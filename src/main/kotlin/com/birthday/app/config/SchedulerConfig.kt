package com.birthday.app.config

import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Включение планировщика `@Scheduled` (PLAN.md §5 M4, §10).
 *
 * Активирует обработку `@Scheduled`-методов: ежечасный cron крона дней рождения
 * ([com.birthday.app.birthday.scheduler.BirthdayCron]) и опрос outbox'а уведомлений
 * ([com.birthday.app.notification.NotificationSender]).
 *
 * Свойства расписания — [SchedulerProperties] (`app.scheduler.morning-hour`, `app.scheduler.enabled`)
 * и [com.birthday.app.notification.config.NotificationProperties] (`app.notification.poll-seconds`) —
 * объявлены как `@Component @ConfigurationProperties` (подхватываются component-scan'ом, как
 * [com.birthday.app.colleague.config.MemberProperties]), поэтому здесь отдельный
 * `@EnableConfigurationProperties` не нужен.
 *
 * **Single-instance assumption:** cron и sender рассчитаны на один инстанс приложения (in-memory
 * dedup-карта крона + условный claim sender'а). При нескольких инстансах (M6) нужен распределённый
 * лок — **M6: ShedLock** (PLAN §5 M6, §10).
 */
@Configuration
@EnableScheduling
class SchedulerConfig
