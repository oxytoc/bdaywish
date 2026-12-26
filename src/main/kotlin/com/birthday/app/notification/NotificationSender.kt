package com.birthday.app.notification

import com.birthday.app.config.PgAdvisoryLock
import com.birthday.app.config.SchedulerProperties
import com.birthday.app.notification.config.NotificationProperties
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.repository.NotificationLogRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Sender outbox'а уведомлений (PLAN.md §4.6, §5 M4): периодически забирает записи, готовые к
 * доставке ([NotificationStatus.PENDING] или [NotificationStatus.ERROR] с `next_retry_at <= now`),
 * реконструирует контент по типу ([NotificationContentBuilder]), доставляет через канал
 * ([NotificationChannel]: Email/VK) и фиксирует результат.
 *
 * **Расписание:** `@Scheduled(fixedRate = app.notification.poll-seconds)` (дефолт 60с).
 *
 * **Ретраи/backoff:** ошибка доставки → status=ERROR, `attempts++`, `next_retry_at = now + backoff`
 * (последовательность 1м/5м/15м/60м/240м, см. [backoffFor]). После [maxAttempts] попыток:
 * Email-канал — терминальный ERROR (`next_retry_at = null`, больше не перечитывается); VK-канал —
 * ОДИН атомарный условный UPDATE [NotificationLogRepository.fallbackToEmail] переписывает запись
 * на Email (§8: channel→EMAIL, status→PENDING, attempts→0, причина VK-неудачи → error_message).
 * Предшествующего терминального ERROR для VK НЕТ: crash между двумя раздельными вызовами оставил
 * бы терминальный ERROR без fallback (нарушение §8) — ревью M4, MINOR-1.
 *
 * **Защита от двойной отправки:** перед доставкой — условный [claimForProcessing]
 * (атомарный `attempts++` + lock-окно `next_retry_at`), возвращающий 0, если запись уже захвачена
 * другим poll'ом. Дополнительная защита при **нескольких инстансах** (M6, PLAN.md §5 M6): весь
 * poll-цикл — под PostgreSQL session-level advisory-локом ([PgAdvisoryLock], ключ
 * [PgAdvisoryLock.SENDER_LOCK_KEY]) — параллельный poll второго инстанса пропускается (try-lock →
 * null); claim-окно остаётся second-line-of-defence внутри одного инстанса.
 *
 * **Тестируемость:** [sendDue] вызывается вручную в тестах с инжектным [Clock] (без sleep);
 * авто-триггер [scheduledPoll] гасится `app.scheduler.enabled=false` в тестах.
 */
