package com.birthday.app.tenant.controller

import com.birthday.app.birthday.scheduler.WorkspaceSyncResult
import com.birthday.app.birthday.scheduler.WorkspaceSyncService
import com.birthday.app.colleague.dto.MemberRow
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.tenant.dto.TransferAdminForm
import com.birthday.app.tenant.dto.WorkspaceCreateForm
import com.birthday.app.tenant.dto.WorkspaceSettingsForm
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.service.TransferAdminException
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpSession
import jakarta.validation.Valid
import org.springframework.http.HttpHeaders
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
import org.springframework.web.util.UriComponentsBuilder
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
    private val syncService: WorkspaceSyncService,
) {

    @GetMapping("/new")
    fun createPage(authentication: Authentication, session: HttpSession, model: Model): String {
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

    /**
     * Переключение активного workspace (navbar-dropdown). Возврат — на страницу-источник
     * переключения (Referer) с same-origin-валидацией: host Referer обязан совпадать с host
     * текущего запроса (иначе — open redirect через подделанный заголовок), путь берётся
     * только из Referer. Workspace-scoped путь (/workspaces/{id}/...) маппится на
     * эквивалентную страницу НОВОЙ команды (иначе пользователь попадал бы на страницу
     * СТАРОЙ команды при уже переключённом navbar). Нет Referer / чужой host / битый
     * заголовок / корень сайта → `/dashboard`.
     * Контракт без изменений: POST + CSRF, изоляция — в activateWorkspace (чужой → 403).
     */
    @PostMapping("/{id}/activate")
    fun activate(
        @PathVariable id: Long,
        authentication: Authentication,
        session: HttpSession,
        request: HttpServletRequest,
    ): String {
        workspaceService.activateWorkspace(id, currentUserId(authentication), session)
        return "redirect:" + contextReturnPath(request, id)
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

        val settings = workspaceService.getSettings(id, userId)
        model.addAttribute("form", settings.form)
        model.addAttribute("inviteCode", settings.inviteCode)
        val members = memberService.listMembers(id, userId)
        model.addAttribute("members", members)
        model.addAttribute("transferCandidates", transferCandidates(members, id, userId))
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
        val members = memberService.listMembers(workspaceId, userId)
        model.addAttribute("members", members)
        model.addAttribute("transferCandidates", transferCandidates(members, workspaceId, userId))
        model.addAttribute("workspaceId", workspaceId)
        return "user/workspaces/settings"
    }

    /**
     * Кандидаты передачи прав администратора: заявленные коллеги (claimed — с учётной
     * записью) без роли ADMIN, кроме самого actor'а (себе передать права нельзя — проверка
     * и в сервисе; UI не предлагает заведомо некорректный вариант).
     */
    private fun transferCandidates(members: List<MemberRow>, workspaceId: Long, userId: Long): List<MemberRow> {
        val myMemberId = workspaceService.findMemberId(workspaceId, userId)
        return members.filter { it.claimed && it.role != WorkspaceMemberRole.ADMIN && it.id != myMemberId }
    }

    /**
     * Ручная синхронизация дней рождения команды (только ADMIN — изоляция в
     * [WorkspaceSyncService.syncWorkspace]: MEMBER / чужой workspace → 403). Прогон — под тем
     * же advisory-локом, что и cron; rate-limit — не чаще раза в минуту на команду. Результат —
     * flash на странице настроек: счётчики («Создано событий: N; сборов запущено: M;
     * пропущено (нет treasurer): K») либо дружелюбная ошибка (лок занят — «Синхронизация уже
     * идет, подождите»; лимит; невалидный TZ команды).
     */
    @PostMapping("/{id}/sync")
    fun sync(
        @PathVariable id: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        val result = syncService.syncWorkspace(id, userId)
        when (result.status) {
            WorkspaceSyncResult.Status.SUCCESS -> redirectAttributes.addFlashAttribute(
                "syncResult",
                "Создано событий: ${result.createdEvents}; сборов запущено: ${result.fundraisingStarted}; " +
                    "пропущено (нет treasurer): ${result.skippedNoTreasurer}",
            )
            WorkspaceSyncResult.Status.BUSY -> redirectAttributes.addFlashAttribute("syncError", SYNC_BUSY_MESSAGE)
            WorkspaceSyncResult.Status.RATE_LIMITED ->
                redirectAttributes.addFlashAttribute("syncError", SYNC_RATE_LIMIT_MESSAGE)
            WorkspaceSyncResult.Status.ERROR -> redirectAttributes.addFlashAttribute(
                "syncError", result.message ?: "Не удалось выполнить синхронизацию команды",
            )
        }
        return "redirect:/workspaces/$id/settings"
    }

    /**
     * Передача прав администратора команды (только ADMIN — изоляция в
     * [WorkspaceService.transferAdmin]: MEMBER / чужой workspace → 403). Цель — заявленный
     * коллега этой команды; опционально actor понижается до MEMBER («передать права и стать
     * участником» — confirm в UI). Бизнес-ошибки (незаявленная цель / сам себе / гард
     * последнего ADMIN) — flash-ошибка на странице настроек (паттерн удаления коллеги).
     */
    @PostMapping("/{id}/transfer-admin")
    fun transferAdmin(
        @PathVariable id: Long,
        @ModelAttribute("transferForm") @Valid form: TransferAdminForm,
        binding: BindingResult,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        if (binding.hasErrors()) {
            redirectAttributes.addFlashAttribute("transferError", "Выберите коллегу, которому передаёте права")
            return "redirect:/workspaces/$id/settings"
        }
        try {
            workspaceService.transferAdmin(id, userId, form.targetMemberId!!, form.demoteSelf)
            redirectAttributes.addFlashAttribute(
                "transferSuccess",
                if (form.demoteSelf) "Права переданы — вы стали участником команды"
                else "Права администратора переданы",
            )
            // После понижения себя actor больше не ADMIN — страница настроек для него
            // недоступна (403), поэтому при понижении редирект на дашборд (flash рендерится
            // там); без понижения — остаётся на странице настроек.
            return if (form.demoteSelf) "redirect:/dashboard" else "redirect:/workspaces/$id/settings"
        } catch (e: TransferAdminException) {
            redirectAttributes.addFlashAttribute("transferError", e.message)
            return "redirect:/workspaces/$id/settings"
        }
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

    /** Путь возврата после переключения: Referer только с текущего host, иначе дашборд. */
    private fun contextReturnPath(request: HttpServletRequest, newWorkspaceId: Long): String {
        val referer = request.getHeader(HttpHeaders.REFERER) ?: return DASHBOARD_PATH
        val uri = try {
            UriComponentsBuilder.fromUriString(referer).build()
        } catch (e: IllegalArgumentException) {
            return DASHBOARD_PATH
        }
        val refererHost = uri.host ?: return DASHBOARD_PATH
        if (!refererHost.equals(request.serverName, ignoreCase = true)) {
            return DASHBOARD_PATH
        }
        val path = uri.path.orEmpty()
        if (path.isBlank() || path == "/") return DASHBOARD_PATH
        return remapWorkspacePath(path, newWorkspaceId)
    }

    /**
     * Workspace-scoped путь Referер → эквивалентная страница новой команды:
     * `/workspaces/{число}` и вложенные получают id новой команды. Если в хвосте есть
     * entity-сегмент (числовой сегмент — id конкретной сущности: `/events/5/collections`,
     * `/members/7/edit`), она принадлежит СТАРОЙ команде и переход по ней в новой команде
     * привёл бы к 403 — хвост заменяется на `/events` (листинг событий новой команды).
     * Хвосты без числовых сегментов (`/events`, `/members`, `/settings`, пустой) — as-is.
     * Всё остальное (`/dashboard`, `/workspaces/abc/...`, `/workspaces/new`,
     * `/workspaces/13extra`) — as-is: matchEntire + `\d+` с якорями пропускает пути,
     * где после цифр следует не-цифра; query/fragment в path не попадают
     * (UriComponentsBuilder их отделяет).
     */
    private fun remapWorkspacePath(path: String, newWorkspaceId: Long): String {
        val match = WORKSPACE_PATH_REGEX.matchEntire(path) ?: return path
        val suffix = match.groupValues[2] // "" для /workspaces/13, "/events/5" для вложенного
        val tail = if (hasEntitySegment(suffix)) EVENTS_PATH else suffix
        return "/workspaces/$newWorkspaceId$tail"
    }

    /** Хвост содержит id-сегмент сущности: непустой сегмент, целиком состоящий из цифр. */
    private fun hasEntitySegment(suffix: String): Boolean =
        suffix.split('/').any { it.isNotEmpty() && it.all { c -> c.isDigit() } }

    private fun currentUserId(authentication: Authentication): Long =
        userRepository.findByEmail(authentication.name)?.id
            ?: throw AccessDeniedException("Пользователь не найден: ${authentication.name}")

    companion object {
        /** Fallback возврата после переключения команды (нет/чужой Referer). */
        private const val DASHBOARD_PATH = "/dashboard"

        /** Workspace-scoped путь Referер: /workspaces/{id} и вложенные (/workspaces/13/events/5). */
        private val WORKSPACE_PATH_REGEX = Regex("""^/workspaces/(\d+)(/.*)?$""")

        /** Листинг событий — эквивалент для entity-страниц старой команды. */
        private const val EVENTS_PATH = "/events"

        /** Верхняя возрастная граница ДР создателя команды (реалистичный максимум). */
        const val MAX_AGE_YEARS = 120L

        const val INVALID_TIMEZONE_MESSAGE = "Невалидный часовой пояс (например, Europe/Moscow)"
        const val WINDOW_MESSAGE = "Окно сбора не может быть больше окна вишлиста"

        /** Advisory-лок занят (крон / другой ручной прогон) — дружелюбное сообщение, не ошибка. */
        const val SYNC_BUSY_MESSAGE = "Синхронизация уже идет, подождите"

        /** Rate-limit ручной синхронизации: не чаще одного прогона в минуту на команду. */
        const val SYNC_RATE_LIMIT_MESSAGE = "Синхронизация запускается не чаще одного раза в минуту — подождите"
    }
}
