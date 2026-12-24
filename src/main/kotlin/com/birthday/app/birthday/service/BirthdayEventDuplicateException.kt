package com.birthday.app.birthday.service

/**
 * Событие на `(member, год)` уже существует — уникат `(birthday_member_id, event_date)` (V5).
 * Контроллер превращает это в ошибку поля `year` формы создания события (паттерн
 * [com.birthday.app.colleague.service.MemberEmailDuplicateException]). Финальный guard —
 * unique-констрейнт БД `uq_birthday_events_member_date` (защита от TOCTOU-дублей двух админов).
 */
class BirthdayEventDuplicateException : RuntimeException("Событие на этот год уже существует")