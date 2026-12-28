package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.scheduler.BirthdayCron
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.FundraisingTrigger
import com.birthday.app.birthday.service.FundraisingTriggerResult
import com.birthday.app.config.MutableClock
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Интеграционные тесты M7.2 (PLAN.md §5, §13.21) — **событийный запуск сбора**:
 * «переход WISH_* → FUNDRAISING + взносы + outbox FUNDRAISING_START» выполняется сразу при
 * сохранении вишлиста / назначении treasurer'а, БЕЗ ожидания крона (крон — страховка).
 *
 * Сценарии:
 * - вишлист в окне сбора + treasurer назначен → FUNDRAISING + взносы + outbox СРАЗУ;
 * - вишлист без treasurer'а → WISH_RECEIVED; после assignTreasurer → старт сразу;
 * - вне окна сбора → не стартует (ждёт крона; когда окно наступит — стартует cron);
 * - updateEventSettings с назначением treasurer'а в окне → старт сразу;
 * - updateEventSettings со снятием treasurer'а → триггер no-op, WISH_RECEIVED сохраняется;
 * - повторный [FundraisingTrigger.tryStartForEvent] → без дублей взносов/outbox
 *   (идемпотентность: гейт статуса + уникаты V6/V7).
 *
 * Часы — @Primary [MutableClock] (паттерн EventLifecycleTest); cron дёргается вручную
 * через [BirthdayCron.run] (app.scheduler.enabled=false в тестах).
 */
@SpringBootTest
@Testcontainers
class FundraisingTriggerTest {

    @Autowired private lateinit var cron: BirthdayCron
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var fundraisingTrigger: FundraisingTrigger
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var contributionRepository: ContributionRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var clock: MutableClock

    @TestConfiguration
    class Config {
        @Bean @Primary fun fundraisingTriggerClock(): MutableClock = MutableClock(BASE_INSTANT)
    }

    @BeforeEach
    fun cleanDb() {
        clock.setTo(BASE_INSTANT)
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Событийный старт: вишлист в окне + treasurer → сразу FUNDRAISING
    // ------------------------------------------------------------------

    @Test
    fun `вишлист в окне сбора + treasurer назначен → FUNDRAISING + взносы + outbox сразу (без крона)`() {
        val s = setup()
        // Treasurer назначен ВНЕ окна (1 июня, daysUntil=19 > startFundraisingDaysBefore=7) —
        // старт НЕ случается (событие дождётся окна).
        setClockMoscow(LOCAL_TODAY.minusDays(14), hour = 10) // 2026-06-01
        eventService.assignTreasurer(s.wsId, s.eventId, s.adminUserId, s.treasurerId)
        setStatus(s.eventId, BirthdayEventStatus.WISH_REQUESTED)
        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).isEmpty()

        // Окно наступило (15 июня, daysUntil=5 ≤ 7): сохранение вишлиста → НЕМЕДЛЕННЫЙ старт.
        setClockMoscow(LOCAL_TODAY, hour = 10) // 2026-06-15
        eventService.saveWish(reload(s.eventId).magicToken, WishType.MONEY, null)

        val event = reload(s.eventId)
        assertThat(event.status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(event.wishType).isEqualTo(WishType.MONEY)

        // Взносы — всем членам КРОМЕ именинника (anti-spoiler, §7): admin + treasurer + плательщик.
        val contributions = contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)
        assertThat(contributions).hasSize(3)
        assertThat(contributions.map { it.payerMemberId })
            .containsExactlyInAnyOrder(s.adminMemberId, s.treasurerId, s.payerId)
        assertThat(contributions).allMatch { it.status == PaymentStatus.PENDING }
        assertThat(contributions).allMatch { it.amount == DEFAULT_AMOUNT }
        assertThat(contributions).allMatch { it.paymentToken?.isNotBlank() == true }

        // Outbox: FUNDRAISING_START каждому плательщику (remind_no=0), в той же транзакции.
        val starts = startNotifications(s.eventId)
        assertThat(starts).hasSize(3)
        assertThat(starts.map { it.memberId })
            .containsExactlyInAnyOrder(s.adminMemberId, s.treasurerId, s.payerId)
        assertThat(starts).allMatch { it.remindNo == 0 }
        // Крон НЕ запускался — напоминаний о неоплате нет (старт событийный).
        assertThat(reminders(s.eventId)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Вишлист без treasurer'а → WISH_RECEIVED; после назначения → старт сразу
    // ------------------------------------------------------------------

    @Test
    fun `вишлист без treasurer → остаётся WISH_RECEIVED, после assignTreasurer → старт сразу`() {
        val s = setup()
        setClockMoscow(LOCAL_TODAY, hour = 10) // окно уже наступило (daysUntil=5 ≤ 7)
        setStatus(s.eventId, BirthdayEventStatus.WISH_REQUESTED)

        // Вишлист без treasurer'а (§4.4) — остаётся WISH_RECEIVED, сбор НЕ стартует.
        eventService.saveWish(reload(s.eventId).magicToken, WishType.GIFT, "Хочу книгу")
        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(reload(s.eventId).wishType).isEqualTo(WishType.GIFT) // WISH_RECEIVED — wishType сохраняется
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).isEmpty()
        assertThat(startNotifications(s.eventId)).isEmpty()

        // Назначение treasurer'а в окне → старт СРАЗУ (M7.2, §13.21), без крона.
        eventService.assignTreasurer(s.wsId, s.eventId, s.adminUserId, s.treasurerId)
        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).hasSize(3)
        assertThat(startNotifications(s.eventId)).hasSize(3)
        assertThat(reminders(s.eventId)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Вне окна → не стартует; ждёт крона (когда окно наступит — cron стартует)
    // ------------------------------------------------------------------

    @Test
    fun `вне окна сбора → не стартует (остаётся WISH_RECEIVED, ждёт крона)`() {
        val s = setup()
        // 1 июня: daysUntil=19 > startFundraisingDaysBefore=7 — окно ещё не наступило.
        setClockMoscow(LOCAL_TODAY.minusDays(14), hour = 10) // 2026-06-01
        eventService.assignTreasurer(s.wsId, s.eventId, s.adminUserId, s.treasurerId)
        setStatus(s.eventId, BirthdayEventStatus.WISH_REQUESTED)

        // Вишлист вне окна — WISH_RECEIVED, сбор НЕ стартует (ни взносов, ни outbox).
        eventService.saveWish(reload(s.eventId).magicToken, WishType.MONEY, null)
        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).isEmpty()
        assertThat(startNotifications(s.eventId)).isEmpty()

        // Регрессия крон-пути (M7.2 п.«крон — страховка»): когда окно наступит, cron стартует сбор.
        setClockMoscow(LOCAL_TODAY, hour = 10) // 2026-06-15 — окно наступило
        cron.run()
        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).hasSize(3)
        assertThat(startNotifications(s.eventId)).hasSize(3)
    }

