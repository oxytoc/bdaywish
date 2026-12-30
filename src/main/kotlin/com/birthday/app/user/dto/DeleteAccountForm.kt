package com.birthday.app.user.dto

import jakarta.validation.constraints.NotBlank

/**
 * Форма удаления аккаунта: подтверждение паролем (сверка BCrypt на стороне
 * сервиса — [com.birthday.app.user.service.UserService.deleteAccount]).
 */
data class DeleteAccountForm(

    @field:NotBlank(message = "Укажите пароль для подтверждения удаления")
    var password: String = "",
)
