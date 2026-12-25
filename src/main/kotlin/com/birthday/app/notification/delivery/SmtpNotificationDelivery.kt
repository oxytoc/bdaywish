package com.birthday.app.notification.delivery

import com.birthday.app.config.EmailProperties
import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.SendResult
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Component

/**
 * Реальная SMTP-доставка email-уведомлений (`app.email.provider=smtp`, PLAN.md §5 M4, §9).
 * Отправляет через [JavaMailSender] (конфигурация `spring.mail.*` из env: MAIL_HOST/PORT/USERNAME/PASSWORD).
 *
 * Активен только при `provider=smtp` (взаимное исключение с [StubNotificationDelivery] через
 * `@ConditionalOnProperty`). Адрес отправителя — [EmailProperties.from] (явный MAIL_FROM, §9),
 * если пуст — `spring.mail.username`.
 *
 * Ошибка SMTP → [SendResult.Error] (исключение перехватывается на границе транспорта, чтобы цикл
 * sender'а не падал; outbox ретраит с backoff). Текст письма — простой (Thymeleaf email-шаблоны
 * не используем, scope M4): текст + ссылка на вишлист-форму.
 *
 * **Живая SMTP-проверка отложена** до появления кредшелов (нет тестового SMTP-сервера) —
 * юнит-тест с моком [JavaMailSender] проверяет формирование письма и включение по свойству.
 */
@Component
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "smtp")
class SmtpNotificationDelivery(
    private val javaMailSender: JavaMailSender,
    private val emailProperties: EmailProperties,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
) : NotificationDelivery {

    private val log = LoggerFactory.getLogger(SmtpNotificationDelivery::class.java)

    override fun send(to: String, content: NotificationContent): SendResult {
        return try {
            val message = SimpleMailMessage().apply {
                setFrom(resolveFrom())
                setTo(to)
                subject = content.subject ?: DEFAULT_SUBJECT
                text = buildText(content)
            }
            javaMailSender.send(message)
            SendResult.Success("smtp")
        } catch (e: Exception) {
            // Транспортная ошибка → Error (outbox ретраит); не логируем полный контент/токены;
            // адрес получателя маскируем — ПДн, PLAN §7, ревью M4 MINOR-2.
            log.warn("SMTP-доставка уведомления не удалась (to={}): {}", maskEmail(to), e.message)
            SendResult.Error(e.message ?: "SMTP delivery failed")
        }
    }

    private fun resolveFrom(): String = emailProperties.from.trim().ifBlank { mailUsername.trim() }

    private fun buildText(content: NotificationContent): String =
        if (content.link.isNullOrBlank()) content.text else "${content.text}\n\n${content.link}"

    /**
     * Маскирование email (PLAN §7: маскирование ПДн в логах): `ivan@example.com` → `i***@example.com`.
     * Копия паттерна [StubNotificationDelivery] /
     * [com.birthday.app.user.service.LoggingEmailSender] (ревью M4, MINOR-2).
     */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }

    companion object {
        private const val DEFAULT_SUBJECT = "Birthday App"
    }
}
