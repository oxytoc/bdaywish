package com.birthday.app.birthday.scheduler

import com.birthday.app.admin.service.SchedulerSettingsChangedEvent
import com.birthday.app.admin.service.SchedulerSettingsService
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.scheduling.support.CronTrigger
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.ScheduledFuture

/**
 * Динамическая регистрация триггера крона дней рождения ([BirthdayCron.scheduledRun]).
 *
 * Расписание берётся из настроек ([SchedulerSettingsService]: БД `scheduler.cron` перекрывает
 * env `app.scheduler.cron`; дефолт — фактический `0 0 * * * *`, каждый час) и **перепланируется
 * без рестарта**: после сохранения настроек в UI ([SchedulerSettingsService.save] публикует
 * [com.birthday.app.admin.service.SchedulerSettingsChangedEvent], слушается здесь AFTER_COMMIT)
 * старый триггер отменяется и регистрируется новый под актуальный cron.
 *
 * Отдельный однопоточный [ThreadPoolTaskScheduler] — прогон крона изолирован от общего
 * планировщика Spring (@Scheduled-метод sender'а outbox'а); прогон защищён advisory-локом
 * [com.birthday.app.config.PgAdvisoryLock.CRON_LOCK_KEY] (внутри [BirthdayCron.run],
 * лок сохранён без изменений).
 *
 * Гейты выполнения — в [BirthdayCron.scheduledRun]: env `app.scheduler.enabled` (kill-switch,
 * в тестах false — авто-триггеры не мешают тестам) И настройка БД `scheduler.enabled` (UI).
 * `enabled=false` глушит именно этот триггер; sender outbox'а — отдельный механизм
 * (`app.notification.poll-seconds`), на этот флаг не влияет.
 */
@Component
class BirthdayCronScheduler(
    private val birthdayCron: BirthdayCron,
    private val schedulerSettingsService: SchedulerSettingsService,
) {

    private val log = LoggerFactory.getLogger(BirthdayCronScheduler::class.java)

    /** Отдельный пул на один поток: прогон крона не вытесняется и не вытесняет другие задачи. */
    private val taskScheduler = ThreadPoolTaskScheduler().apply {
        poolSize = 1
        setThreadNamePrefix("birthday-cron-")
        setWaitForTasksToCompleteOnShutdown(true)
        setAwaitTerminationSeconds(10)
        initialize()
    }

    /** Текущий зарегистрированный триггер (отменяется при перепланировании). */
    @Volatile
    private var scheduledFuture: ScheduledFuture<*>? = null

    /**
     * Cron текущего зарегистрированного триггера (null до первой регистрации).
     * Наблюдаемость для тестов перепланирования (смена cron в UI → новое значение здесь).
     */
    @Volatile
    private var activeCronValue: String? = null

    @PostConstruct
    fun start() {
        reschedule()
    }

    @PreDestroy
    fun stop() {
        scheduledFuture?.cancel(false)
        taskScheduler.shutdown()
    }

    /**
     * Перепланирование после сохранения настроек (событие публикуется в транзакции
     * [com.birthday.app.admin.service.SchedulerSettingsService.save], слушается AFTER_COMMIT —
     * новый триггер регистрируется уже после commit'а, с закоммиченными значениями).
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onSchedulerSettingsChanged(event: SchedulerSettingsChangedEvent) {
        reschedule()
    }

    /** Cron текущего зарегистрированного триггера — для тестов/наблюдаемости. */
    fun activeCron(): String? = activeCronValue

    /**
     * Отменяет текущий триггер (без прерывания выполненного прогона — тот держит advisory-лок)
     * и регистрирует новый под актуальный cron из настроек.
     */
    private fun reschedule() {
        synchronized(this) {
            scheduledFuture?.cancel(false)
            val cron = schedulerSettingsService.cron()
            scheduledFuture = taskScheduler.schedule({ birthdayCron.scheduledRun() }, CronTrigger(cron))
            activeCronValue = cron
            log.info("Планировщик: триггер крона зарегистрирован на cron '{}'", cron)
        }
    }
}
