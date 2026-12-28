package com.birthday.app.payment.repository

import com.birthday.app.payment.model.Contribution
import com.birthday.app.payment.model.PaymentStatus
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Репозиторий взносов (PLAN.md §4.5, §5 M5).
 *
 * Изоляция мультитенантности (правило 1 AGENTS.md, RLS НЕ используем): взносы привязаны к
 * `event_id`; «глобальные» выборки по токену/событию легальны для публичного `/pay/{token}`
 * и системных акторов (крон, sender) — проверка workspace делается на уровне события
 * (event → workspace) в сервисном слое ([com.birthday.app.payment.service.PaymentService]).
 *
 * **Conditional UPDATE для `/pay` (защита от гонок):** [markSentIfPending] переводит PENDING → SENT
 * атомарно (`WHERE status = 'PENDING'`); параллельные POST'ы одного токена — ровно один переход,
 * остальные получают 0 и показывают «уже отмечено» (паттерн условных мутаций
 * [com.birthday.app.notification.repository.NotificationLogRepository]). Native SQL со
 * строковыми литералами — `status` нативный PG enum `contribution_status` (V6); JPQL-литералы
 * с NAMED_ENUM дают некорректный каст (примечание M4 в PLAN.md).
 *
 * **Точечные UPDATE мутаций менеджеров (MINOR-2 ревью M5):** [confirmIfSent] (SENT → CONFIRMED,
 * `WHERE status = 'SENT'`) и [updateAmount] (amount + updated_at) — по образцу
 * [markSentIfPending]: пишут только целевые колонки, а не всю строку из устаревшего чтения
 * Hibernate (lost update: параллельная правка суммы не откатывается подтверждением).
 */
interface ContributionRepository : JpaRepository<Contribution, Long> {

    /** Все взносы события (таблица сбора; порядок — по id, детерминированный). */
    fun findByEventIdOrderByPayerMemberIdAsc(eventId: Long): List<Contribution>

    /** Все взносы события в заданном статусе (напоминания: только PENDING — §5 M5). */
    fun findByEventIdAndStatus(eventId: Long, status: PaymentStatus): List<Contribution>

    /**
     * Публичный поиск по персональному токену `/pay/{token}` (БЕЗ логина — паттерн
     * `findByMagicToken`/`findByInviteToken`: публичный endpoint не знает workspace).
     * GET-просмотр — без лока (лок вне транзакции падает).
     */
    fun findByPaymentToken(paymentToken: String): Contribution?

    /** Взнос по паре `(событие, плательщик)` — уникат V6; для реконструкции контента уведомлений. */
    fun findByEventIdAndPayerMemberId(eventId: Long, payerMemberId: Long): Contribution?

    /** Взнос события по id (изоляция контроллеров collections: чужой взнос → не найден → 403). */
    fun findByIdAndEventId(id: Long, eventId: Long): Contribution?

    /** Prelim-проверка идемпотентности создания взносов (финальный guard — уникат V6). */
    fun existsByEventIdAndPayerMemberId(eventId: Long, payerMemberId: Long): Boolean

    /**
     * Взносы, где плательщик — один из member'ов (блок «Мои взносы» дашборда, M7.5 §0.2 п.6).
     * Выборка БЕЗ workspace-фильтра легальна только так: `payerMemberIds` принадлежат
     * ЗАЛОГИНЕННОМУ пользователю (`WorkspaceMemberRepository.findByUserId`) — изоляция
     * мультитенантности обеспечивается сервисным слоем (паттерн «глобального» поиска по
     * payment_token/magic_token, см. KDoc интерфейса). Пустой список вызывает вызывающий код
     * (IN-пустышка некорректна в нативном PG).
     */
    fun findByPayerMemberIdIn(payerMemberIds: List<Long>): List<Contribution>

    /** Prelim-проверка коллизии payment_token при генерации (финальный guard — UNIQUE, V6). */
    fun existsByPaymentToken(paymentToken: String): Boolean

    /** Количество взносов события в статусе (статистика таблицы сбора / тесты). */
    fun countByEventIdAndStatus(eventId: Long, status: PaymentStatus): Long

    /**
     * Атомарный «Я перевёл»: PENDING → SENT + `sent_at` (условный UPDATE по `status = 'PENDING'`).
     * Возвращает 1, если этот вызов выполнил переход; 0 — взнос уже SENT/CONFIRMED (идемпотентный
     * повтор) или токен не найден (проверяет вызывающий код). `updated_at` проставляется явно —
     * native-запросы не проходят через `@UpdateTimestamp` Hibernate.
     */
    @Modifying
    @Transactional
    @Query(
        value = "update contributions set status = 'SENT', sent_at = :now, updated_at = :now " +
            "where payment_token = :token and status = 'PENDING'",
        nativeQuery = true,
    )
    fun markSentIfPending(@Param("token") token: String, @Param("now") now: Instant): Int

    /**
     * Точечное подтверждение SENT → CONFIRMED (MINOR-2 ревью M5, образцом служит
     * [markSentIfPending]): UPDATE пишет ТОЛЬКО `status` + audit-поля (`confirmed_at`,
     * `confirmed_by_member_id`, `updated_at`), а не всю строку из устаревшего чтения Hibernate
     * — параллельная правка суммы ([updateAmount]) не откатывается подтверждением (lost update).
     * Возвращает 1, если этот вызов выполнил переход; 0 — статус на момент UPDATE уже не SENT
     * (повторный confirm или гонка с другим менеджером). `updated_at` проставляется явно —
     * native-запросы не проходят через `@UpdateTimestamp` Hibernate.
     */
    @Modifying
    @Transactional
    @Query(
        value = "update contributions set status = 'CONFIRMED', confirmed_at = :now, " +
            "confirmed_by_member_id = :memberId, updated_at = :now " +
            "where id = :id and status = 'SENT'",
        nativeQuery = true,
    )
    fun confirmIfSent(@Param("id") id: Long, @Param("memberId") memberId: Long, @Param("now") now: Instant): Int

    /**
     * Точечное изменение суммы взноса менеджером (MINOR-2 ревью M5): UPDATE пишет ТОЛЬКО
     * `amount` + `updated_at` — НЕ трогает audit-поля (`sent_at`/`confirmed_at`/
     * `confirmed_by_member_id`) и `status`/`payment_token` (в отличие от записи всей строки
     * из устаревшего чтения). Одновременные правки суммы — last-write-wins (приемлемо, §13.7:
     * право менять сумму есть и у ADMIN, и у treasurer'а сбора). `updated_at` проставляется
     * явно (native-запросы не проходят через `@UpdateTimestamp`).
     */
    @Modifying
    @Transactional
    @Query(
        value = "update contributions set amount = :amount, updated_at = :now where id = :id",
        nativeQuery = true,
    )
    fun updateAmount(@Param("id") id: Long, @Param("amount") amount: Int, @Param("now") now: Instant): Int
}