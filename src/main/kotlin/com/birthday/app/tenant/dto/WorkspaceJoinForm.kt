package com.birthday.app.tenant.dto

import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PastOrPresent
import jakarta.validation.constraints.Size
import org.springframework.format.annotation.DateTimeFormat
import java.time.LocalDate

/**
 * Форма присоединения к команде по invite-коду (`POST /join`).
 *
 * Собирает минимум данных: код команды, день рождения участника (`workspace_members.birth_date`
 * NOT NULL — обязателен) и явное согласие на обработку персональных данных. Имя повторно НЕ
 * запрашивается: отображаемое имя берётся из учётной записи пользователя (`users.full_name`),
 * email — из учётной записи же (нормализованный). Верхняя возрастная граница (~120 лет)
 * проверяется в контроллере — стандартной jakarta-валидацией «не старше N лет» не выражается.
 */
data class WorkspaceJoinForm(

    @field:NotBlank(message = "Укажите код приглашения")
    @field:Size(max = 100, message = "Код приглашения — не длиннее 100 символов")
    var inviteCode: String = "",

    @field:NotNull(message = "Укажите ваш день рождения")
    @field:PastOrPresent(message = "День рождения не может быть в будущем")
    @field:DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    var birthDate: LocalDate? = null,

    @field:AssertTrue(message = "Необходимо согласие на обработку ПДн")
    var consent: Boolean = false,
)
