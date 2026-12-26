package com.birthday.app.tenant.model

import com.birthday.app.common.EncryptedStringConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant

/**
 * Команда (таблица `workspaces`, PLAN.md §4.2, миграция V2).
 *
 * Реквизиты ([paymentAccount] — телефон СБП или маска карты без PAN, [paymentBankName]) —
 * чувствительные ПДн; шифрование at-rest — на уровне приложения (AES-256-GCM,
 * [EncryptedStringConverter]; PLAN.md §4.2/§7, реализовано в M6, MINOR-5 ревью M5).
 * [defaultTreasurerMemberId] — bigint БЕЗ FK в маппинге: циклический FK
 * (колонка создана в V2 без FK, сам FK добавлен ALTER TABLE в конце V3 — PLAN.md §4).
 */
@Entity
@Table(name = "workspaces")
class Workspace {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Column(name = "name", nullable = false)
    lateinit var name: String

    @Column(name = "invite_code", nullable = false, unique = true)
    lateinit var inviteCode: String

    @Column(name = "default_amount", nullable = false)
    var defaultAmount: Int = 500

    @Column(name = "default_treasurer_member_id")
    var defaultTreasurerMemberId: Long? = null

    // per-workspace TZ для расчёта «за N дней» и запуска крона (§13.5)
    @Column(name = "ask_wish_days_before", nullable = false)
    var askWishDaysBefore: Int = 21

    @Column(name = "start_fundraising_days_before", nullable = false)
    var startFundraisingDaysBefore: Int = 7

    @Column(name = "timezone", nullable = false)
    var timezone: String = "Europe/Moscow"

    @JdbcTypeCode(SqlTypes.NAMED_ENUM)
    @Column(name = "payment_method_type", nullable = false, columnDefinition = "payment_method_type")
    lateinit var paymentMethodType: PaymentMethodType

    // Реквизиты — чувствительные ПДн: шифрование at-rest (AES-256-GCM, M6; §4.2/§7).
    @Convert(converter = EncryptedStringConverter::class)
    @Column(name = "payment_account")
    var paymentAccount: String? = null

    @Convert(converter = EncryptedStringConverter::class)
    @Column(name = "payment_bank_name")
    var paymentBankName: String? = null

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    var createdAt: Instant? = null
}