package com.birthday.app.birthday.model

import com.birthday.app.common.EncryptedPaymentDetailsConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.UpdateTimestamp
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.time.LocalDate

/**
 * Событие «день рождения в конкретном году» (таблица `birthday_events`, PLAN.md §4.4,
 * миграция V5). Создаётся командой в статусе [BirthdayEventStatus.UPCOMING]; статусная
 * модель §13.2: UPCOMING → WISH_REQUESTED → WISH_RECEIVED (опц.) → FUNDRAISING → COMPLETED.
 *
 * [workspaceId]/[birthdayMemberId]/[treasurerMemberId] — голые колонки-FK без @ManyToOne
 * (изоляция по workspace_id на уровне репозиториев; паттерн [com.birthday.app.tenant.model.WorkspaceMember],
 * treasurer — как `Workspace.defaultTreasurerMemberId`: Long? без ассоциации).
 *
 * `custom_payment_details` (jsonb) замаплен в M5 как [customPaymentDetails]: переопределение
 * реквизитов workspace для КОНКРЕТНОГО сбора (формат `{method, account, bank}`, см. KDoc поля);
 * все колонки V5 замаплены полностью.
 *
 * [magicToken] — криптостойкий токен публичной вишлист-формы `/wish/{token}` (≥128 бит,
 * UNIQUE); [magicTokenExpiresAt] — обязательный TTL (§7, правило 4 AGENTS.md):
 * event_date + 3 дня (UTC-полночь + 3 дня). Бизнес-гейт формы — статус события,
 * TTL — defense-in-depth (решение M3, примечание PLAN §4.4).
 *
 * [magicTokenConsumedAt] — одноразовость токена (§13.15, M7.3): момент первого успешного
 * сохранения вишлиста. NULL — токен активен; NOT NULL — вишлист сохранён, форма закрыта
 * («Пожелание уже сохранено. Ссылка больше не действует»); изменение пожелания — только
 * по новой ссылке (перевыпуск: новый magic_token + TTL, consumed_at → NULL). Время в БД — UTC.
 *
 * Уникальность `(birthdayMemberId, eventDate)` — констрейнт `uq_birthday_events_member_date`
 * (V5): одно событие на `(member, год)`; дубли отклоняются приложением и БД.
 */
@Entity
@Table(name = "birthday_events")
class BirthdayEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    // NOT NULL в БД; nullable в Kotlin-типе — lateinit на примитивы не разрешён
    // (паттерн WorkspaceMember). Пропуск при сохранении падает на FK/NOT NULL БД (fail loud).
    @Column(name = "workspace_id", nullable = false)
    var workspaceId: Long? = null

    @Column(name = "birthday_member_id", nullable = false)
    var birthdayMemberId: Long? = null

    // Может быть null (V5): запрет запуска FUNDRAISING без treasurer'а — уровень приложения (M5).
    @Column(name = "treasurer_member_id")
    var treasurerMemberId: Long? = null

    /**
     * Реквизиты ЭТОГО сбора — переопределение реквизитов workspace (`payment_method_type` /
     * `payment_account` / `payment_bank_name`) для конкретного дня рождения (PLAN.md §4.4, §6
     * сценарий 1: «если у treasurer'а скоро ДР — в карточке события переопределить»).
     *
     * Формат jsonb (маппинг M5, `SqlTypes.JSON`): `{method: "PHONE_SBP"|"CARD", account: String,
     * bank: String}` — все ключи опциональны, отсутствие ключа → fallback на реквизит workspace
     * (эффективные реквизиты разрешает `com.birthday.app.payment.service.PaymentDetailsResolver`).
     * Чувствительные ПДн (PAN не храним — только маска/телефон, §4.2/§7); шифруются at-rest
     * (AES-256-GCM) через [EncryptedPaymentDetailsConverter] — jsonb-конверт `{"__enc": "ENC:v1:…"}`,
     * dual-read legacy plaintext (M6, PLAN.md §5 M6, MINOR-5 ревью M5).
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Convert(converter = EncryptedPaymentDetailsConverter::class)
    @Column(name = "custom_payment_details")
    var customPaymentDetails: Map<String, Any>? = null

    @Column(name = "event_date", nullable = false)
    lateinit var eventDate: LocalDate

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "status", nullable = false, columnDefinition = "birthday_event_status")
    var status: BirthdayEventStatus = BirthdayEventStatus.UPCOMING

    // NONE = именинник не ответил → при старте сбора трактуется как MONEY (§13.2, логика M4).
    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "wish_type", columnDefinition = "wish_type")
    var wishType: WishType? = null

    @Column(name = "wish_text")
    var wishText: String? = null

    @Column(name = "magic_token", nullable = false, unique = true)
    lateinit var magicToken: String

    @Column(name = "magic_token_expires_at", nullable = false)
    lateinit var magicTokenExpiresAt: Instant

    /**
     * Одноразовость magic_token (§13.15, M7.3, V10): момент первого успешного сохранения
     * вишлиста ([com.birthday.app.birthday.service.EventService.saveWish]). NULL — токен
     * активен; NOT NULL — вишлист сохранён, форма закрыта («Пожелание уже сохранено. Ссылка
     * больше не действует»); изменение пожелания — по новой ссылке (перевыпуск: новый
     * magic_token + TTL, это поле → NULL). Время в БД — UTC.
     */
    @Column(name = "magic_token_consumed_at")
    var magicTokenConsumedAt: Instant? = null

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: Instant? = null

    @UpdateTimestamp
    @Column(name = "updated_at")
    var updatedAt: Instant? = null
}