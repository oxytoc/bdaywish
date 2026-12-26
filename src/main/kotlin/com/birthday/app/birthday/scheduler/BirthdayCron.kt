package com.birthday.app.birthday.scheduler

import com.birthday.app.config.PgAdvisoryLock
import com.birthday.app.config.SchedulerProperties
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Ежечасный cron дней рождения (PLAN.md §5 M4, §10, решение §13.5 — per-workspace TZ).
 *
 * Запуск по расписанию `app.scheduler.cron` (дефолт `0 0 * * * *` — нулевая минута каждого часа;
 * время в БД — UTC). В каждом запуске
 * обрабатываются **только те команды, у которых сейчас наступило утро** по их локальному
 * `workspaces.timezone`: `localNow = ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone))`;
 * если `localNow.hour >= app.scheduler.morning-hour` (дефолт 10) — команда попадает в обработку.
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
 * авто-триггер [scheduledRun] гасится `app.scheduler.enabled=false` в тестах
 * (src/test/resources/application.yml).
 */
@Component
class BirthdayCron(
    private val workspaceRepository: WorkspaceRepository,
    private val processor: BirthdayWorkspaceProcessor,
    private val clock: Clock,
    private val schedulerProperties: SchedulerProperties,
    private val advisoryLock: PgAdvisoryLock,
) {

    private val log = LoggerFactory.getLogger(BirthdayCron::class.java)

    /** workspaceId → локальная дата последней успешной обработки (in-memory dedup утра; single-instance). */
    private val processedToday = ConcurrentHashMap<Long, LocalDate>()

    /**
     * Авто-триггер: расписание из `app.scheduler.cron` (placeholder резолвится при регистрации
     * планирования — ключ есть в обоих application.yml; в тестах shadow-зеркало содержит тот же
     * ключ); выключен в тестах через `app.scheduler.enabled=false` (runtime-гейт ниже — не
     * конфликтует: placeholder нужен только для регистрации расписания). Ревью M4, MINOR-5.
     */
    @Scheduled(cron = "\${app.scheduler.cron}")
    fun scheduledRun() {
        if (!schedulerProperties.enabled) return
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
        for (workspace in workspaceRepository.findAll()) {
            val workspaceId = workspace.id ?: continue
            val localNow = try {
                ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone))
            } catch (e: Exception) {
                log.warn("Cron: невалидная timezone '{}' команды {} — пропускаю", workspace.timezone, workspaceId)
                continue
            }
            // Обрабатываем только «утро» по локальному TZ команды (§10).
            if (localNow.hour < schedulerProperties.morningHour) continue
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
