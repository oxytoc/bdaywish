package com.birthday.app.admin.service

import com.birthday.app.admin.dto.SchedulerSettingsForm
import com.birthday.app.admin.model.AppSetting
import com.birthday.app.admin.repository.AppSettingRepository
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.core.env.Environment
import org.springframework.scheduling.support.CronExpression
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Настройки планировщика (страница `/admin/scheduler`): единая точка резолва «БД → env»
 * и сохранения, паттерн — как у [IntegrationSettingsService].
 *
 * **Переопределение env:** каждая настройка хранится в `app_settings` (ключ → значение;
 * значения не секреты, но шифруются тем же конвертером — единый паттерн таблицы). При чтении
 * ([cron]/[morningHour]/[enabled]) значение из БД ПЕРЕКРЫВАЕТ env (`app.scheduler.*`);
 * если строки нет — берётся env. Невалидные значения в БД (руная правка) игнорируются
 * с fallback на env — триггер не может упасть из-за «грязной» настройки.
 *
 * **Динамическое перепланирование:** [save] публикует [SchedulerSettingsChangedEvent]
 * (внутри транзакции); [com.birthday.app.birthday.scheduler.BirthdayCronScheduler] слушает
 * его AFTER_COMMIT и перерегистрирует триггер крона под новый cron БЕЗ рестарта.
 * `morning-hour` и `enabled` применяются на каждом прогоне (читаются [com.birthday.app.birthday.scheduler.BirthdayCron]).
 *
 * **Аудит:** каждый upsert проставляет `updated_at`/`updated_by` (email пользователя,
 * вносившего изменение).
 */
@Service
class SchedulerSettingsService(
    private val appSettingRepository: AppSettingRepository,
    private val environment: Environment,
    private val eventPublisher: ApplicationEventPublisher,
) {

    private val log = LoggerFactory.getLogger(SchedulerSettingsService::class.java)

    /**
     * Эффективный cron триггера: БД (`scheduler.cron`) перекрывает env (`app.scheduler.cron`).
     * Невалидное выражение в БД игнорируется (warn + env) — [CronTrigger] не должен получить
     * «грязное» значение при перепланировании.
     */
    fun cron(): String {
        val db = stored(KEY_CRON)?.trim()
        if (db != null) {
            if (CronExpression.isValidExpression(db)) return db
            log.warn("Планировщик: невалидный cron '{}' в настройках — использую env-значение", db)
        }
        return environment.getProperty(P_APP_SCHEDULER_CRON, DEFAULT_CRON)
    }

    /** Эффективный час «утра» (0..23): БД (`scheduler.morning-hour`) перекрывает env. */
    fun morningHour(): Int {
        val db = stored(KEY_MORNING_HOUR)?.trim()?.toIntOrNull()
        if (db != null && db in 0..23) return db
        val envValue = environment.getProperty(P_APP_SCHEDULER_MORNING_HOUR)
        return envValue?.toIntOrNull() ?: DEFAULT_MORNING_HOUR
    }

    /**
     * Эффективный флаг триггера дней рождения: БД (`scheduler.enabled`) перекрывает env
     * (`app.scheduler.enabled`). Env-флаг остаётся kill-switch'ем и в тестах (false) —
     * гейт в [com.birthday.app.birthday.scheduler.BirthdayCron.scheduledRun] проверяет ОБА.
     */
    fun enabled(): Boolean {
        val db = stored(KEY_ENABLED)?.trim()?.lowercase()
        if (db == "true") return true
        if (db == "false") return false
        return environment.getProperty(P_APP_SCHEDULER_ENABLED, "true").toBoolean()
    }

    /** Форма для GET `/admin/scheduler`: предзаполнена эффективными значениями. */
    fun form(): SchedulerSettingsForm = SchedulerSettingsForm(
        cron = cron(),
        morningHour = morningHour(),
        enabled = enabled(),
    )

    /**
     * Сохраняет настройки планировщика (cron/morning-hour/enabled) с аудит-полями и
     * публикует [SchedulerSettingsChangedEvent] — триггер перепланируется после commit'а.
     * [actorEmail] — для аудита (updated_by).
     */
    @Transactional
    fun save(form: SchedulerSettingsForm, actorEmail: String) {
        upsert(KEY_CRON, form.cron.trim(), actorEmail)
        upsert(KEY_MORNING_HOUR, form.morningHour.toString(), actorEmail)
        upsert(KEY_ENABLED, form.enabled.toString(), actorEmail)
        eventPublisher.publishEvent(SchedulerSettingsChangedEvent())
    }

    /** Значение из БД (расшифрованное конвертером) или null — строки настройки нет. */
    private fun stored(key: String): String? =
        appSettingRepository.findById(key).orElse(null)?.valueEncrypted

    /** Upsert настройки с аудит-полями (updated_at/updated_by — на каждом изменении). */
    private fun upsert(key: String, value: String, actorEmail: String) {
        val setting = appSettingRepository.findById(key).orElseGet { AppSetting().apply { this.key = key } }
        setting.valueEncrypted = value
        setting.updatedAt = Instant.now()
        setting.updatedBy = actorEmail
        appSettingRepository.save(setting)
    }

    companion object {
        const val KEY_CRON = "scheduler.cron"
        const val KEY_MORNING_HOUR = "scheduler.morning-hour"
        const val KEY_ENABLED = "scheduler.enabled"

        private const val P_APP_SCHEDULER_CRON = "app.scheduler.cron"
        private const val P_APP_SCHEDULER_MORNING_HOUR = "app.scheduler.morning-hour"
        private const val P_APP_SCHEDULER_ENABLED = "app.scheduler.enabled"

        /** Дефолт при отсутствии и в БД, и в env — фактический текущий cron (каждый час). */
        private const val DEFAULT_CRON = "0 0 * * * *"
        private const val DEFAULT_MORNING_HOUR = 10
    }
}
