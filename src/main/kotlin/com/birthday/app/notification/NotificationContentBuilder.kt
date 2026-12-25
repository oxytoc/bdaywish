package com.birthday.app.notification

import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.notification.config.NotificationProperties
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import org.springframework.stereotype.Component

/**
 * Реконструкция контента уведомления из outbox-записи по типу (PLAN.md §5 M4: «без колонки
 * payload — текст/ссылки реконструируются при отправке по [type]»).
 *
 * Для [NotificationType.WISH_REQUEST]: ссылка `/wish/{event.magicToken}` (базис —
 * [NotificationProperties.baseUrl]) + имя и дата именинника (§6 сценарий 2). Получатель
 * ([NotificationRecipient]) берётся из member'а (email/vkUserId/displayName).
 *
 * Загрузка event/member по id — «глобальная» (без workspace-фильтра): sender — системный актор,
 * а outbox-запись уже привязана к событию/члену (создана кроном в контексте workspace);
 * каскады V7 гарантируют, что удалённое событие/член уносят и запись (PATтерн публичного
 * поиска по magicToken в [BirthdayEventRepository]).
 *
 * [NotificationType.FUNDRAISING_START] / [PAYMENT_REMINDER] зарезервированы под M5 (сборы) —
 * здесь только объявлены; попытка подготовить их в M4 → [IllegalStateException] (в M4 они не
 * enqueue'ятся, так что ветка недостижима).
 */
@Component
class NotificationContentBuilder(
    private val eventRepository: BirthdayEventRepository,
    private val memberRepository: WorkspaceMemberRepository,
    private val properties: NotificationProperties,
) {

    /** Готовит [PreparedNotification] (recipient + content) из outbox-записи [log] по её типу. */
    fun prepare(log: NotificationLog): PreparedNotification = when (log.type) {
        NotificationType.WISH_REQUEST -> prepareWishRequest(log)
        NotificationType.FUNDRAISING_START -> error("FUNDRAISING_START: контент подключенияется в M5 (§5 M5, §6 сценарий 3)")
        NotificationType.PAYMENT_REMINDER -> error("PAYMENT_REMINDER: контент подключенияется в M5 (§5 M5)")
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

    /** Ссылка вишлист-формы `{baseUrl}/wish/{magicToken}` (§6 сценарий 2). */
    private fun buildWishLink(magicToken: String): String =
        "${properties.baseUrl.trimEnd('/')}/wish/$magicToken"
}
