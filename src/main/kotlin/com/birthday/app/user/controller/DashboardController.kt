package com.birthday.app.user.controller

import com.birthday.app.user.service.UserService
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping

/**
 * Заглушка дашборда (M1.2): email пользователя, бейдж статуса верификации email,
 * выход. UI команд — следующий подпункт M1.3 (workspace), здесь НЕ делается.
 *
 * Логин без email_verified НЕ блокируется (решение M1.2) — вместо блокировки
 * показываем бейдж «подтвердите email».
 */
@Controller
class DashboardController(
    private val userService: UserService,
) {

    @GetMapping("/dashboard")
    fun dashboard(authentication: Authentication, model: Model): String {
        val email = authentication.name
        model.addAttribute("email", email)
        model.addAttribute("emailVerified", userService.isEmailVerified(email))
        model.addAttribute("isAuthenticated", true)
        return "dashboard"
    }
}
