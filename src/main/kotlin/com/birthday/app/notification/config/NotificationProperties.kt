package com.birthday.app.notification.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства подсистемы уведомлений (`app.notification.*`, PLAN.md §4.6, §5 M4).
 *
 * - [pollSeconds] — интервал опроса outbox'а sender'ом (`@Scheduled(fixedRate)`); дефолт 60с.
 * - [maxAttempts] — число попыток доставки до терминального ERROR; дефолт 5. После исчерпания
 *   на VK-канале выполняется fallback-переписывание записи на Email (§8).
 * - [baseUrl] — внешний базис для ссылок в уведомлениях (`/wish/{token}`); по умолчанию
 *   `http://localhost:8080`. В проде задаётся `APP_BASE_URL` (за Caddy — внешний HTTPS-домен).
 *
 * Backoff повторов фиксирован последовательностью 1м/5м/15м/… (см.
 * [com.birthday.app.notification.NotificationSender]) и не вынесен в свойства (MVP).
 *
 * Дефолты дублируются в application.yml.
 */
@Component
@ConfigurationProperties(prefix = "app.notification")
class NotificationProperties {

    /** Интервал опроса outbox'а sender'ом, секунды (дефолт 60). */
    var pollSeconds: Long = 60

    /** Число попыток доставки до терминального ERROR (дефолт 5). */
    var maxAttempts: Int = 5

    /** Внешний базис ссылок в уведомлениях (дефолт http://localhost:8080). */
    var baseUrl: String = "http://localhost:8080"
}
