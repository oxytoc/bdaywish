package com.birthday.app.tenant.controller

import com.birthday.app.colleague.service.MemberService
import com.birthday.app.tenant.dto.WorkspaceCreateForm
import com.birthday.app.tenant.dto.WorkspaceSettingsForm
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
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.LocalDate
import java.time.ZoneId

/**
 * Экраны создания и переключения команды (PLAN.md §5 M1.3, §6 сценарий 1).
 *
 * Изоляция (правило 1 AGENTS.md): POST `/workspaces/{id}/activate` проверяет членство
 * в [WorkspaceService.activateWorkspace] — чужой workspace → [AccessDeniedException] → 403
 * (ExceptionHandlerExceptionResolver/ExceptionTranslationFilter Spring Security отдаёт 403;
 * решение: 403, а не редирект — попытка доступа к чужим данным должна быть видима
 * в логах/метриках как ошибка, а не «тихий» редирект).
 *
 * Все POST-формы закрыты CSRF (SecurityConfig); переключение в navbar — обычная
 * форма th:action со скрытым `_csrf` (правило 3 AGENTS.md).
 */
@Controller
@RequestMapping("/workspaces")
class WorkspaceController(
    private val workspaceService: WorkspaceService,
    private val userRepository: UserRepository,
    private val memberService: MemberService,
) {

    @GetMapping("/new")
    fun createPage(authentication: Authentication, session: HttpSession, model: Model): String {
        addNavbarModel(authentication, session, model)
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", WorkspaceCreateForm())
        }
        return "user/workspaces/new"
    }

    @PostMapping("/new")
    fun create(
        @ModelAttribute("form") @Valid form: WorkspaceCreateForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        addNavbarModel(authentication, session, model)
        rejectTooOldBirthDate(binding, form.birthDate)
        if (binding.hasErrors()) {
            return "user/workspaces/new"
        }
        workspaceService.createWorkspace(
            name = form.name,
            creatorUserId = currentUserId(authentication),
            creatorBirthDate = form.birthDate!!,
            creatorDisplayName = null, // displayName берётся из fullName пользователя в сервисе
            session = session,
        )
        return "redirect:/dashboard"
    }

    /** Переключение активного workspace (navbar-dropdown; решение §13.6). */
    @PostMapping("/{id}/activate")
    fun activate(@PathVariable id: Long, authentication: Authentication, session: HttpSession): String {
        workspaceService.activateWorkspace(id, currentUserId(authentication), session)
        return "redirect:/dashboard"
    }

    /**
     * Удаление команды (M6, PLAN.md §5 M6/§13.12): только ADMIN (role-gating в
     * [WorkspaceService.deleteWorkspace] — MEMBER/не-member → 403); каскад всех данных
     * команды — на уровне БД. Кнопка на дашборде (dashboard.html) с JS-подтверждением.
     * После удаления дашборд покажет fallback (следующая команда или CTA создания).
     */
    @PostMapping("/{id}/delete")
    fun delete(@PathVariable id: Long, authentication: Authentication): String {
        workspaceService.deleteWorkspace(id, currentUserId(authentication))
        return "redirect:/dashboard"
    }

    /**
     * Страница настроек команды (только ADMIN — изоляция в
     * [WorkspaceService.getSettings]: MEMBER / чужой workspace → 403). Модель: предзаполненная
     * форма, invite-код, кандидаты treasurer'а (все коллеги команды — для каждого события
     * именинник исключается автоматически при создании события).
     */
    @GetMapping("/{id}/settings")
    fun settingsPage(
        @PathVariable id: Long,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        val settings = workspaceService.getSettings(id, userId)
        model.addAttribute("form", settings.form)
        model.addAttribute("inviteCode", settings.inviteCode)
        model.addAttribute("members", memberService.listMembers(id, userId))
        model.addAttribute("workspaceId", id)
        return "user/workspaces/settings"
    }

    /**
     * Сохранение настроек команды (только ADMIN — изоляция в
     * [WorkspaceService.updateSettings]). Кросс-валидации вне jakarta-аннотаций:
     * часовой пояс — валидный ZoneId; окно сбора ≤ окно вишлиста. Ошибки → перерисовка
     * страницы с submitted-значениями (атрибут `form` уже связан @ModelAttribute).
     */
    @PostMapping("/{id}/settings")
    fun saveSettings(
        @PathVariable id: Long,
        @ModelAttribute("form") @Valid form: WorkspaceSettingsForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        validateTimezone(form, binding)
        validateFundraisingWindow(form, binding)
        if (binding.hasErrors()) {
            return rerenderSettings(id, userId, model)
        }
        workspaceService.updateSettings(id, userId, form)
        redirectAttributes.addFlashAttribute("settingsSuccess", "Настройки команды сохранены")
        return "redirect:/workspaces/$id/settings"
    }

    /**
     * Ротация invite-кода (только ADMIN): новый код вместо старого — старый перестаёт
     * находится по `findByInviteCode`. После ротации — редирект на страницу настроек
     * с flash-сообщением (новый код рендерится из свежего чтения БД).
     */
    @PostMapping("/{id}/settings/invite-code/rotate")
    fun rotateInviteCode(
        @PathVariable id: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        workspaceService.rotateInviteCode(id, userId)
        redirectAttributes.addFlashAttribute("inviteCodeRotated", "Invite-код обновлён")
        return "redirect:/workspaces/$id/settings"
    }

    /** Часовой пояс — валидный `ZoneId` (иначе расчёт «за N дней» и кроны сломаются). */
    private fun validateTimezone(form: WorkspaceSettingsForm, binding: BindingResult) {
        val timezone = form.timezone.trim()
        if (timezone.isEmpty() || runCatching { ZoneId.of(timezone) }.isFailure) {
            binding.rejectValue("timezone", "settings.timezone.invalid", INVALID_TIMEZONE_MESSAGE)
        }
    }

    /** Окно сбора не может быть больше окна вишлиста (сбор стартует внутри окна вишлиста). */
    private fun validateFundraisingWindow(form: WorkspaceSettingsForm, binding: BindingResult) {
        val ask = form.askWishDaysBefore
        val fundraising = form.startFundraisingDaysBefore
        if (ask != null && fundraising != null && fundraising > ask) {
            binding.rejectValue("startFundraisingDaysBefore", "settings.window.invalid", WINDOW_MESSAGE)
        }
    }

    /**
     * Перерисовка страницы настроек с ошибками формы: `form` уже в модели (submitted-значения
     * + BindingResult); добавляются invite-код и кандидаты treasurer'а. requireAdmin внутри
     * [WorkspaceService.getSettings] — MEMBER / чужой workspace получают 403 вместо рендера.
     */
    private fun rerenderSettings(workspaceId: Long, userId: Long, model: Model): String {
        val settings = workspaceService.getSettings(workspaceId, userId)
        model.addAttribute("inviteCode", settings.inviteCode)
        model.addAttribute("members", memberService.listMembers(workspaceId, userId))
        model.addAttribute("workspaceId", workspaceId)
        return "user/workspaces/settings"
    }

    /**
     * Возрастная граница ДР создателя (~120 лет): ДР раньше, чем today − 120 лет, — ошибка.
     * Стандартной jakarta-валидации на «не старше N лет» нет, поэтому вручную.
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

    /** Атрибуты navbar (список команд + активный) — как в DashboardController. */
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
        /** Верхняя возрастная граница ДР создателя команды (реалистичный максимум). */
        const val MAX_AGE_YEARS = 120L

        const val INVALID_TIMEZONE_MESSAGE = "Невалидный часовой пояс (например, Europe/Moscow)"
        const val WINDOW_MESSAGE = "Окно сбора не может быть больше окна вишлиста"
    }
}
