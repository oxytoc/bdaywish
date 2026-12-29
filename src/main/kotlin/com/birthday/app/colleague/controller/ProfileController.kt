package com.birthday.app.colleague.controller

import com.birthday.app.colleague.dto.ProfileMembership
import com.birthday.app.colleague.dto.VkLinkForm
import com.birthday.app.colleague.service.MemberService
import com.birthday.app.common.EmailNormalizer
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.controller.AuthController
import com.birthday.app.user.dto.DeleteAccountForm
import com.birthday.app.user.dto.EmailChangeForm
import com.birthday.app.user.dto.NameForm
import com.birthday.app.user.dto.PasswordChangeForm
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.DuplicateEmailException
import com.birthday.app.user.service.InvalidPasswordException
import com.birthday.app.user.service.UserService
import jakarta.servlet.http.HttpSession
import jakarta.validation.Valid
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import java.nio.charset.StandardCharsets

/**
 * Профиль пользователя: учётные данные, членства, «Подключить VK» и управление аккаунтом
 * (M10.2 — редактирование имени, смена email/пароля, удаление с подтверждением паролем).
 *
 * Управление аккаунтом — формы ordinary POST с серверной валидацией; ошибки полей
 * рендерятся через shared/forms/field (перерисовка страницы профиля с BindingResult —
 * паттерн [AuthController.register]). Успех — flash-сообщение + редирект на профиль
 * (паттерн [connectVk]).
 *
 * Семантика смены email: email — идентичность логина (UserDetailsService и currentUserId
 * резолвят пользователя по email из аутентификации), поэтому [UserService.changeEmail]
 * гасит ВСЕ сессии (включая текущую) → редирект на /login?email-changed. Смена пароля
 * гасит все сессии КРОМЕ текущей ([com.birthday.app.user.service.UserSessionRegistry
 * .invalidateAllForUserExcept]).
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
        populateProfileModel(authentication, session, model)
        return "user/profile"
    }

    // ------------------------------------------------------------------
    // Управление аккаунтом (M10.2)
    // ------------------------------------------------------------------

    /** Изменение имени (опциональное поле; пустое значение очищает имя). */
    @PostMapping("/profile/name")
    fun changeName(
        @ModelAttribute("nameForm") @Valid nameForm: NameForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        if (binding.hasErrors()) {
            populateProfileModel(authentication, session, model)
            return "user/profile"
        }
        userService.updateFullName(userId, nameForm.fullName)
        redirectAttributes.addFlashAttribute("nameSuccess", "Имя сохранено")
        return "redirect:/profile"
    }

    /**
     * Смена email: новый email + текущий пароль (подтверждение владением). Успех —
     * emailVerified=false, письмо на новый адрес, все сессии погашены → /login?email-changed
     * (см. KDoc класса). Дубль email (успех гонки — UNIQUE-констрейнт users.email) —
     * та же ошибка поля, что при регистрации (паттерн [AuthController.register]).
     */
    @PostMapping("/profile/email")
    fun changeEmail(
        @ModelAttribute("emailForm") @Valid emailForm: EmailChangeForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        // Новый email совпадает с текущим — ошибка поля (иначе existsByEmail отсёк бы её
        // как «занятый», что вводит в заблуждение).
        if (EmailNormalizer.normalize(emailForm.newEmail) == authentication.name) {
            binding.rejectValue("newEmail", "email.same", "Новый email должен отличаться от текущего")
        }
        if (binding.hasErrors()) {
            populateProfileModel(authentication, session, model)
            return "user/profile"
        }
        return try {
            userService.changeEmail(userId, emailForm.newEmail, emailForm.currentPassword)
            "redirect:/login?email-changed"
        } catch (e: DuplicateEmailException) {
            binding.rejectValue("newEmail", "email.duplicate", "Этот email уже зарегистрирован")
            populateProfileModel(authentication, session, model)
            "user/profile"
        } catch (e: DataIntegrityViolationException) {
            // Гонка existsByEmail → UPDATE (UNIQUE-констрейнт users.email отсёк дубль) —
            // та же ошибка поля email, а не 500 (паттерн AuthController.register).
            binding.rejectValue("newEmail", "email.duplicate", "Этот email уже зарегистрирован")
            populateProfileModel(authentication, session, model)
            "user/profile"
        } catch (e: InvalidPasswordException) {
            binding.rejectValue("currentPassword", "password.invalid", "Неверный текущий пароль")
            populateProfileModel(authentication, session, model)
            "user/profile"
        }
    }

    /**
     * Смена пароля: текущий + новый + подтверждение (мин. 8 символов, ≤72 байт —
     * [rejectIfPasswordTooLong], как в [AuthController.register]). Успех — все сессии
     * погашены КРОМЕ текущей → flash + редирект на профиль.
     */
    @PostMapping("/profile/password")
    fun changePassword(
        @ModelAttribute("passwordForm") @Valid passwordForm: PasswordChangeForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        val userId = currentUserId(authentication)
        if (passwordForm.newPassword != passwordForm.newPasswordConfirm) {
            binding.rejectValue("newPasswordConfirm", "password.mismatch", "Пароли не совпадают")
        }
        rejectIfPasswordTooLong(binding, passwordForm.newPassword)
        if (binding.hasErrors()) {
            populateProfileModel(authentication, session, model)
            return "user/profile"
        }
        return try {
            userService.changePassword(userId, passwordForm.currentPassword, passwordForm.newPassword, session)
            redirectAttributes.addFlashAttribute("passwordSuccess", "Пароль изменён")
            "redirect:/profile"
        } catch (e: InvalidPasswordException) {
            binding.rejectValue("currentPassword", "password.invalid", "Неверный текущий пароль")
            populateProfileModel(authentication, session, model)
            "user/profile"
        }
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
     * Удаление аккаунта с подтверждением паролем (M10.2; кнопка «Удалить аккаунт» в
     * профиле). [UserService.deleteAccount]: учётка + auth_tokens удаляются
     * (каскад V4), членства в командах остаются как данные коллег (workspace_members.user_id
     * → NULL, V3 SET NULL); все живые сессии гасятся (включая текущую) → следующий запрос
     * анонимный → /login. Форма с JS-подтверждением (profile.html); CSRF — th:action
     * (правило 3 AGENTS.md).
     */
    @PostMapping("/profile/delete")
    fun deleteAccount(
        @ModelAttribute("deleteForm") @Valid deleteForm: DeleteAccountForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        val userId = currentUserId(authentication)
        if (binding.hasErrors()) {
            populateProfileModel(authentication, session, model)
            return "user/profile"
        }
        return try {
            userService.deleteAccount(userId, deleteForm.password)
            "redirect:/login?account-deleted"
        } catch (e: InvalidPasswordException) {
            binding.rejectValue("password", "password.invalid", "Неверный пароль")
            populateProfileModel(authentication, session, model)
            "user/profile"
        }
    }

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    /**
     * Заполняет модель страницы профиля (GET и перерисовку после ошибок POST-форм —
     * иначе шаблону не хватит атрибутов memberships/workspaces/форм). Формы кладутся
     * только при отсутствии в модели: при перерисовке после ошибки в них уже лежит
     * связанный объект с BindingResult (ошибки полей).
     */
    private fun populateProfileModel(authentication: Authentication, session: HttpSession, model: Model) {
        val userId = currentUserId(authentication)
        val email = authentication.name

        model.addAttribute("email", email)
        model.addAttribute("emailVerified", userService.isEmailVerified(email))

        // Navbar-атрибуты (isAuthenticated/workspaces/activeWorkspace) ставит NavbarModelAdvice.
        val workspaces = workspaceService.listWorkspacesForUser(userId)

        // Членства: команда + роль (roleInWorkspace non-null, т.к. workspace из listWorkspacesForUser).
        val memberships = workspaces.map { ws ->
            ProfileMembership(
                workspaceId = ws.id!!,
                workspaceName = ws.name,
                role = workspaceService.roleInWorkspace(ws.id!!, userId)!!,
            )
        }
        model.addAttribute("memberships", memberships)

        // Активный workspace + member текущего пользователя в нём (предзаполнение VK-формы).
        // В модель кладётся ТОЛЬКО факт наличия member'а (boolean), не JPA-сущность
        // (DTO вместо JPA-сущностей): inviteToken/vkUserId в модель не попадают;
        // сущность используется исключительно для предзаполнения vkForm (activeWorkspace в
        // модели — NavbarWorkspaceRow из NavbarModelAdvice, его достаточно для имени в шаблоне).
        val active = workspaceService.getActiveWorkspace(userId, session)
        val activeMember = if (active != null) memberService.findMember(active.id!!, userId) else null
        model.addAttribute("hasActiveMember", activeMember != null)

        val user = userRepository.findById(userId).orElse(null)
        model.addAttribute("fullName", user?.fullName)
        if (!model.containsAttribute("vkForm")) {
            model.addAttribute(
                "vkForm",
                VkLinkForm(
                    vkUserId = activeMember?.vkUserId,
                    vkMessagesAllowed = activeMember?.vkMessagesAllowed ?: false,
                ),
            )
        }
        if (!model.containsAttribute("nameForm")) {
            model.addAttribute("nameForm", NameForm(fullName = user?.fullName))
        }
        if (!model.containsAttribute("emailForm")) {
            model.addAttribute("emailForm", EmailChangeForm())
        }
        if (!model.containsAttribute("passwordForm")) {
            model.addAttribute("passwordForm", PasswordChangeForm())
        }
        if (!model.containsAttribute("deleteForm")) {
            model.addAttribute("deleteForm", DeleteAccountForm())
        }
    }

    private fun currentUserId(authentication: Authentication): Long =
        userRepository.findByEmail(authentication.name)?.id
            ?: throw AccessDeniedException("Пользователь не найден: ${authentication.name}")

    /**
     * Проверка байтовой длины пароля (M2): BCrypt принимает не более
     * [AuthController.MAX_PASSWORD_BYTES] байт; длиннее → IllegalArgumentException из
     * BCryptPasswordEncoder → 500. Ошибку показываем как ошибку поля формы, до обращения
     * к encoder'у (логика — как в [AuthController.rejectIfPasswordTooLong]).
     */
    private fun rejectIfPasswordTooLong(binding: BindingResult, password: String) {
        if (password.toByteArray(StandardCharsets.UTF_8).size > AuthController.MAX_PASSWORD_BYTES) {
            binding.rejectValue(
                "newPassword",
                "password.tooLong",
                "Пароль слишком длинный: не более ${AuthController.MAX_PASSWORD_BYTES} байт в UTF-8 " +
                    "(кириллические символы — по 2 байта)",
            )
        }
    }
}
