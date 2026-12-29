package com.birthday.app.config

import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Включение планировщика `@Scheduled` (PLAN.md §5 M4, §10).
 *
 * Активирует обработку `@Scheduled`-методов. Ежечасный cron дней рождения
 * ([com.birthday.app.birthday.scheduler.BirthdayCron]) БОЛЬШЕ не `@Scheduled`-метод: триггер
 * регистрирует и перепланирует без рестарта [com.birthday.app.birthday.scheduler.BirthdayCronScheduler]
 * (отдельный `ThreadPoolTaskScheduler`, cron из настроек `app_settings` с fallback на env).
 * Под `@Scheduled` остаётся опрос outbox'а уведомлений
 * ([com.birthday.app.notification.NotificationSender], `app.notification.poll-seconds`).
 *
 * Свойства расписания — [SchedulerProperties] (`app.scheduler.morning-hour`, `app.scheduler.enabled`)
 * и [com.birthday.app.notification.config.NotificationProperties] (`app.notification.poll-seconds`) —
 * объявлены как `@Component @ConfigurationProperties` (подхватываются component-scan'ом, как
 * [com.birthday.app.colleague.config.MemberProperties]), поэтому здесь отдельный
 * `@EnableConfigurationProperties` не нужен.
 *
 * **Несколько инстансов (M6, PLAN.md §5 M6/§10):** cron и sender защищены PostgreSQL
 * session-level advisory-локами ([PgAdvisoryLock] — ключи CRON_LOCK_KEY/SENDER_LOCK_KEY):
 * параллельный прогон/poll второго инстанса пропускается (try-lock → null). In-memory dedup-карта
 * крона и claim-окно sender'а остаются per-instance и покрывают повторы ВНЕ параллельного прогона
 * (идемпотентность БД: уникаты событий/outbox + гейты статусов); исключение — PAYMENT_REMINDER
 * кросс-инстанс в пределах дня (см. MINOR-1 ревью M6a и примечания M6a PLAN.md).
 */
@Configuration
@EnableScheduling
class SchedulerConfig
