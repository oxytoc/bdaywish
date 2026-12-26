package com.birthday.app.config

import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.UserSessionRegistry
import org.springframework.boot.autoconfigure.security.SecurityProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.web.session.HttpSessionEventPublisher

/**
 * Регистрация сессионной инфраструктуры инвалидации (PLAN.md §5 M6).
 *
 * - [HttpSessionEventPublisher] (spring-security-web) — публикует
 *   `HttpSessionCreatedEvent`/`HttpSessionDestroyedEvent` (контейнерные servlet-listener'ы):
 *   [com.birthday.app.user.service.UserSessionRegistry] чистит реестр сессий по
 *   `HttpSessionDestroyedEvent` (logout/истечение/invalidate).
 * - [UserSessionTrackingFilter] — order ПОСЛЕ springSecurityFilterChain
 *   (`SecurityProperties.DEFAULT_FILTER_ORDER + 10`): SecurityContextHolder к моменту фильтра
 *   уже заполнен. Явный FilterRegistrationBean — без двойной регистрации bare-фильтра
 *   (паттерн [RateLimitConfig]).
 */
@Configuration
class UserSessionConfig {

    @Bean
    fun httpSessionEventPublisher(): HttpSessionEventPublisher = HttpSessionEventPublisher()

    @Bean
    fun userSessionTrackingFilterRegistration(
        userSessionRegistry: UserSessionRegistry,
        userRepository: UserRepository,
    ): FilterRegistrationBean<UserSessionTrackingFilter> {
        val registration = FilterRegistrationBean(
            UserSessionTrackingFilter(userSessionRegistry, userRepository),
        )
        registration.addUrlPatterns("/*")
        registration.order = SecurityProperties.DEFAULT_FILTER_ORDER + 10
        return registration
    }
}