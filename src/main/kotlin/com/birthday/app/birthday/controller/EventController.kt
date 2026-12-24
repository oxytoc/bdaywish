package com.birthday.app.birthday.controller

import com.birthday.app.birthday.dto.EventCreateForm
import com.birthday.app.birthday.dto.EventRow
import com.birthday.app.birthday.service.BirthdayEventDuplicateException
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.InvalidEventTransitionException
import com.birthday.app.colleague.service.MemberService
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
 * События дня рождения команды (PLAN.md §5 M3, §6 сценарий 2).
 *
 * Изоляция (правило 1 AGENTS.md): все операции проверяют членство/роль в [EventService] —
 * чужой workspace → [AccessDeniedException] → 403. Список доступен всем членам (со своим
 * anti-spoiler-фильтром: именинник не видит своих активных событий — [EventService.listEventsForUser]);
 * создание события и запрос вишлиста — только ADMIN.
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
) {

    /** Список событий — всем членам workspace (чужой → 403 в сервисе; anti-spoiler — в сервисе). */
    @GetMapping
    fun list(@PathVariable workspaceId: Long, authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        val members = memberService.listMembers(workspaceId, userId)
        val names = members.associate { it.id!! to it.displayName }
        val events = eventService.listEventsForUser(workspaceId, userId).map { event ->
            EventRow(
                id = event.id!!,
                eventDate = event.eventDate,
                birthdayMemberName = names[event.birthdayMemberId] ?: FALLBACK_MEMBER_NAME,
                status = event.status,
                wishType = event.wishType,
            )
        }
        model.addAttribute("events", events)
        model.addAttribute("isAdmin", workspaceService.roleInWorkspace(workspaceId, userId) == WorkspaceMemberRole.ADMIN)
        model.addAttribute("workspaceId", workspaceId)
        return "events/list"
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
        return "events/new"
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
            return "events/new"
        }
        return try {
            eventService.createEvent(workspaceId, form.birthdayMemberId!!, form.year!!, userId)
            redirectAttributes.addFlashAttribute("eventSuccess", "Событие создано")
            "redirect:/workspaces/$workspaceId/events"
        } catch (e: BirthdayEventDuplicateException) {
            // Дубль (member, event_date) — ошибка поля `year` (паттерн MemberController email.duplicate).
            model.addAttribute("members", memberService.listMembers(workspaceId, userId))
            binding.rejectValue("year", "event.duplicate", DUPLICATE_EVENT_MESSAGE)
            "events/new"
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

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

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

    companion object {
        const val DUPLICATE_EVENT_MESSAGE = "Событие на этот год уже существует"
        private const val FALLBACK_MEMBER_NAME = "Коллега"
    }
}