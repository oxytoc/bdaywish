package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.hamcrest.Matchers.containsString
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Rate-limit публичного self-service-перевыпуска вишлист-ссылки `POST /wish/{token}/request-new`
 * (PLAN.md §5 M7.3, §13.15): эндпоинт попадает в СУЩЕСТВУЮЩИЙ бакет `/wish/`
 * ([com.birthday.app.config.RateLimitFilter.isWishPath] — префикс, ключ только IP): отдельные
 * лимиты не вводятся. Лимит занижен до 2/мин @TestPropertySource (паттерн RateLimitTest —
 * свой контекст, состояние фильтра не пересекается с другими классами); часы фильтра —
 * дефолтный systemUTC (бёрст укладывается в окно без управляемых часов).
 *
 * Каждый тест работает со своим IP (бакукеты независимы).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.wish-per-minute=2",
    ],
)
class WishRequestNewRateLimitTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var eventService: EventService

    @BeforeEach
    fun cleanDb() {
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    @Test
    fun `request-new - burst сверх лимита wish даёт 429, ключ по IP (существующий бакет, отдельные лимиты не нужны)`() {
        val ip = "10.80.0.1"
        val token = setupConsumedToken()
        val request = { ip: String ->
            post("/wish/$token/request-new").with(csrf()).with(ipPostProcessor(ip))
        }

        // Лимит 2/мин: первые два POST проходят фильтр (200 — успех/отказ контроллера,
        // фильтр их уже засчитал)
        mockMvc.perform(request(ip))
            .andExpect(status().isOk())
        mockMvc.perform(request(ip))
            .andExpect(status().isOk())

        // Третий — 429 + простая страница + Retry-After (фильтр ДО контроллера/CSRF/БД)
        mockMvc.perform(request(ip))
            .andExpect(status().isTooManyRequests())
            .andExpect(content().string(containsString("Слишком много запросов")))
            .andExpect(header().string("Retry-After", "60"))

        // Соседний IP не затронут (ключ — только IP)
        mockMvc.perform(request("10.80.0.2"))
            .andExpect(status().isOk())
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Погашенный токен: WISH_REQUESTED → saveWish (без treasurer'а) → WISH_RECEIVED + consumed. */
    private fun setupConsumedToken(): String {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        val bday = workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                displayName = "Именинник"
                birthDate = LocalDate.of(1990, 5, 15)
                email = "bday-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )
        val event = birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                workspaceId = ws.id
                birthdayMemberId = bday.id
                status = BirthdayEventStatus.WISH_REQUESTED
                eventDate = LocalDate.now().plusDays(1)
                magicToken = "wish-${UUID.randomUUID()}"
                magicTokenExpiresAt = Instant.now().plusSeconds(86_400)
            }
        )
        eventService.saveWish(event.magicToken, WishType.MONEY, null)
        return birthdayEventRepository.findById(event.id!!).orElseThrow().magicToken
    }

    /** MockHttpServletRequestBuilder не умеет remoteAddr — задаём через RequestPostProcessor. */
    private fun ipPostProcessor(ip: String): RequestPostProcessor =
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