    // ------------------------------------------------------------------
    // updateEventSettings — назначение treasurer'а в окне → старт сразу
    // ------------------------------------------------------------------

    @Test
    fun `updateEventSettings — назначение treasurer'а в окне сбора → старт сразу`() {
        val s = setup()
        setClockMoscow(LOCAL_TODAY, hour = 10) // окно наступило (daysUntil=5 ≤ 7)
        setStatus(s.eventId, BirthdayEventStatus.WISH_REQUESTED)

        eventService.updateEventSettings(s.wsId, s.eventId, s.adminUserId, s.treasurerId, null)

        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).hasSize(3)
        assertThat(startNotifications(s.eventId)).hasSize(3)
    }

    // ------------------------------------------------------------------
    // Снятие treasurer'а — событийный триггер остаётся no-op
    // ------------------------------------------------------------------

    @Test
    fun `updateEventSettings — снятие treasurer'а в окне → статус и данные сбора не меняются`() {
        val s = setup()
        // Событие уже получило вишлист и treasurer'а; назначаем treasurer'а вне окна, затем
        // переводим событие в ожидаемом тестом состоянии WISH_RECEIVED и открываем окно.
        setClockMoscow(LOCAL_TODAY.minusDays(14), hour = 10)
        eventService.assignTreasurer(s.wsId, s.eventId, s.adminUserId, s.treasurerId)
        setStatus(s.eventId, BirthdayEventStatus.WISH_RECEIVED)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        eventService.updateEventSettings(s.wsId, s.eventId, s.adminUserId, null, null)

        val event = reload(s.eventId)
        assertThat(event.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(event.treasurerMemberId).isNull()
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId)).isEmpty()
        assertThat(startNotifications(s.eventId)).isEmpty()
    }

    // ------------------------------------------------------------------
    // Идемпотентность: повторный tryStartForEvent — без дублей взносов/outbox
    // ------------------------------------------------------------------

    @Test
    fun `повторный tryStartForEvent → без дублей взносов и outbox (идемпотентность)`() {
        val s = setup()
        setClockMoscow(LOCAL_TODAY.minusDays(14), hour = 10) // treasurer вне окна
        eventService.assignTreasurer(s.wsId, s.eventId, s.adminUserId, s.treasurerId)
        setStatus(s.eventId, BirthdayEventStatus.WISH_REQUESTED)

        // Старт событийный (вишлист в окне) — взносы + outbox созданы.
        setClockMoscow(LOCAL_TODAY, hour = 10)
        eventService.saveWish(reload(s.eventId).magicToken, WishType.MONEY, null)
        assertThat(reload(s.eventId).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        val contributionsBefore = contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId).size
        val startsBefore = startNotifications(s.eventId).size
        assertThat(contributionsBefore).isEqualTo(3)
        assertThat(startsBefore).isEqualTo(3)

        // Повторный вызов триггера — статус уже FUNDRAISING → no-op (гейт статуса + уникаты V6/V7).
        val result = fundraisingTrigger.tryStartForEvent(
            reload(s.eventId),
            workspaceRepository.findById(s.wsId).orElseThrow(),
        )
        assertThat(result).isEqualTo(FundraisingTriggerResult.SKIPPED_WRONG_STATUS)
        assertThat(contributionRepository.findByEventIdOrderByPayerMemberIdAsc(s.eventId))
            .hasSize(contributionsBefore)
        assertThat(startNotifications(s.eventId)).hasSize(startsBefore)
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн EventLifecycleTest)
    // ------------------------------------------------------------------

    private class Setup(
        val wsId: Long,
        val eventId: Long,
        val adminUserId: Long,
        val adminMemberId: Long,
        val birthdayMemberId: Long,
        val treasurerId: Long,
        val payerId: Long,
    )

    /**
     * Workspace (TZ Europe/Moscow; defaults: askWishDaysBefore=21, startFundraisingDaysBefore=7,
     * defaultAmount=500, defaultTreasurerMemberId=null → treasurer события = null) + ADMIN-member
     * (acting для assignTreasurer/updateEventSettings) + именинник (ДР 20 июня → событие 2026-06-20)
     * + treasurer + плательщик. Событие — UPCOMING.
     */
    private fun setup(): Setup {
        val ws = createWorkspace()
        val adminUser = createUser()
        val adminMember = createMember(ws.id!!, month = 3, day = 3, userId = adminUser.id, role = WorkspaceMemberRole.ADMIN)
        val birthdayMember = createMember(ws.id!!, month = 6, day = 20)
        val treasurer = createMember(ws.id!!, month = 12, day = 20)
        val payer = createMember(ws.id!!, month = 8, day = 8)
        val event = eventService.createEventInternal(ws.id!!, birthdayMember.id!!, 2026)
        // TTL magic_token сверяется saveWish с РЕАЛЬНЫМ Instant.now() (не с инжектным clock):
        // продлеваем, чтобы тест был детерминирован независимо от даты прогона (паттерн WishFormTest).
        // Оконная логика (daysUntil) использует eventDate + MutableClock и на этот сдвиг не влияет.
        val managed = reload(event.id!!)
        managed.magicTokenExpiresAt = Instant.now().plusSeconds(86_400)
        birthdayEventRepository.saveAndFlush(managed)
        return Setup(
            wsId = ws.id!!,
            eventId = event.id!!,
            adminUserId = adminUser.id!!,
            adminMemberId = adminMember.id!!,
            birthdayMemberId = birthdayMember.id!!,
            treasurerId = treasurer.id!!,
            payerId = payer.id!!,
        )
    }

    private fun setClockMoscow(localDate: LocalDate, hour: Int) {
        val zdt = localDate.atTime(hour, 0).atZone(ZoneId.of("Europe/Moscow"))
        clock.setTo(zdt.toInstant())
    }

    private fun setStatus(eventId: Long, status: BirthdayEventStatus) {
        val e = reload(eventId)
        e.status = status
        birthdayEventRepository.saveAndFlush(e)
    }

    private fun startNotifications(eventId: Long) =
        notificationLogRepository.findAll().filter {
            it.eventId == eventId && it.type == NotificationType.FUNDRAISING_START
        }

    private fun reminders(eventId: Long) =
        notificationLogRepository.findAll().filter {
            it.eventId == eventId && it.type == NotificationType.PAYMENT_REMINDER
        }

    private fun createWorkspace(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )

    private fun createMember(
        workspaceId: Long,
        month: Int,
        day: Int,
        userId: Long? = null,
        role: WorkspaceMemberRole = WorkspaceMemberRole.MEMBER,
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                displayName = "Член $month.$day"
                birthDate = LocalDate.of(1990, month, day)
                this.role = role
                email = "member-$month$day-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun createUser(): User =
        userRepository.saveAndFlush(
            User().apply {
                email = "admin-${UUID.randomUUID().toString().take(8)}@example.com"
                passwordHash = "bcrypt-hash"
                emailVerified = true
                consentGivenAt = Instant.now()
            }
        )

    private fun reload(eventId: Long): BirthdayEvent =
        birthdayEventRepository.findById(eventId).orElseThrow()

    companion object {
        val BASE_INSTANT: Instant = Instant.parse("2026-06-15T07:00:00Z") // 10:00 MSK
        val LOCAL_TODAY: LocalDate = LocalDate.of(2026, 6, 15)
        const val DEFAULT_AMOUNT = 500 // workspace default (Workspace.defaultAmount)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
