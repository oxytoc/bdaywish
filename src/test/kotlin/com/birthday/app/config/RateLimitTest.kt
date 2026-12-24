package com.birthday.app.config

import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * Управляемые часы для детерминированной проверки sliding-окна (вместо sleep).
 * [RateLimitFilter] читает время через инжектный [Clock]-бин; этот класс подменяет
 * дефолтный systemUTC @Primary-бином в контексте RateLimitTest.
 */
class MutableClock(start: Instant) : Clock() {

    @Volatile
    var current: Instant = start
        private set

    fun setTo(instant: Instant) {
        current = instant
    }

    fun advanceSeconds(seconds: Long) {
        current = current.plusSeconds(seconds)
    }

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = current
}

private val BASE_TIME: Instant = Instant.parse("2026-01-01T00:00:00Z")

/**
 * Интеграционные тесты rate limiting публичных форм (PLAN.md §5 M1, §7):
 * in-memory sliding-window (60s), лимиты из [RateLimitProperties] (тут занижены:
 * register 2/мин, login 1/мин, forgot 1/мин, invite 2/мин, wish 2/мин), превышение → 429 +
 * простая страница; окно sliding — не fixed (hit'ы «выпадают» по одному); разные IP —
 * разные бакеты; очистка старых ключей не ломает счётчики.
 *
 * Ключ счётчика (RateLimitFilter.rateLimitKey): POST-формы — IP+path; GET И POST
 * /invite/{token} («$ip|invite») и /wish/{token} («$ip|wish») — только IP: перебор РАЗНЫХ
 * токенов идёт через GET, и разные токены делят один бакет (invite/wish-path лимитируются,
 * остальные GET-страницы — нет).
 *
 * Свой контекст (@TestPropertySource + свой Clock-бин) — состояние фильтра и часы
 * не пересекаются с другими тестовыми классами; каждый тест работает со своим IP.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=2",
        "app.rate-limit.login-per-minute=1",
        "app.rate-limit.forgot-password-per-minute=1",
        "app.rate-limit.invite-per-minute=2",
        "app.rate-limit.wish-per-minute=2",
    ],
)
class RateLimitTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var clock: MutableClock

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var authTokenRepository: AuthTokenRepository

    @TestConfiguration
    class ClockConfig {

        @Bean
        @Primary
        fun rateLimitTestClock(): MutableClock = MutableClock(BASE_TIME)
    }

    @BeforeEach
    fun reset() {
        clock.setTo(BASE_TIME)
        authTokenRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `register - burst сверх лимита даёт 429, sliding-окно через 30s всё ещё 429 и после окна успех`() {
        val ip = "10.50.0.1"

        // Лимит 2/мин: первые два POST — успех
        repeat(2) {
            mockMvc.perform(registerPost(ip))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?registered"))
        }

        // Третий — 429 + простая страница + Retry-After
        mockMvc.perform(registerPost(ip))
            .andExpect(status().isTooManyRequests())
            .andExpect(content().string(containsString("Слишком много запросов")))
            .andExpect(header().string("Retry-After", "60"))

        // SLIDING (не fixed) окно: через 30s оба hit'а ещё в окне → снова 429
        clock.advanceSeconds(30)
        mockMvc.perform(registerPost(ip))
            .andExpect(status().isTooManyRequests())

        // Через 61s от первых hit'ов они «выпадают» из окна → запрос проходит
        clock.advanceSeconds(31)
        mockMvc.perform(registerPost(ip))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?registered"))
    }

    @Test
    fun `register - другой IP даёт отдельный бакет (ключ IP+path)`() {
        val ipExhausted = "10.50.0.2"
        repeat(2) {
            mockMvc.perform(registerPost(ipExhausted))
                .andExpect(status().is3xxRedirection())
        }
        mockMvc.perform(registerPost(ipExhausted))
            .andExpect(status().isTooManyRequests())

        // Соседний IP не затронут чужим бакетом
        mockMvc.perform(registerPost("10.50.0.3"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?registered"))
    }

    @Test
    fun `login - лимит 1 в минуту, вторая попытка с того же IP даёт 429`() {
        val ip = "10.50.0.4"
        val loginRequest = {
            post(RateLimitFilter.LOGIN_PATH)
                .with(csrf())
                .with(ipPostProcessor(ip))
                .param("username", "nobody-${UUID.randomUUID()}@example.com")
                .param("password", "wrong-password")
        }

        mockMvc.perform(loginRequest())
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?error"))

        mockMvc.perform(loginRequest())
            .andExpect(status().isTooManyRequests())
    }

    @Test
    fun `forgot-password - лимит 1 в минуту, второй запрос даёт 429`() {
        val ip = "10.50.0.5"
        val forgotRequest = {
            post(RateLimitFilter.FORGOT_PASSWORD_PATH)
                .with(csrf())
                .with(ipPostProcessor(ip))
                .param("email", "rl-${UUID.randomUUID()}@example.com")
        }

        mockMvc.perform(forgotRequest())
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/forgot-password?sent"))

        mockMvc.perform(forgotRequest())
            .andExpect(status().isTooManyRequests())
    }

    @Test
    fun `GET-страницы (кроме invite) не лимитируются (счётчик только для POST)`() {
        val ip = "10.50.0.6"
        repeat(12) {
            mockMvc.perform(get("/login").with(ipPostProcessor(ip)))
                .andExpect(status().isOk())
        }

        // GET'ы не должны съедать POST-бюджет: первый POST с этого IP+path — 302, а не 429.
        // (Лимит login в этом классе — 1/мин: если бы GET'ы засчитывались, здесь был бы 429.)
        mockMvc.perform(
            post(RateLimitFilter.LOGIN_PATH)
                .with(csrf())
                .with(ipPostProcessor(ip))
                .param("username", "nobody-${UUID.randomUUID()}@example.com")
                .param("password", "wrong-password")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?error"))
    }

    @Test
    fun `invite - GET burst сверх лимита даёт 429, ключ по IP (разные токены делят один бакет)`() {
        val ip = "10.50.0.7"
        // Лимит invite 2/мин: первые два GET /invite/{token} — успех (страница «инвайт не найден»)
        repeat(2) {
            mockMvc.perform(get("/invite/tok-${UUID.randomUUID()}").with(ipPostProcessor(ip)))
                .andExpect(status().isOk())
        }

        // Третий GET — даже с ДРУГИМ токеном — 429: ключ только по IP (защита от перебора токенов)
        mockMvc.perform(get("/invite/tok-${UUID.randomUUID()}").with(ipPostProcessor(ip)))
            .andExpect(status().isTooManyRequests())
            .andExpect(content().string(containsString("Слишком много запросов")))

        // Соседний IP не затронут
        mockMvc.perform(get("/invite/tok-${UUID.randomUUID()}").with(ipPostProcessor("10.50.0.8")))
            .andExpect(status().isOk())
    }

    @Test
    fun `wish - GET burst сверх лимита даёт 429, ключ по IP (разные токены делят один бакет)`() {
        val ip = "10.50.0.9"
        // Лимит wish 2/мин: первые два GET /wish/{token} — успех (страница «ссылка недействительна»)
        repeat(2) {
            mockMvc.perform(get("/wish/tok-${UUID.randomUUID()}").with(ipPostProcessor(ip)))
                .andExpect(status().isOk())
        }

        // Третий GET — даже с ДРУГИМ токеном — 429: ключ только по IP (защита от перебора
        // magic-токенов вишлист-формы, PLAN §5 M3, §7)
        mockMvc.perform(get("/wish/tok-${UUID.randomUUID()}").with(ipPostProcessor(ip)))
            .andExpect(status().isTooManyRequests())
            .andExpect(content().string(containsString("Слишком много запросов")))

        // Соседний IP не затронут
        mockMvc.perform(get("/wish/tok-${UUID.randomUUID()}").with(ipPostProcessor("10.50.0.10")))
            .andExpect(status().isOk())
    }

    /** MockHttpServletRequestBuilder не умеет remoteAddr — задаём через RequestPostProcessor. */
    private fun ipPostProcessor(ip: String): RequestPostProcessor =
        RequestPostProcessor { request ->
            request.remoteAddr = ip
            request
        }

    private fun registerPost(ip: String) =
        post(RateLimitFilter.REGISTER_PATH)
            .with(csrf())
            .with(ipPostProcessor(ip))
            .param("email", "rl-${UUID.randomUUID()}@example.com")
            .param("password", "supersecret1")
            .param("passwordConfirm", "supersecret1")
            .param("consent", "true")

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
