package com.birthday.app.user.controller

import com.birthday.app.user.dto.ForgotPasswordForm
import com.birthday.app.user.dto.RegisterForm
import com.birthday.app.user.dto.ResetPasswordForm
import com.birthday.app.user.dto.ResendVerificationForm
import com.birthday.app.user.service.DuplicateEmailException
import com.birthday.app.user.service.InvalidAuthTokenException
import com.birthday.app.user.service.PasswordResetService
import com.birthday.app.user.service.UserService
import jakarta.validation.Valid
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import java.nio.charset.StandardCharsets

/**
 * Публичные экраны авторизации (PLAN.md §5 M1.2): логин, регистрация,
 * forgot/reset password, подтверждение email.
 *
 * Формы ordinary POST — скрытый `_csrf` добавляет Spring Security
 * (CsrfRequestDataValueProcessor через th:action). Ошибки — серверная валидация,
 * вывод в alert шаблона.
 */
@Controller
class AuthController(
    private val userService: UserService,
    private val passwordResetService: PasswordResetService,
) {

    // ------------------------------------------------------------------
    // Логин
    // ------------------------------------------------------------------

    @GetMapping("/login")
    fun loginPage(): String = "auth/login"

    // ------------------------------------------------------------------
    // Регистрация
    // ------------------------------------------------------------------

    @GetMapping("/register")
    fun registerPage(model: Model): String {
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", RegisterForm())
        }
        return "auth/register"
    }

    @PostMapping("/register")
    fun register(
        @ModelAttribute("form") @Valid form: RegisterForm,
        binding: BindingResult,
        model: Model,
    ): String {
        if (form.password != form.passwordConfirm) {
            binding.rejectValue("passwordConfirm", "password.mismatch", "Пароли не совпадают")
        }
        rejectIfPasswordTooLong(binding, form.password)
        if (binding.hasErrors()) {
            return "auth/register"
        }
        return try {
            userService.register(form)
            "redirect:/login?registered"
        } catch (e: DuplicateEmailException) {
            binding.rejectValue("email", "email.duplicate", "Этот email уже зарегистрирован")
            "auth/register"
        } catch (e: DataIntegrityViolationException) {
            // Гонка existsByEmail → save (M5): UNIQUE-констрейнт users.email отсёк дубль —
            // та же ошибка поля email, а не 500.
            binding.rejectValue("email", "email.duplicate", "Этот email уже зарегистрирован")
            "auth/register"
        }
    }

    // ------------------------------------------------------------------
    // Запрос/сброс пароля
    // ------------------------------------------------------------------

    @GetMapping("/forgot-password")
    fun forgotPasswordPage(model: Model): String {
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", ForgotPasswordForm())
        }
        return "auth/forgot-password"
    }

    @PostMapping("/forgot-password")
    fun forgotPassword(
        @ModelAttribute("form") @Valid form: ForgotPasswordForm,
        binding: BindingResult,
    ): String {
        if (binding.hasErrors()) {
            return "auth/forgot-password"
        }
        // Одинаковый ответ для существующего и несуществующего email (user enumeration, PLAN §7)
        passwordResetService.requestReset(form.email)
        return "redirect:/forgot-password?sent"
    }

    @GetMapping("/reset-password")
    fun resetPasswordPage(@RequestParam(required = false) token: String?, model: Model): String {
        // Невалидный/отсутствующий токен — сразу сообщение (без формы), одинаковое для всех
        // причин (PLAN §7). Валидность проверяем НЕ потребляя токен (потребление — на POST).
        if (token.isNullOrBlank() || !passwordResetService.isResetTokenValid(token)) {
            model.addAttribute("error", INVALID_TOKEN_MESSAGE)
            return "auth/reset-password"
        }
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", ResetPasswordForm(token = token))
        }
        return "auth/reset-password"
    }

    @PostMapping("/reset-password")
    fun resetPassword(
        @ModelAttribute("form") @Valid form: ResetPasswordForm,
        binding: BindingResult,
        model: Model,
    ): String {
        if (form.password != form.passwordConfirm) {
            binding.rejectValue("passwordConfirm", "password.mismatch", "Пароли не совпадают")
        }
        rejectIfPasswordTooLong(binding, form.password)
        if (binding.hasErrors()) {
            return "auth/reset-password"
        }
        return try {
            passwordResetService.resetPassword(form.token, form.password)
            "redirect:/login?reset"
        } catch (e: InvalidAuthTokenException) {
            model.addAttribute("error", INVALID_TOKEN_MESSAGE)
            "auth/reset-password"
        }
    }

    // ------------------------------------------------------------------
    // Повторная отправка письма верификации email (публично, без логина)
    // ------------------------------------------------------------------

    /**
     * Публичная повторная отправка письма верификации email (M10.3): для пользователя,
     * который не подтвердил email и не может/не хочет войти. Форма — email.
     *
     * **Одинаковый ответ во всех случаях** (редирект `?sent` — паттерн `/forgot-password`):
     * не раскрывает существование email и статус верификации (user enumeration).
     * Rate-limit — [com.birthday.app.config.RateLimitFilter]
     * (`/resend-verification-email`, `app.rate-limit.resend-verification-email-per-minute`).
     */
    @GetMapping("/resend-verification-email")
    fun resendVerificationEmailPage(model: Model): String {
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", ResendVerificationForm())
        }
        return "auth/resend-verification"
    }

    @PostMapping("/resend-verification-email")
    fun resendVerificationEmail(
        @ModelAttribute("form") @Valid form: ResendVerificationForm,
        binding: BindingResult,
    ): String {
        if (binding.hasErrors()) {
            return "auth/resend-verification"
        }
        // Одинаковый ответ для существующего/несуществующего email и верифицированного
        // (user enumeration): [UserService.resendVerificationByEmail] — no-op
        // для всех случаев кроме «email есть и не подтверждён».
        userService.resendVerificationByEmail(form.email)
        return "redirect:/resend-verification-email?sent"
    }

    // ------------------------------------------------------------------
    // Подтверждение email
    // ------------------------------------------------------------------

    @GetMapping("/verify-email")
    fun verifyEmail(@RequestParam(required = false) token: String?, model: Model): String {
        val success = !token.isNullOrBlank() && userService.verifyEmail(token)
        model.addAttribute("success", success)
        if (!success) {
            model.addAttribute("error", INVALID_TOKEN_MESSAGE)
        }
        return "auth/verify-result"
    }

    /**
     * Проверка байтовой длины пароля (M2): BCrypt принимает не более [MAX_PASSWORD_BYTES]
     * байт; длиннее (например 37+ кириллических символов = 74 байта UTF-8) →
     * IllegalArgumentException из BCryptPasswordEncoder → 500. Ошибку показываем как
     * ошибку поля формы, до обращения к encoder'у. `@Size` считает символы, а не байты.
     */
    private fun rejectIfPasswordTooLong(binding: BindingResult, password: String) {
        if (password.toByteArray(StandardCharsets.UTF_8).size > MAX_PASSWORD_BYTES) {
            binding.rejectValue(
                "password",
                "password.tooLong",
                "Пароль слишком длинный: не более $MAX_PASSWORD_BYTES байт в UTF-8 " +
                    "(кириллические символы — по 2 байта)",
            )
        }
    }

    companion object {
        /** Одинаковое сообщение для всех невалидных токенов (без уточнений, PLAN §7). */
        const val INVALID_TOKEN_MESSAGE = "Ссылка недействительна или устарела. Запросите новую."

        /** Лимит BCrypt: максимум 72 байта пароля (M2). */
        const val MAX_PASSWORD_BYTES = 72
    }
}
