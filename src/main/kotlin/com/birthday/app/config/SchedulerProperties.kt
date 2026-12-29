package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства планировщика (`app.scheduler.*`, PLAN.md §5 M4, §10).
 *
 * - [morningHour] — ДЕФОЛТНЫЙ локальный час «утра», с которого команда считается «в утре» и
 *   попадает в обработку крона. Эффективное значение резолвит
 *   [com.birthday.app.admin.service.SchedulerSettingsService]: настройка БД `scheduler.morning-hour`
 *   (UI `/admin/scheduler`) перекрывает это env-значение.
 * - [enabled] — env kill-switch авто-триггеров: гасит `@Scheduled`-поллинг sender'а outbox'а
 *   ([com.birthday.app.notification.NotificationSender]) И гейт [com.birthday.app.birthday.scheduler.BirthdayCron.scheduledRun].
 *   **В тестах выключен** (`src/test/resources/application.yml` → `enabled: false`): бины
 *   СОЗДАЮТСЯ (тесты вызывают их методы вручную с [java.time.Clock]), но авто-запуск не срабатывает —
 *   иначе фоновый cron мутировал бы данные, оставшиеся от предыдущих тестов. У крона есть второй,
 *   UI-гейт: настройка БД `scheduler.enabled` (глушит ТОЛЬКО триггер дней рождения;
 *   sender outbox'а — отдельный механизм `app.notification.poll-seconds`, на этот флаг не влияет).
 *
 * Дефолты дублируются в application.yml.
 */
@Component
@ConfigurationProperties(prefix = "app.scheduler")
class SchedulerProperties {

    /** Локальный час «утра» для обработки команды (дефолт 10, §10). */
    var morningHour: Int = 10

    /** env kill-switch авто-триггеров (дефолт true; в тестах false) — см. KDoc класса. */
    var enabled: Boolean = true
}
