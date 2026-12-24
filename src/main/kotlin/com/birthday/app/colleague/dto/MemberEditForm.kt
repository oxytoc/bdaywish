package com.birthday.app.colleague.dto

import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PastOrPresent
import jakarta.validation.constraints.Size
import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate

/**
 * Форма редактирования коллеги (PLAN.md §5 M2) — только ADMIN.
 *
 * Отличается от [MemberCreateForm] отсутствием [attested]: аттестация админа «коллега не
 * против» требуется только при ПЕРВИЧНОМ добавлении (основание обработки ПДн, 152-ФЗ / §13.1);
 * при правке уже согласованных полей галочка не запрашивается.
 *
 * Повторная отправка инвайта (новый `invite_token`) — отдельное действие
 * (`resend-invite`), не часть редактирования.
 */
data class MemberEditForm(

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

    /** Каналы уведомлений (EMAIL/VK); опционально. */
    var notifyChannels: List<String> = emptyList(),
)
