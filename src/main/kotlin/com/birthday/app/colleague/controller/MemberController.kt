package com.birthday.app.colleague.controller

import com.birthday.app.colleague.config.MemberProperties
import com.birthday.app.colleague.dto.MemberCreateForm
import com.birthday.app.colleague.dto.MemberEditForm
import com.birthday.app.colleague.service.LastAdminDeletionException
import com.birthday.app.colleague.service.MemberEmailDuplicateException
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpSession
import jakarta.validation.Valid
import org.slf4j.LoggerFactory
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.multipart.MaxUploadSizeExceededException
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Управление коллегами команды (PLAN.md §5 M2, §6 сценарий 1).
 *
 * Изоляция (правило 1 AGENTS.md): все операции проверяют членство/роль в [MemberService] —
 * чужой workspace → [AccessDeniedException] → 403. Список доступен всем членам; создание /
 * правка / удаление / resend / импорт — только ADMIN.
 *
 * Все POST-формы закрыты CSRF (SecurityConfig); скрытый `_csrf` добавляет Spring Security
 * через th:action (правило 3 AGENTS.md).
 */
@Controller
@RequestMapping("/workspaces/{workspaceId}/members")
class MemberController(
    private val memberService: MemberService,
    private val workspaceService: WorkspaceService,
    private val workspaceRepository: WorkspaceRepository,
    private val userRepository: UserRepository,
    private val memberProperties: MemberProperties,
) {

    private val log = LoggerFactory.getLogger(MemberController::class.java)

    /**
     * Список коллег — всем членам workspace (чужой → 403 в сервисе).
     *
     * Косметика (ревью M2): `invite_sent_at` в шаблон шёл сырым Instant (ISO-8601 UTC,
     * «2026-12-24T18:02:35.370384Z») — пред-форматируем в `dd.MM.yyyy HH:mm` здесь, в контроллере
     * (карта member id → строка). [#temporals не используется: thymeleaf-extras-java8time не
     * подключён.] Зона — TZ workspace (§13.5, workspace.timezone; MINOR-2 ревью M3 — раньше была
     * системная TZ сервера, в Docker — UTC, что давало неверное время не по поясу команды).
     */
    @GetMapping
    fun list(@PathVariable workspaceId: Long, authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        val members = memberService.listMembers(workspaceId, userId)
        val zone = workspaceZone(workspaceId)
        model.addAttribute("members", members)
        model.addAttribute("inviteSentAtFormatted", members.associate { m ->
            m.id to (m.inviteSentAt?.let { INVITE_SENT_FORMATTER.format(it.atZone(zone)) } ?: DASH)
        })
        model.addAttribute("isAdmin", workspaceService.roleInWorkspace(workspaceId, userId) == WorkspaceMemberRole.ADMIN)
        model.addAttribute("workspaceId", workspaceId)
        return "user/members/list"
    }

    /** Форма добавления коллеги (только ADMIN — проверка в сервисе при POST). */
    @GetMapping("/new")
    fun createPage(@PathVariable workspaceId: Long, authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        requireAdmin(workspaceId, userId)
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", MemberCreateForm())
        }
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("isCreate", true)
        return "admin/members/form"
    }

    @PostMapping("/new")
    fun create(
        @PathVariable workspaceId: Long,
        @ModelAttribute("form") @Valid form: MemberCreateForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("isCreate", true)
        requireAdmin(workspaceId, userId)
        return try {
            rejectTooOldBirthDate(binding, form.birthDate)
            if (binding.hasErrors()) {
                "admin/members/form"
            } else {
                memberService.createMember(workspaceId, userId, form)
                "redirect:/workspaces/$workspaceId/members"
            }
        } catch (e: MemberEmailDuplicateException) {
            binding.rejectValue("email", "email.duplicate", DUPLICATE_EMAIL_MESSAGE)
            "admin/members/form"
        }
    }

    /** Форма правки коллеги (только ADMIN). */
    @GetMapping("/{memberId}/edit")
    fun editPage(
        @PathVariable workspaceId: Long,
        @PathVariable memberId: Long,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        requireAdmin(workspaceId, userId)
        // Сущность (не MemberRow): форме правки нужен notifyChannels (PLAN.md §5 M8.4 —
        // сущность в модель не кладётся, контроллер строит из неё MemberEditForm).
        val member = memberService.findMemberForEdit(workspaceId, memberId, userId)
        if (!model.containsAttribute("form")) {
            model.addAttribute(
                "form",
                MemberEditForm(
                    displayName = member.displayName,
                    birthDate = member.birthDate,
                    email = member.email ?: "",
                    notifyChannels = member.notifyChannels,
                ),
            )
        }
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("memberId", memberId)
        model.addAttribute("isCreate", false)
        return "admin/members/form"
    }

    @PostMapping("/{memberId}/edit")
    fun edit(
        @PathVariable workspaceId: Long,
        @PathVariable memberId: Long,
        @ModelAttribute("form") @Valid form: MemberEditForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("memberId", memberId)
        model.addAttribute("isCreate", false)
        requireAdmin(workspaceId, userId)
        return try {
            rejectTooOldBirthDate(binding, form.birthDate)
            if (binding.hasErrors()) {
                "admin/members/form"
            } else {
                memberService.updateMember(workspaceId, memberId, userId, form)
                "redirect:/workspaces/$workspaceId/members"
            }
        } catch (e: MemberEmailDuplicateException) {
            binding.rejectValue("email", "email.duplicate", DUPLICATE_EMAIL_MESSAGE)
            "admin/members/form"
        }
    }

    /**
     * Удаление коллеги (только ADMIN); confirm() в UI. Каскады — на уровне БД (§4).
     * Гард «последний ADMIN» (MINOR-8): [LastAdminDeletionException] → flash-ошибка на списке.
     */
    @PostMapping("/{memberId}/delete")
    fun delete(
        @PathVariable workspaceId: Long,
        @PathVariable memberId: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        return try {
            memberService.deleteMember(workspaceId, memberId, currentUserId(authentication))
            "redirect:/workspaces/$workspaceId/members"
        } catch (e: LastAdminDeletionException) {
            redirectAttributes.addFlashAttribute("deleteError", e.message)
            "redirect:/workspaces/$workspaceId/members"
        }
    }

    /** «Отправить инвайт заново» (только ADMIN): новый invite_token + письмо. */
    @PostMapping("/{memberId}/resend-invite")
    fun resendInvite(@PathVariable workspaceId: Long, @PathVariable memberId: Long, authentication: Authentication): String {
        memberService.resendInvite(workspaceId, memberId, currentUserId(authentication))
        return "redirect:/workspaces/$workspaceId/members"
    }

    /** Форма CSV-импорта (только ADMIN): file input + описание формата. */
    @GetMapping("/import")
    fun importPage(@PathVariable workspaceId: Long, authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        requireAdmin(workspaceId, userId)
        model.addAttribute("workspaceId", workspaceId)
        return "admin/members/import"
    }

    /**
     * CSV-импорт (только ADMIN, multipart). Лимиты: размер файла ≤ app.members.csv-max-bytes
     * (проверяем до парсинга), строки ≤ app.members.csv-max-rows (в сервисе). Частичный импорт:
     * валидные строки создаются, невалидные — отчёт с номерами строк.
     */
    @PostMapping("/import")
    fun importCsv(
        @PathVariable workspaceId: Long,
        @RequestParam("file") file: MultipartFile?,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        requireAdmin(workspaceId, userId)
        model.addAttribute("workspaceId", workspaceId)

        if (file == null || file.isEmpty) {
            model.addAttribute("importError", "Выберите CSV-файл")
            return "admin/members/import"
        }
        if (file.size > memberProperties.csvMaxBytes) {
            model.addAttribute("importError", "Файл больше ${memberProperties.csvMaxBytes} байт")
            return "admin/members/import"
        }
        val content = runCatching { file.inputStream.bufferedReader(Charsets.UTF_8).readText() }
            .getOrElse {
                model.addAttribute("importError", "Не удалось прочитать файл как UTF-8")
                return "admin/members/import"
            }
        model.addAttribute("result", memberService.importCsv(workspaceId, userId, content))
        return "admin/members/import-result"
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Файл больше `spring.servlet.multipart.max-file-size` (транспортный лимит, MINOR-5):
     * вместо голого 500 — то же friendly-сообщение, что и при app-лимите
     * (`app.members.csv-max-bytes`). Транспортный лимит в application.yml должен быть ≥
     * app-лимита, иначе Spring обрывает файл раньше контроллера.
     *
     * ВАЖНО: в @ExceptionHandler-методах @PathVariable НЕ поддерживается (дефолтные
     * argument resolvers [ExceptionHandlerExceptionResolver] не включают
     * RequestPathVariableMethodArgumentResolver) — workspaceId извлекаем из URI запроса.
     */
    @ExceptionHandler(MaxUploadSizeExceededException::class)
    fun handleMaxUploadSize(request: HttpServletRequest, model: Model): String {
        model.addAttribute("workspaceId", workspaceIdFromUri(request.requestURI))
        model.addAttribute("importError", "Файл больше ${memberProperties.csvMaxBytes} байт")
        return "admin/members/import"
    }

    private fun workspaceIdFromUri(uri: String): Long? =
        IMPORT_PATH_REGEX.find(uri)?.groupValues?.get(1)?.toLongOrNull()

    /**
     * TZ workspace для отображения дат/инстантов (§13.5, MINOR-2 ревью M3). Fallback на системную
     * TZ с warn-логом — defensive: workspace гарантированно существует и пользователь в нём member
     * (проверено [MemberService.listMembers] до вызова); null/невалидная TZ невозможна при норме
     * (колонка NOT NULL, дефолт Europe/Moscow), но не роняем список коллег ради косметики.
     */
    private fun workspaceZone(workspaceId: Long): ZoneId {
        val timezone = workspaceRepository.findById(workspaceId).orElse(null)?.timezone
        if (timezone == null) {
            log.warn("Workspace $workspaceId не найден — invite_sent_at форматируется в системной TZ")
            return ZoneId.systemDefault()
        }
        return try {
            ZoneId.of(timezone)
        } catch (e: DateTimeException) {
            log.warn("Невалидная TZ '$timezone' workspace $workspaceId — invite_sent_at форматируется в системной TZ")
            ZoneId.systemDefault()
        }
    }

    private fun requireAdmin(workspaceId: Long, userId: Long) {
        if (workspaceService.roleInWorkspace(workspaceId, userId) != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException("Доступно только администратору команды")
        }
    }

    /** Возрастная граница ДР (~120 лет) — паттерн WorkspaceController. */
    private fun rejectTooOldBirthDate(binding: BindingResult, birthDate: LocalDate?) {
        if (birthDate != null && birthDate.isBefore(LocalDate.now().minusYears(MAX_AGE_YEARS))) {
            binding.rejectValue("birthDate", "birthDate.tooOld", "Слишком старый день рождения: не более $MAX_AGE_YEARS лет")
        }
    }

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
        const val MAX_AGE_YEARS = 120L
        const val DUPLICATE_EMAIL_MESSAGE = "Этот email уже в команде"

        /** Косметика (ревью M2): формат invite_sent_at в списке коллег (dd.MM.yyyy HH:mm). */
        private val INVITE_SENT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")
        private const val DASH = "—"

        /** Извлечение workspaceId из URI импорта — для @ExceptionHandler (MINOR-5). */
        private val IMPORT_PATH_REGEX = Regex("/workspaces/(\\d+)/members/import")
    }
}
