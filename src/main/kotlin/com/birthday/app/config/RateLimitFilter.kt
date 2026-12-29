package com.birthday.app.config

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory sliding-window rate limiting публичных форм (PLAN.md §5 M1, §7).
 *
 * Ключ счётчика — IP + path; для /invite/{token}, /wish/{token} и /pay/{token} — только IP
 * (перебор токенов с одного IP делит один бакет; см. [rateLimitKey]). Окно — 60 секунд (все
 * лимиты «в минуту», [RateLimitProperties]). Превышение → 429 + единый шаблон ошибки
 * ([ErrorResponder]: HTML-страница / JSON / HTMX-фрагмент по типу клиента; Retry-After —
 * заголовок), без обращения к БД/сессии.
 *
 * IP берётся из `request.remoteAddr`: при `forward-headers-strategy: native` (application.yml)
 * Tomcat (RemoteIpValve) сам применяет `X-Forwarded-For` от Caddy, поэтому remoteAddr —
 * уже клиентский IP. В MockMvc remoteAddr задаётся напрямую. ВАЖНО: если приложение
 * выставлено напрямую без доверенного прокси, X-Forwarded-For подделывается — в проде
 * всё за Caddy (PLAN §12).
 *
 * ОЧИСТКА: (1) ленивая, по таймеру ([CLEANUP_INTERVAL_MILLIS]) — удаляются ключи, чей
 * последний hit старше окна; (2) жёсткий bound на число ключей ([RateLimitProperties.maxKeys],
 * дефолт 10000 — ревью M1.3, MINOR-3): при превышении принудительная очистка stale-ключей,
 * а если и после неё размер больше cap'а — evict самых старых по last-hit (log.warn).
 * Память на ключ ~ строка «IP|path» + ≤ limit boxed-меток; при дефолтах — единицы МБ
 * (оценка в KDoc [RateLimitProperties.maxKeys]). Карта не растёт бесконечно.
 *
 * ХРАНИЛИЩЕ: single-instance in-memory (ConcurrentHashMap). При нескольких инстансах (M6)
 * нужен внешний стор (Redis и т.п.) — см. KDoc [RateLimitProperties].
 *
 * [Clock] инжектится бином (дефолт — systemUTC) ради детерминированных тестов окна
 * (RateLimitTest подменяет его на управляемые часы).
 */
