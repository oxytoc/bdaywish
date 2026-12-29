package com.birthday.app.admin.dto

import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import java.time.Instant
import java.time.LocalDate

/**
 * Строка журнала уведомлений (`/admin/notifications`): запись outbox'а + денормализованные
 * команда/событие/получатель для отображения.
 *
 * **Получатель — МАСКИРОВАННЫЙ email** (конвенция проекта: ПДн в журналах/логах маскируются —
 * `ivan@example.com` → `i***@example.com`, тот же формат, что в логах доставки
 * [com.birthday.app.notification.delivery.SmtpTransport]); для VK-канала показывается VK id.
 * Отображаемое имя члена команды — целиком (как в списках команды: имя не является секретом,
 * нужно для идентификации получателя).
 */
data class NotificationJournalRow(
    val id: Long,
    val workspaceName: String,
    val eventDate: LocalDate?,
    val memberName: String,
    /** Маскированный email получателя либо «VK id N» / «нет контакта». */
    val recipientContact: String,
    val type: NotificationType,
    val channel: NotificationChannelType,
    val status: NotificationStatus,
    val attempts: Int,
    val errorMessage: String?,
    val createdAt: Instant?,
    val nextRetryAt: Instant?,
    val sentAt: Instant?,
)
