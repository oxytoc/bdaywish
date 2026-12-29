package com.birthday.app.tenant.service

import org.springframework.stereotype.Component
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory rate limiting попыток присоединиться к команде по invite-коду (`POST /join`):
 * не чаще [MAX_ATTEMPTS_PER_MINUTE] попыток в минуту НА ПОЛЬЗОВАТЕЛЯ.
 *
 * **Почему пер-пользовательский, а не общий фильтр по IP:** присоединение доступно только
 * аутентифицированным пользователям, а перебор кодов ведётся из-под учётной записи — лимит по
 * IP либо обходился бы сменой аккаунтов, либо душил бы всех сотрудников одной сети (офис/NAT).
 * Ключ — `user_id`, поэтому один бакет на аккаунт; попытка засчитывается
 * ДО поиска команды (и при неверном коде, и при успехе), иначе перебор «дырявых» кодов был бы
 * не ограничен. Сами коды — 128 бит ([com.birthday.app.tenant.service.WorkspaceService]),
 * перебор их нереален; лимит закрывает спам-нагрузку на БД и навязчивые повторные попытки.
 *
 * Окно — скользящее ([WINDOW_MILLIS]): хранятся метки попыток пользователя внутри окна,
 * при [MAX_ATTEMPTS_PER_MINUTE] и больше в окне попытка отклоняется (засчитываются только
 * разрешённые, поэтому после исчерпания окно «разгружается» само).
 *
 * Часы инжектятся бином [Clock] — детерминированные тесты с управляемыми часами
 * (паттерн [com.birthday.app.config.RateLimitFilter] / [SyncRateLimiter]).
 *
 * **Хранилище:** in-memory одного процесса (как у остальных лимитеров проекта): при нескольких
 * инстансах лимит деградирует до «на инстанс» — достаточно для single-node MVP.
 *
 * **Размер карты:** жёсткого cap НЕТ — при превышении [STALE_CLEANUP_THRESHOLD] запускается
 * чистка записей, чьи попытки старше окна ([evictStale]). Этого достаточно: ключи — `user_id`
 * аутентифицированных пользователей, то есть карта растёт не быстрее числа активных за минуту
 * аккаунтов (при ≤5 метках на ключ это единицы МБ даже на десятках тысяч пользователей).
 * Hard-cap по образцу `RateLimitFilter.enforceKeyCap` осознанно не вводится: выбрасывать самые
 * старые бакеты означало бы сбрасывать счётчики активным пользователям, а значит позволять
 * обходчику лимита намеренно набить карту — cap ослабил бы сам лимит.
 */
@Component
class JoinRateLimiter(private val clock: Clock) {

    /** userId → метки разрешённых попыток (ms) внутри окна, хвост — самый свежий. */
    private val attempts = ConcurrentHashMap<Long, List<Long>>()

    /**
     * Засчитывает попытку присоединения пользователя [userId].
     *
     * @return `true` — попытка разрешена; `false` — лимит исчерпан (вызывающий показывает
     *         дружелюбное сообщение, к БД не обращается).
     */
    fun tryAcquire(userId: Long): Boolean {
        val now = clock.millis()
        val cutoff = now - WINDOW_MILLIS
        var allowed = false
        attempts.compute(userId) { _, previous ->
            val window = previous?.filter { it > cutoff } ?: emptyList()
            allowed = window.size < MAX_ATTEMPTS_PER_MINUTE
            if (allowed) window + now else previous ?: emptyList()
        }
        if (allowed && attempts.size > STALE_CLEANUP_THRESHOLD) {
            evictStale(now)
        }
        return allowed
    }

    /** Удаляет записи, чьи попытки старше окна (чистка по устаревшим записям, не hard-cap). */
    private fun evictStale(now: Long) {
        val cutoff = now - WINDOW_MILLIS
        attempts.entries.removeIf { entry ->
            val last = entry.value.lastOrNull()
            last == null || last <= cutoff
        }
    }

    companion object {
        /** Попыток присоединения в минуту на пользователя. */
        const val MAX_ATTEMPTS_PER_MINUTE = 5

        /** Окно sliding-лимита — 60 секунд (как у остальных лимитеров проекта). */
        const val WINDOW_MILLIS = 60_000L

        /**
         * Порог, после которого запускается чистка записей старше окна (не жёсткий bound:
         * см. KDoc класса — карта ограничена числом активных за минуту аккаунтов).
         */
        const val STALE_CLEANUP_THRESHOLD = 10_000
    }
}
