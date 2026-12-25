package com.birthday.app.notification

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.config.MutableClock
import com.birthday.app.notification.delivery.NotificationDelivery
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.notification.vk.VkApi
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
import org.springframework.test.context.TestPropertySource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты outbox'а уведомлений, sender'а и диспетчера каналов (PLAN.md §4.6, §5 M4, §8):
 * enqueue в той же транзакции (PENDING виден, откат убирает), идемпотентность по уникату
 * `(event_id, member_id, type, remind_no)`, sender PENDING→SENT (+sent_at), ошибка→ERROR с
 * attempts++/backoff, max-attempts→терминальный ERROR, VK→Email fallback (перезапись записи, ключ
 * сохранён), выбор канала диспетчером (VK при vk_user_id+allowed, иначе Email).
 *
 * max-attempts занижен до 2 (@TestPropertySource), чтобы терминальные сценарии не делали 5 попыток;
 * полная backoff-последовательность (1м/5м/15м/60м/240м) проверяется юнит-тестом [NotificationSenderTest].
 *
 * Доставка перехватывается @Primary-двойниками ([RecordingNotificationDelivery]/[RecordingVkApi]) —
 * без @MockitoBean (капризничал, см. задачу): результат настраивается полем [result].
 * Часы — @Primary [MutableClock] (без sleep): сдвиг через [MutableClock.setTo]/advance.
 * Триггеры @Scheduled выключены (app.scheduler.enabled=false в test-yml) — sender дёргается вручную.
 */
@SpringBootTest
@Testcontainers
@TestPropertySource(properties = ["app.notification.max-attempts=2"])
class NotificationOutboxTest {

    @Autowired private lateinit var outbox: NotificationOutboxService
    @Autowired private lateinit var sender: NotificationSender
    @Autowired private lateinit var dispatcher: NotificationDispatcher
    @Autowired private lateinit var repository: NotificationLogRepository
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var delivery: RecordingNotificationDelivery
    @Autowired private lateinit var vkApi: RecordingVkApi
    @Autowired private lateinit var clock: MutableClock
    @Autowired private lateinit var transactionManager: PlatformTransactionManager

    @TestConfiguration
    class Config {
        @Bean @Primary fun outboxClock(): MutableClock = MutableClock(BASE_TIME)
        @Bean @Primary fun recordingDelivery(): RecordingNotificationDelivery = RecordingNotificationDelivery()
        @Bean @Primary fun recordingVkApi(): RecordingVkApi = RecordingVkApi()
    }

    @BeforeEach
    fun reset() {
        clock.setTo(BASE_TIME)
        delivery.sent.clear(); delivery.result = SendResult.Success()
        vkApi.sent.clear(); vkApi.result = SendResult.Success()
        repository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // enqueue: поля, идемпотентность, та же транзакция
    // ------------------------------------------------------------------

    @Test
    fun `enqueue — PENDING запись с ключом и дефолтами (attempts=0, next_retry_at=null)`() {
        val (_, member, event) = setup(vk = false)

        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 0)

        val rec = rec(event.id!!, member.id!!)
        assertThat(rec).isNotNull()
        assertThat(rec!!.status).isEqualTo(NotificationStatus.PENDING)
        assertThat(rec.channel).isEqualTo(NotificationChannelType.EMAIL)
        assertThat(rec.type).isEqualTo(NotificationType.WISH_REQUEST)
        assertThat(rec.remindNo).isEqualTo(0)
        assertThat(rec.attempts).isEqualTo(0)
        assertThat(rec.nextRetryAt).isNull()
        assertThat(rec.sentAt).isNull()
    }

