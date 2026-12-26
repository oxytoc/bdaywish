package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.scheduler.BirthdayCron
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.InvalidEventTransitionException
import com.birthday.app.config.MutableClock
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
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
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.security.access.AccessDeniedException
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/**
 * Интеграционные тесты жизненного цикла события (PLAN.md §5 M6, §13.2): после `event_date`
 * событие → COMPLETED (любой статус, идемпотентно); автосоздание события СЛЕДУЮЩЕГО года
 * (UPCOMING) kroном; anti-spoiler — COMPLETED видно имениннику (активные скрыты);
 * напоминания о сборах прекращаются для COMPLETED.
 *
 * Часы — @Primary [MutableClock] (паттерн BirthdayCronTest); триггеры @Scheduled выключены
 * (app.scheduler.enabled=false) — cron дёргается вручную через [BirthdayCron.run].
 */
@SpringBootTest
@Testcontainers
class EventLifecycleTest {

    @Autowired private lateinit var cron: BirthdayCron
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var paymentService: PaymentService
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var contributionRepository: ContributionRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var clock: MutableClock

    @TestConfiguration
    class Config {
        @Bean @Primary fun lifecycleClock(): MutableClock = MutableClock(BASE_INSTANT)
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
    // completeEventInternal — переходы и идемпотентность
    // ------------------------------------------------------------------

    @Test
    fun `completeEventInternal — COMPLETED из любого статуса и идемпотентен`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 6, day = 20)
        // Одно событие на год (уникат member+year) — статус перебираем на нём же
        val event = createEvent(ws.id!!, member.id!!, 2026)

