package com.birthday.app.admin.dto

import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size

/**
 * Форма настроек планировщика (страница `/admin/scheduler`, только супер-админ).
 *
 * Значения хранятся в `app_settings` (ключи `scheduler.cron`, `scheduler.morning-hour`,
 * `scheduler.enabled`); если строки настроек нет — дефолты берутся из env `app.scheduler.*`
 * (см. [com.birthday.app.admin.service.SchedulerSettingsService]). Значения не секреты,
 * но хранятся единым паттерном `app_settings` (шифрование at-rest автоматически).
 *
 * Валидация cron-выражения (Spring [org.springframework.scheduling.support.CronExpression])
 * выполняется в контроллере (rejectValue + перерисовка формы — паттерн проекта);
 * [morningHour] ограничен 0..23 jakarta-аннотациями.
 */
data class SchedulerSettingsForm(

    /**
     * Cron-выражение триггера дней рождения (формат Spring `CronExpression`: 6 полей
     * с секундами, например `0 0 * * * *` — каждый час). Проверяется контроллером.
     */
    @field:NotBlank(message = "Укажите cron-выражение")
    @field:Size(max = 100, message = "Cron-выражение — не длиннее 100 символов")
    var cron: String = "",

    /** Локальный час «утра» (0..23), с которого команда попадает в обработку крона. */
    @field:Min(value = 0, message = "Час утра — от 0 до 23")
    @field:Max(value = 23, message = "Час утра — от 0 до 23")
    var morningHour: Int = 10,

    /**
     * Включён ли триггер дней рождения: `false` глушит cron (прогон не выполняется);
     * sender outbox'а на этот флаг НЕ влияет (отдельный механизм `app.notification.poll-seconds`).
     */
    var enabled: Boolean = true,
)
