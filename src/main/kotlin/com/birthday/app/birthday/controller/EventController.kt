package com.birthday.app.birthday.controller

import com.birthday.app.birthday.dto.EventCreateForm
import com.birthday.app.birthday.dto.EventRow
import com.birthday.app.birthday.dto.EventSettingsForm
import com.birthday.app.birthday.dto.TreasurerAssignmentForm
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.service.BirthdayEventDuplicateException
import com.birthday.app.birthday.service.BirthdayMemberTreasurerException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.InvalidEventTransitionException
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.payment.service.PaymentDetailsResolver
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.WorkspaceMemberRole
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

/**
 * События дня рождения команды (PLAN.md §5 M3–M5, §6 сценарий 2).
 *
 * Изоляция (правило 1 AGENTS.md): все операции проверяют членство/роль в [EventService] —
 * чужой workspace → [AccessDeniedException] → 403. Список доступен всем членам (со своим
 * anti-spoiler-фильтром: именинник не видит своих активных событий — [EventService.listEventsForUser]);
 * создание события и запрос вишлиста — только ADMIN.
 *
 * M5 (§5, §3 п.3): детальная страница события (`/{eventId}` — treasurer + кастомные реквизиты
 * сбора; anti-spoiler (b): именинник не видит детали своего активного события) и её сохранение
 * (`/{eventId}/settings`, ADMIN). Таблица сбора — отдельный
 * [com.birthday.app.payment.controller.CollectionController] (`/{eventId}/collections`).
 *
 * Все POST-формы закрыты CSRF (SecurityConfig); скрытый `_csrf` добавляет Spring Security
 * через th:action (правило 3 AGENTS.md). Ссылку на `/wish/{token}` UI в M3 НЕ показывает —
 * доставка ссылки имениннику через уведомления (Email/VK) — M4.
 */
