package com.birthday.app.config

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * PostgreSQL advisory-локи для триггеров планировщика (PLAN.md §5 M6, §10 — «ShedLock / advisory
 * lock ... иначе гонки при нескольких инстансах»).
 *
 * **Выбор механизма:** session-level `pg_try_advisory_lock` вместо ShedLock — не требует новой
 * таблицы/миграции и фонового cleaning'а; лок привязан к JDBC-сессии и освобождается автоматически
 * при её обрыве (краш инстанса не «вешает» лок навсегда). try-lock (не blocking): если лок занят
 * другим инстансом/триггером — пропускаем цикл, следующий сработает по расписанию.
 *
 * **Одно соединение на lock+unlock:** advisory-лок session-level, поэтому `pg_try_advisory_lock`
 * и `pg_advisory_unlock` выполняются НА ОДНОМ соединении (выделено из пула на время [withTryLock]);
 * собственные транзакции блока (репозитории) берут ДРУГИЕ соединения пула. Цена: на время блока
 * занято одно соединение пула (дефолтный HikariCP-пул ≥ 10 — cron/sender держат 1 + свои
 * транзакции, запас достаточен для single-node MVP).
 *
 * **Ключи** ([CRON_LOCK_KEY]/[SENDER_LOCK_KEY]) — произвольные уникальные 64-битные константы
 * (пространство ключей pg_advisory_lock — bigint; коллизия с внешним кодом исключена проектом).
 *
 * **Тестируемость:** [withTryLock] вызывается из [com.birthday.app.birthday.scheduler.BirthdayCron.run]
 * и [com.birthday.app.notification.NotificationSender.sendDue] — тесты, вызывающие run()/sendDue()
 * вручную, проходят через лок на тестовой БД (Testcontainers) как боевой код.
 */
@Component
class PgAdvisoryLock(private val dataSource: DataSource) {

    private val log = LoggerFactory.getLogger(PgAdvisoryLock::class.java)

    /**
     * Выполняет [block], удерживая advisory-лок [key]. Если лок уже удерживается другой сессией —
     * возвращает `null`, [block] НЕ выполняется (другой инстанс/триггер уже работает). Лок освобождается
     * в `finally` (включая исключение из [block]); соединение возвращается в пул — исключение: при
     * SQLException на unlock соединение прерывается ([java.sql.Connection.abort]), чтобы лок не «уехал»
     * в пул вместе с сессией (MINOR-3 ревью M6a).
     *
     * @throws SQLException если сама операция lock/unlock не удалась (БД недоступна) — вызывающий
     *         код (@Scheduled-триггер) логирует через стандартный error-handler планировщика.
     */
    fun <T> withTryLock(key: Long, block: () -> T): T? {
        val connection = dataSource.connection
        try {
            if (!tryLock(connection, key)) {
                log.debug("AdvisoryLock: лок {} занят другой сессией — пропускаю", key)
                return null
            }
            try {
                return block()
            } finally {
                unlock(connection, key)
            }
        } finally {
            connection.close() // возврат в пул (close() пула — не реальное закрытие); после abort() — discard
        }
    }

    private fun tryLock(connection: Connection, key: Long): Boolean =
        connection.prepareStatement("SELECT pg_try_advisory_lock(?)").use { stmt ->
            stmt.setLong(1, key)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
        }

    /**
     * Освобождает advisory-лок [key] на [connection]. `pg_advisory_unlock` возвращает boolean:
     * `false` = лок не принадлежал сессии (индикатор бага — логируем warn, MINOR-3 ревью M6a).
     * При SQLException (обрыв/ошибка соединения) лок мог остаться удержанным на живой сессии —
     * возвращать такое соединение в пул нельзя (лок «утечёт» к следующему держателю), поэтому
     * прерываем соединение ([Connection.abort]): пул выбросит его, БД освободит лок вместе с
     * сессией. Работу приложения не блокируем (только логи).
     */
    private fun unlock(connection: Connection, key: Long) {
        try {
            val released = connection.prepareStatement("SELECT pg_advisory_unlock(?)").use { stmt ->
                stmt.setLong(1, key)
                stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
            }
            if (!released) {
                log.warn(
                    "AdvisoryLock: pg_advisory_lock({}) вернул false — лок не принадлежал этой сессии " +
                        "(индикатор бага: двойной unlock / лок уже снят)", key,
                )
            }
        } catch (e: SQLException) {
            log.warn("AdvisoryLock: не удалось освободить лок {} — прерываю соединение: {}", key, e.message)
            runCatching { connection.abort(Runnable::run) }
                .onFailure { abortError ->
                    log.warn(
                        "AdvisoryLock: abort() соединения не удался — лок {} может остаться " +
                            "удержанным до конца сессии соединения", key, abortError,
                    )
                }
        }
    }

    companion object {
        /** Лок ежечасного крона дней рождения (PLAN.md §5 M6). Произвольный уникальный ключ. */
        const val CRON_LOCK_KEY = 815401L

        /** Лок sender'а outbox'а уведомлений (PLAN.md §5 M6). Произвольный уникальный ключ. */
        const val SENDER_LOCK_KEY = 815402L
    }
}