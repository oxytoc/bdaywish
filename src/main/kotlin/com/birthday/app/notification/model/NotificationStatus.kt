package com.birthday.app.notification.model

/**
 * Статус записи outbox'а — нативный PG enum `notification_status` (V7, PLAN.md §4.6).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 *
 * Outbox-паттерн: [PENDING] пишется в той же транзакции, что и бизнес-переход; sender читает
 * PENDING/ERROR с `next_retry_at <= now()` и отправляет с ретраями/backoff. [SENT] — доставлено
 * (+`sent_at`); [ERROR] — ошибка доставки (attempts++, `next_retry_at` = backoff). Терминальный
 * ERROR (исчерпан max-attempts) имеет `next_retry_at = null` и НЕ перечитывается sender'ом.
 */
enum class NotificationStatus {
    PENDING,
    SENT,
    ERROR,
}
