package com.birthday.app.tenant.dto

import com.birthday.app.common.PhoneNormalizer
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

/**
 * Форма настроек команды (страница `/workspaces/{id}/settings`) — только ADMIN.
 *
 * Поля: название, часовой пояс (валидный `ZoneId`, проверяется контроллером), окна
 * «за N дней до ДР» (вишлист и сбор, 1..365; окно сбора не может быть больше окна вишлиста —
 * кросс-проверка в контроллере + defensive в сервисе), сумма взноса по умолчанию (> 0),
 * treasurer по умолчанию (коллега этого workspace; для каждого события именинник
 * исключается автоматически) и реквизиты СБП (телефон + банк).
 *
 * [paymentAccount] — телефон СБП: нормализация к `+7XXXXXXXXXX` выполняется в сеттере
 * (ДО валидацией формы, [PhoneNormalizer]); пустое значение → null (реквизиты не заданы).
 * Реквизиты — чувствительные ПДн: at-rest шифрование обеспечивает
 * [com.birthday.app.common.EncryptedStringConverter] на сущности Workspace.
 */
data class WorkspaceSettingsForm(

    @field:NotBlank(message = "Укажите название команды")
    @field:Size(max = 100, message = "Название команды — не длиннее 100 символов")
    var name: String = "",

    @field:NotBlank(message = "Укажите часовой пояс")
    var timezone: String = "Europe/Moscow",

    @field:NotNull(message = "Укажите число дней до ДР для запроса вишлиста")
    @field:Min(value = 1, message = "Число дней — не меньше 1")
    @field:Max(value = 365, message = "Число дней — не больше 365")
    var askWishDaysBefore: Int? = null,

    @field:NotNull(message = "Укажите число дней до ДР для старта сбора")
    @field:Min(value = 1, message = "Число дней — не меньше 1")
    @field:Max(value = 365, message = "Число дней — не больше 365")
    var startFundraisingDaysBefore: Int? = null,

    @field:NotNull(message = "Укажите сумму взноса по умолчанию")
    @field:Min(value = 1, message = "Сумма должна быть больше нуля")
    var defaultAmount: Int? = null,

    /** Коллега этого workspace для сброса по умолчанию; null — не назначен. */
    var defaultTreasurerMemberId: Long? = null,

    @field:Size(max = 200, message = "Банк — не длиннее 200 символов")
    var paymentBank: String? = null,
) {

    /**
     * Телефон СБП (`+7XXXXXXXXXX`). Нормализация (пробелы/скобки/дефисы, 8 → +7) —
     * в сеттере, то есть ДО валидацией: `@Pattern` видит уже каноничный вид.
     * Пустое значение → null (поле опционально: реквизиты могут быть не заданы).
     */
    @field:Size(max = 200, message = "Телефон — не длиннее 200 символов")
    @field:Pattern(regexp = "\\+7\\d{10}", message = "Телефон СБП в формате +7XXXXXXXXXX (например +7 900 000-00-00)")
    var paymentAccount: String? = null
        set(value) {
            field = PhoneNormalizer.normalizeOrNull(value)
        }
}
