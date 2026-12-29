package com.birthday.app.birthday.scheduler

import com.birthday.app.admin.service.SchedulerSettingsService
import com.birthday.app.config.PgAdvisoryLock
import com.birthday.app.config.SchedulerProperties
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Ежечасный cron дней рождения (PLAN.md §5 M4, §10, решение §13.5 — per-workspace TZ).
 *
 * **Динамическое планирование:** триггер регистрирует и перепланирует
 * [BirthdayCronScheduler] (отдельный [org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler],
 * ручная регистрация [org.springframework.scheduling.support.CronTrigger]) — смена cron в UI
 * `/admin/scheduler` применяется СРАЗУ, без рестарта. Расписание и «утреннее» окно читаются
 * из настроек ([SchedulerSettingsService]: БД `app_settings` перекрывает env `app.scheduler.*`;
 * дефолт cron — фактический `0 0 * * * *`, каждый час; время в БД — UTC). В каждом запуске
 * обрабатываются **только те команды, у которых сейчас наступило утро** по их локальному
 * `workspaces.timezone`: `localNow = ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone))`;
 * если `localNow.hour >= <эффективный morning-hour>` (дефолт 10) — команда попадает в обработку.
 * Так «за N дней» считается корректно в TZ каждой команды, без рассинхрона UTC/МСК.
 *
 * **Дедупликация «утра»:** cron запускается ежечасно, но каждое утро (10:00, 11:00, … — все часы
 * `>= morning-hour`) команда должна обработаться ОДИН раз за локальный день. In-memory карта
 * `workspaceId → LocalDate` последней успешной обработки (single-instance). После рестарта карта
 * пуста → повторная обработка в это же утро безопасна (идемпотентность БД: уникаты событий/outbox
 * + гейт статусов — см. [BirthdayWorkspaceProcessor]).
 *
 * **Несколько инстансов (M6, PLAN.md §5 M6):** весь проход защищён PostgreSQL session-level
 * advisory-локом ([PgAdvisoryLock], ключ [PgAdvisoryLock.CRON_LOCK_KEY]) — параллельный прогон
 * второго инстанса в тот же момент пропускается (try-lock → null). Дедуп-карта при этом остаётся
 * per-instance: повторный прогон ПОСЛЕ освобождения лока (другой час/инстанс) идемпотентен на
 * уровне БД для событий/переходов/взносов (уникаты + гейты статусов). **Исключение —
 * PAYMENT_REMINDER (MINOR-1 ревью M6a):** `remind_no = 1 + count(...)` инкрементится каждым
 * прогоном, поэтому второй инстанс, выигравший лок позже в ТОТ ЖЕ локальный день, поставит дубль
 * напоминания (уникат `(event, member, type, remind_no)` не коллидирует — remind_no различается).
 * Известный долг single-instance MVP (примечания M6a PLAN.md); в одноинстансной сборке недостижим
 * (дедуп-карта закрывает повтор того же дня, advisory-лок — параллельный прогон).
 *
 * Обработка каждой команды — в отдельной транзакции ([BirthdayWorkspaceProcessor.processWorkspace]);
 * сбой одной команды не блокирует остальные (исключение логируется, команда повторится в следующий час).
 *
 * **Тестируемость:** [run] вызывается вручную в тестах с инжектным [Clock] (MutableClock, без sleep);
 * авто-триггер [scheduledRun] гасится ДВУМЯ гейтами: env `app.scheduler.enabled=false` в тестах
 * (src/test/resources/application.yml) И настройкой БД `scheduler.enabled=false` (UI).
 */
@Component
class BirthdayCron(
    private val workspaceRepository: WorkspaceRepository,
    private val processor: BirthdayWorkspaceProcessor,
    private val clock: Clock,
    private val schedulerProperties: SchedulerProperties,
    private val schedulerSettingsService: SchedulerSettingsService,
    private val advisoryLock: PgAdvisoryLock,
) {

    private val log = LoggerFactory.getLogger(BirthdayCron::class.java)

    /** workspaceId → локальная дата последней успешной обработки (in-memory dedup утра; single-instance). */
    private val processedToday = ConcurrentHashMap<Long, LocalDate>()

    /**
     * Точка входа авто-триггера: регистрируется динамически [BirthdayCronScheduler]'ом
     * (cron из настроек — БД перекрывает env; перепланирование без рестарта при смене настройки;
     * статическая `@Scheduled`-регистрация убрана). Гейты: env `app.scheduler.enabled`
     * (kill-switch, в тестах false) И настройка БД `scheduler.enabled` (UI `/admin/scheduler`).
     */
    fun scheduledRun() {
        if (!schedulerProperties.enabled) return
        if (!schedulerSettingsService.enabled()) return
        run()
    }

    /**
     * Проходит по всем командам и обрабатывает те, у которых наступило локальное утро
     * (`hour >= morning-hour`) и которые ещё не обработаны сегодня (dedup-карта). Публичный метод
     * для тестов (вызывается с управляемыми часами напрямую).
     *
     * Весь проход — под advisory-локом [PgAdvisoryLock.CRON_LOCK_KEY] (M6, PLAN.md §5 M6): при
     * нескольких инстансах параллельный прогон пропускается (try-lock → null, лог debug).
     */
    fun run() {
        advisoryLock.withTryLock(PgAdvisoryLock.CRON_LOCK_KEY) { processAllWorkspaces() }
    }

    /** Тело прогона (вызывается под локом [run]). */
    private fun processAllWorkspaces() {
        // Эффективный morning-hour резолвится ОДИН раз на прогон (настройка БД перекрывает env;
        // чтение на каждый workspace давало бы лишний запрос к app_settings в цикле).
        val morningHour = schedulerSettingsService.morningHour()
        for (workspace in workspaceRepository.findAll()) {
            val workspaceId = workspace.id ?: continue
            val localNow = try {
                ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone))
            } catch (e: Exception) {
                log.warn("Cron: невалидная timezone '{}' команды {} — пропускаю", workspace.timezone, workspaceId)
                continue
            }
            // Обрабатываем только «утро» по локальному TZ команды (§10).
            if (localNow.hour < morningHour) continue
            val localDate = localNow.toLocalDate()
            // Дедупликация: команда обрабатывается один раз за локальный день.
            if (processedToday[workspaceId] == localDate) continue
            try {
                processor.processWorkspace(workspace, localDate)
                processedToday[workspaceId] = localDate
            } catch (e: Exception) {
                // Сбой одной команды не роняет cron; повтор в следующий час (идемпотентно).
                log.error("Cron: ошибка обработки команды {} — повторю в следующий час", workspaceId, e)
            }
        }
    }
}
