package com.birthday.app.user.controller

import com.birthday.app.birthday.service.EventService
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.UserService
import jakarta.servlet.http.HttpSession
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.servlet.mvc.support.RedirectAttributes

/**
 * Дашборд (PLAN.md §5 M1.2–M1.3): email пользователя, бейдж статуса верификации email,
 * карточка активного workspace (название, число members; invite_code — только для роли
 * ADMIN, ревью M1.3 MINOR-6) либо CTA создания команды, если команд нет. Переключение
 * команд — dropdown в navbar (layouts/base.html), списки кладёт [WorkspaceService]
 * с фильтрацией по membership (изоляция, правило 1 AGENTS.md).
 *
 * Логин без email_verified НЕ блокируется (решение M1.2) — вместо блокировки
 * показываем бейдж «подтвердите email».
 *
 * M2-примечание (MINOR-6): когда invite_code станет join-секретом — оценить ротацию
 * кода и строгий role-gating на всех экранах (см. KDoc WorkspaceService).
 *
 * M7.5 (§0.2 п.6, §5 M7.5): блок «Мои взносы» — взносы пользователя как плательщика ПО ВСЕМ
 * его командам (не только активному workspace), событие не COMPLETED; ссылка `/pay/{token}`
 * только для PENDING ([PaymentService.listMyContributions], anti-spoiler: плательщик ≠
 * именинник, wish-текст не раскрывается).
 *
 * M10.4: блок «Приглашения в команду» — входящие инвайты по email пользователя
 * ([MemberService.listPendingInvitesByEmail]); после claim строка привязывается к аккаунту
 * и из выборки выпадает — блок пустеет.
 */
@Controller
class DashboardController(
    private val userService: UserService,
    private val workspaceService: WorkspaceService,
    private val userRepository: UserRepository,
    private val eventService: EventService,
    private val paymentService: PaymentService,
    private val memberService: MemberService,
) {

    @GetMapping("/dashboard")
    fun dashboard(authentication: Authentication, session: HttpSession, model: Model): String {
        val email = authentication.name
        val userId = currentUserId(authentication)

        model.addAttribute("email", email)
        model.addAttribute("emailVerified", userService.isEmailVerified(email))

        // Navbar-атрибуты (isAuthenticated/workspaces/activeWorkspace — NavbarWorkspaceRow)
        // ставит NavbarModelAdvice. Дашборду нужны полные данные активной команды
        // (inviteCode под ADMIN-гейтом, timezone, реквизиты) — собственный атрибут
        // activeWorkspaceData (сущность в navbar-модель не кладём).
        // ИЗОЛЯЦИЯ: активный — с fallback/dangling-логикой
        // (getActiveWorkspace verifies membership перед возвратом — memberCount вызывается
        // только для верифицированного workspace, MINOR-2).
        val active = workspaceService.getActiveWorkspace(userId, session)
        if (active != null) {
            model.addAttribute("activeWorkspaceData", active)
            model.addAttribute("memberCount", workspaceService.memberCount(active.id!!))
            // Роль для role-gating invite_code в шаблоне (только ADMIN видит код, MINOR-6).
            val activeRole = workspaceService.roleInWorkspace(active.id!!, userId)
            model.addAttribute("activeRole", activeRole)
            // M7.1 (§13.14: управление ≠ просмотр): нейтральный блок ADMIN-имениннику активного
            // workspace — назначить treasurer'а своего события БЕЗ спойлерных данных (детали
            // своего активного события остаются 403 — anti-spoiler (b) сохраняется).
            if (activeRole == WorkspaceMemberRole.ADMIN) {
                eventService.getOwnTreasurerBlock(active.id!!, userId)?.let {
                    model.addAttribute("ownTreasurer", it)
                }
            }
        }

        // M7.5 (§0.2 п.6): «Мои взносы» — по ВСЕМ командам пользователя (не только активной),
        // событие не COMPLETED; ссылка /pay/{token} — только для PENDING (одноразовость §13.10).
        // Плательщик никогда не именинник — свой активный сбор блок не раскрывает (anti-spoiler (b)).
        val myContributions = paymentService.listMyContributions(userId)
        if (myContributions.isNotEmpty()) {
            model.addAttribute("myContributions", myContributions)
        }

        // M10.4: «Приглашения в команду» — входящие инвайты по email пользователя
        // (нормализация — внутри сервиса). После claim member привязывается к аккаунту
        // (user_id проставляется, токен гасится) и из выборки выпадает — блок пустеет.
        val teamInvites = memberService.listPendingInvitesByEmail(email)
        if (teamInvites.isNotEmpty()) {
            model.addAttribute("teamInvites", teamInvites)
        }
        return "user/dashboard"
    }

    /**
     * Повторная отправка письма верификации email (M4, PLAN §5 M4) — кнопка «Отправить письмо
     * повторно» на дашборде для **неподтверждённого** email. Выдаёт новый EMAIL_VERIFY-токен
     * (старые гасятся) и отправляет письмо ([UserService.resendVerification]).
     *
     * **Общий ответ во всех случаях** (редирект на дашборд + одинаковый flash): не раскрывает ни
     * статус верификации, ни существование email (PLAN §7, user enumeration — паттерн
     * `/forgot-password`). Rate-limit — [com.birthday.app.config.RateLimitFilter]
     * (`/resend-verification`, `app.rate-limit.resend-verification-per-minute`).
     */
    @PostMapping("/resend-verification")
    fun resendVerification(authentication: Authentication, redirectAttributes: RedirectAttributes): String {
        val userId = userRepository.findByEmail(authentication.name)?.id
        if (userId != null) {
            userService.resendVerification(userId)
        }
        // Одинаковый ответ независимо от результата (без раскрытия статуса/существования email).
        redirectAttributes.addFlashAttribute("verificationResent", true)
        return "redirect:/dashboard"
    }

    private fun currentUserId(authentication: Authentication): Long =
        userRepository.findByEmail(authentication.name)?.id
            ?: throw AccessDeniedException("Пользователь не найден: ${authentication.name}")
}
