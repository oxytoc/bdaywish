package com.birthday.app.admin.service

/**
 * Событие «настройки планировщика изменены» (`app_settings`: `scheduler.cron` /
 * `scheduler.morning-hour` / `scheduler.enabled`). Публикуется
 * [SchedulerSettingsService.save] внутри транзакции; слушается
 * [com.birthday.app.birthday.scheduler.BirthdayCronScheduler] фазой AFTER_COMMIT —
 * триггер крона перепланируется под новый cron без рестарта приложения.
 */
class SchedulerSettingsChangedEvent
