package com.birthday.app.config

import com.birthday.app.user.repository.UserRepository
import com.birthday.app.user.service.UserSessionRegistry
import jakarta.servlet.Filter
import jakarta.servlet.FilterChain
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder

/**
 * Фильтр регистрации живых сессий в [UserSessionRegistry] (PLAN.md §5 M6: инвалидация сессий
 * после сброса пароля / удаления аккаунта).
 *
 * На КАЖДOM аутентифицированном запросе: если у сессии ещё нет атрибута [TRACKED_USER_ID] —
 * резолвит userId по email аутентификации и кэширует его в сессии (далее — без похода в `users`
 * на каждый запрос); затем [UserSessionRegistry.register]. Анонимные запросы и запросы без
 * сессии игнорируются (сессию НЕ создаём — `request.getSession(false)`).
 *
 * **Порядок:** регистрируется через [UserSessionConfig] с order ПОСЛЕ springSecurityFilterChain
 * (`SecurityProperties.DEFAULT_FILTER_ORDER + 10`) — SecurityContextHolder к этому моменту
 * уже заполнен аутентификацией. Обёрнут в FilterRegistrationBean — без двойной регистрации
 * (паттерн [RateLimitConfig]: bare @Component Filter Boot реистрирует на все пути сам).
 */
class UserSessionTrackingFilter(
    private val userSessionRegistry: UserSessionRegistry,
    private val userRepository: UserRepository,
) : Filter {

    override fun doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain) {
        if (request is HttpServletRequest) {
            registerIfAuthenticated(request)
        }
        chain.doFilter(request, response)
    }

    private fun registerIfAuthenticated(request: HttpServletRequest) {
        val authentication = SecurityContextHolder.getContext().authentication ?: return
        if (!authentication.isAuthenticated || authentication is AnonymousAuthenticationToken) return
        val session = request.getSession(false) ?: return // сессию не создаём
        val cachedUserId = session.getAttribute(TRACKED_USER_ID_ATTR) as? Long
        val userId = cachedUserId ?: userRepository.findByEmail(authentication.name)?.id ?: return
        if (cachedUserId == null) {
            session.setAttribute(TRACKED_USER_ID_ATTR, userId)
        }
        userSessionRegistry.register(userId, session)
    }

    companion object {
        /** Атрибут сессии — кэшированный userId (без похода в `users` на каждый запрос). */
        const val TRACKED_USER_ID_ATTR = "TRACKED_USER_ID"
    }
}