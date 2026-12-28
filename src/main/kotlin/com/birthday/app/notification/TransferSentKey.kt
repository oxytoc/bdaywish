package com.birthday.app.notification

/**
 * Схема ключа идемпотентности `TRANSFER_SENT` (M7.5, фиксация решения — отчёт M7.5):
 * в `notification_logs` `remind_no` = `id` взноса, о котором уведомляем treasurer'а
 * (`(event, treasurer, TRANSFER_SENT, remind_no = contribution_id)` — уникат V7).
 *
 * Единственная точка, где схема выражена в коде (а не только в KDoc):
 * [NotificationDispatcher.enqueueTransferSent] пишет ключ, [NotificationContentBuilder.prepareTransferSent]
 * читает его обратно. Обоснование выбора `contribution_id` — в KDoc [NotificationDispatcher.enqueueTransferSent].
 */
object TransferSentKey {

    /**
     * `remind_no` для outbox-записи `TRANSFER_SENT` из id взноса. Сужение Long → INT-колонка —
     * fail-loud: id > [Int.MAX_VALUE] (~2 млрд взносов) практически недостижим, но молчаливый
     * wrap создал бы коллизию ключей с чужим взносом — лучше упасть.
     */
    fun remindNoOf(contributionId: Long): Int {
        require(contributionId <= Int.MAX_VALUE) {
            "id взноса $contributionId не помещается в INT-колонку remind_no (notification_logs)"
        }
        return contributionId.toInt()
    }

    /** `id` взноса из `remind_no` outbox-записи `TRANSFER_SENT` (реконструкция контента). */
    fun contributionIdOf(remindNo: Int): Long = remindNo.toLong()
}
