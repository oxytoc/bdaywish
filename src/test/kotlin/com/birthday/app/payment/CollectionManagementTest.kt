package com.birthday.app.payment

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.ConfirmResult
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты таблицы сбора и прав (PLAN.md §5 M5, §6 сценарий 3, решение §13.7,
 * audit §13.11): подтверждение SENT → CONFIRMED (+confirmed_at, confirmed_by_member_id) —
 * treasurer ЭТОГО события или ADMIN workspace; MEMBER и treasurer ДРУГОГО события → 403;
 * чужой workspace → 403; повторный confirm — no-op с сообщением; PENDING — ошибка.
 * Изменение суммы: ADMIN и treasurer меняют; MEMBER → 403; сумма ≤ 0 — валидация;
 * audit updated_at. Таблица сбора видна treasurer'у и ADMIN'у; MEMBER → 403.
 *
 * Ревью M5 (MINOR): **anti-spoiler (b)** — залогиненный именинник (даже ADMIN) не видит
 * взносы своего АКТИВНОГО события (403 на list/confirm/amount; COMPLETED — видно);
 * **lost-update** — confirm/сумма пишутся точечными conditional UPDATE'ами
 * (confirmIfSent/updateAmount): параллельная правка суммы не откатывается подтверждением,
 * не-SENT статусы дают результат-сообщение без мутаций.
 *
 * «ADMIN команды» = роль ADMIN в конкретном workspace (§13.7). Паттерн — как BirthdayEventFlowTest:
 * реальный PostgreSQL, MockMvc, логин через POST /login → серверная сессия.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class CollectionManagementTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var contributionRepository: ContributionRepository

    @Autowired
    private lateinit var eventService: EventService

    @Autowired
    private lateinit var paymentService: PaymentService

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Подтверждение: права + audit (§13.7, §13.11)
    // ------------------------------------------------------------------

    @Test
    fun `confirm — treasurer события переводит SENT → CONFIRMED + confirmed_at + confirmed_by_member_id`() {
        val s = setupCollection()
        markSent(s, s.payer)

        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(s.treasurerSession).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl(collectionsPath(s)))
            .andExpect(flash().attribute("collectionSuccess", "Взнос подтверждён"))

        val c = contributionRepository.findById(s.payerContribution.id!!).orElseThrow()
        assertThat(c.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(c.confirmedAt).isNotNull()
        assertThat(c.confirmedByMemberId).isEqualTo(s.treasurerMember.id) // кто подтвердил (§13.11)
    }

    @Test
    fun `confirm — ADMIN workspace тоже может подтверждать`() {
        val s = setupCollection()
        markSent(s, s.payer)

        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(s.adminSession).with(csrf())
        )
            .andExpect(status().is3xxRedirection())

        val c = contributionRepository.findById(s.payerContribution.id!!).orElseThrow()
        assertThat(c.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(c.confirmedByMemberId).isEqualTo(s.adminMember.id)
    }

    @Test
    fun `confirm — MEMBER → 403, статус не меняется`() {
        val s = setupCollection()
        markSent(s, s.payer)

        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(s.memberSession).with(csrf())
        )
            .andExpect(status().isForbidden())

        assertThat(contributionRepository.findById(s.payerContribution.id!!).orElseThrow().status)
            .isEqualTo(PaymentStatus.SENT)
    }

    @Test
    fun `confirm — treasurer ДРУГОГО события → 403 (права привязаны к сбору)`() {
        val s = setupCollection()
        markSent(s, s.payer)
        // Второе событие в том же workspace со своим treasurer'ом (другой member)
        val treasurer2User = createUser()
        val treasurer2 = newMember(s.ws.id!!, "Treasurer Два", LocalDate.of(1990, 4, 4), userId = treasurer2User.id)
        val bday2 = newMember(s.ws.id!!, "Именинник Два", LocalDate.of(1990, 5, 5))
        val event2 = eventService.createEventInternal(s.ws.id!!, bday2.id!!, 2026)
        val managed2 = birthdayEventRepository.findById(event2.id!!).orElseThrow()
        managed2.treasurerMemberId = treasurer2.id
        managed2.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed2)
        val session2 = login(treasurer2User.email)

        // treasurer2 подтверждает взнос СОБЫТИЯ 1 (он treasurer только события 2) → 403
        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(session2).with(csrf())
        )
            .andExpect(status().isForbidden())
        assertThat(contributionRepository.findById(s.payerContribution.id!!).orElseThrow().status)
            .isEqualTo(PaymentStatus.SENT)
    }

    @Test
    fun `confirm — повторный confirm на CONFIRMED → no-op с сообщением, audit не перезаписывается`() {
        val s = setupCollection()
        markSent(s, s.payer)

        // Первый confirm (treasurer)
        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(s.treasurerSession).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
        val first = contributionRepository.findById(s.payerContribution.id!!).orElseThrow()
        val firstConfirmedAt = first.confirmedAt
        val firstConfirmedBy = first.confirmedByMemberId

        // Повторный confirm ДРУГИМ менеджером (ADMIN) — no-op: статус/audit НЕ перезаписываются
        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(s.adminSession).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(flash().attribute("collectionSuccess", "Взнос уже подтверждён ранее"))

        val after = contributionRepository.findById(s.payerContribution.id!!).orElseThrow()
        assertThat(after.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(after.confirmedAt).isEqualTo(firstConfirmedAt)
        assertThat(after.confirmedByMemberId).isEqualTo(firstConfirmedBy)
    }

    @Test
    fun `confirm — PENDING (платёж не отмечен) → сообщение об ошибке, статус не меняется`() {
        val s = setupCollection()
        // Взнос остаётся PENDING

        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(s.treasurerSession).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(flash().attribute("collectionError", "Нельзя подтвердить: коллега ещё не отметил перевод"))

        assertThat(contributionRepository.findById(s.payerContribution.id!!).orElseThrow().status)
            .isEqualTo(PaymentStatus.PENDING)
    }

    @Test
    fun `confirm — пользователь чужого workspace → 403 (изоляция)`() {
        val s = setupCollection()
        markSent(s, s.payer)
        val outsiderUser = createUser()
        val outsiderSession = login(outsiderUser.email) // не member wsA

        mockMvc.perform(
            post(confirmPath(s, s.payerContribution.id!!)).session(outsiderSession).with(csrf())
        )
            .andExpect(status().isForbidden())
        assertThat(contributionRepository.findById(s.payerContribution.id!!).orElseThrow().status)
            .isEqualTo(PaymentStatus.SENT)
    }

    // ------------------------------------------------------------------
    // Сумма взноса (§13.7)
    // ------------------------------------------------------------------

    @Test
    fun `amount — ADMIN и treasurer события меняют сумму, audit updated_at проставляется`() {
        val s = setupCollection()
        val contributionId = s.payerContribution.id!!
        val before = contributionRepository.findById(contributionId).orElseThrow()
        val updatedAtBefore = before.updatedAt

        // ADMIN меняет
        mockMvc.perform(
            post(amountPath(s, contributionId)).session(s.adminSession).with(csrf())
                .param("amount", "700")
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(flash().attribute("collectionSuccess", "Сумма взноса изменена"))
        val afterAdmin = contributionRepository.findById(contributionId).orElseThrow()
        assertThat(afterAdmin.amount).isEqualTo(700)
        assertThat(afterAdmin.updatedAt).isNotNull() // audit §13.11
        if (updatedAtBefore != null) assertThat(afterAdmin.updatedAt).isAfterOrEqualTo(updatedAtBefore)

        // treasurer ЭТОГО события меняет
        mockMvc.perform(
            post(amountPath(s, contributionId)).session(s.treasurerSession).with(csrf())
                .param("amount", "800")
        )
            .andExpect(status().is3xxRedirection())
        assertThat(contributionRepository.findById(contributionId).orElseThrow().amount).isEqualTo(800)
    }

    @Test
    fun `amount — MEMBER → 403, сумма не меняется`() {
        val s = setupCollection()
        val contributionId = s.payerContribution.id!!

        mockMvc.perform(
            post(amountPath(s, contributionId)).session(s.memberSession).with(csrf())
                .param("amount", "999")
        )
            .andExpect(status().isForbidden())

        assertThat(contributionRepository.findById(contributionId).orElseThrow().amount).isEqualTo(s.ws.defaultAmount)
    }

    @Test
    fun `amount — treasurer ДРУГОГО события → 403`() {
        val s = setupCollection()
        val treasurer2User = createUser()
        val treasurer2 = newMember(s.ws.id!!, "Treasurer Два", LocalDate.of(1990, 4, 4), userId = treasurer2User.id)
        val session2 = login(treasurer2User.email)

        mockMvc.perform(
            post(amountPath(s, s.payerContribution.id!!)).session(session2).with(csrf())
                .param("amount", "999")
        )
            .andExpect(status().isForbidden())
        assertThat(contributionRepository.findById(s.payerContribution.id!!).orElseThrow().amount)
            .isEqualTo(s.ws.defaultAmount)
    }

    @Test
    fun `amount — сумма меньше либо равна нулю → валидация (UI-сообщение + сервисный require)`() {
        val s = setupCollection()
        val contributionId = s.payerContribution.id!!

        // UI: amount=0 → перерисовка таблицы с сообщением (сумма не изменена)
        mockMvc.perform(
            post(amountPath(s, contributionId)).session(s.adminSession).with(csrf())
                .param("amount", "0")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Некорректная сумма взноса")))
        assertThat(contributionRepository.findById(contributionId).orElseThrow().amount).isEqualTo(s.ws.defaultAmount)

        // Сервисный уровень (прямой вызов мимо формы): IllegalArgumentException
        assertThatExceptionOfType(IllegalArgumentException::class.java)
            .isThrownBy { paymentService.changeAmount(s.ws.id!!, s.event.id!!, contributionId, s.adminUserId, 0) }
        assertThatExceptionOfType(IllegalArgumentException::class.java)
            .isThrownBy { paymentService.changeAmount(s.ws.id!!, s.event.id!!, contributionId, s.adminUserId, -5) }
    }

    // ------------------------------------------------------------------
    // Таблица сбора: доступ (§13.7)
    // ------------------------------------------------------------------

    @Test
    fun `collections — страница видна treasurer'у события и ADMIN'у, MEMBER и чужой workspace → 403`() {
        val s = setupCollection()

        // treasurer — видит таблицу (имена плательщиков, суммы, статусы)
        mockMvc.perform(get(collectionsPath(s)).session(s.treasurerSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(s.payer.displayName)))
            .andExpect(content().string(containsString("Сбор средств")))

        // ADMIN — видит
        mockMvc.perform(get(collectionsPath(s)).session(s.adminSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(s.payer.displayName)))

        // MEMBER — 403
        mockMvc.perform(get(collectionsPath(s)).session(s.memberSession))
            .andExpect(status().isForbidden())

        // Пользователь чужого workspace — 403
        val outsiderUser = createUser()
        mockMvc.perform(get(collectionsPath(s)).session(login(outsiderUser.email)))
            .andExpect(status().isForbidden())
    }

    @Test
    fun `collections — залогиненный именинник ADMIN → 403 на взносы своего АКТИВНОГО события (list, confirm, amount), COMPLETED видно (MINOR-1)`() {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )
        val adminUser = createUser()
        val adminBday = newMember(
            ws.id!!, "Админ-именинник", LocalDate.of(1990, 1, 10),
            userId = adminUser.id, role = WorkspaceMemberRole.ADMIN,
        )
        val payerUser = createUser()
        val payer = newMember(ws.id!!, "Плательщик", LocalDate.of(1990, 6, 10), userId = payerUser.id)
        // ADMIN сам является именинником события (FUNDRAISING + взносы)
        val event = eventService.createEventInternal(ws.id!!, adminBday.id!!, 2026)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed)
        paymentService.createContributionsForEvent(managed)
        val contributionId = contributionRepository.findByEventIdAndPayerMemberId(event.id!!, payer.id!!)!!.id!!
        val adminSession = login(adminUser.email)
        val path = "/workspaces/${ws.id}/events/${event.id}/collections"

        // Активное событие: прямой URL → 403 даже для ADMIN (anti-spoiler (b), MINOR-1:
        // иначе sequential id обошёл бы 403 detail-страницы через таблицу сбора)
        mockMvc.perform(get(path).session(adminSession))
            .andExpect(status().isForbidden())
        mockMvc.perform(post("$path/$contributionId/confirm").session(adminSession).with(csrf()))
            .andExpect(status().isForbidden())
        mockMvc.perform(post("$path/$contributionId/amount").session(adminSession).with(csrf()).param("amount", "700"))
            .andExpect(status().isForbidden())

        // COMPLETED — видно (anti-spoiler не спойлерит завершённое — решение M3)
        val completed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        completed.status = BirthdayEventStatus.COMPLETED
        birthdayEventRepository.saveAndFlush(completed)
        mockMvc.perform(get(path).session(adminSession))
            .andExpect(status().isOk())
    }

    // ------------------------------------------------------------------
    // Гонки мутаций менеджеров: точечные conditional UPDATE (MINOR-2)
    // ------------------------------------------------------------------

    @Test
    fun `confirm — после конкурентной правки суммы НЕ откатывает amount (lost-update регрессия, MINOR-2)`() {
        val s = setupCollection()
        markSent(s, s.payer)
        val contributionId = s.payerContribution.id!!

        // «Конкурентная» правка суммы (отдельная транзакция менеджера) — точечный UPDATE amount;
        // confirm обязан писать ТОЧКУ, а не всю строку из устаревшего чтения Hibernate
        contributionRepository.updateAmount(contributionId, 700, Instant.now())

        mockMvc.perform(
            post(confirmPath(s, contributionId)).session(s.treasurerSession).with(csrf())
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(flash().attribute("collectionSuccess", "Взнос подтверждён"))

        // Прочитать заново: amount НЕ откачен (был 500), audit подтверждения проставлен
        val after = contributionRepository.findById(contributionId).orElseThrow()
        assertThat(after.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(after.amount).isEqualTo(700)
        assertThat(after.confirmedAt).isNotNull()
        assertThat(after.confirmedByMemberId).isEqualTo(s.treasurerMember.id)
        assertThat(after.sentAt).isNotNull() // audit «Я перевёл» сохранён
    }

    @Test
    fun `confirm — не-SENT (PENDING или CONFIRMED) → результат-сообщение, статус и audit не меняются (MINOR-2)`() {
        val s = setupCollection()
        val contributionId = s.payerContribution.id!!

        // PENDING → NOT_SENT_YET (прямой вызов сервиса); статус не меняется
        assertThat(
            paymentService.confirmContribution(s.ws.id!!, s.event.id!!, contributionId, s.adminUserId),
        ).isEqualTo(ConfirmResult.NOT_SENT_YET)
        assertThat(contributionRepository.findById(contributionId).orElseThrow().status)
            .isEqualTo(PaymentStatus.PENDING)

        // SENT → CONFIRMED (точечный conditional UPDATE confirmIfSent)
        markSent(s, s.payer)
        assertThat(
            paymentService.confirmContribution(s.ws.id!!, s.event.id!!, contributionId, s.adminUserId),
        ).isEqualTo(ConfirmResult.CONFIRMED)
        val firstConfirmedAt = contributionRepository.findById(contributionId).orElseThrow().confirmedAt

        // Повторный confirm → ALREADY_CONFIRMED, audit не перезаписывается
        assertThat(
            paymentService.confirmContribution(s.ws.id!!, s.event.id!!, contributionId, s.adminUserId),
        ).isEqualTo(ConfirmResult.ALREADY_CONFIRMED)
        val after = contributionRepository.findById(contributionId).orElseThrow()
        assertThat(after.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(after.confirmedAt).isEqualTo(firstConfirmedAt)
    }

    @Test
    fun `confirmIfSent и updateAmount — точечные UPDATE пишут только целевые колонки (механизм, MINOR-2)`() {
        val s = setupCollection()
        markSent(s, s.payer)
        val contributionId = s.payerContribution.id!!
        val before = contributionRepository.findById(contributionId).orElseThrow()

        // confirmIfSent на SENT → 1; amount/sent_at/payment_token НЕ тронуты
        assertThat(contributionRepository.confirmIfSent(contributionId, s.treasurerMember.id!!, Instant.now()))
            .isEqualTo(1)
        val afterConfirm = contributionRepository.findById(contributionId).orElseThrow()
        assertThat(afterConfirm.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(afterConfirm.amount).isEqualTo(before.amount)
        assertThat(afterConfirm.sentAt).isEqualTo(before.sentAt)
        assertThat(afterConfirm.paymentToken).isEqualTo(before.paymentToken)
        assertThat(afterConfirm.confirmedAt).isNotNull()
        assertThat(afterConfirm.confirmedByMemberId).isEqualTo(s.treasurerMember.id)

        // 0 на не-SENT: повторный confirm (CONFIRMED) и PENDING-взнос — статусы не меняются
        assertThat(contributionRepository.confirmIfSent(contributionId, s.adminMember.id!!, Instant.now())).isZero()
        val pending = contributionRepository.findByEventIdAndPayerMemberId(s.event.id!!, s.treasurerMember.id!!)!!
        assertThat(contributionRepository.confirmIfSent(pending.id!!, s.adminMember.id!!, Instant.now())).isZero()
        assertThat(contributionRepository.findById(pending.id!!).orElseThrow().status)
            .isEqualTo(PaymentStatus.PENDING)

        // updateAmount → amount + updated_at; status/audit НЕ тронуты
        assertThat(contributionRepository.updateAmount(contributionId, 650, Instant.now())).isEqualTo(1)
        val afterAmount = contributionRepository.findById(contributionId).orElseThrow()
        assertThat(afterAmount.amount).isEqualTo(650)
        assertThat(afterAmount.updatedAt).isNotNull() // проставляется явно (native UPDATE)
        assertThat(afterAmount.status).isEqualTo(PaymentStatus.CONFIRMED)
        assertThat(afterAmount.confirmedAt).isEqualTo(afterConfirm.confirmedAt)
        assertThat(afterAmount.confirmedByMemberId).isEqualTo(afterConfirm.confirmedByMemberId)
        assertThat(afterAmount.sentAt).isEqualTo(before.sentAt)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val event: BirthdayEvent,
        val payer: WorkspaceMember,
        val payerContribution: com.birthday.app.payment.model.Contribution,
        val treasurerMember: WorkspaceMember,
        val adminMember: WorkspaceMember,
        val adminUserId: Long,
        val adminSession: MockHttpSession,
        val treasurerSession: MockHttpSession,
        val memberSession: MockHttpSession,
    )

    /**
     * Workspace + ADMIN-member (user) + treasurer-member (user) + MEMBER-payer (user) + именинник;
     * событие FUNDRAISING (treasurer из workspace-defaults); взносы созданы (PENDING).
     */
    private fun setupCollection(): Setup {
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
        val adminUser = createUser()
        val adminMember = newMember(ws.id!!, "Админ команды", LocalDate.of(1990, 1, 10), userId = adminUser.id, role = WorkspaceMemberRole.ADMIN)
        val treasurerUser = createUser()
        val treasurerMember = newMember(ws.id!!, "Тreasurer Сбора", LocalDate.of(1990, 2, 10), userId = treasurerUser.id)
        val memberUser = createUser()
        val member = newMember(ws.id!!, "Рядовой коллега", LocalDate.of(1990, 3, 10), userId = memberUser.id)
        val payer = newMember(ws.id!!, "Плательщик взноса", LocalDate.of(1990, 6, 10))
        val bday = newMember(ws.id!!, "Именинник", LocalDate.of(1990, 6, 20))
        ws.defaultTreasurerMemberId = treasurerMember.id
        workspaceRepository.saveAndFlush(ws)

        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(managed)
        paymentService.createContributionsForEvent(managed)
        val payerContribution = contributionRepository.findByEventIdAndPayerMemberId(event.id!!, payer.id!!)!!

        return Setup(
            ws = ws,
            event = event,
            payer = payer,
            payerContribution = payerContribution,
            treasurerMember = treasurerMember,
            adminMember = adminMember,
            adminUserId = adminUser.id!!,
            adminSession = login(adminUser.email),
            treasurerSession = login(treasurerUser.email),
            memberSession = login(memberUser.email),
        )
    }

    private fun markSent(s: Setup, payerMember: WorkspaceMember) {
        val contribution = contributionRepository.findByEventIdAndPayerMemberId(s.event.id!!, payerMember.id!!)!!
        val result = paymentService.markSent(contribution.paymentToken)
        assertThat(result).isEqualTo(com.birthday.app.payment.service.MarkSentResult.MARKED)
    }

    private fun collectionsPath(s: Setup) = "/workspaces/${s.ws.id}/events/${s.event.id}/collections"

    private fun confirmPath(s: Setup, contributionId: Long) =
        "/workspaces/${s.ws.id}/events/${s.event.id}/collections/$contributionId/confirm"

    private fun amountPath(s: Setup, contributionId: Long) =
        "/workspaces/${s.ws.id}/events/${s.event.id}/collections/$contributionId/amount"

    private fun createUser(email: String? = null): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email ?: "user-${UUID.randomUUID().toString().take(8)}@example.com"
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
            }
        )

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

    private fun newMember(
        workspaceId: Long,
        displayName: String,
        birthDate: LocalDate,
        userId: Long? = null,
        role: WorkspaceMemberRole = WorkspaceMemberRole.MEMBER,
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                this.displayName = displayName
                this.birthDate = birthDate
                this.role = role
                email = "member-${UUID.randomUUID().toString().take(8)}@example.com"
            }
        )

    companion object {
        const val PASSWORD = "password123"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}