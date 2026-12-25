package com.birthday.app.payment

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.payment.model.Contribution
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты публичной страницы взноса `/pay/{payment_token}` (PLAN.md §5 M5,
 * §6 сценарий 3, решение §13.10): GET рендерит имя именинника, дату, сумму, ЭФФЕКТИВНЫЕ
 * реквизиты и статус СВОЕГО взноса; POST «Я перевёл» PENDING → SENT (+sent_at), повторный POST
 * идемпотентен (без изменения sent_at); CONFIRMED — «уже подтверждено», кнопки нет; невалидный
 * токен → «Ссылка недействительна»; **anti-spoiler для /pay** — на странице НЕТ статусов других
 * плательщиков, treasurer-личных данных и настроек workspace; override реквизитов сбора
 * (custom_payment_details) имеет приоритет над реквизитами workspace.
 *
 * Паттерн — как WishFormTest (публичные формы): реальный PostgreSQL (Testcontainers), MockMvc
 * БЕЗ логина; rate-limit приподнят @TestPropertySource (механика лимита /pay — отдельный
 * PayRateLimitTest). Взносы создаются через [PaymentService.createContributionsForEvent].
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.pay-per-minute=1000",
    ],
)
class PayPageTest {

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

    @BeforeEach
    fun cleanDb() {
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // GET: рендер страницы
    // ------------------------------------------------------------------

    @Test
    fun `GET валидный токен — сумма, реквизиты, имя именинника, статус PENDING, anti-spoiler (нет чужих данных)`() {
        val setup = setupCollection()
        // Второй плательщик уже подтверждён — его статус/имя НЕ должны появиться на странице первого
        val other = contributionFor(setup.event.id!!, setup.payer2.id!!)
        other.status = PaymentStatus.CONFIRMED
        contributionRepository.saveAndFlush(other)

        val result = mockMvc.perform(get("/pay/${setup.contribution.paymentToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Имя Именинника"))) // чей ДР
            .andExpect(content().string(containsString("2026-06-20"))) // дата
            .andExpect(content().string(containsString("500"))) // сумма
            .andExpect(content().string(containsString("СБП"))) // способ (метка)
            .andExpect(content().string(containsString(setup.ws.paymentAccount!!))) // реквизиты плательщику — НАМЕРЕННО
            .andExpect(content().string(containsString(setup.ws.paymentBankName!!)))
            .andExpect(content().string(containsString("Ожидает перевода"))) // статус PENDING
            .andExpect(content().string(containsString("Я перевёл"))) // кнопка активна
            // anti-spoiler: нет имени второго плательщика, treasurer'а и названия workspace
            .andExpect(content().string(not(containsString(setup.payer2.displayName))))
            .andExpect(content().string(not(containsString(setup.treasurer.displayName))))
            .andExpect(content().string(not(containsString(setup.ws.name))))
            // в модели — только данные этого плательщика (PayPageData структурно)
            .andExpect(model().attributeExists("data", "token"))
            .andExpect(model().attributeDoesNotExist("contributions", "treasurer", "workspace", "workspaceName"))
            .andReturn()

        val data = result.modelAndView!!.model["data"] as com.birthday.app.payment.dto.PayPageData
        org.assertj.core.api.Assertions.assertThat(data.status).isEqualTo(PaymentStatus.PENDING)
        org.assertj.core.api.Assertions.assertThat(data.canMarkSent).isTrue()
    }

