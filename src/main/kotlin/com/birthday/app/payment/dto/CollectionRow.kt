package com.birthday.app.payment.dto

import com.birthday.app.payment.model.PaymentStatus
import java.time.Instant

/**
 * Строка таблицы сбора для treasurer'а / ADMIN'а команды (PLAN.md §5 M5, §6 сценарий 3):
 * плательщик, сумма, статус-бейдж, audit-поля (§13.11: `sent_at`, `confirmed_at`,
 * `confirmed_by_member_id`). View-DTO — JPA-сущность [com.birthday.app.payment.model.Contribution]
 * в шаблон не «свечается» (соглашение AGENTS.md: DTO для внешних интерфейсов).
 *
 * Строится [com.birthday.app.payment.service.PaymentService.listCollections] (доступ — только
 * treasurer ЭТОГО события и ADMIN workspace; MEMBER → 403). Порядок строк — по `payer_member_id`
 * (детерминированный порядок создания коллег).
 */
data class CollectionRow(
    val contributionId: Long,
    val payerName: String,
    val amount: Int,
    val status: PaymentStatus,
    /** Время клика «Я перевёл» (null — ещё не отмечен). */
    val sentAt: Instant?,
    /** Время подтверждения treasurer'ом / ADMIN'ом. */
    val confirmedAt: Instant?,
    /** Кто подтвердил (имя; null — ещё не подтверждён или колега удалена, FK SET NULL V6). */
    val confirmedByName: String?,
    /**
     * Отображаемые текст времени (UTC, «yyyy-MM-dd HH:mm») для шаблона — `#temporals`
     * (thymeleaf-extras-java8time) в проекте НЕ подключён, форматирование выполняется здесь
     * (view-DTO; сырые [sentAt]/[confirmedAt] остаются для тестов/аудита).
     */
    val sentAtText: String?,
    val confirmedAtText: String?,
)