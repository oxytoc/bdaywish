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
 *   raw из cookie в заголовке → 403). HTMX-скрипт в layouts/base.html берёт meta (правило 3 AGENTS.md).
 * - Пароли — только BCrypt (решение §13.9).
 * - Логин — по email (UserDetailsService грузит пользователя по email).
 * - CSP (M6b1): `Content-Security-Policy` выставляется здесь (app-level, НЕ в Caddyfile —
 *   тестуемо MockMvc); edge-заголовки Caddy (HSTS/nosniff/X-Frame-Options/Referrer-Policy)
 *   не дублируются намеренно (следующие раунды). Дефолтные заголовки Spring Security
 *   (nosniff, X-Frame-Options DENY, cache) не тронуты.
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
     *
     * Авторитеты: `ROLE_USER` — всем; `ROLE_SUPERADMIN` — только учёткам с
     * `users.is_superadmin` (gate для админ-панели `/admin/` с wildcards, [securityFilterChain]).
     * Роль уровня сервиса не конфликтует с ролями команды (`workspace_members.role` ADMIN/MEMBER
     * проверяются сервисами на уровне конкретного workspace и в GrantedAuthority не попадают).
     */
    @Bean
    fun userDetailsService(userRepository: UserRepository): UserDetailsService =
        UserDetailsService { email ->
            val user = userRepository.findByEmail(EmailNormalizer.normalize(email))
                ?: throw UsernameNotFoundException("Пользователь не найден: $email")
            val authorities = if (user.isSuperadmin) {
                listOf("ROLE_USER", "ROLE_SUPERADMIN")
            } else {
                listOf("ROLE_USER")
            }
            org.springframework.security.core.userdetails.User
                .withUsername(user.email)
                .password(user.passwordHash)
                .authorities(*authorities.toTypedArray())
                .build()
        }

    /**
     * Цепочка фильтров безопасности.
     *
     * **Ширина permitAll для вишлиста (MINOR-4 ревью M3):** матчеры `/wish/` и `/pay/` с wildcards
     * сейчас покрывают ТОЛЬКО публичные формы `/wish/{token}` и `/pay/{token}` (GET/POST) —
     * защищённых админ-путей под этими префиксами нет (админские пути событий — под префиксом
     * `/workspaces`, anyRequest().authenticated()), поэтому permitAll безопасен. **При добавлении
     * любых защищённых эндпоинтов под `/wish/` или `/pay/`** — сузить матчеры (напр.
     * `/wish/{token:[A-Za-z0-9_-]+}`), иначе новые эндпоинты молча станут публичными.
     * Аналогично проверять при расширении `/invite/` (там уже есть claim-flow + публичный токен).
     *
     * Примечание: в этом KDoc пути с wildcards намеренно записаны без двойной звёздочки после
     * слэша — комбинация «слэш + звёздочки» внутри блочного комментария открывает вложенный
     * комментарий (Kotlin nesting) и ломает компиляцию.
     *
     * **Правовые страницы (M6b3b):** `/privacy` и `/terms` — публичные (permitAll):
     * политика конфиденциальности (152-ФЗ) и условия использования. Ссылка на политику стоит
     * рядом с чекбоксом согласия на /register (доступ без авторизации обязателен — согласие
     * даётся ДО создания аккаунта); ссылки на обе страницы — в нижнем футере всех страниц (M10.6).
     * Пути ЗАРЕГИСТРИРОВАНЫ ТОЧНО (не wildcards): под ними нет защищённых эндпоинтов, и
     * в дальнейшем расширение этих путей на подпути потребует отдельного решения.
     * Контроллер — `com.birthday.app.legal.LegalController`.
     */
    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        accessDeniedHandler: CustomAccessDeniedHandler,
    ): SecurityFilterChain {
        http
            .authorizeHttpRequests { auth ->
                auth
                    .requestMatchers(
                        "/login",
                        "/register",
                        "/forgot-password",
                        "/reset-password",
                        "/verify-email",
                        "/resend-verification-email", // публичный повтор верификации без логина (M10.3); rate-limit в RateLimitFilter
                        "/invite/**", // claim-flow: публичный /invite/{token} (PLAN §5 M2); rate-limit в RateLimitFilter
                        "/wish/**", // вишлист-форма: публичный /wish/{token} (PLAN §5 M3); rate-limit в RateLimitFilter
                        "/pay/**", // взносы: публичный /pay/{payment_token} (PLAN §5 M5, §13.10); rate-limit в RateLimitFilter
                        "/error",
                        "/privacy", // правовые документы (M6b3b): публичные — consent-ссылка с /register
                        "/terms", // условия использования (M6b3b): публичные
                        "/css/**",
                        "/js/**",
                        "/actuator/health",
                    )
                    .permitAll()
                    // Админ-панель проекта (настройки интеграций и т.п.) — только супер-админ
                    // (users.is_superadmin → ROLE_SUPERADMIN, userDetailsService выше). ROLE_USER
                    // и роли команды (ADMIN/MEMBER workspace_members) доступа не дают.
                    .requestMatchers("/admin/**")
                    .hasRole("SUPERADMIN")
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
            .exceptionHandling { exceptions ->
                // Branded-обработка отказов (403-страница / JSON / HTMX-фрагмент; протухший
                // CSRF — дружелюбный редирект на /login?expired). AuthenticationEntryPoint
                // (редирект анонимов на /login) НЕ меняется — дефолтный от formLogin.
                // Тот же хендлер подхватывается CsrfFilter-ом (CsrfConfigurer 6.x берёт
                // accessDeniedHandler из ExceptionHandlingConfigurer).
                exceptions.accessDeniedHandler(accessDeniedHandler)
            }
            .sessionManagement { session ->
                // Fixation protection: после логина id сессии меняется (дефолт Spring Security,
                // явно фиксируем намерение).
                session.sessionFixation { fixation -> fixation.changeSessionId() }
            }
            .headers { headers ->
                // CSP (M6b1, PLAN §5 M6/§7). 'unsafe-inline' в script-src НЕ добавлен:
                // inline-скриптов в шаблонах нет (CSRF-скрипт и confirm вынесены в static/js —
                // см. layouts/base :: scripts). 'unsafe-inline' в style-src НУЖЕН: Play CDN
                // Tailwind инъектирует <style> рантаймом. connect-src 'self' — HTMX same-origin.
                headers.contentSecurityPolicy { csp ->
                    csp.policyDirectives(
                        "script-src 'self' https://cdn.tailwindcss.com https://cdn.jsdelivr.net; " +
                            "style-src 'self' 'unsafe-inline' https://cdn.jsdelivr.net; " +
                            "img-src 'self' data:; " +
                            "font-src 'self' data:; " +
                            "connect-src 'self'; " +
                            "frame-ancestors 'none'; " +
                            "base-uri 'self'; " +
                            "form-action 'self'; " +
                            "object-src 'none'",
                    )
                }
            }
        return http.build()
    }
}
