package com.birthday.app.user.dto

/**
 * Форма изменения имени в профиле. Поле опционально — пустое значение очищает
 * имя (та же семантика, что у [RegisterForm.fullName]).
 */
data class NameForm(

    var fullName: String? = null,
)
