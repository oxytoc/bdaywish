package com.birthday.app.user.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank

/**
 * Форма запроса сброса пароля — только email.
 */
data class ForgotPasswordForm(

    @field:NotBlank(message = "Укажите email")
    @field:Email(message = "Некорректный формат email")
    var email: String = "",
)
