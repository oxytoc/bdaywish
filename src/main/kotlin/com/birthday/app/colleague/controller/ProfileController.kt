package com.birthday.app.colleague.controller

import com.birthday.app.colleague.dto.ProfileMembership
import com.birthday.app.colleague.dto.VkLinkForm
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.UserService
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
import org.springframework.web.servlet.mvc.support.RedirectAttributes

/**
 * Профиль пользователя (PLAN.md §5 M2 — минимум): email, статус верификации, список членств
 * и форма «Подключить VK» для активного workspace (VK-стаб до M4: реальный VK ID OAuth — M4,
 * PLAN §8/§13.3 — общее сообщество сервиса).
 *
 * «Подключить VK» обновляет `vk_user_id` + `vk_messages_allowed` у member'а текущего
 * пользователя в активном workspace ([MemberService.connectVk]). Пока `vk_messages_allowed=false`,
 * VK-канал не используется — fallback на Email (§8).
 */
@Controller
class ProfileController(
    private val memberService: MemberService,
    private val workspaceService: WorkspaceService,
    private val userService: UserService,
    private val userRepository: UserRepository,
) {

    @GetMapping("/profile")
    fun profile(authentication: Authentication, session: HttpSession, model: Model): String {
        val userId = currentUserId(authentication)
        val email = authentication.name

        model.addAttribute("isAuthenticated", true)
        model.addAttribute("email", email)
        model.addAttribute("emailVerified", userService.isEmailVerified(email))
        model.addAttribute("workspaces", workspaceService.listWorkspacesForUser(userId))

        // Членства: команда + роль (roleInWorkspace non-null, т.к. workspace из listWorkspacesForUser).
        val memberships = workspaceService.listWorkspacesForUser(userId).map { ws ->
            ProfileMembership(
                workspaceId = ws.id!!,
                workspaceName = ws.name,
                role = workspaceService.roleInWorkspace(ws.id!!, userId)!!,
            )
        }
        model.addAttribute("memberships", memberships)

        // Активный workspace + member текущего пользователя в нём (предзаполнение VK-формы).
        // В модель кладётся ТОЛЬКО факт наличия member'а (boolean), не JPA-сущность
        // (PLAN.md §5 M8.4, §7 «DTO вместо JPA-сущностей»: inviteToken/vkUserId в модель
        // не попадают); сущность используется исключительно для предзаполнения vkForm.
        val active = workspaceService.getActiveWorkspace(userId, session)
        model.addAttribute("activeWorkspace", active)
        val activeMember = if (active != null) memberService.findMember(active.id!!, userId) else null
        model.addAttribute("hasActiveMember", activeMember != null)
        if (!model.containsAttribute("vkForm")) {
            model.addAttribute(
                "vkForm",
                VkLinkForm(
                    vkUserId = activeMember?.vkUserId,
                    vkMessagesAllowed = activeMember?.vkMessagesAllowed ?: false,
                ),
            )
        }
        return "user/profile"
    }

    /** Сохранение «Подключить VK» для активного workspace. */
    @PostMapping("/profile/vk")
    fun connectVk(
        @ModelAttribute("vkForm") @Valid vkForm: VkLinkForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        if (binding.hasErrors()) {
            redirectAttributes.addFlashAttribute("vkError", "Некорректный VK ID (должно быть положительным числом)")
            return "redirect:/profile"
        }
        val active = workspaceService.getActiveWorkspace(userId, session)
            ?: run {
                redirectAttributes.addFlashAttribute("vkError", "Нет активного workspace")
                return "redirect:/profile"
            }
        memberService.connectVk(active.id!!, userId, vkForm.vkUserId, vkForm.vkMessagesAllowed)
        redirectAttributes.addFlashAttribute("vkSuccess", "Настройки VK сохранены")
        return "redirect:/profile"
    }

    /**
     * Удаление аккаунта (M6, PLAN.md §5 M6/§13.12 — кнопка «Удалить аккаунт» в профиле).
     * [UserService.deleteAccount]: учётка + auth_tokens удаляются (каскад V4), членства в
     * командах остаются как данные коллег (workspace_members.user_id → NULL, V3 SET NULL);
     * все живые сессии гасятся (включая текущую) → следующий запрос анонимный → /login.
     * Форма с JS-подтверждением (profile.html); CSRF — th:action (правило 3 AGENTS.md).
     */
    @PostMapping("/profile/delete")
    fun deleteAccount(authentication: Authentication): String {
        userService.deleteAccount(currentUserId(authentication))
        return "redirect:/login?account-deleted"
    }

    private fun currentUserId(authentication: Authentication): Long =
        userRepository.findByEmail(authentication.name)?.id
            ?: throw AccessDeniedException("Пользователь не найден: ${authentication.name}")
}
