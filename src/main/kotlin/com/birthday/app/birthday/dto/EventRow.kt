package com.birthday.app.birthday.dto

import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import java.time.LocalDate

/**
 * Строка списка событий для шаблона `events/list` (PLAN.md §5 M3): id + дата + имя именинника
 * + статус + тип вишлиста. View-DTO, чтобы не «свечать» JPA-сущности в шаблон и не тянуть
 * treasurer/magic_token в UI (соглашение AGENTS.md: DTO для внешних интерфейсов).
 *
 * Строится [com.birthday.app.birthday.controller.EventController] из событий
 * [com.birthday.app.birthday.service.EventService.listEventsForUser] (уже с anti-spoiler-фильтром)
 * и карты member'ов workspace (имя именинника).
 */
data class EventRow(
    val id: Long,
    val eventDate: LocalDate,
    val birthdayMemberName: String,
    val status: BirthdayEventStatus,
    val wishType: WishType?,
    /**
     * Warning-бейдж для админа (PLAN.md §5 M5, §3 п.3): у не-COMPLETED события НЕТ treasurer'а —
     * кроном FUNDRAISING не запустится, пока treasurer не назначен (§4.4). Рендерится только
     * админу в списке событий.
     */
    val treasurerMissing: Boolean,
)