@Controller
@RequestMapping("/workspaces/{workspaceId}/events")
class EventController(
    private val eventService: EventService,
    private val workspaceService: WorkspaceService,
    private val memberService: MemberService,
    private val userRepository: UserRepository,
    private val paymentService: PaymentService,
) {

    /** Список событий — всем членам workspace (чужой → 403 в сервисе; anti-spoiler — в сервисе). */
    @GetMapping
    fun list(@PathVariable workspaceId: Long, authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        val members = memberService.listMembers(workspaceId, userId)
        val names = members.associate { it.id to it.displayName }
        val events = eventService.listEventsForUser(workspaceId, userId).map { event ->
            EventRow(
                id = event.id!!,
                eventDate = event.eventDate,
                birthdayMemberName = names[event.birthdayMemberId] ?: FALLBACK_MEMBER_NAME,
                status = event.status,
                wishType = event.wishType,
                // M5 (§5): warning-бейдж админу «нет treasurer'а» — FUNDRAISING без treasurer'а
                // кроном не запустится (§4.4); рендерится только при isAdmin.
                treasurerMissing = event.treasurerMemberId == null && event.status != BirthdayEventStatus.COMPLETED,
            )
        }
        model.addAttribute("events", events)
        val isAdmin = workspaceService.roleInWorkspace(workspaceId, userId) == WorkspaceMemberRole.ADMIN
        model.addAttribute("isAdmin", isAdmin)
        // M7.1 (§13.14: управление ≠ просмотр): нейтральный блок ADMIN-имениннику — назначить
        // treasurer'а своего события, НЕ раскрывая его детали (anti-spoiler (b) сохраняется:
        // своё активное событие в таблице скрыто, в блоке нет статуса/вишлиста/сумм).
        if (isAdmin) {
            eventService.getOwnTreasurerBlock(workspaceId, userId)?.let {
                model.addAttribute("ownTreasurer", it)
            }
        }
        model.addAttribute("workspaceId", workspaceId)
        return "user/events/list"
    }

    /** Форма создания события (только ADMIN — проверка в сервисе при POST). */
    @GetMapping("/new")
    fun createPage(@PathVariable workspaceId: Long, authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        requireAdmin(workspaceId, userId)
        model.addAttribute("members", memberService.listMembers(workspaceId, userId))
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", EventCreateForm(year = LocalDate.now().year))
        }
        model.addAttribute("workspaceId", workspaceId)
        return "admin/events/new"
    }

    @PostMapping("/new")
    fun create(
        @PathVariable workspaceId: Long,
        @ModelAttribute("form") @Valid form: EventCreateForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        requireAdmin(workspaceId, userId)
        if (binding.hasErrors()) {
            model.addAttribute("members", memberService.listMembers(workspaceId, userId))
            return "admin/events/new"
        }
        return try {
            eventService.createEvent(workspaceId, form.birthdayMemberId!!, form.year!!, userId)
            redirectAttributes.addFlashAttribute("eventSuccess", "Событие создано")
            "redirect:/workspaces/$workspaceId/events"
        } catch (e: BirthdayEventDuplicateException) {
            // Дубль (member, event_date) — ошибка поля `year` (паттерн MemberController email.duplicate).
            model.addAttribute("members", memberService.listMembers(workspaceId, userId))
            binding.rejectValue("year", "event.duplicate", DUPLICATE_EVENT_MESSAGE)
            "admin/events/new"
        }
        // AccessDeniedException (member не из этого workspace / не ADMIN) → 403 — не ловим.
    }

    /**
     * Ручной переход UPCOMING → WISH_REQUESTED (только ADMIN; «Запросить вишлист»).
     * В M3 — admin-override до крона M4 (крон отправит опрос сам); уведомления не шлёт.
     * Недопустимый переход → flash-ошибка на списке ([InvalidEventTransitionException]).
     */
    @PostMapping("/{eventId}/request-wish")
    fun requestWish(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        return try {
            eventService.markWishRequested(eventId, workspaceId, currentUserId(authentication))
            redirectAttributes.addFlashAttribute("eventSuccess", "Вишлист запрошен")
            "redirect:/workspaces/$workspaceId/events"
        } catch (e: InvalidEventTransitionException) {
            redirectAttributes.addFlashAttribute("eventError", e.message)
            "redirect:/workspaces/$workspaceId/events"
        }
    }

    /**
     * Выслать новую ссылку вишлиста (M7.3, §13.15; только ADMIN): новый magic_token + TTL,
     * `magicTokenConsumedAt` → NULL, WISH_REQUEST имениннику в outbox (remind_no + 1,
     * идемпотентно уникатом V7 + pessimistic-локом строки). Старый токен аннулируется —
     * ссылка доставляется имениннику уведомлением (Email/VK), в UI НЕ показывается.
     *
     * Допустимо для WISH_REQUESTED/WISH_RECEIVED (форма ещё принимает вишлист): и для
     * погашенного токена (именинник хочет изменить сохранённый вишлист), и для живого
     * (потерял ссылку — паттерн invite-resend §13.13). Для FUNDRAISING/COMPLETED —
     * flash-ошибка ([InvalidEventTransitionException]). Не-ADMIN / чужой workspace → 403
     * в сервисе (изоляция, правило 1 AGENTS.md).
     */
    @PostMapping("/{eventId}/resend-wish-link")
    fun resendWishLink(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        return try {
            eventService.resendWishLink(workspaceId, eventId, currentUserId(authentication))
            redirectAttributes.addFlashAttribute("eventSuccess", "Новая ссылка вишлиста отправлена")
            "redirect:/workspaces/$workspaceId/events"
        } catch (e: InvalidEventTransitionException) {
            redirectAttributes.addFlashAttribute("eventError", e.message)
            "redirect:/workspaces/$workspaceId/events"
        }
        // AccessDeniedException (не ADMIN / чужой workspace / чужое событие) → 403 — не ловим.
    }

    /**
     * Назначение treasurer'а события (M7.1, PLAN §5, §13.14: **управление ≠ просмотр**) —
     * нейтральный путь для ADMIN-именинника: назначить ответственного за сбор своего события
     * можно, НЕ открывая его детали (anti-spoiler (b): [detail] для своего активного события
     * по-прежнему 403). НЕ вызывает [com.birthday.app.birthday.service.EventService.getEventDetail]
     * и не возвращает wish/статус/взносы — только факт назначения (redirect на список событий
     * + flash «Ответственный назначен»).
     *
     * Именинник не может быть treasurer'ом ([BirthdayMemberTreasurerException] → flash-ошибка
     * на списке); пустая форма → flash-ошибка валидации; не-ADMIN / чужой workspace / чужое
     * событие / treasurer вне workspace → 403 в сервисе (изоляция, правило 1 AGENTS.md).
     */
    @PostMapping("/{eventId}/treasurer")
    fun assignTreasurer(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        @ModelAttribute("treasurerForm") @Valid form: TreasurerAssignmentForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        requireAdmin(workspaceId, userId)
        if (binding.hasErrors()) {
            redirectAttributes.addFlashAttribute("eventError", "Выберите ответственного за сбор")
            return "redirect:/workspaces/$workspaceId/events"
        }
        return try {
            eventService.assignTreasurer(workspaceId, eventId, userId, form.treasurerMemberId!!)
            redirectAttributes.addFlashAttribute("eventSuccess", "Ответственный назначен")
            "redirect:/workspaces/$workspaceId/events"
        } catch (e: BirthdayMemberTreasurerException) {
            // Именинник не может быть ответственным за свой сбор — flash-ошибка на списке.
            redirectAttributes.addFlashAttribute("eventError", e.message)
            "redirect:/workspaces/$workspaceId/events"
        }
        // AccessDeniedException (не ADMIN / чужой workspace / чужое событие / treasurer вне
        // workspace) → 403 — не ловим.
    }

    /**
     * Детальная страница события (PLAN.md §5 M5, §3 п.3): информация + treasurer + кастомные
     * реквизиты сбора (форма — только ADMIN; сохранение — [saveSettings]). Доступ — члену
     * workspace; anti-spoiler (b): залогиненный именинник не видит детали своего активного
     * события (403 в сервисе, §7). Чужой workspace → 403.
     */
    @GetMapping("/{eventId}")
    fun detail(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        val detail = eventService.getEventDetail(workspaceId, eventId, userId)
        model.addAttribute("detail", detail)
        val members = memberService.listMembers(workspaceId, userId)
        // M7.1 (§0.2 п.2): именинник НЕ попадает в select кандидатов treasurer'а — сервис всё
        // равно отклоняет такое назначение (BirthdayMemberTreasurerException), UI не предлагает
        // заведомо невалидный вариант; подсказка — events/detail.html.
        model.addAttribute("members", members.filter { it.id != detail.birthdayMemberId })
        val isAdmin = workspaceService.roleInWorkspace(workspaceId, userId) == WorkspaceMemberRole.ADMIN
        model.addAttribute("isAdmin", isAdmin)
        if (!model.containsAttribute("form")) {
            model.addAttribute(
                "form",
                EventSettingsForm(
                    treasurerMemberId = detail.treasurerMemberId,
                    paymentMethod = detail.customPaymentMethod?.name,
                    paymentAccount = detail.customPaymentAccount,
                    paymentBank = detail.customPaymentBank,
                ),
            )
        }
        // Права на таблицу сбора (§13.7): ADMIN workspace или treasurer ЭТОГО события —
        // для ссылки на /collections (доступ всё равно проверяется PaymentService).
        // MemberRow не содержит userId — свой member ищем отдельным запросом
        // (findMember; членство уже проверено getEventDetail → requireMember выше).
        val myMemberId = memberService.findMember(workspaceId, userId)?.id
        model.addAttribute(
            "canManageCollections",
            detail.hasCollections && (isAdmin || (myMemberId != null && detail.treasurerMemberId == myMemberId)),
        )
        // M7.5 (§0.2 п.6): карточка «Ваш взнос» — ТОЛЬКО у плательщика этого события (у кого
        // ЕСТЬ взнос; у member'а без взноса — null, карточка не рендерится). Anti-spoiler не
        // ломается: плательщик ≠ именинник (взносы создаются для всех КРОМЕ него), а своё
        // активное событие именинник и так не видит — 403 выше в getEventDetail.
        paymentService.getMyEventContribution(workspaceId, eventId, userId)?.let {
            model.addAttribute("myContribution", it)
        }
        return "user/events/detail"
    }

    /**
     * Сохранение настроек события (только ADMIN; §5 M5, §3 п.3): treasurer сбора + кастомные
     * реквизиты `custom_payment_details` (per-field override реквизитов workspace). Переназначение
     * treasurer'а допустимо до и после FUNDRAISING. Невалидный paymentMethod / превышение длины
     * реквизитов → ошибка формы; treasurer == именинник события → ошибка поля `treasurerMemberId`
     * (MINOR-1 ревью M5: [BirthdayMemberTreasurerException]); treasurer не из workspace /
     * чужое событие → 403 в сервисе (изоляция, правило 1).
     */
    @PostMapping("/{eventId}/settings")
    fun saveSettings(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        @ModelAttribute("form") @Valid form: EventSettingsForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        requireAdmin(workspaceId, userId)
        val method = form.paymentMethod?.trim()?.takeIf { it.isNotEmpty() }
        if (method != null && method !in VALID_PAYMENT_METHODS) {
            binding.rejectValue("paymentMethod", "paymentMethod.invalid", INVALID_PAYMENT_METHOD_MESSAGE)
        }
        if (binding.hasErrors()) {
            // Перерисовка детали с ошибками формы (submitted-значение сохраняется в @ModelAttribute).
            return rerenderDetail(workspaceId, eventId, userId, model)
        }
        return try {
            eventService.updateEventSettings(
                workspaceId,
                eventId,
                userId,
                treasurerMemberId = form.treasurerMemberId,
                customPaymentDetails = buildCustomDetails(method, form),
            )
            redirectAttributes.addFlashAttribute("eventSuccess", "Настройки события сохранены")
            "redirect:/workspaces/$workspaceId/events/$eventId"
        } catch (e: BirthdayMemberTreasurerException) {
            // Именинник не может быть treasurer'ом своего события (MINOR-1 ревью M5) —
            // ошибка поля формы, деталь перерисовывается.
            binding.rejectValue("treasurerMemberId", "treasurer.isBirthdayMember", BirthdayMemberTreasurerException.MESSAGE)
            rerenderDetail(workspaceId, eventId, userId, model)
        }
        // AccessDeniedException (member не из этого workspace / не ADMIN / чужое событие) → 403 — не ловим.
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /**
     * Перерисовка страницы события с ошибками формы (detail + members + isAdmin — requireAdmin
     * уже пройден; submitted-значение сохраняется в `@ModelAttribute form`).
     */
    private fun rerenderDetail(workspaceId: Long, eventId: Long, userId: Long, model: Model): String {
        val detail = eventService.getEventDetail(workspaceId, eventId, userId)
        model.addAttribute("detail", detail)
        // M7.1: как в [detail] — именинник исключается из кандидатов treasurer'а.
        model.addAttribute(
            "members",
            memberService.listMembers(workspaceId, userId).filter { it.id != detail.birthdayMemberId },
        )
        model.addAttribute("isAdmin", true) // requireAdmin уже пройден
        // M7.5: как в [detail] — карточка «Ваш взнос» ADMIN'а-плательщика (если он платил).
        paymentService.getMyEventContribution(workspaceId, eventId, userId)?.let {
            model.addAttribute("myContribution", it)
        }
        return "user/events/detail"
    }

    private fun requireAdmin(workspaceId: Long, userId: Long) {
        if (workspaceService.roleInWorkspace(workspaceId, userId) != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException("Доступно только администратору команды")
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

    /**
     * Сборка `custom_payment_details` (jsonb) из формы: per-field override реквизитов workspace
     * (§4.4). Все поля пустые → null (override нет — используются реквизиты команды); иначе map
     * из непустых ключей `{method, account, bank}` (формат читает [PaymentDetailsResolver]).
     */
    private fun buildCustomDetails(method: String?, form: EventSettingsForm): Map<String, Any>? {
        val account = form.paymentAccount?.trim()?.takeIf { it.isNotEmpty() }
        val bank = form.paymentBank?.trim()?.takeIf { it.isNotEmpty() }
        if (method == null && account == null && bank == null) return null
        return buildMap {
            method?.let { put(PaymentDetailsResolver.KEY_METHOD, it) }
            account?.let { put(PaymentDetailsResolver.KEY_ACCOUNT, it) }
            bank?.let { put(PaymentDetailsResolver.KEY_BANK, it) }
        }
    }

    companion object {
        const val DUPLICATE_EVENT_MESSAGE = "Событие на этот год уже существует"
        const val INVALID_PAYMENT_METHOD_MESSAGE = "Некорректный способ оплаты"
        private val VALID_PAYMENT_METHODS = setOf(
            PaymentMethodType.PHONE_SBP.name,
            PaymentMethodType.CARD.name,
        )
        private const val FALLBACK_MEMBER_NAME = "Коллега"
    }
}