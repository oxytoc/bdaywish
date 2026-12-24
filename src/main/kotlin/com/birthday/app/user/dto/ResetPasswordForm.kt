package com.birthday.app.user.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/**
 * Форма сброса пароля по токену из письма.
 *
 * [token] — открытый токен (hidden-поле формы); в БД хранится только его SHA-256 хэш.
 */
data class ResetPasswordForm(

    @field:NotBlank(message = "Токен не передан")
    var token: String = "",

    @field:NotBlank(message = "Укажите новый пароль")
    @field:Size(min = 8, message = "Пароль должен быть не менее 8 символов")
    var password: String = "",

    @field:NotBlank(message = "Подтвердите новый пароль")
    var passwordConfirm: String = "",
)
