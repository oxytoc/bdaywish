package com.birthday.app.tenant.controller

import com.birthday.app.tenant.dto.WorkspaceJoinForm
import com.birthday.app.tenant.service.WorkspaceJoinEmailTakenException
import com.birthday.app.tenant.service.WorkspaceJoinResult
import com.birthday.app.tenant.service.WorkspaceJoinService
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpSession
import jakarta.validation.Valid
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.LocalDate

/**
 * Присоединение к команде по invite-коду: форма `GET /join` и обработка `POST /join`.
 *
 * Эндпоинт доступен только аутентифицированным (цепочка безопасности: `/join` не в списке
 * permitAll → анонимный GET редиректит на страницу входа, а сохранённый запрос возвращает
 * на `/join` после логина). Лимит попыток — пер-пользовательский (JoinRateLimiter, вызывается
 * первым в сервисе); перебор кодов отсечён и лимитом, и длиной кода (128 бит).
 *
 * Ошибки — дружелюбные, без 500:
 * - ошибки валидации полей (код, день рождения, согласие) → перерисовка формы с ошибками;
 * - бизнес-случаи (код не найден / уже участник / email занят в команде / лимит) →
 *   перерисовка формы с сообщением сверху (введённые значения сохраняются);
 * - гонка двух одновременных присоединений с одним email (уникальный индекс отклонил INSERT) →
 *   [WorkspaceJoinEmailTakenException] ловится здесь же: транзакция откатилась штатно,
 *   рисуется то же сообщение «email уже занят»;
 * - успех → редирект на дашборд с flash «Вы присоединились к команде {name}».
 */
@Controller
@RequestMapping("/join")
class JoinController(
    private val joinService: WorkspaceJoinService,
    private val workspaceService: WorkspaceService,
    private val userRepository: UserRepository,
) {

    /** Форма присоединения (доступна всем аутентифицированным — и участникам, и новичкам). */
    @GetMapping
    fun joinPage(authentication: Authentication, session: HttpSession, model: Model): String {
        addNavbarModel(authentication, session, model)
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", WorkspaceJoinForm())
        }
        return "user/join"
    }

    /**
     * Обработка формы: валидация полей → сервис (лимит попыток, код, дубли) → редирект либо
     * перерисовка формы с сообщением.
     */
    @PostMapping
    fun join(
        @ModelAttribute("form") @Valid form: WorkspaceJoinForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        addNavbarModel(authentication, session, model)
        rejectTooOldBirthDate(binding, form.birthDate)
        if (binding.hasErrors()) {
            return "user/join"
        }

        val birthDate = form.birthDate!!
        val result = try {
            joinService.join(form.inviteCode, currentUserId(authentication), birthDate)
        } catch (e: WorkspaceJoinEmailTakenException) {
            // Гонка двух одновременных присоединений с одним email: частичный уникальный
            // индекс отклонил INSERT, транзакция откатилась штатно — дружелюбная ошибка формы.
            model.addAttribute("joinError", EMAIL_TAKEN_MESSAGE)
            return "user/join"
        }
        when (result.status) {
            WorkspaceJoinResult.Status.JOINED -> {
                val message = "Вы присоединились к команде ${result.workspaceName}"
                redirectAttributes.addFlashAttribute("joinSuccess", message)
                return "redirect:/dashboard"
            }
            else -> {
                model.addAttribute("joinError", messageFor(result.status))
                return "user/join"
            }
        }
    }

    /** Дружелюбные сообщения бизнес-случаев (без раскрытия внутренних деталей). */
    private fun messageFor(status: WorkspaceJoinResult.Status): String = when (status) {
        WorkspaceJoinResult.Status.CODE_NOT_FOUND -> CODE_NOT_FOUND_MESSAGE
        WorkspaceJoinResult.Status.ALREADY_MEMBER -> ALREADY_MEMBER_MESSAGE
        WorkspaceJoinResult.Status.EMAIL_TAKEN -> EMAIL_TAKEN_MESSAGE
        WorkspaceJoinResult.Status.RATE_LIMITED -> RATE_LIMITED_MESSAGE
        WorkspaceJoinResult.Status.JOINED -> error("Успех обрабатывается отдельно")
    }

    /**
     * Верхняя возрастная граница дня рождения (~120 лет) — как у формы создания команды:
     * стандартной jakarta-валидацией «не старше N лет» она не выражается.
     */
    private fun rejectTooOldBirthDate(binding: BindingResult, birthDate: LocalDate?) {
        if (birthDate != null && birthDate.isBefore(LocalDate.now().minusYears(MAX_AGE_YEARS))) {
            binding.rejectValue(
                "birthDate",
                "birthDate.tooOld",
                "Слишком старый день рождения: не более $MAX_AGE_YEARS лет",
            )
        }
    }

    /** Атрибуты navbar (список команд + активный) — как в остальных экранах. */
    private fun addNavbarModel(authentication: Authentication, session: HttpSession, model: Model) {
        val userId = currentUserId(authentication)
        model.addAttribute("isAuthenticated", true)
        model.addAttribute("workspaces", workspaceService.listWorkspacesForUser(userId))
        model.addAttribute("activeWorkspace", workspaceService.getActiveWorkspace(userId, session))
    }

    private fun currentUserId(authentication: Authentication): Long =
        userRepository.findByEmail(authentication.name)?.id
            ?: throw AccessDeniedException("Пользователь не найден: ${authentication.name}")

    companion object {
        /** Верхняя возрастная граница ДР участника (реалистичный максимум). */
        const val MAX_AGE_YEARS = 120L

        const val CODE_NOT_FOUND_MESSAGE = "Команда с таким кодом не найдена — проверьте код приглашения"

        const val ALREADY_MEMBER_MESSAGE = "Вы уже участник этой команды"

        const val EMAIL_TAKEN_MESSAGE =
            "В этой команде уже есть участник с вашим email — попросите администратора связать вашу учётную запись с ним"

        const val RATE_LIMITED_MESSAGE = "Слишком много попыток подряд — подождите минуту и повторите"
    }
}
