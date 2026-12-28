package com.birthday.app.birthday

import com.birthday.app.birthday.dto.WishForm
import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты публичной вишлист-формы `/wish/{token}` (PLAN.md §5 M3, §6 сценарий 2, §7,
 * §13.15/M7.3): GET/POST по magic-токену БЕЗ логина, сохранение вишлиста (GIFT + текст / MONEY
 * без текста → WISH_RECEIVED), валидация (GIFT без текста → ошибка формы HTMX-фрагмента; NONE
 * отклоняется — решение M3), истёкший/невалидный токен → «Ссылка недействительна или устарела»,
 * закрытый статус (UPCOMING/FUNDRAISING/COMPLETED) → «Приём пожеланий закрыт», ОДНОРАЗОВСТЬ
 * токена (§13.15, M7.3): после успешного сохранения токен гасится — повторный GET/POST →
 * «Пожелание уже сохранено. Ссылка больше не действует» (данные вишлиста не меняются; полный
 * цикл перевыпуска — WishLinkResendTest) и **anti-spoiler путь (a)** — в модели/контенте
 * страницы НЕТ treasurer'а, взносов и настроек workspace (гарантия
 * [com.birthday.app.birthday.dto.WishPageData]).
 *
 * События создаются ВРУЧНУГ через репозиторий в нужном статусе (логика крона M4/M6 не реализована);
 * rate-limit приподнят @TestPropertySource (механика лимита — отдельный RateLimitTest).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.wish-per-minute=1000",
    ],
)
class WishFormTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @BeforeEach
    fun cleanDb() {
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // GET: форма, предзаполнение, ошибки токена, закрытый статус
    // ------------------------------------------------------------------

    @Test
    fun `GET валидный токен - форма с именем и датой, anti-spoiler (a) без treasurer и настроек workspace`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Таинственный именинник")
        val treasurer = newMemberRaw(ws.id!!, "Секретный казначей")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)
        // treasurer события (чтобы проверить: даже заполненный treasurer_member_id НЕ утекает в модель)
        setStatusTreasurer(event.id!!, treasurer.id!!)

        val result = mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(view().name("public/wish"))
            .andExpect(content().string(containsString("Таинственный именинник")))
            .andExpect(content().string(containsString("2026-05-15")))
            .andExpect(content().string(containsString("Подарок")))
            .andExpect(content().string(containsString("Деньги")))
            // anti-spoiler (a): контент без treasurer'а и настроек/имени workspace
            .andExpect(content().string(not(containsString("Секретный казначей"))))
            .andExpect(content().string(not(containsString(ws.name))))
            // anti-spoiler (a): в модели нет treasurer/взносов/workspace — только безобидные поля
            .andExpect(model().attributeExists("token", "birthdayMemberName", "eventDate", "form"))
            .andExpect(model().attributeDoesNotExist("treasurerMemberId", "treasurer", "contributions", "workspace", "workspaceName"))
            .andReturn()
        // форма пустая (вишлист ещё не сохранялся)
        val form = result.modelAndView!!.model["form"] as WishForm
        assertThat(form.wishType).isNull()
        assertThat(form.wishText).isNull()
    }

    @Test
    fun `GET валидный токен - hx-post содержит ОТРЕНДЕРЕННЫЙ URL без литералов выражений (регрессия — th-префикс HTMX-атрибута)`() {
        // Регрессия (баг M3): hx-post БЕЗ th:-префикса не является Thymeleaf-атрибутом —
        // выражение @{...}/${token} НЕ вычисляется и попадает в HTML буквально; HTMX в живом
        // браузере постит на строку-литерал → 404, вишлист не сохраняется. юнит-тесты с прямым
        // POST на эндпоинт этот баг не ловили — проверяем именно ОТРЕНДЕРЕННУЮ страницу.
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            // Thymeleaf вычислил URL-выражение: в hx-post готовый URL с реальным токеном
            .andExpect(content().string(containsString("hx-post=\"/wish/${event.magicToken}\"")))
            // на странице нет невычисленных выражений Thymeleaf (литералы @{ и ${)
            .andExpect(content().string(not(containsString("@{"))))
            .andExpect(content().string(not(containsString("\${"))))
    }

    @Test
    fun `GET при WISH_RECEIVED - форма с предзаполнением (повторное редактирование, решение M3)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.WISH_RECEIVED,
            wishType = WishType.GIFT, wishText = "Мечта",
        )

        val result = mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Мечта"))) // textarea предзаполнен
            .andReturn()
        // модель формы предзаполнена сохранённым вишлистом
        val form = result.modelAndView!!.model["form"] as WishForm
        assertThat(form.wishType).isEqualTo(WishType.GIFT)
        assertThat(form.wishText).isEqualTo("Мечта")
    }

    @Test
    fun `GET невалидный токен - «Ссылка недействительна или устарела»`() {
        mockMvc.perform(get("/wish/tok-никогда-не-существовал"))
            .andExpect(status().isOk())
            .andExpect(view().name("public/wish"))
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))
    }

    @Test
    fun `GET истёкший токен (TTL) - «Ссылка недействительна или устарела» (defense-in-depth поверх статуса)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        // статус открыт, но TTL истёк (magicTokenExpiresAt в прошлом)
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED,
            expiresAt = Instant.now().minusSeconds(3600),
        )

        mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))
    }

    @Test
    fun `GET закрытый статус (UPCOMING, FUNDRAISING, COMPLETED) - «Приём пожеланий закрыт»`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")

        listOf(
            BirthdayEventStatus.UPCOMING to LocalDate.of(2026, 5, 15), // опрос ещё не начат (крон M4)
            BirthdayEventStatus.FUNDRAISING to LocalDate.of(2026, 6, 15), // сбор уже идёт
            BirthdayEventStatus.COMPLETED to LocalDate.of(2026, 7, 15), // событие завершено
        ).forEach { (status, date) ->
            val event = newEventRaw(ws.id!!, bday.id!!, status, eventDate = date)
            mockMvc.perform(get("/wish/${event.magicToken}"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Приём пожеланий закрыт")))
        }
    }

    // ------------------------------------------------------------------
    // Регрессия дубля контента (баг M3/M5): хвостовое определение th:fragment="content"
    // после </html> рендерилось ДОПОЛНИТЕЛЬНО к инстансу из хоста th:replace — два
    // id="wish-content" (невалидный HTML, дубль h1); HTMX заменял только первую копию.
    // Фрагмент-див жив ВНУТРЬ <main> — на странице он РОВНО один.
    // ------------------------------------------------------------------

    @Test
    fun `GET валидный токен - id=wish-content и h1 РОВНО ОДИН раз в HTML (регрессия дубля фрагмента)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        val html = mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        assertThat(countOccurrences(html, "id=\"wish-content\"")).isEqualTo(1)
        assertThat(countOccurrences(html, "<h1")).isEqualTo(1)
    }

    @Test
    fun `GET невалидный токен - id=wish-content РОВНО ОДИН раз (ошибка токена, регрессия дубля)`() {
        val html = mockMvc.perform(get("/wish/tok-никогда-не-существовал"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        assertThat(countOccurrences(html, "id=\"wish-content\"")).isEqualTo(1)
    }

    @Test
    fun `GET закрытый статус - id=wish-content РОВНО ОДИН раз (closed-состояние, регрессия дубля)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.FUNDRAISING)

        val html = mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andReturn().response.contentAsString

        assertThat(countOccurrences(html, "id=\"wish-content\"")).isEqualTo(1)
    }

    // ------------------------------------------------------------------
    // POST: сохранение вишлиста (HTMX-фрагмент), валидация, статусы
    // ------------------------------------------------------------------

    @Test
    fun `POST GIFT с текстом - сохранено, статус WISH_RECEIVED, success-блок`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "GIFT")
                .param("wishText", "Книга или ссылка на вишлист")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.wishType).isEqualTo(WishType.GIFT)
        assertThat(saved.wishText).isEqualTo("Книга или ссылка на вишлист")
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
    }

    @Test
    fun `POST MONEY без текста - ок (wish_text опционален при MONEY)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "MONEY")
                // wishText намеренно не передаём
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.wishType).isEqualTo(WishType.MONEY)
        assertThat(saved.wishText).isNull()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
    }

    @Test
    fun `POST GIFT без текста - ошибка формы (HTMX-фрагмент), статус не меняется`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "GIFT")
                // wishText намеренно пуст — обязателен при GIFT (решение M3)
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Опишите подарок или укажите ссылку")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED) // не сохранялся
        assertThat(saved.wishType).isNull()
    }

    @Test
    fun `POST wishType NONE - отклоняется («нет ответа» проставляет крон M4, не человек)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "NONE")
                .param("wishText", "что-нибудь")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Выберите вариант пожелания")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        assertThat(saved.wishType).isNull()
    }

    @Test
    fun `POST пустой wishType - ошибка валидации (@NotNull), статус не меняется`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                // wishType намеренно не передаём
                .param("wishText", "текст")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Выберите вариант пожелания")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
    }

    @Test
    fun `POST истёкший токен - «Ссылка недействительна или устарела», вишлист не сохранён`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(
            ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED,
            expiresAt = Instant.now().minusSeconds(3600),
        )

        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "MONEY")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Ссылка недействительна или устарела")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.wishType).isNull()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
    }

    @Test
    fun `POST закрытый статус (FUNDRAISING, COMPLETED) - «Приём пожеланий закрыт», вишлист не сохраняется`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")

        listOf(
            BirthdayEventStatus.FUNDRAISING to LocalDate.of(2026, 5, 15),
            BirthdayEventStatus.COMPLETED to LocalDate.of(2026, 6, 15),
        ).forEach { (status, date) ->
            val event = newEventRaw(ws.id!!, bday.id!!, status, eventDate = date)
            mockMvc.perform(
                post("/wish/${event.magicToken}").with(csrf())
                    .param("wishType", "MONEY")
            )
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Приём пожеланий закрыт")))

            val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
            assertThat(saved.wishType).isNull()
            assertThat(saved.status).isEqualTo(status)
        }
    }

    @Test
    fun `POST невалидный wishType на ЗАКРЫТУЮ форму (FUNDRAISING) - closed-состояние вместо перерисовки формы (MINOR-3)`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.FUNDRAISING)

        // Crafted POST: NONE и пустой wishType — обе ветки ошибок идут через rerenderFormWithError,
        // которая при formOpen=false должна рендерить closed-состояние, а не форму (MINOR-3 ревью M3).
        listOf("NONE", null).forEach { wishType ->
            val request = post("/wish/${event.magicToken}").with(csrf())
                .param("wishText", "что-нибудь")
            if (wishType != null) request.param("wishType", wishType)

            mockMvc.perform(request)
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Приём пожеланий закрыт")))
                // перерисованной формы нет: ни radio, ни textarea, ни кнопки сабмита
                .andExpect(content().string(not(containsString("type=\"radio\""))))
                .andExpect(content().string(not(containsString("<textarea"))))
                .andExpect(content().string(not(containsString("Сохранить пожелание"))))
        }

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.FUNDRAISING)
        assertThat(saved.wishType).isNull()
    }

    @Test
    fun `POST повторное сохранение по тому же токену - токен погашён, consumed-состояние, данные вишлиста не меняются`() {
        val ws = newWorkspaceRaw()
        val bday = newMemberRaw(ws.id!!, "Именинник")
        val event = newEventRaw(ws.id!!, bday.id!!, BirthdayEventStatus.WISH_REQUESTED)

        // первый сабмит: GIFT — сохранение успешно, токен гасится (magic_token_consumed_at, V10)
        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "GIFT")
                .param("wishText", "Первый вариант")
        )
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val savedAfterFirst = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(savedAfterFirst.magicTokenConsumedAt).isNotNull() // токен погашен при первом сохранении

        // повторный сабмит тем же токеном: MONEY — ОТКЛОНЯЕТСЯ (§13.15 отменяет last-write-wins
        // решения M3 «редактируемый до FUNDRAISING»): consumed-состояние вместо успеха,
        // форма не перерисовывается, данные вишлиста НЕ меняются
        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "MONEY")
        )
            .andExpect(content().string(containsString("Пожелание уже сохранено. Ссылка больше не действует")))
            .andExpect(content().string(not(containsString("Спасибо! Пожелание сохранено"))))
            // consumed-состояние вместо формы: ни radio, ни textarea, ни кнопки сабмита
            .andExpect(content().string(not(containsString("type=\"radio\""))))
            .andExpect(content().string(not(containsString("<textarea"))))
            .andExpect(content().string(not(containsString("Сохранить пожелание"))))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.wishType).isEqualTo(WishType.GIFT) // первый сабмит сохранён, повтор не тронул
        assertThat(saved.wishText).isEqualTo("Первый вариант")
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        // токен остаётся в строке (NOT NULL UNIQUE — для аудита, §13.15), но погашен
        assertThat(birthdayEventRepository.findByMagicToken(event.magicToken)).isNotNull()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun newWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun newMemberRaw(workspaceId: Long, displayName: String, birthDate: LocalDate = LocalDate.of(1990, 5, 15)): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                this.birthDate = birthDate
            }
        )

    private fun newEventRaw(
        workspaceId: Long,
        birthdayMemberId: Long,
        status: BirthdayEventStatus,
        expiresAt: Instant = Instant.now().plusSeconds(86_400), // дефолт: TTL не истёк
        wishType: WishType? = null,
        wishText: String? = null,
        // разная дата на итерацию циклов — уникат (member, event_date) V5
        eventDate: LocalDate = LocalDate.of(2026, 5, 15),
    ): BirthdayEvent =
        birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                this.workspaceId = workspaceId
                this.birthdayMemberId = birthdayMemberId
                this.status = status
                this.eventDate = eventDate
                magicToken = "wish-${UUID.randomUUID()}"
                magicTokenExpiresAt = expiresAt
                this.wishType = wishType
                this.wishText = wishText
            }
        )

    private fun setStatusTreasurer(eventId: Long, treasurerMemberId: Long) {
        val managed = birthdayEventRepository.findById(eventId).orElseThrow()
        managed.treasurerMemberId = treasurerMemberId
        birthdayEventRepository.saveAndFlush(managed)
    }

    /** Число вхождений литеральной подстроки в HTML (для проверок «РОВНО один раз»). */
    private fun countOccurrences(html: String, needle: String): Int = html.split(needle).size - 1

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}