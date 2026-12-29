package com.birthday.app.config

import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.Cookie
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.UUID

/**
 * Кастомные страницы ошибок (UI 3): ErrorController (`/error` — 404/403/429/500/generic),
 * [CustomAccessDeniedHandler] (403 + дружелюбная обработка протухшего CSRF),
 * [RateLimitFilter] (единый шаблон 429 вместо голого HTML).
 *
 * Покрываются три пути рендеринга:
 * - прямой вызов `/error` с request-атрибутом `jakarta.servlet.error.status_code` — так
 *   MockMvc эмулирует error dispatch контейнера (сам диспатч — стандартный механизм Boot);
 * - РЕАЛЬНЫЙ поток AccessDeniedException (аутентифицированный пользователь без прав);
 * - РЕАЛЬНЫЙ rate-limit (бёрст POST /register, лимит занижен @TestPropertySource).
 *
 * Форматы: HTML (браузер; Accept «any» или отсутствует) — страница в layout;
 * JSON (Accept application/json) — `{error, status, message}`; HTMX (`HX-Request: true`) —
 * фрагмент. Статусы вне списка: 5xx → шаблон 500 (фактический статус сохраняется),
 * прочие 4xx → generic-страница.
 *
 * Свой контекст (@TestPropertySource — заниженный register-лимит): состояние фильтра не
 * пересекается с другими классами; csrf()-постпроцессоры НЕ используются (контекст с
 * нетронутым CookieCsrfTokenRepository — детерминированные ветки Missing/Invalid CSRF).
 * Аутентификация — `user()`-постпроцессор (БД для аутентификации не нужна).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.register-per-minute=2",
    ],
)
class ErrorPagesTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    // ------------------------------------------------------------------
    // 404: HTML-страница в layout (аноним / аутентифицированный)
    // ------------------------------------------------------------------

    @Test
    fun `404 аноним - HTML-страница в layout, без navbar, ссылка на вход`() {
        mockMvc.perform(errorGet(404).accept(MediaType.TEXT_HTML))
            .andExpect(status().isNotFound())
            .andExpect(content().string(containsString("Страница не найдена")))
            .andExpect(content().string(containsString("<!DOCTYPE html>")))
            .andExpect(content().string(containsString("daisyui")))
            .andExpect(content().string(containsString("href=\"/login\"")))
            .andExpect(content().string(not(containsString("navbar bg-base-100"))))
    }

    @Test
    fun `404 аутентифицированный - navbar и ссылка на дашборд`() {
        mockMvc.perform(
            errorGet(404)
                .accept(MediaType.TEXT_HTML)
                .with(user("user-${UUID.randomUUID()}@example.com")),
        )
            .andExpect(status().isNotFound())
            .andExpect(content().string(containsString("navbar bg-base-100")))
            .andExpect(content().string(containsString("href=\"/dashboard\"")))
            .andExpect(content().string(containsString("На дашборд")))
    }

    // ------------------------------------------------------------------
    // 403: рендеринг по форматам + реальный поток AccessDeniedException
    // ------------------------------------------------------------------

    @Test
    fun `403 HTML - страница с понятным текстом и навигацией`() {
        mockMvc.perform(errorGet(403).accept(MediaType.TEXT_HTML))
            .andExpect(status().isForbidden())
            .andExpect(content().string(containsString("Доступ запрещён")))
            .andExpect(content().string(containsString("<!DOCTYPE html>")))
            .andExpect(content().string(containsString("href=\"/login\"")))
    }

    @Test
    fun `403 JSON - тело error-status-message без внутренних деталей`() {
        mockMvc.perform(errorGet(403).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isForbidden())
            // Полный Content-Type с charset: без явного charset реальный Tomcat отдаёт
            // ISO-8859-1 и кириллица в теле необратимо теряется (MockMvc сам подставляет
            // UTF-8 для JSON — этот ассерт единственный ловит регрессию в MockMvc).
            .andExpect(content().contentType("application/json;charset=UTF-8"))
            .andExpect(jsonPath("$.error").value("forbidden"))
            .andExpect(jsonPath("$.status").value(403))
            .andExpect(content().string(containsString("У вас нет прав")))
    }

    @Test
    fun `403 HTMX - фрагмент вместо полной страницы`() {
        mockMvc.perform(errorGet(403).header("HX-Request", "true"))
            .andExpect(status().isForbidden())
            .andExpect(content().string(containsString("alert-error")))
            .andExpect(content().string(containsString("Доступ запрещён")))
            .andExpect(content().string(not(containsString("<!DOCTYPE"))))
    }

    @Test
    fun `403 реальный поток - аутентифицированный без прав получает 403-страницу`() {
        // GET /workspaces/{id}/members: пользователя нет в БД → сервис бросает
        // AccessDeniedException → ExceptionTranslationFilter → CustomAccessDeniedHandler.
        mockMvc.perform(get("/workspaces/1/members").with(user("ghost-${UUID.randomUUID()}@example.com")))
            .andExpect(status().isForbidden())
            .andExpect(content().string(containsString("Доступ запрещён")))
            .andExpect(content().string(containsString("navbar bg-base-100")))
    }

    // ------------------------------------------------------------------
    // 429: реальный rate-limit (бёрст POST /register, лимит 2/мин)
    // ------------------------------------------------------------------

    @Test
    fun `429 HTML - третий POST register с того же IP - единый шаблон + Retry-After`() {
        val ip = "10.91.0.1"
        // Лимит 2/мин: первые два проходят фильтр (дальше их rejecting CSRF — на 429 не влияем)
        repeat(2) {
            mockMvc.perform(post("/register").with(ipProcessor(ip)))
        }
        mockMvc.perform(post("/register").with(ipProcessor(ip)).accept(MediaType.TEXT_HTML))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "60"))
            .andExpect(content().string(containsString("Слишком много запросов")))
            .andExpect(content().string(containsString("<!DOCTYPE html>")))
    }

    @Test
    fun `429 JSON - JSON-тело для JSON-клиента`() {
        val ip = "10.91.0.2"
        repeat(2) {
            mockMvc.perform(post("/register").with(ipProcessor(ip)))
        }
        mockMvc.perform(post("/register").with(ipProcessor(ip)).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "60"))
            .andExpect(content().contentType("application/json;charset=UTF-8"))
            .andExpect(jsonPath("$.error").value("too-many-requests"))
            .andExpect(jsonPath("$.status").value(429))
            .andExpect(content().string(containsString("Превышен лимит запросов")))
    }

    @Test
    fun `429 HTMX - фрагмент для HTMX-запроса`() {
        val ip = "10.91.0.3"
        repeat(2) {
            mockMvc.perform(post("/register").with(ipProcessor(ip)))
        }
        mockMvc.perform(post("/register").with(ipProcessor(ip)).header("HX-Request", "true"))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "60"))
            .andExpect(content().string(containsString("alert-error")))
            .andExpect(content().string(containsString("Слишком много запросов")))
            .andExpect(content().string(not(containsString("<!DOCTYPE"))))
    }

    // ------------------------------------------------------------------
    // 500 / 5xx / generic
    // ------------------------------------------------------------------

    @Test
    fun `500 - страница без стектрейса и деталей исключения`() {
        mockMvc.perform(
            errorGet(500)
                .requestAttr(RequestDispatcher.ERROR_EXCEPTION, RuntimeException("secret-internal-details"))
                .accept(MediaType.TEXT_HTML),
        )
            .andExpect(status().isInternalServerError())
            .andExpect(content().string(containsString("Внутренняя ошибка сервера")))
            .andExpect(content().string(not(containsString("secret-internal-details"))))
            .andExpect(content().string(not(containsString("RuntimeException"))))
            .andExpect(content().string(not(containsString("at com.birthday"))))
    }

    @Test
    fun `5xx отличный от 500 - шаблон 500, фактический статус сохраняется`() {
        mockMvc.perform(errorGet(502).accept(MediaType.TEXT_HTML))
            .andExpect(status().isBadGateway())
            .andExpect(content().string(containsString("Внутренняя ошибка сервера")))
    }

    @Test
    fun `405 вне списка - generic-страница с кодом статуса`() {
        mockMvc.perform(errorGet(405).accept(MediaType.TEXT_HTML))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(content().string(containsString("Запрос не может быть обработан")))
            .andExpect(content().string(containsString("405")))
    }

    // ------------------------------------------------------------------
    // Протухший/отсутствующий CSRF
    // ------------------------------------------------------------------

    @Test
    fun `csrf отсутствует - POST без токена - дружелюбный редирект на login`() {
        mockMvc.perform(post("/login").param("username", "x@y.z").param("password", "p"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?expired"))
    }

    @Test
    fun `csrf протух - POST с устаревшим токеном - дружелюбный редирект на login`() {
        mockMvc.perform(
            post("/login")
                .cookie(Cookie("XSRF-TOKEN", "stale-raw-token"))
                .header("X-XSRF-TOKEN", "wrong-masked-value")
                .param("username", "x@y.z")
                .param("password", "p"),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?expired"))
    }

    @Test
    fun `csrf отсутствует JSON - 403 + сообщение сессия истекла`() {
        mockMvc.perform(
            post("/login")
                .accept(MediaType.APPLICATION_JSON)
                .param("username", "x@y.z")
                .param("password", "p"),
        )
            .andExpect(status().isForbidden())
            .andExpect(content().contentType("application/json;charset=UTF-8"))
            .andExpect(jsonPath("$.error").value("session_expired"))
            .andExpect(jsonPath("$.status").value(403))
            .andExpect(content().string(containsString("Сессия истекла")))
    }

    @Test
    fun `csrf отсутствует HTMX - 403 + фрагмент сессия истекла`() {
        mockMvc.perform(
            post("/login")
                .header("HX-Request", "true")
                .param("username", "x@y.z")
                .param("password", "p"),
        )
            .andExpect(status().isForbidden())
            .andExpect(content().string(containsString("alert-error")))
            .andExpect(content().string(containsString("Сессия истекла")))
    }

    @Test
    fun `login expired - алерт на странице входа`() {
        mockMvc.perform(get("/login").param("expired", "1"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("alert alert-warning")))
            .andExpect(content().string(containsString("Сессия истекла")))
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Эмуляция error dispatch: контейнер ставит статус в request-атрибут. */
    private fun errorGet(status: Int) =
        get("/error").requestAttr(RequestDispatcher.ERROR_STATUS_CODE, status)

    /** MockHttpServletRequestBuilder не умеет remoteAddr — задаём через RequestPostProcessor. */
    private fun ipProcessor(ip: String): RequestPostProcessor =
        RequestPostProcessor { request ->
            request.remoteAddr = ip
            request
        }

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
