package com.birthday.app.payment.model

/**
 * Статус взноса (колонка `status` таблицы `contributions`, нативный PG enum
 * `contribution_status`, миграция V6; PLAN.md §4.5).
 *
 * Переходы: PENDING → SENT (коллега жмёт «Я перевёл» по `/pay/{paymentToken}`, без логина)
 * → CONFIRMED (подтверждение treasurer'ом / ADMIN'ом команды). Токен одноразовый: после
 * SENT/CONFIRMED публичный `/pay` статус не меняет (решение §13.10).
 */
enum class PaymentStatus {
    /** Ожидает перевода. */
    PENDING,

    /** Коллега отметил перевод («Я перевёл»); ждёт подтверждения treasurer'а. */
    SENT,

    /** Перевод подтверждён treasurer'ом / ADMIN'ом команды (audit: confirmed_at, confirmed_by_member_id). */
    CONFIRMED,
}