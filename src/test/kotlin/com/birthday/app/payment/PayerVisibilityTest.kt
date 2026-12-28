package com.birthday.app.payment

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.notification.NotificationContentBuilder
import com.birthday.app.notification.NotificationDispatcher
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.model.NotificationStatus
import com.birthday.app.notification.model.NotificationType
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.payment.model.Contribution
import com.birthday.app.payment.model.PaymentStatus
import com.birthday.app.payment.repository.ContributionRepository
import com.birthday.app.payment.service.MarkSentResult
import com.birthday.app.payment.service.PaymentService
import com.birthday.app.payment.service.RemindResult
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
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
 * Интеграционные тесты M7.5 (PLAN.md §5 M7.5, §0.2 дефект 6): видимость взносов для
 * плательщика + уведомление treasurer'а.
 *
 * - **markSent → TRANSFER_SENT treasurer'у**: outbox-запись В ТОЙ ЖЕ транзакции, ключ
 *   идемпотентности `(event, treasurer, TRANSFER_SENT, remind_no = contribution_id)`;
 *   повторный markSent — без дублей (переход одноразовый + уникат V7); treasurer не назначен
 *   — enqueue пропускается, markSent не падает;
 * - **контент TRANSFER_SENT**: плательщик + сумма + имя именинника + ссылка на collections
 *   события; получатель — treasurer (NotificationContentBuilder.prepareTransferSent);
 * - **дашборд «Мои взносы»** ([com.birthday.app.user.controller.DashboardController]):
 *   ссылка `/pay/{token}` для PENDING; взносы из ДРУГИХ workspace видны (не только активного);
 *   чужие взносы и COMPLETED-события — нет;
 * - **anti-spoiler (b) регрессия**: именинник не видит ни своего сбора (detail/collections —
 *   403), ни чужих взносов на дашборде; будучи плательщиком в ДРУГОМ workspace — видит только
 *   их;
 * - **деталь события**: карточка «Ваш взнос» только у плательщика (у member'а без взноса
 *   отсутствует); после SENT — «ожидает подтверждения treasurer'ом», ссылка `/pay` скрыта
 *   (одноразовость §13.10);
 * - **«Напомнить» в коллекции**: PAYMENT_REMINDER с remind_no++ (серия 1, 2, ...), дедуп
 *   одного номера уникатом V7 + повтор со сдвинутым номером при коллизии (DUPLICATE — без
 *   дублей outbox, MINOR-1), права §13.7 (MEMBER / treasurer чужого сбора → 403; ADMIN —
 *   можно), не-PENDING — сообщение об ошибке без записи в outbox.
 *
 * Паттерн — как CollectionManagementTest: реальный PostgreSQL (Testcontainers), MockMvc,
 * логин через POST /login → серверная сессия; триггеры @Scheduled выключены (test-yml).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class PayerVisibilityTest {

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var contributionRepository: ContributionRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var paymentService: PaymentService
    @Autowired private lateinit var dispatcher: NotificationDispatcher
    @Autowired private lateinit var contentBuilder: NotificationContentBuilder
    @Autowired private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        // Порядок важен из-за FK: notification_logs/contributions → birthday_events → members → workspaces
        notificationLogRepository.deleteAll()
        contributionRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // markSent → TRANSFER_SENT treasurer'у (outbox, ключ идемпотентности)
    // ------------------------------------------------------------------

    @Test
    fun `markSent — treasurer получает TRANSFER_SENT в outbox (ключ remind_no = contribution_id), повторный markSent — без дублей`() {
        val s = setupCollection()
        val contribution = s.payerContribution

        assertThat(paymentService.markSent(contribution.paymentToken))
            .isEqualTo(MarkSentResult.MARKED)

        // Outbox-запись treasurer'у с ключом (event, treasurer, TRANSFER_SENT, remind_no = contribution_id)
        val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            s.event.id!!, s.treasurer.id!!, NotificationType.TRANSFER_SENT, contribution.id!!.toInt(),
        )
        assertThat(log).isNotNull()
        assertThat(log!!.status).isEqualTo(NotificationStatus.PENDING)
        assertThat(log.channel).isEqualTo(NotificationChannelType.EMAIL) // у treasurer'а нет VK

        // Ровно одна запись TRANSFER_SENT на пару (event, treasurer)
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.treasurer.id!!, NotificationType.TRANSFER_SENT,
            ),
        ).isEqualTo(1)

        // Повторный markSent (токен одноразовый, §13.10) — ALREADY_SENT, дублей нет
        assertThat(paymentService.markSent(contribution.paymentToken))
            .isEqualTo(MarkSentResult.ALREADY_SENT)
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.treasurer.id!!, NotificationType.TRANSFER_SENT,
            ),
        ).isEqualTo(1)
        // Статус и audit не перезаписаны повтором
        val after = contributionRepository.findByPaymentToken(contribution.paymentToken)!!
        assertThat(after.status).isEqualTo(PaymentStatus.SENT)
    }

    @Test
    fun `контент TRANSFER_SENT — плательщик, сумма, имя именинника, ссылка на collections, получатель — treasurer`() {
        val s = setupCollection()
        paymentService.markSent(s.payerContribution.paymentToken)
        val log = notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
            s.event.id!!, s.treasurer.id!!, NotificationType.TRANSFER_SENT, s.payerContribution.id!!.toInt(),
        )!!

        val prepared = contentBuilder.prepare(log)

        // Получатель — treasurer (email/vk из его member-записи)
        assertThat(prepared.recipient.displayName).isEqualTo(s.treasurer.displayName)
        assertThat(prepared.recipient.email).isEqualTo(s.treasurer.email)
        // Контент: «{плательщик} отметил перевод N ₽ на ДР {имя} — подтвердите в таблице сбора»
        assertThat(prepared.content.text)
            .contains(s.payer.displayName)
            .contains("${s.payerContribution.amount} ₽")
            .contains(s.bday.displayName)
            .contains("подтвердите в таблице сбора")
        // Ссылка — таблица сбора события (авторизованное действие treasurer'а)
        assertThat(prepared.content.link)
            .isEqualTo("http://localhost:8080/workspaces/${s.ws.id}/events/${s.event.id}/collections")
        assertThat(prepared.content.subject).contains(s.payer.displayName)
    }

    @Test
    fun `markSent — treasurer не назначен — TRANSFER_SENT не ставится, markSent не падает (defensive)`() {
        val s = setupCollection(treasurerAssigned = false)
        val contribution = s.payerContribution

        assertThat(paymentService.markSent(contribution.paymentToken)).isEqualTo(MarkSentResult.MARKED)
        assertThat(contributionRepository.findByPaymentToken(contribution.paymentToken)!!.status)
            .isEqualTo(PaymentStatus.SENT)
        // Ни одной записи TRANSFER_SENT в outbox (treasurer'а нет — enqueue пропущен, без исключения)
        assertThat(
            notificationLogRepository.findAll().filter { it.type == NotificationType.TRANSFER_SENT },
        ).isEmpty()
    }

    // ------------------------------------------------------------------
    // Дашборд «Мои взносы» (§0.2 п.6)
    // ------------------------------------------------------------------

    @Test
    fun `дашборд — «Мои взносы» со ссылкой для PENDING, взносы из ДРУГИХ workspace видны, чужие и COMPLETED — нет`() {
        val user = createUser()
        val ws1 = createWorkspace()
        val ws2 = createWorkspace()
        val bday1 = newMember(ws1.id!!, "Именинник первый", LocalDate.of(1990, 6, 20))
        val bday2 = newMember(ws2.id!!, "Именинник второй", LocalDate.of(1990, 7, 21))
        val myMember1 = newMember(ws1.id!!, "Моя запись 1", LocalDate.of(1990, 1, 1), userId = user.id)
        val myMember2 = newMember(ws2.id!!, "Моя запись 2", LocalDate.of(1990, 1, 2), userId = user.id)
        val otherUser = createUser()
        val otherPayer = newMember(ws1.id!!, "Чужой плательщик", LocalDate.of(1990, 3, 3), userId = otherUser.id)

        val event1 = startFundraising(ws1, bday1) // 2026
        val event2 = startFundraising(ws2, bday2) // 2026
        // COMPLETED-событие того же именинника (прошлый год) — его взносы НЕ показываем
        val eventOld = eventService.createEventInternal(ws1.id!!, bday1.id!!, 2025)
        val managedOld = birthdayEventRepository.findById(eventOld.id!!).orElseThrow()
        managedOld.status = BirthdayEventStatus.COMPLETED
        birthdayEventRepository.saveAndFlush(managedOld)
        paymentService.createContributionsForEvent(managedOld)

        val c1 = contributionRepository.findByEventIdAndPayerMemberId(event1.id!!, myMember1.id!!)!!
        val c2 = contributionRepository.findByEventIdAndPayerMemberId(event2.id!!, myMember2.id!!)!!
        val cOther = contributionRepository.findByEventIdAndPayerMemberId(event1.id!!, otherPayer.id!!)!!
        val cOld = contributionRepository.findByEventIdAndPayerMemberId(eventOld.id!!, myMember1.id!!)!!

        val session = login(user.email)
        // Активируем ws1 — взносы ws2 всё равно обязаны быть видны (не только активный workspace)
        mockMvc.perform(post("/workspaces/${ws1.id}/activate").session(session).with(csrf()))
            .andExpect(status().is3xxRedirection())

        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            // Заголовок блока рендерится как <h2 ...>Мои взносы</h2> — точная подстрока
            // (HTML-комментарии шаблона содержат те же слова, голый containsString
            // давал бы ложные срабатывания на отрицательных ассертах)
            .andExpect(content().string(containsString(">Мои взносы</h2>")))
            .andExpect(content().string(containsString(bday1.displayName)))
            .andExpect(content().string(containsString(bday2.displayName)))
            .andExpect(content().string(containsString(c1.paymentToken)))
            .andExpect(content().string(containsString(c2.paymentToken)))
            .andExpect(content().string(containsString("Отметить перевод"))) // PENDING → ссылка
            .andExpect(content().string(not(containsString(cOther.paymentToken)))) // чужой взнос
            .andExpect(content().string(not(containsString(cOld.paymentToken)))) // COMPLETED-событие
    }

    @Test
    fun `дашборд — именинник не видит свой сбор и чужие взносы — в чужом workspace видит только свои взносы (anti-spoiler (b))`() {
        val bdayUser = createUser()
        val ws = createWorkspace()
        val bday = newMember(ws.id!!, "Именинник", LocalDate.of(1990, 6, 20), userId = bdayUser.id)
        val payerUser = createUser()
        val payer = newMember(ws.id!!, "Плательщик", LocalDate.of(1990, 5, 5), userId = payerUser.id)
        val event = startFundraising(ws, bday) // АКТИВНОЕ событие, bday — именинник
        val cPayer = contributionRepository.findByEventIdAndPayerMemberId(event.id!!, payer.id!!)!!
        val session = login(bdayUser.email)

        // Дашборд: bday не плательщик → блока «Мои взносы» НЕТ (точная подстрока заголовка —
        // HTML-комментарии шаблона содержат те же слова), чужих токенов нет
        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString(">Мои взносы</h2>"))))
            .andExpect(content().string(not(containsString(cPayer.paymentToken))))
        // Своё активное событие: деталь и таблица сбора — 403 (anti-spoiler (b), регрессия)
        mockMvc.perform(get("/workspaces/${ws.id}/events/${event.id}").session(session))
            .andExpect(status().isForbidden())
        mockMvc.perform(get("/workspaces/${ws.id}/events/${event.id}/collections").session(session))
            .andExpect(status().isForbidden())

        // bday — также member ws2, где НЕ именинник (tam плательщик): дашборд показывает
        // ТОЛЬКО взнос ws2, взносы ws1 (где он именинник) — нет
        val ws2 = createWorkspace()
        val bday2 = newMember(ws2.id!!, "Именинник 2", LocalDate.of(1990, 8, 8))
        val bdayInWs2 = newMember(ws2.id!!, "Именинник (вторая команда)", LocalDate.of(1990, 6, 20), userId = bdayUser.id)
        val event2 = startFundraising(ws2, bday2)
        val cBdayInWs2 = contributionRepository.findByEventIdAndPayerMemberId(event2.id!!, bdayInWs2.id!!)!!

        mockMvc.perform(get("/dashboard").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">Мои взносы</h2>")))
            .andExpect(content().string(containsString(cBdayInWs2.paymentToken)))
            .andExpect(content().string(containsString(bday2.displayName)))
            .andExpect(content().string(not(containsString(cPayer.paymentToken))))
    }

    // ------------------------------------------------------------------
    // Деталь события: карточка «Ваш взнос»
    // ------------------------------------------------------------------

    @Test
    fun `деталь события — карточка «Ваш взнос» со ссылкой у плательщика, отсутствует у member'а без взноса`() {
        val s = setupCollection()
        // plainMember — member БЕЗ взноса (удаляем авто-созданный): карточка ему не рендерится
        val plainC = contributionRepository.findByEventIdAndPayerMemberId(s.event.id!!, s.plainMember.id!!)!!
        contributionRepository.delete(plainC)
        contributionRepository.flush()
        val detailPath = "/workspaces/${s.ws.id}/events/${s.event.id}"

        // Плательщик: карточка «Ваш взнос» + сумма + ссылка /pay/{token} («Отметить перевод»)
        // (точная подстрока заголовка — HTML-комментарий шаблона содержит те же слова)
        mockMvc.perform(get(detailPath).session(s.payerSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">Ваш взнос</h2>")))
            .andExpect(content().string(containsString("Сумма:")))
            .andExpect(content().string(containsString("${s.payerContribution.amount}")))
            .andExpect(content().string(containsString("/pay/${s.payerContribution.paymentToken}")))
            .andExpect(content().string(containsString("Отметить перевод")))

        // Member без взноса: карточки нет
        mockMvc.perform(get(detailPath).session(s.memberSession))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString(">Ваш взнос</h2>"))))
    }

    @Test
    fun `деталь события — после SENT — «ожидает подтверждения treasurer'ом», ссылки на pay-страницу нет (одноразовость токена)`() {
        val s = setupCollection()
        paymentService.markSent(s.payerContribution.paymentToken)

        mockMvc.perform(get("/workspaces/${s.ws.id}/events/${s.event.id}").session(s.payerSession))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">Ваш взнос</h2>")))
            .andExpect(content().string(containsString("Ожидает подтверждения treasurer'ом")))
            // Токен одноразовый: после SENT ссылки /pay на странице нет
            .andExpect(content().string(not(containsString("/pay/${s.payerContribution.paymentToken}"))))
    }

    // ------------------------------------------------------------------
    // «Напомнить» в таблице сбора (§0.2 п.6, §13.7)
    // ------------------------------------------------------------------

    @Test
    fun `collections — «Напомнить» — PAYMENT_REMINDER с remind_no++, серия растёт, дедуп одного номера — уникат V7`() {
        val s = setupCollection()
        val remindPath = remindPath(s, s.payerContribution.id!!)

        // Первый клик — remind_no = 1 (серия с крона начинается с 1)
        mockMvc.perform(post(remindPath).session(s.treasurerSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/workspaces/${s.ws.id}/events/${s.event.id}/collections"))
            .andExpect(flash().attribute("collectionSuccess", "Напоминание отправлено плательщику"))
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER, 1,
            ),
        ).isNotNull()

        // Второй клик — remind_no = 2 (повторные клики увеличивают серию)
        mockMvc.perform(post(remindPath).session(s.treasurerSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER, 2,
            ),
        ).isNotNull()

        // Дедуп одного номера (уникат V7): повторный enqueue с remind_no=1 — no-op, без дублей
        assertThat(dispatcher.enqueuePaymentReminder(s.event, s.payer, remindNo = 1)).isNull()
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER,
            ),
        ).isEqualTo(2)
    }

    @Test
    fun `collections — «Напомнить» для не-PENDING взноса — сообщение об ошибке, outbox не пополняется`() {
        val s = setupCollection()
        paymentService.markSent(s.payerContribution.paymentToken)

        // Сервисный уровень: NOT_PENDING, запись в outbox не создана
        assertThat(
            paymentService.remindPayer(s.ws.id!!, s.event.id!!, s.payerContribution.id!!, s.adminUserId),
        ).isEqualTo(RemindResult.NOT_PENDING)
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER,
            ),
        ).isZero()

        // UI: error-flash на таблице сбора
        mockMvc.perform(post(remindPath(s, s.payerContribution.id!!)).session(s.treasurerSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(
                flash().attribute(
                    "collectionError",
                    "Напомнить можно только взнос со статусом «Не сдан»",
                ),
            )
    }

    @Test
    fun `remindPayer — первый номер серии занят (крон успел) — повтор с remind_no+1 — REMINDED`() {
        val s = setupCollection()
        // Занят remind_no=2: count=1 → remindPayer пытается 2 (коллизия), повтор с 3 — успех
        assertThat(dispatcher.enqueuePaymentReminder(s.event, s.payer, remindNo = 2)).isNotNull()

        assertThat(
            paymentService.remindPayer(s.ws.id!!, s.event.id!!, s.payerContribution.id!!, s.adminUserId),
        ).isEqualTo(RemindResult.REMINDED)
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER, 3,
            ),
        ).isNotNull()
        // Ровно 2 записи (2 — занята заранее, 3 — повтор), дублей нет
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER,
            ),
        ).isEqualTo(2)
    }

    @Test
    fun `remindPayer — заняты оба номера серии (гонка) — DUPLICATE без дублей outbox, error-flash на таблице`() {
        val s = setupCollection()
        // Занимаем номера, которые рассчитывает remindPayer: count=2 → первый 3, повтор 4
        assertThat(dispatcher.enqueuePaymentReminder(s.event, s.payer, remindNo = 3)).isNotNull()
        assertThat(dispatcher.enqueuePaymentReminder(s.event, s.payer, remindNo = 4)).isNotNull()

        // Сервис: честный DUPLICATE (не ложный REMINDED), дублей в outbox нет (MINOR-1)
        assertThat(
            paymentService.remindPayer(s.ws.id!!, s.event.id!!, s.payerContribution.id!!, s.adminUserId),
        ).isEqualTo(RemindResult.DUPLICATE)
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER,
            ),
        ).isEqualTo(2)
        assertThat(
            notificationLogRepository.findByEventIdAndMemberIdAndTypeAndRemindNo(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER, 5,
            ),
        ).isNull()

        // UI: error-flash «уже в очереди» (повторный POST — та же коллизия)
        mockMvc.perform(post(remindPath(s, s.payerContribution.id!!)).session(s.treasurerSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(flash().attribute("collectionError", "Напоминание с этим номером уже в очереди"))
        assertThat(
            notificationLogRepository.countByEventIdAndMemberIdAndType(
                s.event.id!!, s.payer.id!!, NotificationType.PAYMENT_REMINDER,
            ),
        ).isEqualTo(2) // POST не создал дубль
    }

    @Test
    fun `collections — «Напомнить» — права доступа §13 — MEMBER и treasurer чужого сбора → 403, ADMIN — можно`() {
        val s = setupCollection()
        val remindPath = remindPath(s, s.payerContribution.id!!)

        // MEMBER (рядовой коллега) — 403
        mockMvc.perform(post(remindPath).session(s.memberSession).with(csrf()))
            .andExpect(status().isForbidden())

        // Treasurer ДРУГОГО сбора — 403 (права §13.7: treasurer только ЭТОГО события)
        val treasurer2User = createUser()
        val treasurer2 = newMember(s.ws.id!!, "Treasurer 2", LocalDate.of(1990, 4, 10), userId = treasurer2User.id)
        val bday2 = newMember(s.ws.id!!, "Именинник 2", LocalDate.of(1990, 5, 10))
        val event2 = startFundraising(s.ws, bday2, treasurer = treasurer2)
        val c2 = contributionRepository.findByEventIdAndPayerMemberId(event2.id!!, s.payer.id!!)!!
        mockMvc.perform(
            post("/workspaces/${s.ws.id}/events/${event2.id}/collections/${c2.id}/remind")
                .session(s.treasurerSession).with(csrf()),
        ).andExpect(status().isForbidden())

        // ADMIN workspace — можно (REMINDED)
        mockMvc.perform(post(remindPath).session(s.adminSession).with(csrf()))
            .andExpect(status().is3xxRedirection())
            .andExpect(flash().attribute("collectionSuccess", "Напоминание отправлено плательщику"))
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн CollectionManagementTest)
    // ------------------------------------------------------------------

    private class Setup(
        val ws: Workspace,
        val event: BirthdayEvent,
        val bday: WorkspaceMember,
        val payer: WorkspaceMember,
        val payerContribution: Contribution,
        val plainMember: WorkspaceMember,
        val treasurer: WorkspaceMember,
        val adminMember: WorkspaceMember,
        val adminUserId: Long,
        val adminSession: MockHttpSession,
        val treasurerSession: MockHttpSession,
        val memberSession: MockHttpSession,
        val payerSession: MockHttpSession,
    )

    /**
     * Workspace + ADMIN + treasurer + рядовой MEMBER + плательщик (все с учётками/сессиями)
     * + именинник; событие FUNDRAISING; взносы созданы (PENDING).
     *
     * @param treasurerAssigned false — у события НЕТ treasurer'а (§4.4 defensive-ветка markSent).
     */
    private fun setupCollection(treasurerAssigned: Boolean = true): Setup {
        val ws = createWorkspace()
        val adminUser = createUser()
        val adminMember = newMember(
            ws.id!!, "Админ команды", LocalDate.of(1990, 1, 10),
            userId = adminUser.id, role = WorkspaceMemberRole.ADMIN,
        )
        val treasurerUser = createUser()
        val treasurer = newMember(ws.id!!, "Тreasurer Сбора", LocalDate.of(1990, 2, 10), userId = treasurerUser.id)
        val plainUser = createUser()
        val plainMember = newMember(ws.id!!, "Рядовой коллега", LocalDate.of(1990, 3, 10), userId = plainUser.id)
        val payerUser = createUser()
        val payer = newMember(ws.id!!, "Плательщик взноса", LocalDate.of(1990, 6, 10), userId = payerUser.id)
        val bday = newMember(ws.id!!, "Именинник", LocalDate.of(1990, 6, 20))
        if (treasurerAssigned) {
            ws.defaultTreasurerMemberId = treasurer.id
            workspaceRepository.saveAndFlush(ws)
        }

        val event = eventService.createEventInternal(ws.id!!, bday.id!!, 2026)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        if (!treasurerAssigned) {
            managed.treasurerMemberId = null // §4.4 defensive: взносы есть, treasurer'а нет
        }
        birthdayEventRepository.saveAndFlush(managed)
        paymentService.createContributionsForEvent(managed)
        val payerContribution = contributionRepository.findByEventIdAndPayerMemberId(event.id!!, payer.id!!)!!

        return Setup(
            ws = ws,
            event = birthdayEventRepository.findById(event.id!!).orElseThrow(),
            bday = bday,
            payer = payer,
            payerContribution = payerContribution,
            plainMember = plainMember,
            treasurer = treasurer,
            adminMember = adminMember,
            adminUserId = adminUser.id!!,
            adminSession = login(adminUser.email),
            treasurerSession = login(treasurerUser.email),
            memberSession = login(plainUser.email),
            payerSession = login(payerUser.email),
        )
    }

    /** Событие [year] для [bday] в статусе FUNDRAISING + взносы (treasurer — опционально). */
    private fun startFundraising(
        ws: Workspace,
        bday: WorkspaceMember,
        year: Int = 2026,
        treasurer: WorkspaceMember? = null,
    ): BirthdayEvent {
        val event = eventService.createEventInternal(ws.id!!, bday.id!!, year)
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.FUNDRAISING
        if (treasurer != null) {
            managed.treasurerMemberId = treasurer.id
        }
        birthdayEventRepository.saveAndFlush(managed)
        paymentService.createContributionsForEvent(birthdayEventRepository.findById(event.id!!).orElseThrow())
        return birthdayEventRepository.findById(event.id!!).orElseThrow()
    }

    private fun remindPath(s: Setup, contributionId: Long) =
        "/workspaces/${s.ws.id}/events/${s.event.id}/collections/$contributionId/remind"

    private fun createWorkspace(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                paymentAccount = "+7 900 123-45-67"
                paymentBankName = "Банк команды"
                timezone = "Europe/Moscow"
            }
        )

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
                .param("password", PASSWORD),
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