    @Test
    fun `двойной enqueue — одна запись (идемпотентность по unique-ключу)`() {
        val (_, member, event) = setup(vk = false)

        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 0)
        val second = outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 0)

        assertThat(second).isNull() // no-op (pre-check)
        assertThat(repository.findAll()).hasSize(1)
        // другой remind_no — НЕ дубль (серия напоминаний работает)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 1)
        assertThat(repository.findAll()).hasSize(2)
    }

    @Test
    fun `enqueue в той же транзакции — PENDING виден внутри, откат убирает запись`() {
        val (_, member, event) = setup(vk = false)
        val template = TransactionTemplate(transactionManager)

        template.execute { status ->
            outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 0)
            // Внутри той же транзакции запись видна (PENDING) — enqueue не REQUIRES_NEW.
            val found = repository.findByEventIdAndMemberIdAndTypeAndRemindNo(event.id!!, member.id!!, NotificationType.WISH_REQUEST, 0)
            assertThat(found).isNotNull()
            assertThat(found!!.status).isEqualTo(NotificationStatus.PENDING)
            status.setRollbackOnly()
            null
        }

        // После отката транзакции записи нет — она была в той же транзакции.
        assertThat(repository.findByEventIdAndMemberIdAndTypeAndRemindNo(event.id!!, member.id!!, NotificationType.WISH_REQUEST, 0)).isNull()
    }

    // ------------------------------------------------------------------
    // sender: успех, ошибки, backoff, терминал, VK→Email fallback
    // ------------------------------------------------------------------

    @Test
    fun `sender — PENDING → SENT + sent_at, WISH_REQUEST-контент содержит magic-ссылку и имя`() {
        val (_, member, event) = setup(vk = false)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 0)

        sender.sendDue()

        val rec = rec(event.id!!, member.id!!)!!
        assertThat(rec.status).isEqualTo(NotificationStatus.SENT)
        assertThat(rec.sentAt).isNotNull()
        assertThat(rec.attempts).isEqualTo(1)
        // Email-доставка перехвачена; контент реконструирован по типу.
        assertThat(delivery.sent).hasSize(1)
        assertThat(delivery.sent[0].first).isEqualTo(member.email)
        assertThat(delivery.sent[0].second.link).contains(event.magicToken)
        assertThat(delivery.sent[0].second.text).contains(member.displayName)
    }

    @Test
    fun `sender — ошибка VK — ERROR, attempts=1, next_retry_at = now + 1м (backoff)` () {
        val (_, member, event) = setup(vk = true)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.VK, 0)
        vkApi.result = SendResult.Error("VK: пользователь не разрешил сообщения")

        sender.sendDue() // clock = BASE_TIME

        val rec = rec(event.id!!, member.id!!)!!
        assertThat(rec.status).isEqualTo(NotificationStatus.ERROR)
        assertThat(rec.attempts).isEqualTo(1)
        assertThat(rec.nextRetryAt).isEqualTo(BASE_TIME.plusSeconds(60)) // backoff 1м
        assertThat(rec.errorMessage).contains("VK")
    }

    @Test
    fun `sender — max-attempts → терминальный ERROR (next_retry_at=null, не ретраится)`() {
        val (_, member, event) = setup(vk = false)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.EMAIL, 0)
        delivery.result = SendResult.Error("SMTP refused")

        sender.sendDue() // попытка 1 → retry (backoff 1м)
        clock.setTo(BASE_TIME.plusSeconds(60))
        sender.sendDue() // попытка 2 (attempts=2 >= max=2) → терминальный ERROR

        val rec = rec(event.id!!, member.id!!)!!
        assertThat(rec.status).isEqualTo(NotificationStatus.ERROR)
        assertThat(rec.attempts).isEqualTo(2)
        assertThat(rec.nextRetryAt).isNull() // терминальная — не перечитывается
        assertThat(rec.channel).isEqualTo(NotificationChannelType.EMAIL) // Email-канал — fallback-перезаписи нет (MINOR-1)

        // Продвигаем время далеко вперёд — терминальная запись НЕ ретраится.
        clock.setTo(BASE_TIME.plusSeconds(86_400))
        sender.sendDue()
        val after = rec(event.id!!, member.id!!)!!
        assertThat(after.attempts).isEqualTo(2) // без изменений (третьей попытки не было)
        assertThat(after.status).isEqualTo(NotificationStatus.ERROR)
        assertThat(delivery.sent).hasSize(2) // ровно 2 попытки (до терминала), третьей нет
    }

    @Test
    fun `sender — VK после max-attempts — запись ПЕРЕЗАПИСАНА на EMAIL (ключ сохранён, attempts=0), затем доставлена`() {
        val (_, member, event) = setup(vk = true)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.VK, 0)
        vkApi.result = SendResult.Error("VK: permission denied")

        sender.sendDue() // попытка 1 (VK) → retry
        clock.setTo(BASE_TIME.plusSeconds(60))
        sender.sendDue() // попытка 2 (VK) → терминальный ERROR + fallback → EMAIL/PENDING/attempts=0

        val fallback = rec(event.id!!, member.id!!)!!
        assertThat(fallback.channel).isEqualTo(NotificationChannelType.EMAIL) // перезапись канала
        assertThat(fallback.status).isEqualTo(NotificationStatus.PENDING) // готова к отправке
        assertThat(fallback.attempts).isEqualTo(0) // сброшен
        assertThat(fallback.errorMessage).contains("fallback")
        // Ключ идемпотентности сохранён (та же запись — unique (event, member, type, remind_no)).
        assertThat(fallback.eventId).isEqualTo(event.id)
        assertThat(fallback.memberId).isEqualTo(member.id)
        assertThat(fallback.type).isEqualTo(NotificationType.WISH_REQUEST)
        assertThat(fallback.remindNo).isEqualTo(0)

        // next_retry_at=null → PENDING готова сразу; отправляем через Email (двойник Success).
        sender.sendDue()
        val sent = rec(event.id!!, member.id!!)!!
        assertThat(sent.status).isEqualTo(NotificationStatus.SENT)
        assertThat(sent.channel).isEqualTo(NotificationChannelType.EMAIL)
        assertThat(delivery.sent).hasSize(1) // доставлено по Email после fallback
        assertThat(vkApi.sent).hasSize(2) // 2 неудачные VK-попытки до fallback
    }

    @Test
    fun `sender — VK max-attempts — ОДНА запись EMAIL PENDING attempts=0 с причиной VK в error_message (атомарный fallback)`() {
        val (_, member, event) = setup(vk = true)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.VK, 0)
        vkApi.result = SendResult.Error("VK: permission denied (reason-XYZ)")

        sender.sendDue() // попытка 1 (VK) → retry (backoff 1м)
        clock.setTo(BASE_TIME.plusSeconds(60))
        sender.sendDue() // попытка 2 → max-attempts → атомарный fallback → EMAIL/PENDING

        // Ровно ОДНА запись: без предшествующего markTerminalError лишней ERROR-строки не остаётся
        // (MINOR-1 ревью M4: fallback — единственный условный UPDATE, crash-окно отсутствует).
        assertThat(repository.findAll()).hasSize(1)
        val rec = rec(event.id!!, member.id!!)!!
        assertThat(rec.channel).isEqualTo(NotificationChannelType.EMAIL) // перезапись канала
        assertThat(rec.status).isEqualTo(NotificationStatus.PENDING) // НЕ терминальный ERROR — готова к Email
        assertThat(rec.attempts).isEqualTo(0) // сброшен
        assertThat(rec.nextRetryAt).isNull() // готова к отправке сразу
        // Причина VK-неудачи зафиксирована в error_message (аудит) — не только пометка "fallback".
        assertThat(rec.errorMessage).contains("fallback")
        assertThat(rec.errorMessage).contains("permission denied (reason-XYZ)")
    }

    @Test
    fun `fallbackToEmail — SENT-запись НЕ перезаписывается (conditional UPDATE, guard status не SENT)`() {
        val (_, member, event) = setup(vk = true)
        outbox.enqueue(event.id!!, member.id!!, NotificationType.WISH_REQUEST, NotificationChannelType.VK, 0)
        vkApi.result = SendResult.Success("msg-42")
        sender.sendDue() // VK-доставка успешна → SENT

        val sent = rec(event.id!!, member.id!!)!!
        val updated = repository.fallbackToEmail(sent.id!!, "test fallback after SENT")

        assertThat(updated).isEqualTo(0) // guard: no-op на уже доставленной записи
        val after = rec(event.id!!, member.id!!)!!
        assertThat(after.status).isEqualTo(NotificationStatus.SENT)
        assertThat(after.channel).isEqualTo(NotificationChannelType.VK)
        assertThat(after.attempts).isEqualTo(1)
        assertThat(after.errorMessage).isNull()
    }

    // ------------------------------------------------------------------
    // диспетчер: выбор канала
    // ------------------------------------------------------------------

    @Test
    fun `dispatcher — vk_messages_allowed=false → EMAIL, vk_user_id+allowed → VK`() {
        val noVk = setup(vk = false).second
        val vkNotApproved = createMember(vkUserId = 999L, vkAllowed = false)
        val vkApproved = setup(vk = true).second

        assertThat(dispatcher.chooseChannel(noVk)).isEqualTo(NotificationChannelType.EMAIL)
        assertThat(dispatcher.chooseChannel(vkNotApproved)).isEqualTo(NotificationChannelType.EMAIL) // нет разрешения
        assertThat(dispatcher.chooseChannel(vkApproved)).isEqualTo(NotificationChannelType.VK)
    }

    @Test
    fun `dispatcher — enqueueWishRequest пишет запись с каналом по VK-правилу`() {
        val (wsVk, memberVk, eventVk) = setup(vk = true)
        val (wsEmail, memberEmail, eventEmail) = setup(vk = false)

        dispatcher.enqueueWishRequest(eventVk, memberVk)
        dispatcher.enqueueWishRequest(eventEmail, memberEmail)

        assertThat(rec(eventVk.id!!, memberVk.id!!)!!.channel).isEqualTo(NotificationChannelType.VK)
        assertThat(rec(eventEmail.id!!, memberEmail.id!!)!!.channel).isEqualTo(NotificationChannelType.EMAIL)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun rec(eventId: Long, memberId: Long) =
        repository.findByEventIdAndMemberIdAndTypeAndRemindNo(eventId, memberId, NotificationType.WISH_REQUEST, 0)

    /** Создаёт workspace + member (с VK-настройками) + событие на 2026 год. Возвращает тройку. */
    private fun setup(vk: Boolean): Triple<Workspace, WorkspaceMember, BirthdayEvent> {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            }
        )
        val member = createMember(ws.id!!, vkUserId = if (vk) 12345L else null, vkAllowed = vk)
        val event = eventService.createEventInternal(ws.id!!, member.id!!, 2026)
        return Triple(ws, member, event)
    }

    private fun createMember(workspaceId: Long? = null, vkUserId: Long? = null, vkAllowed: Boolean = false): WorkspaceMember {
        val wsId = workspaceId ?: workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        ).id!!
        return workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = wsId
                displayName = "Именинник-${UUID.randomUUID().toString().take(8)}"
                birthDate = LocalDate.of(1990, 5, 15)
                role = WorkspaceMemberRole.MEMBER
                email = "member-${UUID.randomUUID().toString().take(8)}@example.com"
                vkUserId?.let { this.vkUserId = it }
                this.vkMessagesAllowed = vkAllowed
            }
        )
    }

    companion object {
        val BASE_TIME: Instant = Instant.parse("2026-06-15T07:00:00Z")

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}

/** Тестовый двойник email-доставки: захватывает отправки, возвращает настраиваемый [result]. */
class RecordingNotificationDelivery : NotificationDelivery {
    val sent = mutableListOf<Pair<String, NotificationContent>>()
    var result: SendResult = SendResult.Success()
    override fun send(to: String, content: NotificationContent): SendResult {
        sent += to to content
        return result
    }
}

/** Тестовый двойник VK API: захватывает отправки, возвращает настраиваемый [result]. */
class RecordingVkApi : VkApi {
    val sent = mutableListOf<Pair<Long, String>>()
    var result: SendResult = SendResult.Success()
    override fun send(vkUserId: Long, message: String): SendResult {
        sent += vkUserId to message
        return result
    }
}