        for (status in listOf(
            BirthdayEventStatus.UPCOMING,
            BirthdayEventStatus.WISH_REQUESTED,
            BirthdayEventStatus.WISH_RECEIVED,
            BirthdayEventStatus.FUNDRAISING,
        )) {
            val e = reload(event.id!!)
            e.status = status
            birthdayEventRepository.saveAndFlush(e)

            val completed = eventService.completeEventInternal(event.id!!, ws.id!!)
            assertThat(completed.status).isEqualTo(BirthdayEventStatus.COMPLETED)
            // Повторный вызов — no-op (идемпотентность: cron мог отработать событие дважды)
            assertThat(eventService.completeEventInternal(event.id!!, ws.id!!).status)
                .isEqualTo(BirthdayEventStatus.COMPLETED)
        }
    }

    @Test
    fun `completeEventInternal — чужое событие в workspace → AccessDenied (изоляция)` () {
        val ws1 = createWorkspace()
        val ws2 = createWorkspace()
        val member1 = createMember(ws1.id!!, month = 6, day = 20)
        val member2 = createMember(ws2.id!!, month = 7, day = 7)
        val event = createEvent(ws1.id!!, member1.id!!, 2026)

        assertThatThrownBy { eventService.completeEventInternal(event.id!!, ws2.id!!) }
            .isInstanceOf(AccessDeniedException::class.java)
        // Событие ws1 не тронуто переходом в чужой workspace
        assertThat(reload(event.id!!).status).isEqualTo(BirthdayEventStatus.UPCOMING)
        assertThat(member2.id).isNotNull()
    }

    // ------------------------------------------------------------------
    // Cron: прошедшее событие → COMPLETED + событие следующего года
    // ------------------------------------------------------------------

    @Test
    fun `cron — event_date прошёл → COMPLETED, и автосоздано событие следующего года (UPCOMING)`() {
        val ws = createWorkspace()
        // ДР 15 июня; «сегодня» 16 июня → event_date (2026-06-15) прошёл
        val member = createMember(ws.id!!, month = 6, day = 15)
        val pastEvent = createEvent(ws.id!!, member.id!!, 2026) // 2026-06-15
        pastEvent.status = BirthdayEventStatus.FUNDRAISING // не дошедший до конца сбор — тоже закрывается
        birthdayEventRepository.saveAndFlush(pastEvent)

        setClockMoscow(LOCAL_TODAY.plusDays(1), hour = 10) // 2026-06-16
        cron.run()

        // Прошедшее событие завершено
        assertThat(reload(pastEvent.id!!).status).isEqualTo(BirthdayEventStatus.COMPLETED)
        // Автосоздано событие СЛЕДУЮЩЕГО года (ближайший ДР: 2027-06-15), UPCOMING
        val nextYear = birthdayEventRepository
            .findByWorkspaceId(ws.id!!)
            .single { it.eventDate == LocalDate.of(2027, 6, 15) }
        assertThat(nextYear.status).isEqualTo(BirthdayEventStatus.UPCOMING)
        assertThat(nextYear.magicToken).isNotBlank()
    }

    @Test
    fun `cron — событие в день ДР (days_until = 0) НЕ завершается`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 6, day = 16)
        val todayEvent = createEvent(ws.id!!, member.id!!, 2026) // 2026-06-16
        todayEvent.status = BirthdayEventStatus.FUNDRAISING
        birthdayEventRepository.saveAndFlush(todayEvent)

        setClockMoscow(LOCAL_TODAY, hour = 10) // 2026-06-16 — сам день ДР
        cron.run()

        // day-of-event ещё «активен» (напоминания работают до event_date включительно)
        assertThat(reload(todayEvent.id!!).status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
    }

    // ------------------------------------------------------------------
    // Anti-spoiler: COMPLETED видно имениннику
    // ------------------------------------------------------------------

    @Test
    fun `anti-spoiler — своё АКТИВное событие имениннику скрыто (403), COMPLETED — видно`() {
        val ws = createWorkspace()
        val birthdayUser = createUser()
        val member = createMember(ws.id!!, month = 6, day = 20, userId = birthdayUser.id)
        val event = createEvent(ws.id!!, member.id!!, 2026) // UPCOMING — активное

        // Активное событие — именинник не видит (anti-spoiler путь (b), §7)
        assertThatThrownBy { eventService.getEventDetail(ws.id!!, event.id!!, birthdayUser.id!!) }
            .isInstanceOf(AccessDeniedException::class.java)
        assertThat(eventService.listEventsForUser(ws.id!!, birthdayUser.id!!))
            .noneMatch { it.id == event.id }

        // COMPLETED — событие больше не «активно» → видно имениннику (решение M3/§7)
        eventService.completeEventInternal(event.id!!, ws.id!!)
        val detail = eventService.getEventDetail(ws.id!!, event.id!!, birthdayUser.id!!)
        assertThat(detail.status).isEqualTo(BirthdayEventStatus.COMPLETED)
        assertThat(eventService.listEventsForUser(ws.id!!, birthdayUser.id!!))
            .anyMatch { it.id == event.id }
    }

    // ------------------------------------------------------------------
    // Напоминания прекращаются для COMPLETED
    // ------------------------------------------------------------------

    @Test
    fun `cron — COMPLETED-событие не получает PAYMENT_REMINDER (напоминания прекращены)`() {
        val ws = createWorkspace()
        val treasurer = createMember(ws.id!!, month = 12, day = 20)
        val wsSaved = workspaceRepository.findById(ws.id!!).orElseThrow()
        wsSaved.defaultTreasurerMemberId = treasurer.id
        workspaceRepository.saveAndFlush(wsSaved)

        val member = createMember(ws.id!!, month = 6, day = 15)
        val event = createEvent(ws.id!!, member.id!!, 2026) // 2026-06-15
        event.status = BirthdayEventStatus.FUNDRAISING
        event.wishType = WishType.MONEY
        birthdayEventRepository.saveAndFlush(event)
        // Взнос плательщика (не именинника) — PENDING
        val payer = createMember(ws.id!!, month = 8, day = 8)
        paymentService.createContributionsForEvent(reload(event.id!!))
        assertThat(contributionRepository.findByEventIdAndStatus(event.id!!, PaymentStatus.PENDING)).isNotEmpty()
        assertThat(payer.id).isNotNull()

        // «Сегодня» 16 июня — event_date прошёл: событие ЗАВЕРШАЕТСЯ, напоминаний НЕТ
        setClockMoscow(LOCAL_TODAY.plusDays(1), hour = 10)
        cron.run()

        assertThat(reload(event.id!!).status).isEqualTo(BirthdayEventStatus.COMPLETED)
        assertThat(
            notificationLogRepository.findAll().filter { it.type == com.birthday.app.notification.model.NotificationType.PAYMENT_REMINDER },
        ).isEmpty()
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн BirthdayCronTest)
    // ------------------------------------------------------------------

    private fun setClockMoscow(localDate: LocalDate, hour: Int) {
        val zdt = localDate.atTime(hour, 0).atZone(ZoneId.of("Europe/Moscow"))
        clock.setTo(zdt.toInstant())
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
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.userId = userId
                displayName = "Именинник $month.$day"
                birthDate = LocalDate.of(1990, month, day)
                role = WorkspaceMemberRole.MEMBER
                email = "member-$month$day-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun createUser(): User =
        userRepository.saveAndFlush(
            User().apply {
                email = "birthday-${UUID.randomUUID().toString().take(8)}@example.com"
                passwordHash = "bcrypt-hash"
                emailVerified = true
                consentGivenAt = Instant.now()
            }
        )

    private fun createEvent(workspaceId: Long, memberId: Long, year: Int): BirthdayEvent =
        eventService.createEventInternal(workspaceId, memberId, year)

    private fun reload(eventId: Long): BirthdayEvent =
        birthdayEventRepository.findById(eventId).orElseThrow()

    companion object {
        val BASE_INSTANT: Instant = Instant.parse("2026-06-15T07:00:00Z") // 10:00 MSK
        val LOCAL_TODAY: LocalDate = LocalDate.of(2026, 6, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}