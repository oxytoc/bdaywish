package com.birthday.app.payment.service

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.payment.dto.EffectivePaymentDetails
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import org.springframework.stereotype.Component

/**
 * Разрешение ЭФФЕКТИВНЫХ реквизитов сбора (PLAN.md §5 M5, §4.4 `custom_payment_details`,
 * §6 сценарий 1/3). Чистая функция без зависимостей — используется и [PaymentService]
 * (страница `/pay/{token}`), и `NotificationContentBuilder` (контент FUNDRAISING_START /
 * PAYMENT_REMINDER), чтобы реквизиты в уведомлениях и на публичной странице не разъезжались.
 *
 * **Приоритет — per-field override:** каждый ключ `custom_payment_details`
 * (`{method: "PHONE_SBP"|"CARD", account, bank}`) перекрывает реквизит workspace, если он
 * присутствует и валиден; отсутствующий/невалидный ключ → fallback на workspace
 * (`payment_method_type` / `payment_account` / `payment_bank_name`). Так частичное переопределение
 * (например, только карта у конкретного treasurer'а) не «теряет» остальные реквизиты команды.
 *
 * Defensive: `workspace == null` (событие без workspace — недостижимо при FK-каскадах V5, но не
 * ломает рендер) → method = [PaymentMethodType.PHONE_SBP] (дефолт схемы V2), account/bank = null.
 */
@Component
class PaymentDetailsResolver {

    fun resolve(event: BirthdayEvent, workspace: Workspace?): EffectivePaymentDetails {
        val custom = event.customPaymentDetails
        val method = parseMethod(custom?.get(KEY_METHOD))
            ?: workspace?.paymentMethodType
            ?: PaymentMethodType.PHONE_SBP
        val account = stringOrNull(custom?.get(KEY_ACCOUNT)) ?: workspace?.paymentAccount
        val bank = stringOrNull(custom?.get(KEY_BANK)) ?: workspace?.paymentBankName
        return EffectivePaymentDetails(method = method, account = account, bank = bank)
    }

    /** Строгое паршение enum'а метода: невалидное значение в jsonb → null → fallback на workspace. */
    fun parseMethod(value: Any?): PaymentMethodType? =
        (value as? String)?.let { raw ->
            runCatching { PaymentMethodType.valueOf(raw.trim().uppercase()) }.getOrNull()
        }

    private fun stringOrNull(value: Any?): String? = (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val KEY_METHOD = "method"
        const val KEY_ACCOUNT = "account"
        const val KEY_BANK = "bank"
    }
}