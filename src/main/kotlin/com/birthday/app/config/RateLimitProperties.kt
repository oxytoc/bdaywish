package com.birthday.app.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Свойства rate limiting публичных форм (PLAN.md §5 M1, §7; `app.rate-limit.*`).
 *
 * Лимит — число POST-запросов в минуту на ключ IP+path (sliding window).
 *
 * ВАЖНО: реализация single-instance in-memory (ConcurrentHashMap внутри
 * [RateLimitFilter]) — счётчики живут в памяти одного процесса. При нескольких
 * инстансах приложения (M6) нужен внешний стор (Redis и т.п.) либо shared session
 * storage; до тех пор лимит деградирует до «на инстанс», что для MVP достаточно.
 */
@ConfigurationProperties(prefix = "app.rate-limit")
data class RateLimitProperties(

    /** POST /register — попыток регистрации в минуту на IP (защита от спама аккаунтов). */
    var registerPerMinute: Int = 5,

    /** POST /login — попыток входа в минуту на IP (защита от brute force). */
    var loginPerMinute: Int = 10,

    /** POST /forgot-password — запросов сброса пароля в минуту на IP. */
    var forgotPasswordPerMinute: Int = 5,

    /**
     * POST /resend-verification — повторных отправок письма верификации email в минуту на IP
     * (M4, PLAN §5). Лимит ниже, чем у /register: письмо выдаёт новый токен, спам дороже.
     */
    var resendVerificationPerMinute: Int = 3,

    /**
     * POST /resend-verification-email — публичная повторная отправка письма верификации
     * email БЕЗ логина в минуту на IP (M10.3). Отдельный бакет (не общий с
     * [resendVerificationPerMinute] и /register): путь свой, лимит тот же — 3/мин.
     */
    var resendVerificationEmailPerMinute: Int = 3,

    /**
     * /invite/{token} — запросов в минуту на IP (claim-flow, PLAN §5 M2, §7). Лимитируются
     * И GET (перебор токенов — основной вектор), и POST (сабмит активации). Ключ — только IP
     * (не IP+path), иначе перебор РАЗНЫХ токенов обходил бы пер-токенный бакет.
     */
    var invitePerMinute: Int = 10,

    /**
     * /wish/{token} — запросов в минуту на IP (вишлист-форма, PLAN §5 M3, §7). Лимитируются
     * И GET (перебор magic-токенов — основной вектор), и POST (сабмит вишлиста). Ключ — только
     * IP (не IP+path), как у /invite: перебор РАЗНЫХ wish-токенов с одного IP делит один бакет.
     */
    var wishPerMinute: Int = 10,

    /**
     * /pay/{payment_token} — запросов в минуту на IP (страница взноса, PLAN §5 M5, §13.10, §7).
     * Лимитируются И GET (перебор payment-токенов — основной вектор), и POST («Я перевёл»).
     * Ключ — только IP (не IP+path), как у /invite и /wish: перебор РАЗНЫХ payment-токенов
     * с одного IP делит один бакет.
     */
    var payPerMinute: Int = 10,

    /**
     * Жёсткий bound на число ключей счётчиков (IP|path) в памяти процесса
     * (ревью M1.3, MINOR-3). При превышении [RateLimitFilter] принудительно чистит
     * stale-ключи, а если и после этого размер больше cap'а — evict'ит самые старые
     * по last-hit.
     *
     * Оценка памяти: ключ — строка «IP|path» (~40–80 байт) + ≤ limit меток попаданий
     * (boxed Long ~16 байт + оверхед списка/entry ~100 байт). При дефолтных лимитах
     * (≤10/мин) и max-keys=10000 — порядка единиц МБ; память линейна по max-keys × limit,
     * поэтому большие лимиты пер-минуту напрямую увеличивают худший случай.
     */
    var maxKeys: Int = 10_000,
)