@Component
class NotificationSender(
    private val repository: NotificationLogRepository,
    private val contentBuilder: NotificationContentBuilder,
    channels: List<NotificationChannel>,
    private val properties: NotificationProperties,
    private val schedulerProperties: SchedulerProperties,
    private val clock: Clock,
    private val advisoryLock: PgAdvisoryLock,
) {

    private val log = LoggerFactory.getLogger(NotificationSender::class.java)

    /** Маппинг channel→implementation (Email/VK) для маршрутизации записи outbox'а. */
    private val channelByType: Map<NotificationChannelType, NotificationChannel> =
        channels.associateBy { it.channelType }

    /** Авто-триггер опроса (ежечасно… фактически каждые poll-seconds); в тестах выключен. */
    @Scheduled(fixedRateString = "#{\${app.notification.poll-seconds:60} * 1000}")
    fun scheduledPoll() {
        if (!schedulerProperties.enabled) return
        sendDue()
    }

    /**
     * Забирает готовые к доставке записи и обрабатывает каждую (публично для тестов).
     *
     * Весь poll-цикл — под advisory-локом [PgAdvisoryLock.SENDER_LOCK_KEY] (M6, PLAN.md §5 M6):
     * при нескольких инстансах параллельный poll пропускается (try-lock → null).
     */
    fun sendDue() {
        advisoryLock.withTryLock(PgAdvisoryLock.SENDER_LOCK_KEY) { processDue() }
    }

    /** Тело poll-цикла (вызывается под локом [sendDue]). */
    private fun processDue() {
        val now = clock.instant()
        val due = repository.findDue(now)
        for (record in due) {
            try {
                processRecord(record, now)
            } catch (e: Exception) {
                // Не даём одной сбойной записи уронить весь цикл sender'а.
                log.error("Outbox: необработанная ошибка при обработке записи id={}", record.id, e)
            }
        }
    }

    private fun processRecord(record: NotificationLog, now: Instant) {
        val id = record.id!!
        // Claim (защита от двойной отправки): условный UPDATE — если 0, запись уже захвачена/сменила состояние.
        if (repository.claimForProcessing(id, now, now.plusSeconds(CLAIM_LOCK_SECONDS)) == 0) {
            return
        }
        val attemptNumber = record.attempts + 1 // attempts уже инкрементирован claim'ом

        val prepared = try {
            contentBuilder.prepare(record)
        } catch (e: Exception) {
            handleFailure(record, attemptNumber, "Не удалось реконструировать контент: ${e.message}", now)
            return
        }

        val channel = channelByType[record.channel]
        if (channel == null) {
            handleFailure(record, attemptNumber, "Канал ${record.channel} не подключён в контексте", now)
            return
        }

        val result = try {
            channel.send(prepared.recipient, prepared.content)
        } catch (e: Exception) {
            SendResult.Error("Ошибка канала ${record.channel}: ${e.message}")
        }

        when (result) {
            is SendResult.Success -> {
                repository.markSent(id, clock.instant())
                log.debug("Outbox: доставлено id={} ({} через {})", id, record.type, record.channel)
            }
            is SendResult.Error -> handleFailure(record, attemptNumber, result.message, now)
        }
    }

    private fun handleFailure(record: NotificationLog, attemptNumber: Int, errorMessage: String, now: Instant) {
        val id = record.id!!
        if (attemptNumber >= properties.maxAttempts) {
            if (record.channel == NotificationChannelType.VK) {
                // §8 VK→Email fallback: ОДИН условный UPDATE перезаписывает запись (unique-ключ сохранён):
                // channel→EMAIL, status→PENDING, attempts→0, next_retry_at→null (сразу готова),
                // причина VK-неудачи → error_message (аудит). БЕЗ предшествующего markTerminalError:
                // crash между двумя раздельными вызовами оставил бы терминальный ERROR без fallback
                // (нарушение §8) — ревью M4, MINOR-1.
                repository.fallbackToEmail(id, "VK fallback: $errorMessage")
                log.info("Outbox: VK-запись id={} исчерпала попытки — переписана на EMAIL (fallback §8)", id)
            } else {
                // Терминальный ERROR: исчерпан max-attempts — больше не ретраим (next_retry_at = null).
                repository.markTerminalError(id, errorMessage)
                log.warn("Outbox: запись id={} — терминальная ошибка после {} попыток: {}", id, attemptNumber, errorMessage)
            }
        } else {
            val backoff = backoffFor(attemptNumber)
            repository.markRetryableError(id, now.plus(backoff), errorMessage)
            log.warn("Outbox: доставка id={} не удалась (попытка {}): {} — повтор через {}", id, attemptNumber, errorMessage, backoff)
        }
    }

    companion object {
        /**
         * Backoff-последовательность (минуты) по номеру попытки: 1м, 5м, 15м, 60м, 240м (§4.6).
         * Индексируется `attempt-1`, при выходе за диапазон — последняя (240м).
         */
        private val BACKOFF_MINUTES = listOf(1L, 5L, 15L, 60L, 240L)

        /** Lock-окно claim'а (секунды) — защита от параллельного poll'а во время обработки. */
        private const val CLAIM_LOCK_SECONDS = 300L

        /** Backoff для [attempt]-й (1-based) неудачи: 1м/5м/15м/60м/240м. */
        internal fun backoffFor(attempt: Int): Duration {
            val minutes = BACKOFF_MINUTES.getOrElse(attempt - 1) { BACKOFF_MINUTES.last() }
            return Duration.ofMinutes(minutes)
        }
    }
}
