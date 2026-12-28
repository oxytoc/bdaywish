package com.birthday.app.notification.model

/**
 * Тип уведомления (колонка `type` VARCHAR в V7, PLAN.md §4.6). Хранится именем константы
 * (`@Enumerated(EnumType.STRING)`), так как `type` — обычный varchar, а не нативный PG enum.
 *
 * Ключ идемпотентности outbox'а — `(event_id, member_id, type, remind_no)`: одно и то же
 * [WISH_REQUEST] с одним `remind_no` не дублируется; серия напоминаний ([remindNo] 1..N) работает.
 *
 * В M4 реализован [WISH_REQUEST] (ссылка на вишлист-форму). В M5 реализованы [FUNDRAISING_START]
 * (первичное уведомление о старте сбора: сумма, реквизиты treasurer'а, `/pay/{token}`, §6 сценарий 3)
 * и [PAYMENT_REMINDER] (напоминание несдавшим с увеличенным `remind_no`, §5 M5) — контент
 * реконструируется [com.birthday.app.notification.NotificationContentBuilder].
 *
 * M7.5 (§0.2 п.6) добавил [TRANSFER_SENT] — уведомление treasurer'у об отметке перевода
 * плательщиком. Контент реконструируется тем же builder'ом; `type` — VARCHAR (V7), миграция
 * НЕ требовалась.
 */
enum class NotificationType {
    /** Опрос именинника: ссылка `/wish/{magicToken}` на вишлист-форму (M4). */
    WISH_REQUEST,

    /** Первичное уведомление о старте сбора — сумма, реквизиты, `/pay/{token}` (M5, remind_no=0). */
    FUNDRAISING_START,

    /** Напоминание о неоплаченном взносе с увеличенным `remind_no` (M5, только плательщики PENDING). */
    PAYMENT_REMINDER,

    /**
     * Treasurer'у сообщено, что плательщик отметил перевод (M7.5, §0.2 п.6): «{плательщик}
     * отметил перевод N ₽ на ДР {имя} — подтвердите в таблице сбора» + ссылка на collections
     * события. Ставится [com.birthday.app.payment.service.PaymentService.markSent] в той же
     * транзакции.
     *
     * **Ключ идемпотентности:** `(event, treasurer, TRANSFER_SENT, remind_no = contribution_id)`
     * (фиксация решения — отчёт M7.5): `contribution_id` стабилен и уникален на взнос, поэтому
     * повторный markSent того же взноса дедуплицируется уникатом V7, а разные взносы одного
     * сбора — РАЗНЫЕ записи (treasurer уведомлён про каждого плательщика; фиксированный
     * `remind_no=0` схлопнул бы их в одну). Реконструкция взноса по `remind_no` — в
     * [com.birthday.app.notification.NotificationContentBuilder].
     */
    TRANSFER_SENT,
}
