package com.birthday.app.payment.dto

import com.birthday.app.tenant.model.PaymentMethodType

/**
 * Эффективные реквизиты сбора: override из `birthday_events.custom_payment_details`
 * с fallback на реквизиты workspace (`payment_method_type` / `payment_account` /
 * `payment_bank_name`) — разрешение [com.birthday.app.payment.service.PaymentDetailsResolver].
 *
 * Отображаются плательщику на `/pay/{token}` и в уведомлениях FUNDRAISING_START / PAYMENT_REMINDER
 *. Реквизиты — чувствительные ПДн: PAN не храним (только маска карты / телефон СБП).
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