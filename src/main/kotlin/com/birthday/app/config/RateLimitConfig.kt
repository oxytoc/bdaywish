package com.birthday.app.config

import org.springframework.boot.autoconfigure.security.SecurityProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * Регистрация rate-limit фильтра публичных форм.
 *
 * Фильтр намеренно НЕ объявлен отдельным @Bean-фильтром (Boot авто-реистрирует bare Filter
 * на все пути — двойной учёт); экземпляр создаётся внутри [FilterRegistrationBean] с явными
 * urlPatterns и порядком ДО springSecurityFilterChain ([SecurityProperties.DEFAULT_FILTER_ORDER]),
 * чтобы brute-force POST не доходил до провайдера аутентификации/БД.
 *
 * [Clock] — бином с дефолтом systemUTC; тесты (RateLimitTest) подменяют его @Primary-бином
 * для детерминированной проверки sliding-окна.
 */
@Configuration
@EnableConfigurationProperties(RateLimitProperties::class)
class RateLimitConfig {

    @Bean
    fun rateLimitClock(): Clock = Clock.systemUTC()

    @Bean
    fun rateLimitFilterRegistration(
        properties: RateLimitProperties,
        clock: Clock,
        errorResponder: ErrorResponder,
    ): FilterRegistrationBean<RateLimitFilter> {
        val registration = FilterRegistrationBean(
            RateLimitFilter(properties, clock, errorResponder),
        )
        registration.addUrlPatterns(
            RateLimitFilter.REGISTER_PATH,
            RateLimitFilter.LOGIN_PATH,
            RateLimitFilter.FORGOT_PASSWORD_PATH,
            RateLimitFilter.RESEND_VERIFICATION_PATH, // /resend-verification — повтор верификации
            RateLimitFilter.RESEND_VERIFICATION_EMAIL_PATH, // /resend-verification-email — публичный повтор верификации
            "${RateLimitFilter.INVITE_PATH}/*", // /invite/{token} — GET и POST (claim-flow)
            "${RateLimitFilter.WISH_PATH}/*", // /wish/{token} — GET и POST (вишлист-форма)
            "${RateLimitFilter.PAY_PATH}/*", // /pay/{token} — GET и POST (взнос без логина)
        )
        // До цепочки Spring Security (Boot регистрирует её с DEFAULT_FILTER_ORDER = -100):
        // лимит должен срабатывать раньше аутентификации/CSRF/БД.
        registration.order = SecurityProperties.DEFAULT_FILTER_ORDER - 10
        return registration
    }
}