    @Test
    fun `GET — эффективные реквизиты — override custom_payment_details приоритетнее реквизитов workspace`() {
        val setup = setupCollection()
        val managed = birthdayEventRepository.findById(setup.event.id!!).orElseThrow()
        managed.customPaymentDetails = mapOf(
            "method" to "CARD",
            "account" to "4321 87**",
            "bank" to "Личный банк",
        )
        birthdayEventRepository.saveAndFlush(managed)

        mockMvc.perform(get("/pay/${setup.contribution.paymentToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Карта")))
            .andExpect(content().string(containsString("4321 87**")))
            .andExpect(content().string(containsString("Личный банк")))
            .andExpect(content().string(not(containsString(setup.ws.paymentAccount!!)))) // workspace вытеснён
    }

    @Test
    fun `GET невалидный токен — «Ссылка недействительна» (без уточнений)`() {
        mockMvc.perform(get("/pay/invalid-token-xyz"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна")))
            .andExpect(model().attributeExists("error"))
    }

    // ------------------------------------------------------------------
    // Регрессия дубля контента (баг M5): хвостовое определение th:fragment="content"
    // после </html> рендерилось ДОПОЛНИТЕЛЬНО к инстансу из хоста th:replace — два
    // id="pay-content" (невалидный HTML, дубль h1); HTMX заменял только первую копию.
    // Фрагмент-див жив ВНУТРЬ <main> — на странице он РОВНО один.
    // ------------------------------------------------------------------

    @Test
    fun `GET валидный токен — id=pay-content и h1 РОВНО ОДИН раз в HTML (регрессия дубля фрагмента)`() {
        val setup = setupCollection()
        val html = mockMvc.perform(get("/pay/${setup.contribution.paymentToken}"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        org.assertj.core.api.Assertions.assertThat(countOccurrences(html, "id=\"pay-content\"")).isEqualTo(1)
        org.assertj.core.api.Assertions.assertThat(countOccurrences(html, "<h1")).isEqualTo(1)
    }

    @Test
    fun `GET невалидный токен — id=pay-content РОВНО ОДИН раз (ошибка токена, регрессия дубля)`() {
        val html = mockMvc.perform(get("/pay/invalid-token-xyz"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        org.assertj.core.api.Assertions.assertThat(countOccurrences(html, "id=\"pay-content\"")).isEqualTo(1)
    }

    // ------------------------------------------------------------------
    // POST «Я перевёл»: PENDING → SENT, идемпотентность, CONFIRMED
    // ------------------------------------------------------------------

    @Test
    fun `POST PENDING → SENT + sent_at, повторный POST — без изменения статуса и sent_at`() {
        val setup = setupCollection()
        val token = setup.contribution.paymentToken

        mockMvc.perform(post("/pay/$token").with(csrf()))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Перевод отмечен")))

        val afterFirst = contributionRepository.findByPaymentToken(token)!!
        org.assertj.core.api.Assertions.assertThat(afterFirst.status).isEqualTo(PaymentStatus.SENT)
        org.assertj.core.api.Assertions.assertThat(afterFirst.sentAt).isNotNull()

        // Повторный POST (гонка/двойной клик) — идемпотентный no-op: статус и sent_at НЕ меняются
        val sentAtFirst = afterFirst.sentAt
        mockMvc.perform(post("/pay/$token").with(csrf()))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Вы уже отметили перевод ранее")))

        val afterSecond = contributionRepository.findByPaymentToken(token)!!
        org.assertj.core.api.Assertions.assertThat(afterSecond.status).isEqualTo(PaymentStatus.SENT)
        org.assertj.core.api.Assertions.assertThat(afterSecond.sentAt).isEqualTo(sentAtFirst)
    }

    @Test
    fun `POST на CONFIRMED — «уже подтверждено», treasurer не отменяет через pay-страницу, кнопки нет`() {
        val setup = setupCollection()
        val token = setup.contribution.paymentToken
        val managed = contributionRepository.findByPaymentToken(token)!!
        managed.status = PaymentStatus.CONFIRMED
        managed.confirmedAt = Instant.now()
        contributionRepository.saveAndFlush(managed)

        // GET: статус CONFIRMED, формы сабмита НЕТ (одноразовость токена, §13.10) —
        // проверяем отсутствие hx-post-формы (кнопка «Я перевёл» рендерится только для PENDING)
        mockMvc.perform(get("/pay/$token"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Подтверждено")))
            .andExpect(content().string(not(containsString("hx-post="))))

        // POST: «уже подтверждено», статус не меняется
        mockMvc.perform(post("/pay/$token").with(csrf()))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Взнос уже подтверждён")))
        org.assertj.core.api.Assertions.assertThat(
            contributionRepository.findByPaymentToken(token)!!.status,
        ).isEqualTo(PaymentStatus.CONFIRMED)
    }

    @Test
    fun `POST на SENT — статус-сообщение, sent_at не перезаписывается`() {
        val setup = setupCollection()
        val token = setup.contribution.paymentToken
        val firstSentAt = Instant.parse("2026-06-16T10:00:00Z")
        val managed = contributionRepository.findByPaymentToken(token)!!
        managed.status = PaymentStatus.SENT
        managed.sentAt = firstSentAt
        contributionRepository.saveAndFlush(managed)

        mockMvc.perform(post("/pay/$token").with(csrf()))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Вы уже отметили перевод ранее")))

        val after = contributionRepository.findByPaymentToken(token)!!
        org.assertj.core.api.Assertions.assertThat(after.status).isEqualTo(PaymentStatus.SENT)
        org.assertj.core.api.Assertions.assertThat(after.sentAt).isEqualTo(firstSentAt) // не перезаписан
    }

    @Test
    fun `POST невалидный токен — «Ссылка недействительна», взносы не созданы и не изменены`() {
        mockMvc.perform(post("/pay/no-such-token").with(csrf()))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна")))
        org.assertj.core.api.Assertions.assertThat(contributionRepository.count()).isZero()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private class CollectionSetup(
        val ws: Workspace,
        val bday: WorkspaceMember,
        val treasurer: WorkspaceMember,
        val payer1: WorkspaceMember,
        val payer2: WorkspaceMember,
        val event: BirthdayEvent,
        val contribution: Contribution,
    )

    /** Workspace + именинник (ДР 2026-06-20) + treasurer + 2 плательщика; событие FUNDRAISING + взносы. */
    private fun setupCollection(): CollectionSetup {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                paymentAccount = "+7 900 123-45-67"
                paymentBankName = "Банк команды"
                timezone = "Europe/Moscow"
            }
        )
        val bday = newMember(ws.id!!, "Имя Именинника", LocalDate.of(1990, 6, 20))
        val treasurer = newMember(ws.id!!, "Имя Казначея", LocalDate.of(1990, 1, 1))
        ws.defaultTreasurerMemberId = treasurer.id
        workspaceRepository.saveAndFlush(ws)
        val payer1 = newMember(ws.id!!, "Плательщик первый", LocalDate.of(1990, 2, 2))
        val payer2 = newMember(ws.id!!, "Плательщик второй", LocalDate.of(1990, 3, 3))

        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed)

        paymentService.createContributionsForEvent(managed)
        // Взнос payer1 (первый в порядке payer_member_id) — «свой» для тестов страницы
        val contribution = contributionRepository.findByEventIdAndPayerMemberId(event.id!!, payer1.id!!)!!
        return CollectionSetup(ws, bday, treasurer, payer1, payer2, event, contribution)
    }

    private fun newMember(workspaceId: Long, displayName: String, birthDate: LocalDate): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                this.birthDate = birthDate
                role = WorkspaceMemberRole.MEMBER
                email = "member-${UUID.randomUUID().toString().take(8)}@example.com"
            }
        )

    private fun contributionFor(eventId: Long, payerId: Long): Contribution =
        contributionRepository.findByEventIdAndPayerMemberId(eventId, payerId)!!

    /** Число вхождений литеральной подстроки в HTML (для проверок «РОВНО один раз»). */
    private fun countOccurrences(html: String, needle: String): Int = html.split(needle).size - 1

    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}