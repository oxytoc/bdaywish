package com.birthday.app.user.dto

/**
 * Форма изменения имени в профиле (M10.2). Поле опционально — пустое значение очищает
 * имя (та же семантика, что у [RegisterForm.fullName]).
 */
data class NameForm(

    var fullName: String? = null,
)
