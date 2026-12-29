package com.birthday.app.notification.delivery

import com.birthday.app.admin.dto.EffectiveEmailSettings
import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.SendResult
import org.slf4j.LoggerFactory
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSenderImpl
import org.springframework.stereotype.Component
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * SMTP-транспорт отправки писем по ЭФФЕКТИВНЫМ настройкам ([IntegrationSettingsService.email]:
 * БД-настройки перекрывают env `spring.mail.*` / `app.email.*`).
 *
 * Единая точка реальной SMTP-отправки для всех путей (канал уведомлений — Stub и Smtp-доставки,
 * auth-письма, тестовое письмо из админ-панели, [SettingsAwareJavaMailSender]): соединения
 * строятся из эффективных настроек и кэшируются по отпечатку конфигурации (смена host/port/
 * учётных данных при следующем вызове строит новый [JavaMailSenderImpl] — настройка в
 * админ-панели вступает в силу без рестарта).
 *
 * **Гейт провайдера — здесь (авторитетная проверка):** каждый метод отправки сверяет
 * эффективный провайдер; если он НЕ `smtp` (БД-настройка переопределила env в обе стороны),
 * реальная отправка НЕ выполняется: логируется подавление (маскированный получатель) и
 * возвращается [SendResult.Success] с detail `stub` — та же семантика, что у заглушек
 * (outbox помечает запись SENT). Вызывающие стороны со СВОЕЙ stub-ветвью
 * ([StubNotificationDelivery], [com.birthday.app.user.service.LoggingEmailSender],
 * [com.birthday.app.user.service.NoOpEmailSender]) проверяют провайдер до вызова транспорта —
 * их лог есть поведение (ссылка/тема письма), а не дубль гейта: при их проверке до транспорта
 * доходит только smtp-ветка, гейт срабатывает ровно один раз на отправку.
 *
 * Эффективные настройки передаются параметром [eff] (по умолчанию резолвятся внутри):
 * вызывающие стороны, уже разрешившие настройки для собственной проверки, прокидывают их —
 * один резолв на отправку вместо двух.
 *
 * Исключения транспорта НЕ выбрасываются наружу — превращаются в [SendResult.Error]
 * (цикл sender'а не падает на одной сбойной доставке; outbox ретраит). Токены/пароли
 * и полный контент не логируются — решение об логировании ошибки принимает вызывающая
 * сторона (маскируя ПДн).
 */
@Component
class SmtpTransport(
    private val settingsService: IntegrationSettingsService,
) {

    private val log = LoggerFactory.getLogger(SmtpTransport::class.java)

    /** Кэш JavaMailSender'ов по отпечатку конфигурации соединения (смена настроек → новый ключ). */
    private val senders = ConcurrentHashMap<String, JavaMailSenderImpl>()

    /**
     * Отправляет письмо уведомления ([content]: тема/текст/ссылка) по эффективным настройкам;
     * адрес отправителя — эффективный `from`, если пуст — SMTP-логин.
     */
    fun sendContent(
        to: String,
        content: NotificationContent,
        eff: EffectiveEmailSettings = settingsService.email(),
    ): SendResult {
        suppressed(eff, to)?.let { return it }
        val from = eff.from.trim().ifBlank { eff.username.trim() }
        val subject = content.subject?.trim()?.ifBlank { null } ?: DEFAULT_SUBJECT
        val text = if (content.link.isNullOrBlank()) content.text else "${content.text}\n\n${content.link}"
        return send(from, to, subject, text, eff)
    }

    /**
     * Отправляет произвольное письмо (auth-письма, тестовое письмо) по эффективным настройкам;
     * адрес отправителя — эффективный `from`, если пуст — [fromFallbackUsername]
     * (env `spring.mail.username`).
     */
    fun sendRaw(
        to: String,
        subject: String,
        text: String,
        fromFallbackUsername: String,
        eff: EffectiveEmailSettings = settingsService.email(),
    ): SendResult {
        suppressed(eff, to)?.let { return it }
        val from = eff.from.trim().ifBlank { fromFallbackUsername.trim() }
        return send(from, to, subject, text, eff)
    }

    /**
     * Отправляет письмо с явным адресом отправителя (для [SettingsAwareJavaMailSender],
     * которому адрес уже определён вызывающим sender'ом).
     */
    fun sendWithFrom(
        from: String,
        to: String,
        subject: String,
        text: String,
        eff: EffectiveEmailSettings = settingsService.email(),
    ): SendResult {
        suppressed(eff, to)?.let { return it }
        return send(from, to, subject, text, eff)
    }

    /**
     * [JavaMailSenderImpl] по эффективным настройкам (кэш по отпечатку; новый экземпляр —
     * при смене host/port/учётных данных/TLS). Доступен для [SettingsAwareJavaMailSender]
     * (MimeMessage-пути и createMimeMessage — минуют гейт провайдера: вызывающая сторона
     * фильтрует провайдер сама).
     */
    fun sender(eff: EffectiveEmailSettings): JavaMailSenderImpl =
        senders.computeIfAbsent(eff.connectionFingerprint()) { newSender(eff) }

    /**
     * Гейт эффективного провайдера: `null` — отправка разрешена (provider=smtp);
     * иначе [SendResult.Success] с detail `stub` — реальная отправка выключена
     * (БД-настройка переопределила env), подавление залогировано.
     */
    private fun suppressed(eff: EffectiveEmailSettings, to: String): SendResult? {
        if (eff.provider == IntegrationSettingsService.PROVIDER_SMTP) return null
        log.info(
            "SMTP-отправка пропущена (эффективный провайдер email = {}): получатель {} — " +
                "БД-настройки перекрывают env",
            eff.provider, maskEmail(to),
        )
        return SendResult.Success(STUB_DETAIL)
    }

    private fun send(from: String, to: String, subject: String, text: String, eff: EffectiveEmailSettings): SendResult =
        try {
            sender(eff).send(
                SimpleMailMessage().apply {
                    setFrom(from)
                    setTo(to)
                    this.subject = subject
                    this.text = text
                },
            )
            SendResult.Success("smtp")
        } catch (e: Exception) {
            SendResult.Error(e.message ?: "SMTP delivery failed")
        }

    private fun newSender(eff: EffectiveEmailSettings): JavaMailSenderImpl =
        JavaMailSenderImpl().apply {
            host = eff.host
            port = eff.port
            username = eff.username
            password = eff.password
            javaMailProperties = Properties().apply {
                put("mail.smtp.auth", "true")
                put("mail.smtp.starttls.enable", eff.starttls.toString())
                put("mail.smtp.ssl.enable", eff.ssl.toString())
                // Таймауты внешнего I/O — зависший SMTP не блокирует насовсем однопоточный
                // планировщик (паттерн spring.mail.properties из application.yml).
                put("mail.smtp.connectiontimeout", "10000")
                put("mail.smtp.timeout", "10000")
                put("mail.smtp.writetimeout", "10000")
            }
        }

    /** Маскирование email (ПДн в логах): `ivan@example.com` → `i***@example.com`. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }

    companion object {
        private const val DEFAULT_SUBJECT = "Birthday App"

        /** Detail заглушечной отправки — совпадает со [StubNotificationDelivery]/[com.birthday.app.notification.vk.StubVkApi]. */
        const val STUB_DETAIL = "stub"
    }
}
