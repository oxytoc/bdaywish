package com.birthday.app.notification

/**
 * Реконструированное уведомление перед отправкой: получатель ([recipient]) + контент ([content]).
 *
 * Готовит [NotificationContentBuilder.prepare] из outbox-записи (по [com.birthday.app.notification.model.NotificationType]),
 * так как в outbox'е payload НЕ хранится — текст/ссылки восстанавливаются по типу при отправке.
 */
data class PreparedNotification(
    val recipient: NotificationRecipient,
    val content: NotificationContent,
)