class RateLimitFilter(
    private val properties: RateLimitProperties,
    private val clock: Clock,
    private val errorResponder: ErrorResponder,
) : OncePerRequestFilter() {

    private val log = LoggerFactory.getLogger(RateLimitFilter::class.java)

    /** Ключ (IP|path) → временные метки попаданий (ms), хвост — самый свежий. */
    private val hits = ConcurrentHashMap<String, List<Long>>()

    private val lastCleanupAt = AtomicLong(0)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val limit = limitFor(request)
        if (limit == null) {
            // Не лимитируемый путь (или не POST) — пропускаем без учёта.
            filterChain.doFilter(request, response)
            return
        }

        val now = clock.millis()
        val key = rateLimitKey(request)
        val allowed = tryAcquire(key, now, limit)
        cleanupIfNeeded(now)
        enforceKeyCap(now)

        if (!allowed) {
            respondTooManyRequests(request, response)
            return
        }
        filterChain.doFilter(request, response)
    }

    /** Лимит для пути из [RateLimitProperties]; null — путь не лимитируется. */
    private fun limitFor(request: HttpServletRequest): Int? {
        val uri = request.requestURI
        // /invite/{token} — лимитируем GET И POST (перебор токенов идёт через GET; §5 M2, §7).
        if (isInvitePath(uri)) return properties.invitePerMinute
        // /wish/{token} — так же: GET И POST (перебор magic-токенов через GET; §5 M3, §7).
        if (isWishPath(uri)) return properties.wishPerMinute
        // /pay/{token} — так же: GET И POST (перебор payment-токенов через GET; §5 M5, §7).
        if (isPayPath(uri)) return properties.payPerMinute
        if (!HttpMethod.POST.matches(request.method)) return null
        return when (uri) {
            REGISTER_PATH -> properties.registerPerMinute
            LOGIN_PATH -> properties.loginPerMinute
            FORGOT_PASSWORD_PATH -> properties.forgotPasswordPerMinute
            RESEND_VERIFICATION_PATH -> properties.resendVerificationPerMinute
            RESEND_VERIFICATION_EMAIL_PATH -> properties.resendVerificationEmailPerMinute
            else -> null
        }
    }

    /**
     * Ключ счётчика. Для /invite, /wish и /pay — только IP (не IP+path): перебор РАЗНЫХ токенов
     * с одного IP дал бы разные path-ключи и обходил бы лимит, поэтому все запросы одного IP к
     * этим путям делят один бакет. Для остальных путей — как прежде (IP+path).
     */
    private fun rateLimitKey(request: HttpServletRequest): String {
        val ip = request.remoteAddr ?: "unknown"
        val uri = request.requestURI
        return when {
            isInvitePath(uri) -> "$ip|invite"
            isWishPath(uri) -> "$ip|wish"
            isPayPath(uri) -> "$ip|pay"
            else -> "$ip|$uri"
        }
    }

    private fun isInvitePath(uri: String): Boolean = uri == INVITE_PATH || uri.startsWith("$INVITE_PATH/")

    private fun isWishPath(uri: String): Boolean = uri == WISH_PATH || uri.startsWith("$WISH_PATH/")

    private fun isPayPath(uri: String): Boolean = uri == PAY_PATH || uri.startsWith("$PAY_PATH/")

    /**
     * Sliding window: выбрасываем метки старше окна; если остаток < limit — засчитываем
     * hit и разрешаем. Атомарно на ключ через [ConcurrentHashMap.compute]; значения —
     * immutable-списки (copy-on-write), чтобы ленивая очистка читала их без гонок.
     */
    private fun tryAcquire(key: String, now: Long, limit: Int): Boolean {
        val cutoff = now - WINDOW_MILLIS
        var blocked = false
        hits.compute(key) { _, previous ->
            val window = previous?.filter { it > cutoff } ?: emptyList()
            blocked = window.size >= limit
            if (blocked) previous ?: emptyList() else window + now
        }
        return !blocked
    }

    /** Периодическая очистка по таймеру: ключи, чей последний hit старше окна. */
    private fun cleanupIfNeeded(now: Long) {
        val previous = lastCleanupAt.get()
        if (now - previous < CLEANUP_INTERVAL_MILLIS) return
        if (!lastCleanupAt.compareAndSet(previous, now)) return
        removeStaleKeys(now)
    }

    /** Удаление ключей, чей последний hit старше окна (используется таймером и hard-cap'ом). */
    private fun removeStaleKeys(now: Long) {
        val cutoff = now - WINDOW_MILLIS
        val iterator = hits.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val lastHit = entry.value.lastOrNull()
            if (lastHit == null || lastHit <= cutoff) {
                iterator.remove()
            }
        }
    }

    /**
     * Жёсткий bound на число ключей ([RateLimitProperties.maxKeys], ревью M1.3, MINOR-3):
     * при превышении cap'а — (1) принудительная очистка stale-ключей (без ожидания
     * таймера), (2) если размер всё ещё больше — evict самых старых по last-hit
     * (условный remove(key, value): не задевает ключи, обновлённые гонкой; недосчитали —
     * повторим на следующем запросе). Ключи создаются только при allow (см. [tryAcquire]),
     * поэтому вызов после tryAcquire покрывает все источники роста карты.
     */
    private fun enforceKeyCap(now: Long) {
        val cap = properties.maxKeys
        if (hits.size <= cap) return

        removeStaleKeys(now)
        if (hits.size <= cap) return

        val excess = hits.size - cap
        val evicted = hits.entries
            .sortedBy { it.value.lastOrNull() ?: Long.MIN_VALUE }
            .take(excess)
            .count { entry -> hits.remove(entry.key, entry.value) }
        log.warn(
            "Rate-limit: карта счётчиков превысила hard-cap (keys={}, cap={}) — evicted {} самых старых ключей",
            hits.size, cap, evicted,
        )
    }

    private fun respondTooManyRequests(request: HttpServletRequest, response: HttpServletResponse) {
        response.setHeader("Retry-After", "${WINDOW_MILLIS / 1000}")
        errorResponder.respond(request, response, HttpStatus.TOO_MANY_REQUESTS.value())
    }

    companion object {
        const val REGISTER_PATH = "/register"
        const val LOGIN_PATH = "/login"
        const val FORGOT_PASSWORD_PATH = "/forgot-password"

        /** POST `/resend-verification` — повторная отправка письма верификации email (M4, §5). */
        const val RESEND_VERIFICATION_PATH = "/resend-verification"

        /**
         * POST `/resend-verification-email` — публичная повторная отправка письма верификации
         * email без логина (M10.3). Отдельный путь и бакет (не путать с
         * [RESEND_VERIFICATION_PATH] — дашборд-версия для залогиненных).
         */
        const val RESEND_VERIFICATION_EMAIL_PATH = "/resend-verification-email"

        /** Префикс claim-flow `/invite/{token}` (PLAN §5 M2). */
        const val INVITE_PATH = "/invite"

        /** Префикс вишлист-формы `/wish/{token}` (PLAN §5 M3). */
        const val WISH_PATH = "/wish"

        /** Префикс страницы взноса `/pay/{token}` (PLAN §5 M5, §13.10). */
        const val PAY_PATH = "/pay"

        /** Окно sliding rate limit — 60 секунд (лимиты «в минуту»). */
        const val WINDOW_MILLIS = 60_000L

        /** Периодичность ленивой очистки карты счётчиков — 5 минут. */
        const val CLEANUP_INTERVAL_MILLIS = 300_000L
    }
}
