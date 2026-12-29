package com.birthday.app.admin.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

/**
 * Форма настроек email-интеграции (страница `/admin/email`, только супер-админ).
 *
 * [password] — WRITE-ONLY: не рендерится обратно на GET (и при перерисовке после ошибок
 * валидации), пустое значение при сохранении означает «без изменения» (ранее сохранённый
 * пароль остаётся). Сохранённое значение шифруется at-rest
 * ([com.birthday.app.common.EncryptedStringConverter] на `app_settings.value_encrypted`).
 *
 * Кросс-проверки (provider=smtp → host обязателен, port 1..65535; starttls и ssl
 * взаимоисключающие) — в контроллере (паттерн проекта: rejectValue + перерисовка формы).
 */
data class EmailSettingsForm(

    @field:NotBlank(message = "Укажите провайдера email")
    @field:Pattern(regexp = "stub|smtp", message = "Провайдер email — stub или smtp")
    var provider: String = "stub",

    @field:Size(max = 253, message = "Host — не длиннее 253 символов")
    var host: String = "",

    /** SMTP-порт; обязателен при provider=smtp (проверяется контроллером). */
    var port: Int? = null,

    @field:Size(max = 200, message = "Логин — не длиннее 200 символов")
    var username: String = "",

    /** Пароль SMTP — write-only (см. KDoc класса); пустое значение — без изменения. */
    var password: String = "",

    @field:Size(max = 200, message = "Адрес отправителя — не длиннее 200 символов")
    var from: String = "",

    /** STARTTLS (порт 587 — Gmail, Mail.ru и т.п.). */
    var starttls: Boolean = true,

    /** Implicit SSL при подключении (порт 465 — Яндекс и т.п.). */
    var ssl: Boolean = false,
)
