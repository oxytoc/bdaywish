package com.birthday.app.colleague.dto

import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PastOrPresent
import jakarta.validation.constraints.Size
import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate

/**
 * Форма добавления коллеги (PLAN.md §5 M2, §6 сценарий 1, §13.1 — claim-flow + 152-ФЗ).
 *
 * Минимальный набор ПДн: имя, ДР, рабочий email (лишних данных не храним — §7).
 * Email ОБЯЗАТЕЛЕН: инвайт `/invite/{token}` — основной канал активации коллеги (§4.3).
 *
 * [attested] — **аттестация админа** «коллега не против быть добавленным» (основание
 * обработки ПДн коллег, 152-ФЗ / §13.1). Поля в БД НЕТ — это аттестация уровня UI/сервиса:
 * без галочки форма не проходит валидацию и member не создаётся. Самостоятельное согласие
 * коллеги ставится позже — при активации по `/invite/{token}` (`users.consent_given_at`).
 *
 * Верхняя возрастная граница ДР (~120 лет) проверяется в контроллере — её нет стандартной
 * jakarta-валидацией (паттерн [com.birthday.app.tenant.controller.WorkspaceController]).
 *
 * [notifyChannels] — выбор каналов уведомлений (EMAIL/VK), опционально (§4.3, text[]).
 */
data class MemberCreateForm(

    @field:NotBlank(message = "Укажите имя коллеги")
    @field:Size(max = 100, message = "Имя — не длиннее 100 символов")
    var displayName: String = "",

    @field:NotNull(message = "Укажите день рождения")
    @field:PastOrPresent(message = "День рождения не может быть в будущем")
    @field:DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    var birthDate: LocalDate? = null,

    @field:NotBlank(message = "Укажите email коллеги — это основной канал инвайта")
    @field:Email(message = "Некорректный формат email")
    var email: String = "",

    /** Каналы уведомлений (EMAIL/VK); опционально. Значения валидируются на бэкенде. */
    var notifyChannels: List<String> = emptyList(),

    @field:AssertTrue(message = "Подтвердите, что коллега не против быть добавленным")
    var attested: Boolean = false,
)
