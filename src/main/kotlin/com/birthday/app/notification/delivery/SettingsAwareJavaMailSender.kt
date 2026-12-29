package com.birthday.app.notification.delivery

import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.notification.SendResult
import jakarta.mail.internet.MimeMessage
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Primary
import org.springframework.mail.MailSendException
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Component
import java.io.InputStream

/**
 * settings-aware [JavaMailSender] (единственный бин этого типа в контексте — `@Primary`,
 * автоконфигурация Boot отступает по `@ConditionalOnMissingBean`): подменяет автоконфигурируемый
 * `JavaMailSenderImpl` (собираемый из env `spring.mail.*` на старте) так, что отправка идёт
 * по ЭФФЕКТИВНЫМ настройкам ([IntegrationSettingsService.email]: БД-настройки перекрывают env)
 * И вступает в силу без рестарта — настройки резолвятся на КАЖДУЮ отправку и ОДИН раз
 * (разрешённый [com.birthday.app.admin.dto.EffectiveEmailSettings] прокидывается в транспорт).
 *
 * Зачем нужен отдельный бин: [com.birthday.app.user.service.SmtpEmailSender] (auth-письма)
 * инжектит `JavaMailSender` и его код не зависит от настроек в БД — поведение настраивается
 * на уровне транспорта:
 * - провайдер `smtp` (БД или env) — реальная отправка через [SmtpTransport] (эффективный
 *   host/port/логин/пароль/STARTTLS/SSL; адрес отправителя — эффективный `from`, если пуст —
 *   адрес из письма, разрешённый sender'ом из env);
 * - провайдер `stub` (БД-настройка переопределила env-`smtp`) — реальная отправка НЕ
 *   выполняется: гейт в [SmtpTransport] логирует подавление и возвращает Success(`stub`),
 *   для вызывающего sender'а это успешный fire-and-forget (бизнес-операция не падает);
 * - MimeMessage-пути (`send(MimeMessage)`, `createMimeMessage`) — гейт провайдера здесь
 *   (эти пути минуют send-методы транспорта), сквозное делегирование [SmtpTransport.sender];
 *   в этом приложении не используются (отправка только SimpleMailMessage), но контракт
 *   интерфейса сохраняется.
 *
 * Ошибка отправки превращается в [MailSendException] (контракт JavaMailSender) — вызывающий
 * sender (fire-and-forget auth-писем) перехватывает её и не роняет бизнес-операцию.
 * Пароли/токены не логируются.
 */
@Primary
@Component
class SettingsAwareJavaMailSender(
    private val settingsService: IntegrationSettingsService,
    private val smtpTransport: SmtpTransport,
) : JavaMailSender {

    private val log = LoggerFactory.getLogger(SettingsAwareJavaMailSender::class.java)

    override fun send(message: SimpleMailMessage) {
        // Единственный резолв настроек на письмо — прокидывается в транспорт (гейт провайдера
        // и адрес отправителя используют один и тот же снимок эффективных настроек).
        val eff = settingsService.email()
        val from = eff.from.trim().ifBlank { (message.from ?: "").trim() }
        for (recipient in message.to ?: emptyArray()) {
            val result = smtpTransport.sendWithFrom(
                from = from,
                to = recipient,
                subject = message.subject.orEmpty(),
                text = message.text.orEmpty(),
                eff = eff,
            )
            if (result is SendResult.Error) {
                throw MailSendException("SMTP-отправка не удалась: ${result.message}")
            }
        }
    }

    override fun send(messages: Array<SimpleMailMessage>) {
        messages.forEach { send(it) }
    }

    override fun send(messages: Array<MimeMessage>) {
        val eff = settingsService.email()
        if (eff.provider != IntegrationSettingsService.PROVIDER_SMTP) {
            log.info("SMTP-отправка пропущена: провайдер email = {} (настройки БД перекрывают env)", eff.provider)
            return
        }
        smtpTransport.sender(eff).send(*messages)
    }

    override fun createMimeMessage(): MimeMessage =
        smtpTransport.sender(settingsService.email()).createMimeMessage()

    override fun createMimeMessage(input: InputStream): MimeMessage =
        smtpTransport.sender(settingsService.email()).createMimeMessage(input)
}
