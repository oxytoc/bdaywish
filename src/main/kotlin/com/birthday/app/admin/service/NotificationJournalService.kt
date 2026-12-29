package com.birthday.app.admin.service

import com.birthday.app.admin.dto.NotificationJournalRow
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * Журнал уведомлений (`/admin/notifications`): чтение outbox'а ([NotificationLogRepository])
 * для супер-админа — строки с денормализованной командой/событием/получателем, фильтры
 * (статус/тип/канал) и ручная переотправка ERROR-записей.
 *
 * **Получатель — маскированный email** (конвенция ПДн в журналах, как в логах доставки;
 * VK-канал — «VK id N»). Email-подобные подстроки маскируются и в тексте ошибки
 * ([maskEmailsIn] — сырые сообщения JavaMail содержат адрес получателя).
 * См. [NotificationJournalRow].
 *
 * **Объём:** журнал — диагностическая страница, а не архив: отдаются последние [JOURNAL_LIMIT]
 * записей (свежие сверху) с учётом фильтров; пагинация по страницам сознательно не вводится.
 *
 * **Ручная переотправка** ([retry]) — условный UPDATE только для status=ERROR: меняются лишь
 * `status`→PENDING и `next_retry_at`→now (история доставки `attempts`/`error_message` сохраняется
 * — семантика и обоснование в KDoc [NotificationLogRepository.manualRetry]).
 */
@Service
class NotificationJournalService(
    private val notificationLogRepository: NotificationLogRepository,
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val birthdayEventRepository: BirthdayEventRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val clock: Clock,
) {

    /**
     * Журнал с необязательными фильтрами (null/недопустимое значение — без фильтра; select'ы
     * страницы шлют только имена enum'ов). Возвращает строки, свежие сверху, не более [JOURNAL_LIMIT].
     */
    fun journal(
        status: String? = null,
        channel: String? = null,
        type: String? = null,
    ): List<NotificationJournalRow> {
        val logs = notificationLogRepository.findRecent(
            normalize(status, NotificationStatus.values().map { it.name }),
            normalize(channel, NotificationChannelType.values().map { it.name }),
            normalize(type, NotificationType.values().map { it.name }),
            JOURNAL_LIMIT,
        )
        return assemble(logs)
    }

    /** Последние [limit] ERROR-записей — блок «последние ошибки» на обзоре `/admin`. */
    fun recentErrors(limit: Int = RECENT_ERRORS_LIMIT): List<NotificationJournalRow> =
        assemble(notificationLogRepository.findRecent(NotificationStatus.ERROR.name, null, null, limit))

    /**
     * Ручная переотправка ERROR-записи: status→PENDING, `next_retry_at`=now — sender подхватит
     * её на ближайшем poll'е. Остальные поля не меняются (см. KDoc [NotificationJournalService]).
     *
     * @return true — запись переотправлена; false — записи с таким id нет либо она не в статусе
     *         ERROR (уже доставлена/в обработке — «Повторить» к ней не применяется).
     */
    @Transactional
    fun retry(id: Long): Boolean =
        notificationLogRepository.manualRetry(id, clock.instant()) > 0

    /** Значение фильтра, если оно допустимо (имя enum'а), иначе null — без фильтра. */
    private fun normalize(value: String?, allowed: List<String>): String? {
        val trimmed = value?.trim()?.uppercase()
        return trimmed?.takeIf { it in allowed }
    }

    /** Записи → строки журнала: батч-дочитка members/events/workspaces (до [JOURNAL_LIMIT] строк). */
    private fun assemble(logs: List<NotificationLog>): List<NotificationJournalRow> {
        if (logs.isEmpty()) return emptyList()
        val members = workspaceMemberRepository
            .findAllById(logs.mapNotNull { it.memberId }.toSet())
            .associateBy { it.id }
        val events = birthdayEventRepository
            .findAllById(logs.mapNotNull { it.eventId }.toSet())
            .associateBy { it.id }
        val workspaces = workspaceRepository
            .findAllById(events.values.mapNotNull { it.workspaceId }.toSet())
            .associateBy { it.id }
        return logs.map { log ->
            val event = log.eventId?.let { events[it] }
            val member = log.memberId?.let { members[it] }
            val workspace = event?.workspaceId?.let { workspaces[it] }
            NotificationJournalRow(
                id = log.id ?: 0,
                workspaceName = workspace?.name ?: "—",
                eventDate = event?.eventDate,
                memberName = member?.displayName ?: "—",
                recipientContact = recipientContact(member, log.channel),
                type = log.type,
                channel = log.channel,
                status = log.status,
                attempts = log.attempts,
                errorMessage = maskEmailsIn(log.errorMessage),
                createdAt = log.createdAt,
                nextRetryAt = log.nextRetryAt,
                sentAt = log.sentAt,
            )
        }
    }

    /** Контакт получателя: VK id для VK-канала, иначе маскированный email (конвенция ПДн). */
    private fun recipientContact(member: WorkspaceMember?, channel: NotificationChannelType): String {
        if (member == null) return "—"
        val email = member.email?.trim().orEmpty()
        return when {
            channel == NotificationChannelType.VK && member.vkUserId != null -> "VK id ${member.vkUserId}"
            email.isNotEmpty() -> maskEmail(email)
            member.vkUserId != null -> "VK id ${member.vkUserId}"
            else -> "нет контакта"
        }
    }

    /** Маскирование email (ПДн в журналах): `ivan@example.com` → `i***@example.com`. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }

    /**
     * Email-подобные подстроки в тексте ошибки → маскированная форма.
     * `error_message` пишется из сырых сообщений доставки (JavaMail SendFailedException /
     * MessagingException обычно содержат адрес получателя, напр. «550 User unknown
     * <ivan@example.com>») — без маскирования полный email утекал бы в HTML журнала в обход
     * masking-колонки получателя (конвенция ПДн в журналах).
     */
    private fun maskEmailsIn(text: String?): String? =
        text?.replace(EMAIL_LIKE) { match -> maskEmail(match.value) }

    companion object {
        /** Верхний предел строк журнала (диагностическая страница, не архив). */
        const val JOURNAL_LIMIT = 100
        private const val RECENT_ERRORS_LIMIT = 5

        /**
         * Email-подобная подстрока для маскирования в тексте ошибки. Unicode-классы вместо
         * ASCII `\w`: не-ASCII local-part (напр. кириллический «иван@example.com») должен
         * маскироваться наравне с ASCII — консистентно с [maskEmail], который режет любой
         * строкой по `@`.
         */
        private val EMAIL_LIKE = Regex("""[\p{L}\p{N}_][\p{L}\p{N}.%+-]*@[\p{L}\p{N}.-]+""")
    }
}
