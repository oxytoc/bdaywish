package com.birthday.app.payment

import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.LocalDate
import java.util.UUID

/**
 * Rate-limit публичного `/pay/{token}` (PLAN.md §5 M5, §7): лимит `app.rate-limit.pay-per-minute`
 * (тут занижен до 2), ключ бакета — ТОЛЬКО IP (не IP+path): перебор РАЗНЫХ payment-токенов с
 * одного IP делит один бакет (паттерн /invite и /wish — RateLimitFilter.rateLimitKey). Лимитируются
 * GET И POST (перебор токенов идёт через GET). Превышение → 429 + Retry-After.
 *
 * Свой контекст (@TestPropertySource) — состояние фильтра не пересекается с другими тестовыми
 * классами; каждый тест со своим IP. Часы — дефолтный systemUTC-бин (окно 60с, тесты быстрые).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = ["app.rate-limit.pay-per-minute=2"])
class PayRateLimitTest {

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
    private lateinit var eventService: EventService

    @Autowired
    private lateinit var paymentService: PaymentService

    private var token: String = ""

    @BeforeEach
    fun cleanDb() {
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        token = setupContributionToken()
    }

    @Test
    fun `GET pay-страницы — третий запрос с того же IP в минуту даёт 429 + Retry-After`() {
        val ip = "10.60.0.1"

        repeat(2) {
            mockMvc.perform(get("/pay/$token").with(ipPostProcessor(ip)))
                .andExpect(status().isOk())
        }

        mockMvc.perform(get("/pay/$token").with(ipPostProcessor(ip)))
            .andExpect(status().isTooManyRequests())
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Слишком много запросов")))
            .andExpect(header().string("Retry-After", "60"))
    }

    @Test
    fun `GET и POST pay-страницы делят один бакет (ключ только IP)`() {
        val ip = "10.60.0.2"

        mockMvc.perform(get("/pay/$token").with(ipPostProcessor(ip)))
            .andExpect(status().isOk())
        mockMvc.perform(get("/pay/$token").with(ipPostProcessor(ip)))
            .andExpect(status().isOk())
        // Бакет IP|pay исчерпан GET'ами → POST «Я перевёл» тоже 429
        mockMvc.perform(post("/pay/$token").with(csrf()).with(ipPostProcessor(ip)))
            .andExpect(status().isTooManyRequests())
    }

    @Test
    fun `перебор РАЗНЫХ токенов с одного IP делит один бакет (ключ не IP+path)`() {
        val ip = "10.60.0.3"

        mockMvc.perform(get("/pay/token-aaaa").with(ipPostProcessor(ip)))
            .andExpect(status().isOk()) // невалидный токен — но лимит учитывает запрос
        mockMvc.perform(get("/pay/token-bbbb").with(ipPostProcessor(ip)))
            .andExpect(status().isOk())
        // Третий РАЗНЫЙ токен с того же IP — 429 (разные path-ключи обходили бы лимит)
        mockMvc.perform(get("/pay/token-cccc").with(ipPostProcessor(ip)))
            .andExpect(status().isTooManyRequests())
    }

    @Test
    fun `другой IP — отдельный бакет`() {
        val ipExhausted = "10.60.0.4"
        repeat(2) {
            mockMvc.perform(get("/pay/$token").with(ipPostProcessor(ipExhausted)))
                .andExpect(status().isOk())
        }
        mockMvc.perform(get("/pay/$token").with(ipPostProcessor(ipExhausted)))
            .andExpect(status().isTooManyRequests())

        // Соседний IP не затронут чужим бакетом
        mockMvc.perform(get("/pay/$token").with(ipPostProcessor("10.60.0.5")))
            .andExpect(status().isOk())
    }

    /** MockHttpServletRequestBuilder не умеет remoteAddr — задаём через RequestPostProcessor (паттерн RateLimitTest). */
    private fun ipPostProcessor(ip: String): RequestPostProcessor =
        RequestPostProcessor { request ->
            request.remoteAddr = ip
            request
        }

    /** Взнос с FUNDRAISING-события — валидный токен для GET-страницы (200 до исчерпания лимита). */
    private fun setupContributionToken(): String {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )
        val bday = workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                displayName = "Именинник"
                birthDate = LocalDate.of(1990, 6, 20)
                role = WorkspaceMemberRole.MEMBER
            }
        )
        // Плательщик — иначе взносов нет (создаются для всех КРОМЕ именинника)
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                displayName = "Плательщик"
                birthDate = LocalDate.of(1990, 7, 7)
                role = WorkspaceMemberRole.MEMBER
            }
        )
        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed)
        paymentService.createContributionsForEvent(managed)
        return contributionRepository.findByEventIdOrderByPayerMemberIdAsc(event.id!!)
            .first().paymentToken
    }

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}