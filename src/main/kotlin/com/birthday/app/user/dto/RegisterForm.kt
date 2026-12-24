package com.birthday.app.user.dto

import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/**
 * Форма регистрации (PLAN.md §5 M1.2, 152-ФЗ).
 *
 * [consent] — обязательное согласие на обработку персональных данных;
 * без него форма не проходит валидацию (сообщение «Необходимо согласие на обработку ПДн»).
 */
data class RegisterForm(

    @field:NotBlank(message = "Укажите email")
    @field:Email(message = "Некорректный формат email")
    var email: String = "",

    @field:NotBlank(message = "Укажите пароль")
    @field:Size(min = 8, message = "Пароль должен быть не менее 8 символов")
    var password: String = "",

    @field:NotBlank(message = "Подтвердите пароль")
    var passwordConfirm: String = "",

    /** Опциональное поле — fullname для отображения в интерфейсе. */
    var fullName: String? = null,

    @field:AssertTrue(message = "Необходимо согласие на обработку ПДн")
    var consent: Boolean = false,
)
