package com.birthday.app.user.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank

/**
 * Форма публичной повторной отправки письма верификации email (M10.3) — только email.
 * Ответ контроллера одинаков во всех случаях (защита от user enumeration).
 */
data class ResendVerificationForm(

    @field:NotBlank(message = "Укажите email")
    @field:Email(message = "Некорректный формат email")
    var email: String = "",
)
