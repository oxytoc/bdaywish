package com.birthday.app.legal

import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.assertj.core.api.Assertions.assertThat
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * Публичные правовые страницы (PLAN.md §5 M6 — «Политику конфиденциальности + условия
 * использования», §7 152-ФЗ, §12 РФ-хостинг): /privacy и /terms.
 *
 * - **Публичность (permitAll):** GET /privacy и /terms БЕЗ аутентификации → 200
 *   (SecurityConfig — точные матчеры, не wildcards; согласие с /register даётся ДО аккаунта).
 * - **Контент:** ключевые фрагменты политики («152-ФЗ», «персональных данных»,
 *   «черновик» — юр.дисклеймер) и условий («Условия использования», «черновик»,
 *   «платежи» — сервис платежи НЕ обрабатывает).
 * - **CSP:** заголовок `Content-Security-Policy` применяется и к правовым страницам
 *   (паттерн — SecurityHeadersTest M6b1); регрессия: в отрендеренном HTML нет
 *   inline-скриптов и inline-обработчиков (script-src без 'unsafe-inline').
 * - **UI-ссылки:** /register содержит ссылку на /privacy (рядом с чекбоксом согласия);
 *   **нижний футер (M10.6):** /login и /register — единый site-wide футер (правовые ссылки
 *   /privacy и /terms, © год · версия); мини-футеры внутри страниц удалены как дубли.
 *
 * Паттерн — как в LoginTest/SecurityHeadersTest: реальный PostgreSQL (Testcontainers),
 * MockMvc. Rate-limit на /privacy и /terms НЕ распространяется (фильтр ограничивает только
 * /register, /login, /forgot-password и токен-страницы /invite, /wish, /pay) — отдельный
 * контекст с @TestPropertySource не нужен, класс делит default-контекст.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class LegalPagesTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    /**
     * Версия из build-info (M10.6) — тот же источник, что у FooterModelAdvice
     * (META-INF/build-info.properties, ключ `build.version`).
     */
    @Value("\${build.version:0.0.0}")
    private lateinit var buildVersion: String

    @Test
    fun `privacy - публичная страница доступна без аутентификации с ключевым контентом`() {
        mockMvc.perform(get("/privacy"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Политика конфиденциальности")))
            .andExpect(content().string(containsString("152-ФЗ")))
            .andExpect(content().string(containsString("персональных данных")))
            .andExpect(content().string(containsString("черновик")))
            .andExpect(content().string(containsString("юридическая экспертиза")))
            // Локализация ПДн (ст. 18 152-ФЗ) и отсутствие трансграничной передачи.
            .andExpect(content().string(containsString("Российской Федерации")))
            .andExpect(content().string(containsString("Трансграничная передача ПДн НЕ осуществляется")))
            // Плейсхолдеры реквизитов оператора — черновик, не выдуманные данные.
            .andExpect(content().string(containsString("[УКАЗАТЬ")))
    }

    @Test
    fun `terms - публичные условия использования с ключевым контентом`() {
        mockMvc.perform(get("/terms"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Условия использования")))
            .andExpect(content().string(containsString("черновик")))
            .andExpect(content().string(containsString("юридическая экспертиза")))
            // Честный дисклеймер про платежи: сервис платежи НЕ обрабатывает.
            .andExpect(content().string(containsString("НЕ обрабатывает платежи")))
            .andExpect(content().string(containsString("Российской Федерации")))
            .andExpect(content().string(containsString("[УКАЗАТЬ")))
    }

    @Test
    fun `csp - заголовок Content-Security-Policy применяется к правовым страницам`() {
        for (path in listOf("/privacy", "/terms")) {
            mockMvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", containsString("script-src 'self'")))
                .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")))
                .andExpect(header().string("Content-Security-Policy", containsString("form-action 'self'")))
        }
    }

    @Test
    fun `csp-регрессия - в HTML правовых страниц нет inline-скриптов и inline-обработчиков`() {
        for (path in listOf("/privacy", "/terms")) {
            val html = mockMvc.perform(get(path))
                .andExpect(status().isOk())
                .andReturn().response.contentAsString

            // HTML-комментарии инертны — вырезаем, чтобы проверки смотрели на реальные теги.
            val markup = html.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

            // Inline-скрипт = тег без src-атрибута; script-src без 'unsafe-inline' его бы заблокировал.
            assertThat(Regex("""<script\b(?![^>]*\bsrc=)[^>]*>""").findAll(markup).toList())
                .describedAs("inline-скрипты в HTML $path не допускаются (CSP script-src без 'unsafe-inline')")
                .isEmpty()
            assertThat(Regex("""\bon[a-z]+=""").containsMatchIn(markup))
                .describedAs("inline-обработчики в HTML $path не допускаются (CSP script-src без 'unsafe-inline')")
                .isFalse()
        }
    }

    @Test
    fun `register - страница содержит ссылку на политику конфиденциальности рядом с согласием`() {
        mockMvc.perform(get("/register"))
            .andExpect(status().isOk())
            // Ссылка на /privacy (target=_blank) — согласие даётся ДО создания аккаунта.
            .andExpect(content().string(containsString("""href="/privacy" target="_blank"""")))
            .andExpect(content().string(containsString("политике конфиденциальности")))
    }

    @Test
    fun `login и register - нижний футер со ссылками на правовые документы, годом и версией`() {
        // Guard (MINOR-2 ревью): версия реально пришла из build-info, а не дефолтная
        // заглушка — иначе ассенты ниже тавтологичны (обе стороны читают один ключ)
        assertThat(buildVersion).isNotEqualTo("0.0.0")
        for (path in listOf("/login", "/register")) {
            mockMvc.perform(get(path))
                .andExpect(status().isOk())
                // Правовые ссылки — из site-wide футера (shared/footer.html, M10.6)
                .andExpect(content().string(containsString("""<a class="link" href="/privacy">Политика конфиденциальности</a>""")))
                .andExpect(content().string(containsString("""<a class="link" href="/terms">Условия использования</a>""")))
                // © текущий год + версия сборки (build-info) — маркеры site-wide футера
                .andExpect(content().string(containsString("© ${java.time.Year.now().value} Birthday App")))
                .andExpect(content().string(containsString("v$buildVersion")))
                // Дубли удалены: старого мини-футера (внутрь страницы) больше нет
                .andExpect(content().string(not(containsString("Мини-футер"))))
        }
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
