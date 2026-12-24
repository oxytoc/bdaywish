package com.birthday.app.user

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

/**
 * C1 (M1.2, ревью): HTMX-CSRF — сервер принимает МАСКИРОВАННОЕ значение из
 * `meta[name="_csrf"]` в заголовке `X-XSRF-TOKEN` (cookie XSRF-TOKEN при этом хранит RAW).
 *
 * Выделен в ОТДЕЛЬНЫЙ класс с уникальным @ActiveProfiles, потому что контекст должен
 * быть НЕЗАГРЯЗНЁННЫМ: post-processor `csrf()` (SecurityMockMvcRequestPostProcessors)
 * через reflection подменяет поле `tokenRepository` у общего синглтон-бина CsrfFilter на
 * TestCsrfTokenRepository(HttpSessionCsrfTokenRepository) — после любого csrf()-запроса
 * cookie XSRF-TOKEN в ответе БОЛЬШЕ НЕ ВЫСТАВЛЯЕТСЯ (токен живёт в сессии). Уникальный
 * профиль → отдельный cache key TestContext → собственный контекст с нетронутым
 * CookieCsrfTokenRepository. В этом классе csrf()-post-processor'ов нет — контекст чист.
 *
 * Проверяем на POST /login с НЕВЕРНЫМИ кредами: CSRF прошёл → аутентификация упала →
 * 302 /login?error. Главное — НЕ 403 (иначе CSRF-отказ, как было с raw из cookie до фикса).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("csrf-isolated")
@Testcontainers
class HtmxCsrfTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Test
    fun `csrf - HTMX scheme, masked value из meta в заголовке X-XSRF-TOKEN принимается (не 403)`() {
        // Рендерим страницу: meta[name="_csrf"] = МАСКИРОВАННОЕ значение
        // (XorCsrfTokenRequestAttributeHandler, BREACH-защита), cookie XSRF-TOKEN = RAW-токен.
        val page = mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andReturn()

        val masked = Regex("name=\"_csrf\"\\s+content=\"([^\"]+)\"")
            .find(page.response.contentAsString)
            ?.groupValues?.get(1)
        assertThat(masked).isNotBlank()
        val csrfCookie = page.response.getCookie("XSRF-TOKEN")
        assertThat(csrfCookie).isNotNull()

        // POST с маскированным значением в заголовке + raw в cookie — ровно как делает
        // скрипт HTMX в layout/base.html (правило 3 AGENTS.md). Неверные креды →
        // 302 /login?error: CSRF ПРОШЁЛ (не 403).
        mockMvc.perform(
            post("/login")
                .cookie(csrfCookie!!)
                .header("X-XSRF-TOKEN", masked!!)
                .param("username", "nobody-${UUID.randomUUID()}@example.com")
                .param("password", "wrong-password")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?error"))
    }

    @Test
    fun `csrf - raw значение из cookie в заголовке X-XSRF-TOKEN отклоняется (403)`() {
        // Негатив к позитивному тесту: cookie XSRF-TOKEN хранит RAW-токен, но в заголовок
        // нужно МАСКИРОВАННОЕ значение (XorCsrfTokenRequestAttributeHandler, BREACH-защита).
        // Raw из cookie в заголовке → CSRF-отказ 403 (правило 3 AGENTS.md). Доказывает, что
        // CSRF активен: без этого теста позитивный кейс теоретически мог бы пройти и при
        // выключенном CSRF.
        val page = mockMvc.perform(get("/login"))
            .andExpect(status().isOk())
            .andReturn()

        val csrfCookie = page.response.getCookie("XSRF-TOKEN")
        assertThat(csrfCookie).isNotNull()
        val raw = csrfCookie!!.value

        mockMvc.perform(
            post("/login")
                .cookie(csrfCookie)
                .header("X-XSRF-TOKEN", raw)
                .param("username", "nobody-${UUID.randomUUID()}@example.com")
                .param("password", "wrong-password")
        )
            .andExpect(status().isForbidden())
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}