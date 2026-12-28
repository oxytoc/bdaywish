package com.birthday.app.notification

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.notification.config.NotificationProperties
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.PaymentDetailsResolver
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * Реконструкция контента уведомления из outbox-записи по типу (PLAN.md §5 M4: «без колонки
 * payload — текст/ссылки реконструируются при отправке по [type]»).
 *
 * Для [NotificationType.WISH_REQUEST]: ссылка `/wish/{event.magicToken}` (базис —
 * [NotificationProperties.baseUrl]) + имя и дата именинника (§6 сценарий 2). Получатель
 * ([NotificationRecipient]) берётся из member'а (email/vkUserId/displayName).
 *
 * Для [NotificationType.FUNDRAISING_START] / [NotificationType.PAYMENT_REMINDER] (M5,
 * §5 M5, §6 сценарий 3): контент реконструируется из ВЗНОСА плательщика
 * ([ContributionRepository.findByEventIdAndPayerMemberId]) — сумма + персональная ссылка
 * `/pay/{contribution.paymentToken}` + ЭФФЕКТИВНЫЕ реквизиты (override сбора
 * `custom_payment_details`, иначе реквизиты workspace — [PaymentDetailsResolver], те же, что
 * на публичной странице `/pay`). Формулировка пожелания: GIFT → текст пожелания; MONEY →
 * «деньгами»; нет ответа (null/NONE) → «Пожелание не указано — собираем деньгами» (§13.2).
 * PAYMENT_REMINDER — то же + «вы ещё не отметили перевод» (отправляется только плательщикам
 * со статусом взноса PENDING — кроном, §5 M5).
 *
 * Для [NotificationType.TRANSFER_SENT] (M7.5, §0.2 п.6): treasurer'у сообщено, что плательщик
 * отметил перевод. Взнос реконструируется по ключу идемпотентности `remind_no = contribution_id`
 * (PK взноса — payload-колонки в outbox'е нет), получатель — treasurer; ссылка — таблица сбора
 * события (`/workspaces/{id}/events/{id}/collections`).
 *
 * Загрузка event/member по id — «глобальная» (без workspace-фильтра): sender — системный актор,
 * а outbox-запись уже привязана к событию/члену (создана кроном в контексте workspace);
 * каскады V7 гарантируют, что удалённое событие/член уносят и запись (PATтерн публичного
 * поиска по magicToken в [BirthdayEventRepository]).
 *
 * [Clock] — для расчёта «Через N дней» в FUNDRAISING_START (дата отправки; паттерн
 * инжектного Clock крона/sender'а — детерминированные тесты с MutableClock). Дата считается
 * в ЛОКАЛЬНОЙ таймзоне workspace (`workspaces.timezone`, MINOR-6 ревью M5) — для не-UTC
 * команды UTC-дата у полночи давала расхождение на 1 день.
 */
@Component
class NotificationContentBuilder(
    private val eventRepository: BirthdayEventRepository,
    private val memberRepository: WorkspaceMemberRepository,
    private val contributionRepository: ContributionRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val detailsResolver: PaymentDetailsResolver,
    private val properties: NotificationProperties,
    private val clock: Clock,
) {

    /** Готовит [PreparedNotification] (recipient + content) из outbox-записи [log] по её типу. */
    fun prepare(log: NotificationLog): PreparedNotification = when (log.type) {
        NotificationType.WISH_REQUEST -> prepareWishRequest(log)
        NotificationType.FUNDRAISING_START -> prepareFundraising(log, reminder = false)
        NotificationType.PAYMENT_REMINDER -> prepareFundraising(log, reminder = true)
        NotificationType.TRANSFER_SENT -> prepareTransferSent(log)
    }

    private fun prepareWishRequest(log: NotificationLog): PreparedNotification {
        val event = eventRepository.findById(log.eventId!!)
            .orElseThrow { IllegalStateException("Событие ${log.eventId} не найдено для WISH_REQUEST-уведомления") }
        val member = memberRepository.findById(log.memberId!!)
            .orElseThrow { IllegalStateException("Member ${log.memberId} не найден для WISH_REQUEST-уведомления") }
        val content = NotificationContent(
            subject = "Скоро день рождения — вишлист",
            text = "${member.displayName}, ваш день рождения — ${event.eventDate}. " +
                "Заполните, пожалуйста, вишлист — так будет проще с подарком:",
            link = buildWishLink(event.magicToken),
        )
        val recipient = NotificationRecipient(member.email, member.vkUserId, member.displayName)
        return PreparedNotification(recipient, content)
    }

    /**
     * Контент FUNDRAISING_START (первичное, §6 сценарий 3) и PAYMENT_REMINDER (повторное,
     * «вы ещё не отметили перевод») — из взноса плательщика [log]: сумма, эффективные реквизиты,
     * ссылка `/pay/{paymentToken}`. Взнос создаётся кроном в той же транзакции, что и
     * FUNDRAISING_START (идемпотентный уникат `(event, payer)` V6), поэтому его отсутствие —
     * ошибка состояния (fail loud, как у WISH_REQUEST).
     */
    private fun prepareFundraising(log: NotificationLog, reminder: Boolean): PreparedNotification {
        val event = eventRepository.findById(log.eventId!!)
            .orElseThrow { IllegalStateException("Событие ${log.eventId} не найдено для ${log.type}-уведомления") }
        val member = memberRepository.findById(log.memberId!!)
            .orElseThrow { IllegalStateException("Member ${log.memberId} не найден для ${log.type}-уведомления") }
        val contribution = contributionRepository.findByEventIdAndPayerMemberId(log.eventId!!, log.memberId!!)
            ?: throw IllegalStateException(
                "Взнос не найден для ${log.type}-уведомления (event=${log.eventId}, member=${log.memberId})"
            )
        val workspace = event.workspaceId?.let { wsId -> workspaceRepository.findById(wsId).orElse(null) }
        val details = detailsResolver.resolve(event, workspace)
        val birthdayName = event.birthdayMemberId?.let { bdayId ->
            event.workspaceId?.let { wsId ->
                memberRepository.findByWorkspaceIdAndId(wsId, bdayId)?.displayName
            }
        } ?: FALLBACK_MEMBER_NAME
        // «Через N дн.» — от ЛОКАЛЬНОЙ даты workspace (MINOR-6 ревью M5): для не-UTC команды
        // у полночи UTC-дата даёт расхождение на 1 день. Невалидный/отсутствующий TZ (defensive)
        // → UTC (паттерн дефолта §13.5 — Europe/Moscow задаётся при создании workspace).
        val zoneId = workspace?.timezone?.let { tz -> runCatching { ZoneId.of(tz) }.getOrNull() } ?: ZoneOffset.UTC
        val daysUntil = ChronoUnit.DAYS.between(
            LocalDate.ofInstant(clock.instant(), zoneId),
            event.eventDate,
        )
        val detailsText = buildString {
            append(details.methodLabel())
            details.account?.let { append(' ').append(it) }
            details.bank?.let { append(" (").append(it).append(')') }
        }
        val payLink = "${properties.baseUrl.trimEnd('/')}/pay/${contribution.paymentToken}"
        val text = if (reminder) {
            "Напоминание: вы ещё не отметили перевод на ДР $birthdayName " +
                "(${event.eventDate}, ${contribution.amount} ₽)."
        } else {
            "Через ${daysUntil.coerceAtLeast(0)} дн. ДР у $birthdayName. ${wishPhrase(event)}. " +
                "Скидываемся по ${contribution.amount} ₽."
        }
        val content = NotificationContent(
            subject = if (reminder) "Напоминание: взнос не отмечен" else "Сбор на день рождения — $birthdayName",
            text = "$text Реквизиты: $detailsText. Отметить перевод:",
            link = payLink,
        )
        val recipient = NotificationRecipient(member.email, member.vkUserId, member.displayName)
        return PreparedNotification(recipient, content)
    }

    /**
     * Контент TRANSFER_SENT (M7.5, §0.2 п.6): treasurer'у сообщено, что плательщик отметил
     * перевод — «{плательщик} отметил перевод N ₽ на ДР {имя} — подтвердите в таблице сбора»
     * + ссылка на collections события.
     *
     * **Реконструкция взноса без payload-колонки:** ключ идемпотентности TRANSFER_SENT —
     * `remind_no = contribution_id` (фиксация решения — отчёт M7.5, KDoc
     * [com.birthday.app.notification.NotificationDispatcher.enqueueTransferSent]), поэтому
     * взнос находится по PK (`findById(remindNo)`) — плательщик и сумма берутся оттуда.
     * Получатель — treasurer (member из `log.memberId`); загрузка event/member по id —
     * «глобальная» (паттерн KDoc класса: sender — системный актор, каскады V7 уносят запись).
     * Ссылка на collections требует логина treasurer'а с правами §13.7 (иначе — редирект на
     * вход/403; это нормально: подтверждение — авторизованное действие).
     */
    private fun prepareTransferSent(log: NotificationLog): PreparedNotification {
        val event = eventRepository.findById(log.eventId!!)
            .orElseThrow { IllegalStateException("Событие ${log.eventId} не найдено для TRANSFER_SENT-уведомления") }
        val treasurer = memberRepository.findById(log.memberId!!)
            .orElseThrow { IllegalStateException("Member ${log.memberId} не найден для TRANSFER_SENT-уведомления") }
        val contribution = contributionRepository.findById(TransferSentKey.contributionIdOf(log.remindNo))
            .orElseThrow {
                IllegalStateException("Взнос не найден для TRANSFER_SENT-уведомления (remind_no=${log.remindNo})")
            }
        val payerName = memberRepository.findById(contribution.payerMemberId!!)
            .map { it.displayName }.orElse(FALLBACK_MEMBER_NAME)
        val birthdayName = event.birthdayMemberId?.let { bdayId ->
            event.workspaceId?.let { wsId ->
                memberRepository.findByWorkspaceIdAndId(wsId, bdayId)?.displayName
            }
        } ?: FALLBACK_MEMBER_NAME
        val workspaceId = event.workspaceId
            ?: throw IllegalStateException("Событие ${event.id} без workspace_id — ссылка на таблицу сбора невозможна")
        val content = NotificationContent(
            subject = "Взнос отмечен — $payerName",
            text = "$payerName отметил перевод ${contribution.amount} ₽ на ДР $birthdayName — " +
                "подтвердите в таблице сбора",
            link = "${properties.baseUrl.trimEnd('/')}/workspaces/$workspaceId/events/${event.id}/collections",
        )
        val recipient = NotificationRecipient(treasurer.email, treasurer.vkUserId, treasurer.displayName)
        return PreparedNotification(recipient, content)
    }

    /**
     * Формулировка пожелания для текста сбора (§13.2, §6 сценарий 3):
     * - GIFT → «Пожелание: подарок — {текст}»;
     * - MONEY с текстом → «Пожелание: деньги — {текст}»;
     * - иначе (MONEY БЕЗ текста, null, NONE) → «Пожелание не указано — собираем деньгами».
     *
     * **Компромисс реконструкции без payload (примечание M5 в PLAN.md):** кроном принудительный
     * MONEY для именинника БЕЗ ответа (WISH_REQUESTED → FUNDRAISING, §13.2) при отправке
     * неразличим от явного WISH_RECEIVED+MONEY без текста (wish_text у MONEY опционален) —
     * обе ветки получают формулировку «собираем деньгами» (для плательщика итог тот же: сбор
     * деньгами). Явный MONEY С текстом отличается («Пожелание: деньги — …»).
     */
    private fun wishPhrase(event: BirthdayEvent): String = when {
        event.wishType == WishType.GIFT -> "Пожелание: подарок — ${event.wishText ?: "см. вишлист"}"
        event.wishType == WishType.MONEY && !event.wishText.isNullOrBlank() -> "Пожелание: деньги — ${event.wishText}"
        else -> "Пожелание не указано — собираем деньгами"
    }

    /** Ссылка вишлист-формы `{baseUrl}/wish/{magicToken}` (§6 сценарий 2). */
    private fun buildWishLink(magicToken: String): String =
        "${properties.baseUrl.trimEnd('/')}/wish/$magicToken"

    companion object {
        private const val FALLBACK_MEMBER_NAME = "Коллега"
    }
}