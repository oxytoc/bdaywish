package com.birthday.app.config

import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * Валидация и нормализация `app.email.provider` на самом раннем этапе старта
 * ([EnvironmentPostProcessor] — ДО создания бинов и Tomcat).
 *
 * **Зачем:** бины email-доставки выбирают ВЗАИМНО через
 * `@ConditionalOnProperty(havingValue = "stub" / "smtp")`
 * ([com.birthday.app.notification.delivery.StubNotificationDelivery] /
 * [com.birthday.app.notification.delivery.SmtpNotificationDelivery]). При опечатке в
 * `APP_EMAIL_PROVIDER` (напр. `smpt`) НЕ создаётся НИ ОДИН
 * [com.birthday.app.notification.delivery.NotificationDelivery], и приложение падает
 * с неочевидной ошибкой контекста («No qualifying bean of type NotificationDelivery
 * available») — по ней непонятно, что проблема в одной букве в .env. Здесь:
 *
 * 1) значение приводится к нижнему регистру — `SMTP`/`Stub` валидны наравне со
 *    `smtp`/`stub` (частая ошибка ручного заполнения .env);
 * 2) невалидное значение (`smpt`, `true`, ...) — **fail-fast С ПОНЯТНЫМ СООБЩЕНИЕМ**
 *    до старта бинов, а не падающий контекст с загадочной ошибкой внедрения зависимостей.
 *
 * Нормализованное значение кладётся в property source с НАИВЫСШИМ приоритетом —
 * условия бинов и binder'ы видят его при evaluation. Если значение уже в нижнем
 * регистре — ничего не добавляем (нет лишнего слоя приоритетов).
 *
 * **Порядок:** `ConfigDataEnvironmentPostProcessor` имеет порядок `HIGHEST_PRECEDENCE + 10`;
 * наш `+ 11` гарантированно выполняется ПОСЛЕ загрузки application.yml (иначе свойство
 * из yml ещё не было бы видно). Регистрация — `META-INF/spring.factories`.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 11)
class EmailProviderEnvironmentPostProcessor : EnvironmentPostProcessor {

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication?) {
        val raw = environment.getProperty(PROPERTY, DEFAULT).trim()
        val normalized = raw.lowercase()
        if (normalized !in ALLOWED) {
            throw IllegalStateException(
                "app.email.provider='$raw' — недопустимое значение. Допустимо: 'stub' (dev-заглушка, " +
                    "письма только логируются) или 'smtp' (реальная отправка), регистронезависимо. " +
                    "Проверь APP_EMAIL_PROVIDER в .env / окружении (опечатка, напр. 'smpt', — типичная причина)."
            )
        }
        if (normalized != raw) {
            environment.propertySources.addFirst(
                MapPropertySource(SOURCE_NAME, mapOf(PROPERTY to normalized))
            )
        }
    }

    companion object {
        private const val PROPERTY = "app.email.provider"
        private const val DEFAULT = "stub"
        private const val SOURCE_NAME = "emailProviderNormalized"
        private val ALLOWED = setOf("stub", "smtp")
    }
}