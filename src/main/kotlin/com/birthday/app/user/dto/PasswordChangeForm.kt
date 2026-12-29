package com.birthday.app.user.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/**
 * Форма смены пароля в профиле (M10.2): текущий пароль (подтверждение владением),
 * новый пароль (мин. 8 символов — как в [RegisterForm]) и подтверждение.
 */
data class PasswordChangeForm(

    @field:NotBlank(message = "Укажите текущий пароль")
    var currentPassword: String = "",

    @field:NotBlank(message = "Укажите новый пароль")
    @field:Size(min = 8, message = "Пароль должен быть не менее 8 символов")
    var newPassword: String = "",

    @field:NotBlank(message = "Подтвердите новый пароль")
    var newPasswordConfirm: String = "",
)
