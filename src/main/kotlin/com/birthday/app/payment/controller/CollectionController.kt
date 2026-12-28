package com.birthday.app.payment.controller

import com.birthday.app.payment.dto.AmountForm
import com.birthday.app.payment.service.ConfirmResult
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.payment.service.RemindResult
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

/**
 * Таблица сбора и управление взносами (PLAN.md §5 M5, §6 сценарий 3) — для treasurer'а ЭТОГО
 * события и ADMIN'а workspace: список плательщиков со статус-бейджами, подтверждение «Я перевёл»
 * (SENT → CONFIRMED) и изменение суммы (§13.7).
 *
 * Изоляция (правило 1 AGENTS.md): все операции проверяются в [PaymentService] — чужой workspace /
 * не member → 403; MEMBER и treasurer ДРУГОГО события → 403 (права §13.7: сумму и подтверждение
 * меняют только ADMIN команды и treasurer этого сбора). CSRF — скрытый `_csrf` через th:action
 * (правило 3 AGENTS.md); rate-limit не требуется (защищённые пути).
 *
 * «ADMIN команды» = роль ADMIN в конкретном workspace ([WorkspaceMemberRole.ADMIN]) — не
 * системная роль (§13.7, задокументировано в примечаниях M5 PLAN.md).
 */
@Controller
@RequestMapping("/workspaces/{workspaceId}/events/{eventId}/collections")
class CollectionController(
    private val paymentService: PaymentService,
    private val workspaceService: WorkspaceService,
    private val userRepository: UserRepository,
) {

    /** Таблица сбора: плательщики, суммы, статусы, audit-поля, действия (подтверждение/сумма). */
    @GetMapping
    fun list(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("eventId", eventId)
        // Права (treasurer события / ADMIN workspace; чужой → 403) — внутри сервисного listCollections.
        model.addAttribute("collections", paymentService.listCollections(workspaceId, eventId, userId))
        model.addAttribute("isAdmin", workspaceService.roleInWorkspace(workspaceId, userId) == WorkspaceMemberRole.ADMIN)
        return "admin/events/collections"
    }

    /**
     * Подтверждение взноса treasurer'ом / ADMIN'ом (SENT → CONFIRMED + confirmed_at +
     * confirmed_by_member_id) — точечный conditional UPDATE (MINOR-2 ревью M5). Повторный
     * confirm на CONFIRMED — no-op с сообщением (§5 M5); PENDING — ошибка («платёж ещё не
     * отмечен»); статус сменился гонкой между чтением и UPDATE — «Статус уже изменился,
     * обновите страницу». Результат — flash на странице сбора.
     */
    @PostMapping("/{contributionId}/confirm")
    fun confirm(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        @PathVariable contributionId: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        val result = paymentService.confirmContribution(workspaceId, eventId, contributionId, userId)
        val message = when (result) {
            ConfirmResult.CONFIRMED -> "Взнос подтверждён"
            ConfirmResult.ALREADY_CONFIRMED -> "Взнос уже подтверждён ранее"
            ConfirmResult.NOT_SENT_YET -> "Нельзя подтвердить: коллега ещё не отметил перевод"
            ConfirmResult.STATUS_CONFLICT -> "Статус уже изменился, обновите страницу"
        }
        val isError = result == ConfirmResult.NOT_SENT_YET || result == ConfirmResult.STATUS_CONFLICT
        redirectAttributes.addFlashAttribute(if (isError) "collectionError" else "collectionSuccess", message)
        return "redirect:/workspaces/$workspaceId/events/$eventId/collections"
    }

    /**
     * Внеочередное напоминание плательщику (M7.5, §0.2 п.6): кнопка «Напомнить» в строке PENDING
     * таблицы сбора. `PAYMENT_REMINDER` с remind_no = 1 + число существующих напоминаний пары
     * (event, payer) — серия увеличивается повторными кликами; дедуп одного номера — уникат V7.
     * Права §13.7 (treasurer события / ADMIN workspace; MEMBER / treasurer чужого сбора /
     * именинник своего активного события → 403 в сервисе — раньше рендера). Не-PENDING взнос —
     * сообщение об ошибке на таблице (статус не меняется).
     */
    @PostMapping("/{contributionId}/remind")
    fun remind(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        @PathVariable contributionId: Long,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        val result = paymentService.remindPayer(workspaceId, eventId, contributionId, userId)
        val message = when (result) {
            RemindResult.REMINDED -> "Напоминание отправлено плательщику"
            // MINOR-1 ревью M7.5: номер серии был занят (гонка с кроном/кликом) и повтор со
            // сдвинутым номером тоже — честное сообщение вместо ложного «отправлено».
            RemindResult.DUPLICATE -> "Напоминание с этим номером уже в очереди"
            RemindResult.NOT_PENDING -> "Напомнить можно только взнос со статусом «Не сдан»"
        }
        val isError = result != RemindResult.REMINDED
        redirectAttributes.addFlashAttribute(if (isError) "collectionError" else "collectionSuccess", message)
        return "redirect:/workspaces/$workspaceId/events/$eventId/collections"
    }

    /**
     * Изменение суммы взноса (§13.7: только ADMIN команды и treasurer ЭТОГО сбора; MEMBER → 403).
     * Валидация суммы > 0 — форма ([AmountForm]) + defensive `require` в сервисе; audit —
     * `updated_at` (§13.11). Ошибка валидации/суммы ≤ 0 → перерисовка таблицы с сообщением;
     * нет прав → 403 в сервисе (раньше рендера — чужой workspace не получает таблицу).
     */
    @PostMapping("/{contributionId}/amount")
    fun changeAmount(
        @PathVariable workspaceId: Long,
        @PathVariable eventId: Long,
        @PathVariable contributionId: Long,
        @ModelAttribute("amountForm") @Valid form: AmountForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        addNavbarModel(authentication, session, model)
        if (binding.hasErrors()) {
            return rerenderCollections(workspaceId, eventId, userId, model, INVALID_AMOUNT_MESSAGE)
        }
        return try {
            paymentService.changeAmount(workspaceId, eventId, contributionId, userId, form.amount!!)
            redirectAttributes.addFlashAttribute("collectionSuccess", "Сумма взноса изменена")
            "redirect:/workspaces/$workspaceId/events/$eventId/collections"
        } catch (e: IllegalArgumentException) {
            // Defensive (форма уже валидировала): сумма ≤ 0 — сообщение на таблице.
            rerenderCollections(workspaceId, eventId, userId, model, e.message ?: INVALID_AMOUNT_MESSAGE)
        }
        // AccessDeniedException (MEMBER / treasurer чужого события / чужой workspace) → 403 — не ловим.
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн EventController)
    // ------------------------------------------------------------------

    /**
     * Перерисовка таблицы сбора с сообщением об ошибке (валидация суммы). Права проверяются
     * [PaymentService.listCollections] — MEMBER/чужой workspace получает 403 ВМЕСТО рендера
     * чужой таблицы (изоляция раньше отображения ошибки).
     */
    private fun rerenderCollections(
        workspaceId: Long,
        eventId: Long,
        userId: Long,
        model: Model,
        error: String,
    ): String {
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("eventId", eventId)
        model.addAttribute("collections", paymentService.listCollections(workspaceId, eventId, userId))
        model.addAttribute("isAdmin", workspaceService.roleInWorkspace(workspaceId, userId) == WorkspaceMemberRole.ADMIN)
        model.addAttribute("collectionError", error)
        return "admin/events/collections"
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
        const val INVALID_AMOUNT_MESSAGE = "Некорректная сумма взноса"
    }
}