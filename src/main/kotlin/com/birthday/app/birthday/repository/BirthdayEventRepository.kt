package com.birthday.app.birthday.repository

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import java.time.LocalDate

/**
 * Репозиторий событий дня рождения (PLAN.md §4.4, §5 M3).
 * Все finders, кроме поиска по magic_token, обязательным образом фильтруют по workspaceId —
 * изоляция мультитенантности на уровне репозиториев (AGENTS.md, правило 1; RLS не используем).
 *
 * Поиск по `magicToken` — единственный легальный «глобальный» доступ: публичный `/wish/{token}`
 * не знает workspace (паттерн `WorkspaceMemberRepository.findByInviteToken`).
 */
interface BirthdayEventRepository : JpaRepository<BirthdayEvent, Long> {

    /** Все события workspace (список с anti-spoiler-фильтром делает сервисный слой). */
    fun findByWorkspaceId(workspaceId: Long): List<BirthdayEvent>

    /** Событие по id В ТОМУ workspace (изоляция: чужое событие → не найдено → 403). */
    fun findByWorkspaceIdAndId(workspaceId: Long, id: Long): BirthdayEvent?

    /**
     * Событие по id В ТОМУ workspace с pessimistic-локом строки (`SELECT ... FOR UPDATE`).
     * Использовать только внутри активной транзакции: сериализует конкурентные переходы одного
     * события (например, событийный старт сбора и параллельную смену статуса) и перед переходом
     * читает актуальное состояние строки, а не snapshot ранее выполненного обычного SELECT.
     */
    @Query("SELECT e FROM BirthdayEvent e WHERE e.workspaceId = :workspaceId AND e.id = :id")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByWorkspaceIdAndIdForUpdate(workspaceId: Long, id: Long): BirthdayEvent?

    /** События workspace в заданном статусе (оконная логика крона — M4). */
    fun findByWorkspaceIdAndStatus(workspaceId: Long, status: BirthdayEventStatus): List<BirthdayEvent>

    /** Публичный поиск по токену вишлист-формы (GET-просмотр; без лока — лок вне транзакции падает). */
    fun findByMagicToken(magicToken: String): BirthdayEvent?

    /**
     * Тот же поиск по [findByMagicToken], но с pessimistic-локом строки (`SELECT ... FOR UPDATE`).
     * Использовать ТОЛЬКО внутри активной транзакции (@Transactional сервиса): сериализует
     * параллельные сабмиты/перевыпуски одного токена — второй ждёт коммита первого и видит
     * актуальную строку. Токен одноразовый (§13.15, M7.3): успешный saveWish гасит его
     * (`magic_token_consumed_at`, V10); повторный сабмит погашенного токена отклоняется
     * ([com.birthday.app.birthday.service.WishTokenConsumedException]), перевыпуск
     * ([com.birthday.app.birthday.service.EventService.requestNewWishLink]) заменяет значение
     * magic_token (старый токен перестаёт находиться). Паттерн `findByInviteTokenForUpdate`
     * (claim-flow).
     */
    @Query("SELECT e FROM BirthdayEvent e WHERE e.magicToken = :magicToken")
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findByMagicTokenForUpdate(magicToken: String): BirthdayEvent?

    /** Prelim-проверка коллизии magic_token при генерации (финальный guard — UNIQUE в БД, V5). */
    fun existsByMagicToken(magicToken: String): Boolean

    /** Уникат `(birthday_member_id, event_date)` — Prelim-проверка дубля события на год (V5). */
    fun existsByBirthdayMemberIdAndEventDate(birthdayMemberId: Long, eventDate: LocalDate): Boolean

    /** Событие member'а на конкретную дату (уникат-пара `(member, event_date)`, V5). */
    fun findByBirthdayMemberIdAndEventDate(birthdayMemberId: Long, eventDate: LocalDate): BirthdayEvent?
}