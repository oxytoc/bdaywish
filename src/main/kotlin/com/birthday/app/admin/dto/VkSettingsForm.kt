package com.birthday.app.admin.dto

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

/**
 * Форма настроек VK-интеграции (страница `/admin/vk`, только супер-админ).
 *
 * [token] — токен сообщества: WRITE-ONLY (не рендерится обратно; пустое значение при
 * сохранении — «без изменения»), шифруется at-rest. [apiVersion] — версия VK API
 * (формат `major.minor`, например `5.199`).
 */
data class VkSettingsForm(

    /** Токен сообщества VK — write-only (см. KDoc класса); пустое значение — без изменения. */
    @field:Size(max = 500, message = "Токен — не длиннее 500 символов")
    var token: String = "",

    @field:NotBlank(message = "Укажите версию VK API")
    @field:Pattern(regexp = "\\d{1,3}\\.\\d{1,3}", message = "Версия VK API в формате major.minor (например 5.199)")
    var apiVersion: String = "",
)
