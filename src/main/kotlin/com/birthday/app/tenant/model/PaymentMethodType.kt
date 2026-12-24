package com.birthday.app.tenant.model

/**
 * Способ сбора средств в команде — нативный PG enum `payment_method_type` (V2, PLAN.md §4.2).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 */
enum class PaymentMethodType {
    PHONE_SBP,
    CARD,
}