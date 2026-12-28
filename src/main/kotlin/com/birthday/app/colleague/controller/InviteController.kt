package com.birthday.app.colleague.controller

import com.birthday.app.colleague.dto.ClaimForm
import com.birthday.app.colleague.service.InvalidInviteException
import com.birthday.app.colleague.service.InviteExpiredException
import com.birthday.app.colleague.service.MemberClaimService
import com.birthday.app.common.EmailNormalizer
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.DuplicateEmailException
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.time.Instant
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.savedrequest.HttpSessionRequestCache
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import java.nio.charset.StandardCharsets

/**
 * Публичный claim-flow `/invite/{token}` (PLAN.md §5 M2, §6 сценарий 2, §13.1).
 *
 * Коллега открывает персональную ссылку из инвайт-письма:
 * - токен не найден / уже погашен / member активирован → страница ошибки / «вы уже член команды»;
 * - email member'а уже зарегистрирован и пользователь НЕ аутентифицирован → сохраняем запрос
 *   ([HttpSessionRequestCache.saveRequest], ключ сессии тот же, что у success-handler'а) и
 *   редиректим на /login; после логина `defaultSuccessUrl(..., false)` возвращает на /invite/{token}
 *   (saved request) → аутентифицированный GET привязывает member к user (consent уже дан);
 * - иначе — форма активации (пароль + согласие 152-ФЗ + опц. VK-стаб).
 *
 * После claim'а `invite_token` гасится (одноразовость, [MemberClaimService]). Путь публичный
 * (SecurityConfig permitAll) и под rate-limit (префикс invite, config/RateLimitFilter).
 *
 * Валидация формы — manual (двойной режим: аутентифицированный consent-only vs публичный
 * activation с паролем), байтовая длина пароля ≤72 (лимит BCrypt) — паттерн AuthController.
 */
