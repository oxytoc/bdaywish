package com.birthday.app.payment.dto

import com.birthday.app.tenant.model.PaymentMethodType

/**
 * Эффективные реквизиты сбора (PLAN.md §5 M5): override из `birthday_events.custom_payment_details`
 * (M5, §4.4) с fallback на реквизиты workspace (`payment_method_type` / `payment_account` /
 * `payment_bank_name`) — разрешение [com.birthday.app.payment.service.PaymentDetailsResolver].
 *
 * Отображаются плательщику на `/pay/{token}` и в уведомлениях FUNDRAISING_START / PAYMENT_REMINDER
 * (§6 сценарий 3). Реквизиты — чувствительные ПДн: PAN не храним (только маска карты / телефон СБП,
 * §4.2, §7).
 */
data class EffectivePaymentDetails(
    val method: PaymentMethodType,
    val account: String?,
    val bank: String?,
) {

    /** Человекочитаемый способ сбора для шаблонов/текста уведомлений. */
    fun methodLabel(): String = when (method) {
        PaymentMethodType.PHONE_SBP -> "СБП"
        PaymentMethodType.CARD -> "Карта"
    }
}