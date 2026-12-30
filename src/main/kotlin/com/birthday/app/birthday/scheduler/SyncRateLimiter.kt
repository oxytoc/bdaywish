package com.birthday.app.birthday.scheduler

import org.springframework.stereotype.Component
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory rate limiting ручной синхронизации команды: не чаще одного прогона в минуту
 * на команду ([WorkspaceSyncService]).
 *
 * **Почему не общий RateLimitFilter:** фильтр ключуется по IP+path и зарегистрирован для
 * публичных неаутентифицированных форм (срабатывает ДО цепочки безопасности); ручная
 * синхронизация — аутентифицированное админ-действие, а лимит нужен НА КОМАНДУ (все админы
 * одной команды делят один бакет), а не на IP+путь. Здесь — простая карта
 * «workspace → время последнего прогона» со sliding-окном [WINDOW_MILLIS].
 *
 * Часы инжектятся бином [Clock] (детерминированные тесты с MutableClock — паттерн
 * [com.birthday.app.config.RateLimitFilter]).
 *
 * **Хранилище:** in-memory одного процесса (то же ограничение, что у RateLimitFilter):
 * при нескольких инстансах лимит деградирует до «на инстанс» — достаточно для single-node MVP.
 * Ключи чистятся лениво: при росте карты свыше [MAX_KEYS] удаляются записи, чей последний
 * прогон старше окна (ключи удалённых команд не накапливаются).
 */
@Component
class SyncRateLimiter(private val clock: Clock) {

    /** workspaceId → время последнего разрешённого прогона (ms); sliding-окно [WINDOW_MILLIS]. */
    private val lastRunAt = ConcurrentHashMap<Long, Long>()

    /**
     * Засчитывает попытку запуска синхронизации команды [workspaceId].
     *
     * @return `true` — прогон разрешён (последний был больше [WINDOW_MILLIS] назад или не было);
     * `false` — лимит исчерпан (вызывающий показывает дружелюбное сообщение, не ошибку).
     */
    fun tryAcquire(workspaceId: Long): Boolean {
        val now = clock.millis()
        val cutoff = now - WINDOW_MILLIS
        var allowed = false
        lastRunAt.compute(workspaceId) { _, previous ->
            allowed = previous == null || previous <= cutoff
            if (allowed) now else previous
        }
        if (allowed && lastRunAt.size > MAX_KEYS) {
            evictStale(now)
        }
        return allowed
    }

    /** Удаляет записи, чей последний прогон старше окна (чистка по устаревшим записям, не hard-cap). */
    private fun evictStale(now: Long) {
        val cutoff = now - WINDOW_MILLIS
        lastRunAt.entries.removeIf { it.value <= cutoff }
    }

    companion object {
        /** Окно лимита — 60 секунд (как лимиты публичных форм). */
        const val WINDOW_MILLIS = 60_000L

        /** Порог, после которого запускается чистка stale-ключей (не жёсткий bound: карта ограничена числом активных команд). */
        const val MAX_KEYS = 10_000
    }
}
