package com.birthday.app.birthday.scheduler

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.config.MutableClock
import com.birthday.app.notification.NotificationContentBuilder
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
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
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Интеграционные тесты крона дней рождения (PLAN.md §5 M4, §10, решение §13.5 — per-workspace TZ):
 * «утреннее» окно по локальному TZ команды (до morning-hour → no-op, после → обработка), дедуп
 * повторного прогона в тот же локальный день, автосоздание события на ближайший год (этот год /
 * следующий, если ДР уже прошёл), оконные переходы UPCOMING→WISH_REQUESTED (+enqueue WISH_REQUEST,
 * magic-ссылка валидна), WISH_REQUESTED→FUNDRAISING (+MONEY), WISH_RECEIVED(GIFT)→FUNDRAISING (тип
 * сохранён), границы окна `days_until == N` (переход) и `N+1` (нет перехода — окно, не равенство).
 *
 * Часы — @Primary [MutableClock] (Fixed Clock, без sleep): [setClockMoscow] ставит локальное время
 * Europe/Moscow. Триггеры @Scheduled выключены (app.scheduler.enabled=false в test-yml) — cron
 * дёргается вручную через [BirthdayCron.run]. Dедup-карта крона in-memory; каждый тест со своим
 * workspace (уникальный id) — карта не пересекается между тестами.
 */
@SpringBootTest
@Testcontainers
class BirthdayCronTest {

    @Autowired private lateinit var cron: BirthdayCron
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var contentBuilder: NotificationContentBuilder
    @Autowired private lateinit var clock: MutableClock

    @TestConfiguration
    class Config {
        @Bean @Primary fun cronClock(): MutableClock = MutableClock(BASE_INSTANT)
    }

    @BeforeEach
    fun cleanDb() {
        clock.setTo(BASE_INSTANT)
        notificationLogRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // «Утреннее» окно по локальному TZ + дедуп
    // ------------------------------------------------------------------

    @Test
    fun `до morning-hour (локально 08-00 MSK) — no-op, событие не создано`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 12, day = 20) // ДР через полгода — должен быть автосоздан в утре
        setClockMoscow(LOCAL_TODAY, hour = 8) // 08:00 MSK < 10 → окно не наступило

