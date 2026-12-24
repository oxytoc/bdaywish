package com.birthday.app.tenant.dto

import org.springframework.format.annotation.DateTimeFormat
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.PastOrPresent
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.LocalDate

/**
 * Форма создания команды (PLAN.md §5 M1.3, §6 сценарий 1).
 *
 * [birthDate] — день рождения СОЗДАТЕЛЯ, обязателен: создатель сразу становится
 * member'ом своей команды, а `workspace_members.birth_date` — NOT NULL (§4.3).
 * Верхняя возрастная граница (~120 лет) проверяется в контроллере — её нет
 * стандартной jakarta-валидацией.
 */
data class WorkspaceCreateForm(

    @field:NotBlank(message = "Укажите название команды")
    @field:Size(max = 100, message = "Название команды — не длиннее 100 символов")
    var name: String = "",

    @field:NotNull(message = "Укажите ваш день рождения")
    @field:PastOrPresent(message = "День рождения не может быть в будущем")
    @field:DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    var birthDate: LocalDate? = null,
)
