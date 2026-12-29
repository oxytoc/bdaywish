package com.birthday.app.user

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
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
 *
 * Покрытые HTMX-потоки (паттерн «POST на URL из отрендеренного hx-post»): /wish/{token}
 * (M3) и публичный /pay/{token} (M5, MINOR-7 ревью M5: извлечение hx-post → masked-CSRF →
 * 200 + статус SENT в БД).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("csrf-isolated")
@Testcontainers
class HtmxCsrfTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var contributionRepository: ContributionRepository

    @Autowired
    private lateinit var paymentService: PaymentService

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
        // скрипт HTMX в layouts/base.html (правило 3 AGENTS.md). Неверные креды →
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
    fun `csrf - raw значение из cookie в заголовке X-XSRF-TOKEN отклоняется (редирект на login)`() {
        // Негатив к позитивному тесту: cookie XSRF-TOKEN хранит RAW-токен, но в заголовок
        // нужно МАСКИРОВАННОЕ значение (XorCsrfTokenRequestAttributeHandler, BREACH-защита).
        // Raw из cookie в заголовке → CSRF-отказ. Доказывает, что CSRF активен: без этого
        // теста позитивный кейс теоретически мог бы пройти и при выключенном CSRF.
        // Формат отказа — дружелюбный редирект на /login?expired (CustomAccessDeniedHandler:
        // HTML-запрос без Accept → browser-ветка; раньше был голый 403).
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
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/login?expired"))
    }

    @Test
    fun `csrf - HTMX scheme для публичной вишлист-формы wish принимается (не 403)`() {
        // Публичная HTMX-форма /wish/{token} (PLAN §5 M3): GET рендерит meta[name="_csrf"]
        // (МАСКИРОВАННОЕ) + cookie XSRF-TOKEN (RAW); скрипт layouts/base.html шлёт masked
        // значение в X-XSRF-TOKEN — ровно как здесь вручную.
        val workspace = newWorkspaceRaw()
        val member = newMemberRaw(workspace.id!!)
        val event = newWishOpenEventRaw(workspace.id!!, member.id!!)

        val page = mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andReturn()

        val masked = Regex("name=\"_csrf\"\\s+content=\"([^\"]+)\"")
            .find(page.response.contentAsString)
            ?.groupValues?.get(1)
        assertThat(masked).isNotBlank()
        val csrfCookie = page.response.getCookie("XSRF-TOKEN")
        assertThat(csrfCookie).isNotNull()

        // POST с маскированным значением в заголовке + raw в cookie (схема HTMX из base.html).
        // Валидный вишлист → 200 + success-фрагмент (НЕ 403: CSRF прошёл).
        mockMvc.perform(
            post("/wish/${event.magicToken}")
                .cookie(csrfCookie!!)
                .header("X-XSRF-TOKEN", masked!!)
                .param("wishType", "GIFT")
                .param("wishText", "Книга")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
    }

    @Test
    fun `HTMX flow wish - POST РОВНО на URL из отрендеренного hx-post сохраняет вишлист (регрессия — th-префикс)`() {
        // Регрессия (баг M3): hx-post БЕЗ th:-префикса не вычисляется Thymeleaf и попадает
        // в HTML литералом (@{/wish/{token}(token=${token})}) — HTMX в живом браузере постит
        // на строку-литерал → 404, вишлист не сохраняется. Здесь ровно то, что делает браузер:
        // извлекаем значение атрибута hx-post из ОТРЕНДЕРЕННОЙ страницы и постим на него.
        // Контекст класса чист (CookieCsrfTokenRepository) — cookie XSRF-TOKEN выдаётся.
        val workspace = newWorkspaceRaw()
        val member = newMemberRaw(workspace.id!!)
        val event = newWishOpenEventRaw(workspace.id!!, member.id!!)

        val page = mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andReturn()

        // URL из отрендеренного атрибута hx-post — именно на него HTMX отправит форму.
        // Regex заякорен на hx-target (следующий атрибут той же формы): если в layouts/base-шаблон
        // когда-нибудь попадёт комментарий или другой hx-post="..." раньше формы, regex не схватит его.
        // При старом баге здесь был бы литерал выражения → ассерт ниже падает сразу.
        val hxPostUrl = Regex("hx-post=\"([^\"]+)\"\\s+hx-target")
            .find(page.response.contentAsString)
            ?.groupValues?.get(1)
        assertThat(hxPostUrl).isEqualTo("/wish/${event.magicToken}")

        val masked = Regex("name=\"_csrf\"\\s+content=\"([^\"]+)\"")
            .find(page.response.contentAsString)
            ?.groupValues?.get(1)
        assertThat(masked).isNotBlank()
        val csrfCookie = page.response.getCookie("XSRF-TOKEN")
        assertThat(csrfCookie).isNotNull()

        // POST на ИЗВЛЕЧЁННЫЙ URL (не захардкоженный): masked-CSRF заголовок + cookie —
        // схема скрипта layouts/base.html (правило 3 AGENTS.md). Валидный вишлист →
        // 200 + success-фрагмент (при старом баге — 404 на URL-литерале).
        mockMvc.perform(
            post(hxPostUrl!!)
                .cookie(csrfCookie!!)
                .header("X-XSRF-TOKEN", masked!!)
                .param("wishType", "GIFT")
                .param("wishText", "тест")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(saved.wishText).isEqualTo("тест")
    }

    @Test
    fun `HTMX flow pay - POST на извлечённый hx-post URL с masked-CSRF переводит взнос в SENT (MINOR-7)`() {
        // Публичная HTMX-форма /pay/{token} (PLAN §5 M5, §6 сценарий 3, §13.10): GET рендерит
        // meta[name="_csrf"] (МАСКИРОВАННОЕ) + cookie XSRF-TOKEN (RAW) + форму «Я перевёл».
        // Контекст класса чист (CookieCsrfTokenRepository) — cookie выдаётся. Rate-limit /pay:
        // бакет IP|pay (10/мин) — GET+POST этого теста = 2 хита, вписываются в дефолт.
        val workspace = newWorkspaceRaw()
        val bday = newMemberRaw(workspace.id!!)
        val payer = newMemberRaw(workspace.id!!, "Плательщик")
        val event = newFundraisingEventRaw(workspace.id!!, bday.id!!)
        paymentService.createContributionsForEvent(event)
        val contribution = contributionRepository.findByEventIdAndPayerMemberId(event.id!!, payer.id!!)!!

        val page = mockMvc.perform(get("/pay/${contribution.paymentToken}"))
            .andExpect(status().isOk())
            .andReturn()

        // URL из отрендеренного атрибута hx-post — именно на него HTMX отправит форму.
        // Regex заякорен на hx-target (следующий атрибут той же формы) — паттерн wish-теста
        // выше (регрессия th-префикса M3).
        val hxPostUrl = Regex("hx-post=\"([^\"]+)\"\\s+hx-target")
            .find(page.response.contentAsString)
            ?.groupValues?.get(1)
        assertThat(hxPostUrl).isEqualTo("/pay/${contribution.paymentToken}")

        val masked = Regex("name=\"_csrf\"\\s+content=\"([^\"]+)\"")
            .find(page.response.contentAsString)
            ?.groupValues?.get(1)
        assertThat(masked).isNotBlank()
        val csrfCookie = page.response.getCookie("XSRF-TOKEN")
        assertThat(csrfCookie).isNotNull()

        // POST на ИЗВЛЕЧЁННЫЙ URL: masked-CSRF заголовок + raw cookie — схема скрипта
        // layouts/base.html (правило 3 AGENTS.md). PENDING → 200 + success-фрагмент (НЕ 403).
        mockMvc.perform(
            post(hxPostUrl!!)
                .cookie(csrfCookie!!)
                .header("X-XSRF-TOKEN", masked!!)
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Перевод отмечен")))

        // Статус взноса в БД — SENT (§13.10)
        assertThat(contributionRepository.findByPaymentToken(contribution.paymentToken)!!.status)
            .isEqualTo(PaymentStatus.SENT)
    }

    private fun newWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "CSRF Team ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun newMemberRaw(workspaceId: Long, displayName: String = "Именинник"): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                birthDate = LocalDate.of(1990, 5, 15)
            }
        )

    private fun newWishOpenEventRaw(workspaceId: Long, birthdayMemberId: Long): BirthdayEvent =
        birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                this.workspaceId = workspaceId
                this.birthdayMemberId = birthdayMemberId
                status = BirthdayEventStatus.WISH_REQUESTED
                eventDate = LocalDate.of(2026, 5, 15)
                magicToken = "wish-${UUID.randomUUID()}"
                magicTokenExpiresAt = Instant.now().plusSeconds(86_400)
            }
        )

    private fun newFundraisingEventRaw(workspaceId: Long, birthdayMemberId: Long): BirthdayEvent =
        birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                this.workspaceId = workspaceId
                this.birthdayMemberId = birthdayMemberId
                status = BirthdayEventStatus.FUNDRAISING
                eventDate = LocalDate.of(2026, 6, 20)
                magicToken = "wish-${UUID.randomUUID()}"
                magicTokenExpiresAt = Instant.now().plusSeconds(86_400)
            }
        )

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}