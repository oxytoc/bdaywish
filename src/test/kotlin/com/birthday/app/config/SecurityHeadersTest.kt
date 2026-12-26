package com.birthday.app.config

import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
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
import java.time.Instant
import java.util.UUID

/**
 * Frontend-безопасность M6b1 (PLAN.md §5 M6/§7): CSP-заголовок, SRI CDN-ресурсов,
 * статические js-скрипты.
 *
 * - **CSP:** заголовок `Content-Security-Policy` (SecurityConfig headers, app-level —
 *   тестуемо MockMvc, не Caddy) присутствует на публичной (/login) и аутентифицированной
 *   (/dashboard) страницах и содержит ключевые директивы (script-src 'self',
 *   frame-ancestors 'none', style-src с 'unsafe-inline' для Play CDN и т.д.).
 * - **SRI:** у link[daisyui] и script[htmx] (cdn.jsdelivr.net — отдаёт ACAO *) атрибут
 *   `integrity` непустой, начинается с "sha384-", есть `crossorigin="anonymous"`.
 *   Для script[Tailwind — versioned URL /3.4.17] — ОБРАТНЫЙ guard: `integrity` и
 *   `crossorigin` ОТСУТСТВУЮТ (cdn.tailwindcss.com не отдаёт ACAO; браузер требует
 *   CORS-режим для проверки SRI кросс-доменного скрипта — любая SRI-конфигурация
 *   блокируется; см. примечания M6b1 в PLAN.md).
 * - **Регрессия CSP:** в отрендеренном HTML нет inline-`<script>` (script-src без
 *   'unsafe-inline' их заблокировал бы) — csrf-скрипт и confirm вынесены в static/js.
 * - **Статик:** GET /js/csrf-htmx.js и /js/confirm-forms.js → 200.
 *
 * Паттерн — как в LoginTest/WorkspaceFlowTest: реальный PostgreSQL (Testcontainers),
 * логин через POST /login → серверная сессия. Rate-limit приподнят @TestPropertySource —
 * класс получает ОТДЕЛЬНЫЙ контекст (счётчики фильтра и csrf()-post-processor не
 * пересекаются с другими классами; см. KDoc HtmxCsrfTest про изоляцию контекста).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
        "app.rate-limit.forgot-password-per-minute=1000",
    ],
)
class SecurityHeadersTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        userRepository.deleteAll()
    }

    @Test
    fun `csp - заголовок на публичной странице login содержит ключевые директивы`() {
        mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", containsString("script-src 'self'")))
            .andExpect(header().string("Content-Security-Policy", containsString("https://cdn.tailwindcss.com")))
            .andExpect(header().string("Content-Security-Policy", containsString("https://cdn.jsdelivr.net")))
            .andExpect(header().string("Content-Security-Policy", containsString("style-src 'self' 'unsafe-inline'")))
            .andExpect(header().string("Content-Security-Policy", containsString("img-src 'self' data:")))
            .andExpect(header().string("Content-Security-Policy", containsString("font-src 'self' data:")))
            .andExpect(header().string("Content-Security-Policy", containsString("connect-src 'self'")))
            .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")))
            .andExpect(header().string("Content-Security-Policy", containsString("base-uri 'self'")))
            .andExpect(header().string("Content-Security-Policy", containsString("form-action 'self'")))
            .andExpect(header().string("Content-Security-Policy", containsString("object-src 'none'")))
    }

    @Test
    fun `csp - заголовок на аутентифицированной странице dashboard`() {
        val email = "csp-dash-${UUID.randomUUID()}@example.com"
        createUser(email)
        val session = login(email)

        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", containsString("script-src 'self'")))
            .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")))
            .andExpect(header().string("Content-Security-Policy", containsString("form-action 'self'")))
    }

    @Test
    fun `csp-регрессия - в отрендеренном HTML нет inline-скриптов и есть static js (M6b1)`() {
        val html = mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        // HTML-комментарии инертны (браузер/CSP их не исполняет) — вырезаем, чтобы проверки
        // смотрели только на реальные теги/атрибуты (в комментариях layout упоминаются
        // <script>/onsubmit как текст).
        val markup = html.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

        // Inline-скрипт = тег без src-атрибута; script-src без 'unsafe-inline' его бы заблокировал.
        // Скрипты M6b1 подключены через th:src (рендерится как src="/js/...").
        assertThat(Regex("""<script\b(?![^>]*\bsrc=)[^>]*>""").findAll(markup).toList())
            .describedAs("inline-скрипты в HTML не допускается (CSP script-src без 'unsafe-inline')")
            .isEmpty()
        assertThat(markup).contains("""<script src="/js/csrf-htmx.js">""")
        assertThat(markup).contains("""<script src="/js/confirm-forms.js">""")
        // Inline-обработчики (onsubmit и т.п.) заменены на data-confirm (confirm-forms.js).
        assertThat(Regex("""\bon[a-z]+=""").containsMatchIn(markup))
            .describedAs("inline-обработчики в HTML не допускаются (CSP script-src без 'unsafe-inline')")
            .isFalse()
    }

    @Test
    fun `sri - daisyui link и htmx script имеют integrity sha384 и crossorigin anonymous`() {
        val html = mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        // DaisyUI (link stylesheet) — jsdelivr отдаёт ACAO *, SRI работает в браузере
        val daisyTag = Regex("""<link\b[^>]*daisyui[^>]*>""").find(html)?.value
        assertThat(daisyTag).isNotNull()
        assertThatSri(daisyTag!!)

        // HTMX (script) — jsdelivr, ACAO * → SRI работает
        val htmxTag = Regex("""<script\b[^>]*htmx\.org[^>]*>""").find(html)?.value
        assertThat(htmxTag).isNotNull()
        assertThatSri(htmxTag!!)
    }

    @Test
    fun `sri-guard - tailwind подключён БЕЗ integrity и crossorigin (CDN без ACAO, SRI недостижим)`() {
        val html = mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        val tailwindTag = Regex("""<script\b[^>]*cdn\.tailwindcss\.com[^>]*>""").find(html)?.value
        assertThat(tailwindTag).isNotNull()
        // Пиннинг версии как митигация вместо SRI (bare-URL 302-редиректит на /3.4.17).
        assertThat(attribute(tailwindTag!!, "src")).contains("cdn.tailwindcss.com/3.4.17")

        // Guard: возвращение integrity/crossorigin СЛОМАЕТ загрузку скрипта. cdn.tailwindcss.com
        // не отдаёт Access-Control-Allow-Origin, а браузер требует CORS-режим для проверки SRI
        // кросс-доменного скрипта (проверено в браузере, обе конфигурации блокируются):
        // integrity+crossorigin → «blocked by CORS policy: No 'Access-Control-Allow-Origin'
        // header»; integrity без crossorigin → «resource requires the request to be CORS
        // enabled» → скрипт не исполняется, Tailwind-утилиты не применяются.
        // SRI для Play CDN недостижим; долг — сборка Tailwind на билде (PLAN.md, прим. M6b1).
        // Substring-проверка (а не regex по атрибуту): ловит и bare-атрибут без значения.
        assertThat(tailwindTag).doesNotContain("integrity")
        assertThat(tailwindTag).doesNotContain("crossorigin")
    }

    @Test
    fun `static - js-скрипты M6b1 отдаются (csrf-htmx, confirm-forms)`() {
        mockMvc.perform(get("/js/csrf-htmx.js"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("X-XSRF-TOKEN")))

        mockMvc.perform(get("/js/confirm-forms.js"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("data-confirm")))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Атрибут значения из HTML-тега (первое вхождение). */
    private fun attribute(tag: String, name: String): String? =
        Regex("""\b$name="([^"]*)"""").find(tag)?.groupValues?.get(1)

    /** SRI-контракт: integrity непустой, начинается с "sha384-", crossorigin="anonymous". */
    private fun assertThatSri(tag: String) {
        val integrity = attribute(tag, "integrity")
        assertThat(integrity).isNotNull()
        assertThat(integrity).startsWith("sha384-")
        assertThat(integrity).hasSizeGreaterThan("sha384-".length)
        assertThat(attribute(tag, "crossorigin")).isEqualTo("anonymous")
    }

    private fun createUser(email: String) {
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                consentGivenAt = Instant.now()
                emailVerified = false
            }
        )
    }

    private fun login(email: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf())
                .param("username", email)
                .param("password", PASSWORD)
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/dashboard"))
            .andReturn()
        return result.request.getSession(false) as MockHttpSession
    }

    companion object {

        private const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
