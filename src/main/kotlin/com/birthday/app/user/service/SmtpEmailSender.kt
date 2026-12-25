package com.birthday.app.user.service

import com.birthday.app.config.EmailProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Component

/**
 * Реальный SMTP-sender auth-писем (верификация email / сброс пароля / инвайт коллеги) —
 * PLAN.md §5 M4, §9. Активен при `app.email.provider=smtp` (взаимное исключение с
 * [LoggingEmailSender] (`!prod`, stub) и [NoOpEmailSender] (`prod`, stub) через
 * `@ConditionalOnProperty` — ровно один [EmailSender] в контексте при любом значении провайдера).
 *
 * Отправка через [JavaMailSender] (конфигурация `spring.mail.*` из env: MAIL_HOST/PORT/USERNAME/PASSWORD).
 * Адрес отправителя — [EmailProperties.from] (явный MAIL_FROM, §9), если пуст — `spring.mail.username`.
 *
 * **Отказ SMTP НЕ роняет бизнес-поток** (регистрация/запрос сброса/инвайт): ошибка логируется и
 * гасится (методы [EmailSender] возвращают Unit — контракт «fire-and-forget», как у заглушек).
 * Пользователь может повторить отправку через resend-flow (верификация — M4, `/resend-verification`)
 * или повторный запрос сброса/инвайта. Текст письма — простой (Thymeleaf email-шаблоны не используем,
 * scope M4): intro + персональная ссылка.
 *
 * **Живая SMTP-проверка отложена** до появления кредшелов (нет тестового SMTP-сервера) —
 * юнит-тест с моком [JavaMailSender] проверяет формирование письма и включение по свойству.
 */
@Component
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "smtp")
class SmtpEmailSender(
    private val javaMailSender: JavaMailSender,
    private val emailProperties: EmailProperties,
    @Value("\${spring.mail.username:}") private val mailUsername: String,
) : EmailSender {

    private val log = LoggerFactory.getLogger(SmtpEmailSender::class.java)

    override fun sendVerification(email: String, link: String) =
        sendMail(email, SUBJECT_VERIFICATION, "Подтвердите адрес вашей электронной почты, перейдя по ссылке:", link)

    override fun sendPasswordReset(email: String, link: String) =
        sendMail(email, SUBJECT_PASSWORD_RESET, "Для сброса пароля перейдите по ссылке:", link)

    override fun sendMemberInvite(email: String, link: String) =
        sendMail(email, SUBJECT_MEMBER_INVITE, "Вас приглашают в команду Birthday App. Перейдите по ссылке, чтобы присоединиться:", link)

    private fun sendMail(to: String, subject: String, intro: String, link: String) {
        try {
            val message = SimpleMailMessage().apply {
                setFrom(resolveFrom())
                setTo(to)
                this.subject = subject
                text = "$intro\n\n$link\n"
            }
            javaMailSender.send(message)
        } catch (e: Exception) {
            // Отказ SMTP не роняет бизнес-операцию (полный контент/токены не логируем;
            // адрес получателя маскируем — ПДн, PLAN §7, ревью M4 MINOR-2).
            log.error("SMTP: не удалось отправить письмо '{}' на {}: {}", subject, maskEmail(to), e.message)
        }
    }

    private fun resolveFrom(): String = emailProperties.from.trim().ifBlank { mailUsername.trim() }

    /**
     * Маскирование email (PLAN §7: маскирование ПДн в логах): `ivan@example.com` → `i***@example.com`.
     * Копия паттерна [com.birthday.app.notification.delivery.StubNotificationDelivery] /
     * [LoggingEmailSender] (ревью M4, MINOR-2).
     */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }

    companion object {
        private const val SUBJECT_VERIFICATION = "Birthday App — подтверждение email"
        private const val SUBJECT_PASSWORD_RESET = "Birthday App — сброс пароля"
        private const val SUBJECT_MEMBER_INVITE = "Birthday App — приглашение в команду"
    }
}
