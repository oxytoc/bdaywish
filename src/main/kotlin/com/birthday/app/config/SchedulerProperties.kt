package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component

/**
 * Свойства планировщика (`app.scheduler.*`, PLAN.md §5 M4, §10).
 *
 * - [morningHour] — локальный час, с которого команда считается «в утре» и попадает в обработку
 *   ежечасного крона (§10: «обрабатывает только те команды, у которых сейчас наступило утро»).
 * - [enabled] — флаг включения триггеров `@Scheduled` (крон дней рождения и sender outbox'а).
 *   **В тестах выключен** (`src/test/resources/application.yml` → `enabled: false`): бины
 *   СОЗДАЮТСЯ (тесты вызывают их методы вручную с [java.time.Clock]), но авто-запуск по расписанию
 *   не срабатывает — иначе фоновый cron мутировал бы данные, оставшиеся от предыдущих тестов.
 *
 * Дефолты дублируются в application.yml.
 */
@Component
@ConfigurationProperties(prefix = "app.scheduler")
class SchedulerProperties {

    /** Локальный час «утра» для обработки команды (дефолт 10, §10). */
    var morningHour: Int = 10

    /** Включены ли авто-триггеры @Scheduled (дефолт true; в тестах false). */
    var enabled: Boolean = true
}
