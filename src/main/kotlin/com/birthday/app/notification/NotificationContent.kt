package com.birthday.app.notification

/**
 * Контент уведомления: текст + ссылка (опционально) + тема письма (для Email).
 *
 * Реконструируется sender'ом из [com.birthday.app.notification.model.NotificationType] при
 * отправке (в outbox'е payload НЕ хранится — см. KDoc [com.birthday.app.notification.model.NotificationLog]).
 * Для WISH_REQUEST: текст с именем/датой именинника + ссылка `/wish/{magicToken}`.
 *
 * [subject] используется Email-каналом (письмо); VK-канал шлёт только [text] (+ [link]).
 * [link] добавляется в текст каналами, которые не имеют отдельного поля для ссылки.
 */
data class NotificationContent(
    val subject: String?,
    val text: String,
    val link: String? = null,
)
