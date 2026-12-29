package com.birthday.app.notification.delivery

import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.SendResult
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

/**
 * Реальная SMTP-доставка email-уведомлений (`app.email.provider=smtp`, PLAN.md §5 M4, §9).
 * Отправляет через [SmtpTransport] по ЭФФЕКТИВНЫМ настройкам ([IntegrationSettingsService.email]:
 * БД-настройки админ-панели перекрывают env `spring.mail.*` / `app.email.*`; настройка
 * вступает в силу без рестарта). Адрес отправителя — эффективный `from`, если пуст — SMTP-логин.
 *
 * Активен только при `provider=smtp` (взаимное исключение с [StubNotificationDelivery] через
 * `@ConditionalOnProperty`).
 *
 * **Переопределение через БД (обе стороны):** гейт эффективного провайдера — в [SmtpTransport]:
 * если БД-настройка переключила провайдер на `stub` (env говорит `smtp`), реальная отправка
 * НЕ выполняется — транспорт логирует подавление и возвращает Success(`stub`) (та же
 * семантика, что у заглушки: outbox помечает запись SENT). Обратное направление
 * (env=stub → БД=smtp) покрывает [StubNotificationDelivery].
 *
 * Ошибка SMTP → [SendResult.Error] (исключение перехватывается на границе транспорта, чтобы цикл
 * sender'а не падал; outbox ретраит с backoff). Текст письма — простой (Thymeleaf email-шаблоны
 * не используем, scope M4): текст + ссылка на вишлист-форму.
 *
 * **Живая SMTP-проверка отложена** до появления кредшелов (нет тестового SMTP-сервера) —
 * юнит-тесты SMTP-отправки auth-писем ([com.birthday.app.user.service.SmtpEmailSenderTest])
 * проверяют формирование писем на моках.
 */
@Component
@ConditionalOnProperty(name = ["app.email.provider"], havingValue = "smtp")
class SmtpNotificationDelivery(
    private val smtpTransport: SmtpTransport,
) : NotificationDelivery {

    private val log = LoggerFactory.getLogger(SmtpNotificationDelivery::class.java)

    override fun send(to: String, content: NotificationContent): SendResult {
        val result = smtpTransport.sendContent(to, content)
        if (result is SendResult.Error) {
            // Адрес получателя маскируем — ПДн (PLAN §7); контент/креды не логируем.
            log.warn("SMTP-доставка уведомления не удалась (to={}): {}", maskEmail(to), result.message)
        }
        return result
    }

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
}
