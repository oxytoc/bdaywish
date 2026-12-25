package com.birthday.app.payment.model

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.UpdateTimestamp
import org.hibernate.type.SqlTypes
import java.time.Instant

/**
 * Взнос на день рождения (таблица `contributions`, PLAN.md §4.5, миграция V6).
 *
 * Создаётся кроном при переходе события в FUNDRAISING для ВСЕХ членов команды КРОМЕ именинника
 * (§6 сценарий 3): [amount] = `workspaces.default_amount`, у каждого взноса свой
 * [paymentToken] — персональная одноразовая ссылка `/pay/{paymentToken}` БЕЗ регистрации
 * (решение §13.10): коллега видит реквизиты treasurer'а и жмёт «Я перевёл» →
 * [status] PENDING → SENT (+ [sentAt]); treasurer подтверждает → CONFIRMED (+ [confirmedAt],
 * [confirmedByMemberId]).
 *
 * **Audit без отдельной таблицы (решение §13.11):** достаточно полей [status], [sentAt],
 * [confirmedAt], [confirmedByMemberId] + [updatedAt] прямо в строке взноса.
 *
 * Уникальность `(eventId, payerMemberId)` — констрейнт `uq_contributions_event_payer` (V6):
 * один взнос на `(событие, плательщик)`; повторное создание пропускается приложением
 * (идемпотентность крона). UNIQUE [paymentToken] — финальный guard коллизий генерации.
 *
 * [eventId]/[payerMemberId]/[confirmedByMemberId] — голые колонки-FK без @ManyToOne (паттерн
 * [com.birthday.app.birthday.model.BirthdayEvent]); изоляция workspace — через event → workspace.
 * FK `confirmed_by_member_id` — ON DELETE SET NULL (V6): взнос и audit-запись переживают
 * удаление колеги, подтвердившего платёж.
 */
@Entity
@Table(name = "contributions")
class Contribution {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    // NOT NULL в БД; nullable в Kotlin-типе — lateinit на примитивы не разрешён
    // (паттерн BirthdayEvent/WorkspaceMember). Пропуск при сохранении падает на FK/NOT NULL БД.
    @Column(name = "event_id", nullable = false)
    var eventId: Long? = null

    @Column(name = "payer_member_id", nullable = false)
    var payerMemberId: Long? = null

    // NOT NULL в БД без DEFAULT — всегда задаётся при создании (workspaces.default_amount);
    // 0 — лишь технический дефолт типа (паттерн Workspace.defaultAmount).
    @Column(name = "amount", nullable = false)
    var amount: Int = 0

    /**
     * Персональный токен публичной страницы `/pay/{token}` (≥128 бит, UNIQUE, V6).
     * Одноразовый: после SENT/CONFIRMED не даёт менять статус (§13.10).
     */
    @Column(name = "payment_token", nullable = false, unique = true)
    lateinit var paymentToken: String

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "status", nullable = false, columnDefinition = "contribution_status")
    var status: PaymentStatus = PaymentStatus.PENDING

    /** Время клика «Я перевёл» (PENDING → SENT). */
    @Column(name = "sent_at")
    var sentAt: Instant? = null

    /** Время проверки treasurer'ом / ADMIN'ом (SENT → CONFIRMED). */
    @Column(name = "confirmed_at")
    var confirmedAt: Instant? = null

    /** Кто подтвердил платёж (FK workspace_members, SET NULL при удалении колеги — V6). */
    @Column(name = "confirmed_by_member_id")
    var confirmedByMemberId: Long? = null

    /** Audit-поле (решение §13.11): Hibernate обновляет при каждой мутации сущности. */
    @UpdateTimestamp
    @Column(name = "updated_at")
    var updatedAt: Instant? = null
}