@Controller
class InviteController(
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val userRepository: UserRepository,
    private val memberClaimService: MemberClaimService,
) {

    /**
     * Кэш сохранённых запросов с ДЕФОЛТНЫМ ключом сессии (`SPRING_SECURITY_SAVED_REQUEST`) —
     * тот же, что читает `SavedRequestAwareAuthenticationSuccessHandler` после логина. Ручной
     * [saveRequest] для публичного /invite (path не защищается автоматически, т.к. permitAll).
     */
    private val requestCache = HttpSessionRequestCache()

    @GetMapping("/invite/{token}")
    fun invitePage(
        @PathVariable token: String,
        model: Model,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): String {
        model.addAttribute("token", token)
        val member = workspaceMemberRepository.findByInviteToken(token)
        if (member == null) {
            model.addAttribute("error", INVALID_INVITE_MESSAGE)
            return "auth/invite"
        }
        if (member.userId != null || member.inviteToken == null) {
            model.addAttribute("alreadyMember", true)
            return "auth/invite"
        }
        // TTL инвайта (M6, §13.13, V9): истёкший токен — понятное сообщение (не общее «не найден»).
        if (member.inviteTokenExpiresAt?.isBefore(Instant.now()) == true) {
            model.addAttribute("error", EXPIRED_INVITE_MESSAGE)
            return "auth/invite"
        }

        val memberEmail = member.email?.let { EmailNormalizer.normalize(it) }
        val existingUser = memberEmail?.let { userRepository.findByEmail(it) }
        val auth = currentAuthentication()

        if (existingUser != null) {
            if (auth == null) {
                // Email занят, пользователь не вошёл → saved request + /login.
                requestCache.saveRequest(request, response)
                return "redirect:/login"
            }
            if (auth.name != memberEmail) {
                model.addAttribute("error", "Этот инвайт отправлен на другой email. Войдите под соответствующим аккаунтом.")
                return "auth/invite"
            }
            // Свой инвайт, вошёл: согласие есть → привязка без формы; нет → форма согласия.
            if (existingUser.consentGivenAt != null) {
                memberClaimService.linkExisting(member, existingUser, null, false)
                model.addAttribute("success", true)
            } else {
                if (!model.containsAttribute("form")) model.addAttribute("form", ClaimForm())
                model.addAttribute("consentMode", true)
            }
            return "auth/invite"
        }

        // Email ещё не зарегистрирован → форма активации (создаст аккаунт).
        if (!model.containsAttribute("form")) model.addAttribute("form", ClaimForm())
        return "auth/invite"
    }

    @PostMapping("/invite/{token}")
    fun claim(
        @PathVariable token: String,
        @ModelAttribute("form") form: ClaimForm,
        binding: BindingResult,
        model: Model,
    ): String {
        model.addAttribute("token", token)
        val member = workspaceMemberRepository.findByInviteToken(token)
        if (member == null || member.userId != null || member.inviteToken == null) {
            model.addAttribute("error", INVALID_INVITE_MESSAGE)
            return "auth/invite"
        }
        // TTL инвайта (M6, §13.13, V9): истёкший токен — понятное сообщение до любых прочих проверок.
        if (member.inviteTokenExpiresAt?.isBefore(Instant.now()) == true) {
            model.addAttribute("error", EXPIRED_INVITE_MESSAGE)
            return "auth/invite"
        }
        val memberEmail = member.email?.let { EmailNormalizer.normalize(it) }
        val auth = currentAuthentication()

        if (auth != null) {
            // Аутентифицированный режим: привязка существующего аккаунта (форма согласия).
            val existingUser = memberEmail?.let { userRepository.findByEmail(it) }
            if (existingUser == null || existingUser.email != auth.name) {
                model.addAttribute("error", "Этот инвайт отправлен на другой email. Войдите под соответствующим аккаунтом.")
                return "auth/invite"
            }
            if (!form.consent) {
                binding.rejectValue("consent", "consent.required", CONSENT_MESSAGE)
                model.addAttribute("consentMode", true)
                return "auth/invite"
            }
            // VK-стаб: та же проверка положительности, что в публичной ветке (MINOR-1) —
            // иначе отрицательный/нулевой vk_user_id персистился бы через linkExisting.
            val vk = form.vkUserId
            if (vk != null && vk <= 0) {
                binding.rejectValue("vkUserId", "vkUserId.positive", "VK ID должен быть положительным числом")
                model.addAttribute("consentMode", true)
                return "auth/invite"
            }
            return try {
                memberClaimService.linkExisting(member, existingUser, form.vkUserId, form.vkMessagesAllowed)
                model.addAttribute("success", true)
                "auth/invite"
            } catch (e: InvalidInviteException) {
                // Гонка claim'ов (MINOR-3): токен успели погашить параллельно — friendly-ошибка.
                model.addAttribute("error", INVALID_INVITE_MESSAGE)
                "auth/invite"
            }
        }

        // Публичный режим: активация с созданием аккаунта.
        validateActivation(form, binding)
        if (binding.hasErrors()) return "auth/invite"
        return try {
            memberClaimService.claim(token, form)
            model.addAttribute("success", true)
            "auth/invite"
        } catch (e: InviteExpiredException) {
            // Гонка TTL (M6): токен истёк между pre-check'ом и claim'ом — то же понятное сообщение.
            model.addAttribute("error", EXPIRED_INVITE_MESSAGE)
            "auth/invite"
        } catch (e: InvalidInviteException) {
            model.addAttribute("error", INVALID_INVITE_MESSAGE)
            "auth/invite"
        } catch (e: DuplicateEmailException) {
            model.addAttribute("error", "Этот email уже зарегистрирован. Войдите — вас привяжут к команде автоматически.")
            "auth/invite"
        } catch (e: DataIntegrityViolationException) {
            // Гонка claim'ов (MINOR-3): параллельный claim уже создал User с этим email
            // (users.email UNIQUE) — данные не портятся (транзакция откатилась), показываем
            // то же сообщение, что и для погашенного токена.
            model.addAttribute("error", INVALID_INVITE_MESSAGE)
            "auth/invite"
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Аутентификация из SecurityContext; null если не аутентифицирован (в т.ч. anonymous). */
    private fun currentAuthentication(): Authentication? {
        val auth = SecurityContextHolder.getContext().authentication
        return if (auth != null && auth.isAuthenticated && auth !is AnonymousAuthenticationToken) auth else null
    }

    /** Manual-валидация публичной активации (пароль + согласие + VK-стаб). */
    private fun validateActivation(form: ClaimForm, binding: BindingResult) {
        if (form.password != form.passwordConfirm) {
            binding.rejectValue("passwordConfirm", "password.mismatch", "Пароли не совпадают")
        }
        if (form.password.isBlank()) {
            binding.rejectValue("password", "password.blank", "Укажите пароль")
        } else if (form.password.length < MIN_PASSWORD_LENGTH) {
            binding.rejectValue("password", "password.size", "Пароль должен быть не менее $MIN_PASSWORD_LENGTH символов")
        }
        rejectIfPasswordTooLong(binding, form.password)
        if (!form.consent) {
            binding.rejectValue("consent", "consent.required", CONSENT_MESSAGE)
        }
        val vk = form.vkUserId
        if (vk != null && vk <= 0) {
            binding.rejectValue("vkUserId", "vkUserId.positive", "VK ID должен быть положительным числом")
        }
    }

    /** Байтовая длина пароля ≤72 (лимит BCrypt) — паттерн AuthController. */
    private fun rejectIfPasswordTooLong(binding: BindingResult, password: String) {
        if (password.toByteArray(StandardCharsets.UTF_8).size > MAX_PASSWORD_BYTES) {
            binding.rejectValue(
                "password",
                "password.tooLong",
                "Пароль слишком длинный: не более $MAX_PASSWORD_BYTES байт в UTF-8 (кириллические символы — по 2 байта)",
            )
        }
    }

    companion object {
        const val INVALID_INVITE_MESSAGE = "Инвайт не найден или устарел."

        /** Понятное сообщение для истёкшего по TTL инвайта (M6, §13.13, V9). */
        const val EXPIRED_INVITE_MESSAGE = "Приглашение истекло, попросите администратора отправить заново"

        const val CONSENT_MESSAGE = "Необходимо согласие на обработку ПДн"
        const val MIN_PASSWORD_LENGTH = 8
        const val MAX_PASSWORD_BYTES = 72
    }
}
