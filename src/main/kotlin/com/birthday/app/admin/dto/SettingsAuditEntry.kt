package com.birthday.app.admin.dto

import java.time.Instant

/**
 * Строка аудита изменений настроек (блок «последние изменения настроек» на обзоре `/admin`):
 * ключ настройки, время и автор изменения. **Значения намеренно отсутствуют** — секции
 * (пароль SMTP, токен VK) не рендерятся нигде, не-секции на обзоре тоже не показываются
 * (аудит отвечает на вопрос «кто/когда/что менял», а не «что именно установлено»).
 */
data class SettingsAuditEntry(
    val key: String,
    val updatedAt: Instant,
    val updatedBy: String?,
)
