package com.birthday.app.config

import com.birthday.app.common.EmailNormalizer
import com.birthday.app.user.repository.UserRepository
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.csrf.CookieCsrfTokenRepository

/**
 * Конфигурация безопасности (PLAN.md §7, M1.2).
 *
 * - Серверные сессии (без JWT), fixation protection — дефолтная (changeSessionId).
 * - CSRF: [CookieCsrfTokenRepository.withHttpOnlyFalse] — cookie `XSRF-TOKEN` хранит RAW-токен,
 *   но в заголовке `X-XSRF-TOKEN` нужно **маскированное** значение из `meta[name="_csrf"]` /
 *   hidden `_csrf` (дефолт Security 6.x — `XorCsrfTokenRequestAttributeHandler`, BREACH-защита:
 *   raw из cookie в заголовке → 403). HTMX-скрипт в layout/base.html берёт meta (правило 3 AGENTS.md).
 * - Пароли — только BCrypt (решение §13.9).
 * - Логин — по email (UserDetailsService грузит пользователя по email).
 */
@Configuration
class SecurityConfig {

    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    /**
     * Загрузка пользователя по email для formLogin. Email нормализуется (trim + lowercase —
     * логин регистронезависим, иначе `User@X.com` и `user@x.com` — две учётки).
     * Пользователь не найден → [UsernameNotFoundException] (DaoAuthenticationProvider превратит его в
     * BadCredentials — наружу ошибка логина не раскрывает существование email).
     */
    @Bean
    fun userDetailsService(userRepository: UserRepository): UserDetailsService =
        UserDetailsService { email ->
            val user = userRepository.findByEmail(EmailNormalizer.normalize(email))
                ?: throw UsernameNotFoundException("Пользователь не найден: $email")
            org.springframework.security.core.userdetails.User
                .withUsername(user.email)
                .password(user.passwordHash)
                .authorities("ROLE_USER")
                .build()
        }

    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http
            .authorizeHttpRequests { auth ->
                auth
                    .requestMatchers(
                        "/login",
                        "/register",
                        "/forgot-password",
                        "/reset-password",
                        "/verify-email",
                        "/invite/**", // claim-flow: публичный /invite/{token} (PLAN §5 M2); rate-limit в RateLimitFilter
                        "/error",
                        "/css/**",
                        "/js/**",
                        "/actuator/health",
                    )
                    .permitAll()
                    .anyRequest()
                    .authenticated()
            }
            .formLogin { form ->
                form
                    .loginPage("/login")
                    // alwaysUse=false (PLAN §5 M1, deep links): если перед логином пользователь
                    // запрашивал защищённую страницу (saved request), возвращаем НА НЕЁ,
                    // а не всегда на /dashboard. /workspaces/** и прочие — под anyRequest().authenticated().
                    .defaultSuccessUrl("/dashboard", false)
                    .failureUrl("/login?error")
                    .permitAll()
            }
            .logout { logout ->
                logout.logoutSuccessUrl("/login?logout")
            }
            .csrf { csrf ->
                csrf.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
            }
            .sessionManagement { session ->
                // Fixation protection: после логина id сессии меняется (дефолт Spring Security,
                // явно фиксируем намерение).
                session.sessionFixation { fixation -> fixation.changeSessionId() }
            }
        return http.build()
    }
}
