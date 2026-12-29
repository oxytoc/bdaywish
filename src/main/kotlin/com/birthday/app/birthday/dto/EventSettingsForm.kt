package com.birthday.app.birthday.dto

import com.birthday.app.common.PhoneNormalizer
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

/**
 * Форма настроек события: treasurer сбора + кастомные реквизиты (`custom_payment_details`).
 * Сохраняет только ADMIN workspace (проверка в сервисе; чужой workspace → 403).
 *
 * Все поля опциональны:
 * - `treasurerMemberId` — null/пусто → treasurer не назначен; именинник события treasurer'ом
 *   быть не может ( BirthdayMemberTreasurerException);
 * - реквизиты — per-field override Реквизитов workspace: пустые поля → fallback на реквизиты
 *   команды (PaymentDetailsResolver); длина — не более 200 символов.
 *
 * Способ оплаты — только СБП: `paymentMethod` ∈ {`""`, `"PHONE_SBP"`} (валидируется
 * контроллером). Legacy-`CARD` в БД отображается как есть (read-only), новый выбор не
 * предлагаётся.
 */
data class EventSettingsForm(
    var treasurerMemberId: Long? = null,
    /** "" / null — не задан; иначе "PHONE_SBP" (валидируется контроллером). */
    var paymentMethod: String? = null,

    @field:Size(max = 200, message = "Банк — не длиннее 200 символов")
    var paymentBank: String? = null,
) {

    /**
     * Телефон СБП-переопределения (`+7XXXXXXXXXX`). Нормализация (пробелы/скобки/дефисы,
     * 8 → +7) — в сеттере, то есть ДО валидацией: `@Pattern` видит каноничный вид.
     * Пустое значение → null (переопределение не задаётся → реквизиты команды).
     */
    @field:Size(max = 200, message = "Телефон — не длиннее 200 символов")
    @field:Pattern(regexp = "\\+7\\d{10}", message = "Телефон СБП в формате +7XXXXXXXXXX (например +7 900 000-00-00)")
    var paymentAccount: String? = null
        set(value) {
            field = PhoneNormalizer.normalizeOrNull(value)
        }
}