        cron.run()

        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).isEmpty()
    }

    @Test
    fun `после morning-hour (локально 10-00 MSK) — обработка, событие автосоздано`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 12, day = 20)
        setClockMoscow(LOCAL_TODAY, hour = 10) // 10:00 MSK >= 10 → окно наступило

        cron.run()

        val events = birthdayEventRepository.findByWorkspaceId(ws.id!!)
        assertThat(events).hasSize(1)
        assertThat(events.single().eventDate).isEqualTo(LocalDate.of(2026, 12, 20))
        assertThat(events.single().status).isEqualTo(BirthdayEventStatus.UPCOMING)
    }

    @Test
    fun `повторный прогон в тот же локальный день — дедуп (без дублей события и outbox)`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 6, day = 25) // ДР через 10 дней → попадёт в окно вишлиста
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run() // первый прогон: автосоздание + переход UPCOMING→WISH_REQUESTED + enqueue
        val eventsAfterFirst = birthdayEventRepository.findByWorkspaceId(ws.id!!)
        val outboxAfterFirst = notificationLogRepository.findAll()

        cron.run() // второй прогон в тот же локальный день — дедуп (обработка пропускается)

        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(eventsAfterFirst.size)
        assertThat(notificationLogRepository.findAll()).hasSize(outboxAfterFirst.size)
    }

    @Test
    fun `следующий локальный день — повторная обработка (дедуп сбрасывается по дате)`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 12, day = 20)
        setClockMoscow(LOCAL_TODAY, hour = 10)
        cron.run() // обработка 15 июня
        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(1)

        setClockMoscow(LOCAL_TODAY.plusDays(1), hour = 10) // 16 июня — новый локальный день
        cron.run() // дедуп-карта (15 июня) != 16 июня → повторная обработка (идемпотентно — без дублей)

        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(1) // событие то же (уникат (member, year))
    }

    // ------------------------------------------------------------------
    // Автосоздание: ближайший год
    // ------------------------------------------------------------------

    @Test
    fun `автосоздание — ДР уже прошёл в этом году → событие следующего года`() {
        val ws = createWorkspace()
        createMember(ws.id!!, month = 5, day = 15) // 15 мая < 15 июня (LOCAL_TODAY) → прошёл → следующий год
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val events = birthdayEventRepository.findByWorkspaceId(ws.id!!)
        assertThat(events).hasSize(1)
        assertThat(events.single().eventDate).isEqualTo(LocalDate.of(2027, 5, 15))
        assertThat(events.single().status).isEqualTo(BirthdayEventStatus.UPCOMING)
    }

    @Test
    fun `автосоздание — нет события на ближайший год → UPCOMING создан (этот год, ДР в будущем)`() {
        val ws = createWorkspace()
        createMember(ws.id!!, month = 12, day = 20) // 20 дек >= 15 июн → этот год
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val event = birthdayEventRepository.findByWorkspaceId(ws.id!!).single()
        assertThat(event.eventDate).isEqualTo(LocalDate.of(2026, 12, 20))
        assertThat(event.status).isEqualTo(BirthdayEventStatus.UPCOMING)
        assertThat(event.magicToken).isNotBlank() // magic_token сгенерирован (TTL — M3)
    }

    @Test
    fun `автосоздание события в окне вишлиста — переход в WISH_REQUESTED + enqueue в ТОМ ЖЕ прогоне`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 6, day = 25) // eventDate 2026-06-25, days_until=10 (<=21), события НЕТ
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run() // автосоздание (UPCOMING) + оконный переход в одном прогоне (одна транзакция)

        val events = birthdayEventRepository.findByWorkspaceId(ws.id!!)
        assertThat(events).hasSize(1)
        assertThat(events.single().eventDate).isEqualTo(LocalDate.of(2026, 6, 25))
        // Автосозданное событие УЖЕ перешло в WISH_REQUESTED (findByWorkspaceId видит вставленное в той же транзакции)
        assertThat(events.single().status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        val outbox = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            events.single().id!!, member.id!!, NotificationType.WISH_REQUEST, 0,
        )
        assertThat(outbox).isNotNull() // WISH_REQUEST enqueue в той же транзакции
    }

    // ------------------------------------------------------------------
    // Оконные переходы
    // ------------------------------------------------------------------

    @Test
    fun `переход UPCOMING → WISH_REQUESTED + WISH_REQUEST enqueued, magic-ссылка валидна`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 6, day = 25) // eventDate 2026-06-25, days_until=10 (<=21 ask, >7 fundraising)
        val event = createEvent(ws.id!!, member.id!!, 2026) // UPCOMING
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val updated = reload(event.id!!)
        assertThat(updated.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        // WISH_REQUEST enqueued в outbox (та же транзакция)
        val outbox = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(event.id!!, member.id!!, NotificationType.WISH_REQUEST, 0)
        assertThat(outbox).isNotNull()
        // magic-ссылка валидна и содержит токен события (детерминированно — без зависимости от
        // реального Instant.now(), который использует getWishPageData для проверки TTL):
        val prepared = contentBuilder.prepare(outbox!!)
        assertThat(prepared.content.link).endsWith("/wish/${updated.magicToken}")
        assertThat(prepared.recipient.displayName).isEqualTo(member.displayName)
    }

    @Test
    fun `переход WISH_REQUESTED → FUNDRAISING + wish_type=MONEY (нет ответа именинника)` () {
        val ws = createWorkspace()
        appointTreasurer(ws.id!!) // M5 (§4.4): FUNDRAISING без treasurer'а не запускается
        val member = createMember(ws.id!!, month = 6, day = 20) // days_until=5 (<=7 fundraising)
        val event = createEvent(ws.id!!, member.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_REQUESTED, wishType = null) // нет ответа
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val updated = reload(event.id!!)
        assertThat(updated.status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(updated.wishType).isEqualTo(WishType.MONEY) // WISH_REQUESTED (нет ответа) → MONEY (§13.2)
    }

    @Test
    fun `переход WISH_RECEIVED(GIFT) → FUNDRAISING, wish_type=GIFT сохранён`() {
        val ws = createWorkspace()
        appointTreasurer(ws.id!!) // M5 (§4.4): FUNDRAISING без treasurer'а не запускается
        val member = createMember(ws.id!!, month = 6, day = 20) // days_until=5
        val event = createEvent(ws.id!!, member.id!!, 2026)
        setEventStatus(event.id!!, BirthdayEventStatus.WISH_RECEIVED, wishType = WishType.GIFT, wishText = "Книга")
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        val updated = reload(event.id!!)
        assertThat(updated.status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(updated.wishType).isEqualTo(WishType.GIFT) // ответ есть → тип сохранён (не MONEY)
        assertThat(updated.wishText).isEqualTo("Книга")
    }

    // ------------------------------------------------------------------
    // Границы окна (days_until == N и N+1 — окно, не равенство)
    // ------------------------------------------------------------------

    @Test
    fun `граница ask_wish — days_until == 21 → переход, days_until == 22 → нет`() {
        // days_until == 21 (== ask_wish_days_before) → UPCOMING → WISH_REQUESTED
        val ws21 = createWorkspace()
        val m21 = createMember(ws21.id!!, month = 7, day = 6) // 2026-07-06, days_until=21
        val e21 = createEvent(ws21.id!!, m21.id!!, 2026)
        // days_until == 22 → нет перехода
        val ws22 = createWorkspace()
        val m22 = createMember(ws22.id!!, month = 7, day = 7) // 2026-07-07, days_until=22
        val e22 = createEvent(ws22.id!!, m22.id!!, 2026)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        assertThat(ChronoUnit.DAYS.between(LOCAL_TODAY, LocalDate.of(2026, 7, 6))).isEqualTo(21)
        assertThat(reload(e21.id!!).status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED) // окно (<=21)
        assertThat(reload(e22.id!!).status).isEqualTo(BirthdayEventStatus.UPCOMING) // 22 > 21 — нет перехода
    }

    @Test
    fun `граница fundraising — days_until == 7 → переход, days_until == 8 → нет`() {
        val ws7 = createWorkspace()
        appointTreasurer(ws7.id!!) // M5 (§4.4): переход в FUNDRAISING требует treasurer'а
        val m7 = createMember(ws7.id!!, month = 6, day = 22) // 2026-06-22, days_until=7
        val e7 = createEvent(ws7.id!!, m7.id!!, 2026)
        setEventStatus(e7.id!!, BirthdayEventStatus.WISH_REQUESTED)
        val ws8 = createWorkspace()
        val m8 = createMember(ws8.id!!, month = 6, day = 23) // 2026-06-23, days_until=8
        val e8 = createEvent(ws8.id!!, m8.id!!, 2026)
        setEventStatus(e8.id!!, BirthdayEventStatus.WISH_REQUESTED)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        assertThat(reload(e7.id!!).status).isEqualTo(BirthdayEventStatus.FUNDRAISING) // 7 <= 7 → сбор
        assertThat(reload(e8.id!!).status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED) // 8 > 7 — нет перехода
    }

    @Test
    fun `COMPLETED-событие в будущем не трогается, прошедшее событие (days_until меньше 0) → COMPLETED (M6)`() {
        val ws = createWorkspace()
        val member = createMember(ws.id!!, month = 6, day = 20)
        val completed = createEvent(ws.id!!, member.id!!, 2026) // 2026-06-20 — в БУДУЩЕМ (days_until=5)
        setEventStatus(completed.id!!, BirthdayEventStatus.COMPLETED)
        val past = createEvent(ws.id!!, member.id!!, 2025) // 2025-06-20 — в прошлом (days_until < 0)
        setClockMoscow(LOCAL_TODAY, hour = 10)

        cron.run()

        assertThat(reload(completed.id!!).status).isEqualTo(BirthdayEventStatus.COMPLETED) // будущее + уже COMPLETED — не тронуто
        // M6 (§5/§13.2): event_date прошёл → COMPLETED (ранее — «пропущено, очистка = M6»)
        assertThat(reload(past.id!!).status).isEqualTo(BirthdayEventStatus.COMPLETED)
    }

    // ------------------------------------------------------------------
    // Helpers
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
                // defaults: ask_wish_days_before=21, start_fundraising_days_before=7 (§4.2)
            }
        )

    private fun createMember(workspaceId: Long, month: Int, day: Int): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                displayName = "Именинник $month.$day"
                birthDate = LocalDate.of(1990, month, day)
                role = WorkspaceMemberRole.MEMBER
                email = "member-$month$day-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )

    private fun createEvent(workspaceId: Long, memberId: Long, year: Int): BirthdayEvent =
        eventService.createEventInternal(workspaceId, memberId, year)

    /**
     * Назначает treasurer'а workspace (M5, §4.4): создаёт member'а с ДР в декабре (вне окна
     * вишлиста/сбора — его автособытие остаётся UPCOMING) и выставляет
     * `default_treasurer_member_id` ДО создания целевых событий (createEventInternal берёт
     * treasurer из workspace-defaults). Без treasurer'а переход в FUNDRAISING пропускается.
     */
    private fun appointTreasurer(workspaceId: Long): WorkspaceMember {
        val treasurer = createMember(workspaceId, month = 12, day = 20)
        val ws = workspaceRepository.findById(workspaceId).orElseThrow()
        ws.defaultTreasurerMemberId = treasurer.id
        workspaceRepository.saveAndFlush(ws)
        return treasurer
    }

    private fun reload(eventId: Long): BirthdayEvent = birthdayEventRepository.findById(eventId).orElseThrow()

    /** Прямая установка статуса/wish полей события (для тестовых предусловий переходов). */
    private fun setEventStatus(eventId: Long, status: BirthdayEventStatus, wishType: WishType? = null, wishText: String? = null) {
        val managed = reload(eventId)
        managed.status = status
        managed.wishType = wishType
        managed.wishText = wishText
        birthdayEventRepository.saveAndFlush(managed)
    }

    companion object {
        val BASE_INSTANT: Instant = Instant.parse("2026-06-15T07:00:00Z") // 10:00 MSK
        val LOCAL_TODAY: LocalDate = LocalDate.of(2026, 6, 15)

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
