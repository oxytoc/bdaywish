package com.birthday.app.user.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank

/**
 * Форма смены email в профиле (M10.2): новый email + текущий пароль (подтверждение
 * владением учётной записью).
 */
data class EmailChangeForm(

    @field:NotBlank(message = "Укажите новый email")
    @field:Email(message = "Некорректный формат email")
    var newEmail: String = "",

    @field:NotBlank(message = "Укажите текущий пароль")
    var currentPassword: String = "",
)
