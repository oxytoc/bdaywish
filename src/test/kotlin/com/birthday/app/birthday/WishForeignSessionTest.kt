package com.birthday.app.birthday

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.model.BirthdayEventStatus
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Интеграционные тесты баннера «чужая сессия» на публичной вишлист-странице
 * `/wish/{token}` (PLAN.md §5 M7.4, §13.16, §0.2 дефект 5): публичность magic-link
 * СОХРАНЯЕТСЯ (коллега может быть не зарегистрирован) — в чужой сессии показывается
 * ПРЕДУПРЕЖДЕНИЕ «Вы вошли как {email}. Эта ссылка предназначена для {имя именинника}»
 * + кнопки «Продолжить» / «Выйти» (POST /logout с CSRF); аноним — без баннера;
 * POST НЕ блокируется (авторизация — сам токен, регрессия §13.15/M7.3);
 * структурный anti-spoiler путь (a) — `WishPageData` без treasurer/взносов — сохраняется.
 *
 * Паттерн — как в WishFormTest: реальный PostgreSQL (Testcontainers), MockMvc;
 * логин через POST /login → серверная сессия (как WorkspaceFlowTest). События/члены/
 * пользователи создаются ВРУЧНУГ через репозитории; rate-limit приподнят
 * @TestPropertySource (механика лимита — отдельный RateLimitTest).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.wish-per-minute=1000",
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WishForeignSessionTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @BeforeEach
    fun cleanDb() {
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        userRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // Чужая сессия: баннер-предупреждение (не блокировка)
    // ------------------------------------------------------------------

    @Test
    fun `GET чужая сессия - баннер «Вы вошли как {email}, ссылка для {имя}» + кнопки «Продолжить» и «Выйти», форма НЕ блокируется`() {
        val ws = newWorkspaceRaw()
        val userB = newUser("bday-b@example.com") // владелец ссылки (именинник)
        val memberB = newMemberRaw(
            ws.id!!, "Таинственный именинник",
            userId = userB.id, email = userB.email,
        )
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)
        val userA = newUser("alice-a@example.com") // ЧУЖОЙ пользователь

        val session = login(userA.email)

        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("public/wish"))
            // баннер: email чужого пользователя + имя именинника
            .andExpect(content().string(containsString("Вы вошли как")))
            .andExpect(content().string(containsString("alice-a@example.com")))
            .andExpect(content().string(containsString("Таинственный именинник")))
            .andExpect(content().string(containsString("Эта ссылка предназначена для")))
            // кнопки «Продолжить» / «Выйти»
            .andExpect(content().string(containsString("Продолжить")))
            .andExpect(content().string(containsString("Выйти")))
            // «Выйти» — POST-форма на существующий /logout (скрытый _csrf добавляет
            // Spring Security через th:action — правило 3 AGENTS.md)
            .andExpect(content().string(containsString("action=\"/logout\"")))
            .andExpect(content().string(containsString("method=\"post\"")))
            // модель: атрибуты баннера
            .andExpect(model().attributeExists("foreignSessionWarning", "foreignSessionEmail", "foreignSessionMemberName"))
            .andExpect(model().attribute("foreignSessionEmail", "alice-a@example.com"))
            .andExpect(model().attribute("foreignSessionMemberName", "Таинственный именинник"))
            // НЕ блокировка: форма рендерится и работает
            .andExpect(content().string(containsString("Сохранить пожелание")))
            .andExpect(content().string(containsString("hx-post=\"/wish/${event.magicToken}\"")))
    }

    @Test
    fun `GET чужая сессия на consumed-ветке - баннер показывается, форма НЕ рендерится (консистентно с 7_3)`() {
        val ws = newWorkspaceRaw()
        val userB = newUser("bday-b@example.com")
        val memberB = newMemberRaw(ws.id!!, "Именинник Б", userId = userB.id, email = userB.email)
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)
        val userA = newUser("alice-a@example.com")

        // токен гасим анонимным POST (первичное сохранение вишлиста)
        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "GIFT")
                .param("wishText", "Книга")
        ).andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val session = login(userA.email)

        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            // consumed-состояние (форма не рендерится — как в 7.3)
            .andExpect(content().string(containsString("Пожелание уже сохранено. Ссылка больше не действует")))
            .andExpect(content().string(not(containsString("type=\"radio\""))))
            .andExpect(content().string(not(containsString("<textarea"))))
            // но предупреждение о чужой сессии уместно и здесь
            .andExpect(content().string(containsString("Вы вошли как")))
            .andExpect(content().string(containsString("alice-a@example.com")))
            .andExpect(content().string(containsString("Именинник Б")))
            .andExpect(model().attributeExists("consumed", "foreignSessionWarning"))
    }

    @Test
    fun `GET чужая сессия на closed-ветке (FUNDRAISING) - баннер + «Приём пожеланий закрыт», treasurer и вишлист-текст НЕ утекают`() {
        val ws = newWorkspaceRaw()
        val userB = newUser("bday-b@example.com")
        val memberB = newMemberRaw(ws.id!!, "Именинник Б", userId = userB.id, email = userB.email)
        val treasurer = newMemberRaw(ws.id!!, "Секретный казначей")
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.FUNDRAISING)
        // данные события, которые НЕ должны утечь в контент чужой сессии: treasurer + вишлист-текст
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.treasurerMemberId = treasurer.id
        managed.wishText = "Секретный вишлист-текст"
        birthdayEventRepository.saveAndFlush(managed)
        val userA = newUser("alice-a@example.com")

        val session = login(userA.email)

        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            // closed-состояние: форма не рендерится, «Приём пожеланий закрыт»
            .andExpect(content().string(containsString("Приём пожеланий закрыт")))
            .andExpect(content().string(not(containsString("type=\"radio\""))))
            .andExpect(content().string(not(containsString("<textarea"))))
            // но предупреждение о чужой сессии уместно и здесь (консистентно с формой/consumed)
            .andExpect(content().string(containsString("Вы вошли как")))
            .andExpect(content().string(containsString("alice-a@example.com")))
            .andExpect(content().string(containsString("Именинник Б")))
            .andExpect(model().attributeExists("closed", "foreignSessionWarning"))
            // регрессия anti-spoiler (a): treasurer/взносы/вишлист-текст в контенте и модели НЕТ
            .andExpect(model().attributeDoesNotExist("treasurerMemberId", "treasurer", "contributions"))
            .andExpect(content().string(not(containsString("Секретный казначей"))))
            .andExpect(content().string(not(containsString("Секретный вишлист-текст"))))
    }

    // ------------------------------------------------------------------
    // Своя сессия / аноним: без баннера
    // ------------------------------------------------------------------

    @Test
    fun `GET своя сессия (именинник залогинен, совпадение по user_id claimed-члена) - без баннера`() {
        val ws = newWorkspaceRaw()
        val userB = newUser("bday-b@example.com")
        val memberB = newMemberRaw(ws.id!!, "Именинник Б", userId = userB.id, email = userB.email)
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)

        val session = login(userB.email)

        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Именинник Б"))) // форма именинника видна
            .andExpect(content().string(not(containsString("Вы вошли как"))))
            .andExpect(model().attributeDoesNotExist("foreignSessionWarning", "foreignSessionEmail", "foreignSessionMemberName"))
    }

    @Test
    fun `GET своя сессия по email (claimed-член без user_id, email совпал) - без баннера`() {
        val ws = newWorkspaceRaw()
        // member заведён админом с email, но НЕ claim'нут (user_id = null)
        val memberB = newMemberRaw(ws.id!!, "Именинник Б", email = "bday-b@example.com")
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)
        val userB = newUser("bday-b@example.com") // зарегистрировался ПОСЛЕ создания member'а

        val session = login(userB.email)

        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Вы вошли как"))))
            .andExpect(model().attributeDoesNotExist("foreignSessionWarning", "foreignSessionEmail", "foreignSessionMemberName"))
    }

    @Test
    fun `GET анонимно - без баннера (публичность magic-link сохранена, как до 7_4)`() {
        val ws = newWorkspaceRaw()
        val memberB = newMemberRaw(ws.id!!, "Таинственный именинник")
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)

        mockMvc.perform(get("/wish/${event.magicToken}"))
            .andExpect(status().isOk())
            .andExpect(view().name("public/wish"))
            .andExpect(content().string(containsString("Таинственный именинник")))
            .andExpect(content().string(containsString("Сохранить пожелание")))
            .andExpect(content().string(not(containsString("Вы вошли как"))))
            .andExpect(model().attributeDoesNotExist("foreignSessionWarning", "foreignSessionEmail", "foreignSessionMemberName"))
    }

    // ------------------------------------------------------------------
    // POST НЕ блокируется (авторизация — сам токен) + регрессия 7.3
    // ------------------------------------------------------------------

    @Test
    fun `POST из чужой сессии НЕ блокируется - вишлист сохраняется, токен гасится (регрессия 7_3)`() {
        val ws = newWorkspaceRaw()
        val userB = newUser("bday-b@example.com")
        val memberB = newMemberRaw(ws.id!!, "Именинник Б", userId = userB.id, email = userB.email)
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)
        val userA = newUser("alice-a@example.com")

        val session = login(userA.email)

        mockMvc.perform(
            post("/wish/${event.magicToken}").session(session).with(csrf())
                .param("wishType", "GIFT")
                .param("wishText", "Книга из чужой сессии")
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        val saved = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(saved.wishType).isEqualTo(WishType.GIFT)
        assertThat(saved.wishText).isEqualTo("Книга из чужой сессии")
        assertThat(saved.status).isEqualTo(BirthdayEventStatus.WISH_RECEIVED)
        assertThat(saved.magicTokenConsumedAt).isNotNull() // токен погашён (§13.15)

        // повторный POST тем же токеном из чужой сессии — consumed-состояние (7.3 не сломан)
        mockMvc.perform(
            post("/wish/${event.magicToken}").session(session).with(csrf())
                .param("wishType", "MONEY")
        )
            .andExpect(content().string(containsString("Пожелание уже сохранено. Ссылка больше не действует")))

        val after = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(after.wishText).isEqualTo("Книга из чужой сессии") // данные не изменились
    }

    // ------------------------------------------------------------------
    // Регрессия anti-spoiler (a): структурная гарантия WishPageData сохраняется
    // ------------------------------------------------------------------

    @Test
    fun `GET чужая сессия - anti-spoiler (a), в модели и контенте НЕТ treasurer и взносов (обе ветки)`() {
        val ws = newWorkspaceRaw()
        val userB = newUser("bday-b@example.com")
        val memberB = newMemberRaw(ws.id!!, "Таинственный именинник", userId = userB.id, email = userB.email)
        val treasurer = newMemberRaw(ws.id!!, "Секретный казначей")
        val event = newEventRaw(ws.id!!, memberB.id!!, BirthdayEventStatus.WISH_REQUESTED)
        // treasurer события заполнен — даже так НЕ утекает в модель/контент чужой сессии
        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.treasurerMemberId = treasurer.id
        birthdayEventRepository.saveAndFlush(managed)
        val userA = newUser("alice-a@example.com")
        val session = login(userA.email)

        // ветка «форма открыта»
        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            .andExpect(model().attributeExists("foreignSessionWarning"))
            .andExpect(model().attributeDoesNotExist("treasurerMemberId", "treasurer", "contributions", "workspace", "workspaceName"))
            .andExpect(content().string(not(containsString("Секретный казначей"))))
            .andExpect(content().string(not(containsString(ws.name))))

        // ветка «consumed» (токен гасим анонимно) — гарантии те же
        mockMvc.perform(
            post("/wish/${event.magicToken}").with(csrf())
                .param("wishType", "GIFT")
                .param("wishText", "Книга")
        ).andExpect(content().string(containsString("Спасибо! Пожелание сохранено")))

        mockMvc.perform(get("/wish/${event.magicToken}").session(session))
            .andExpect(status().isOk())
            .andExpect(model().attributeExists("consumed", "foreignSessionWarning"))
            .andExpect(model().attributeDoesNotExist("treasurerMemberId", "treasurer", "contributions", "workspace", "workspaceName"))
            .andExpect(content().string(not(containsString("Секретный казначей"))))
            .andExpect(content().string(not(containsString(ws.name))))
    }

    // ------------------------------------------------------------------
    // Helpers (паттерн WishFormTest / WorkspaceFlowTest)
    // ------------------------------------------------------------------

    private fun newWorkspaceRaw(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun newUser(email: String): User =
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = false
                consentGivenAt = Instant.now()
            }
        )

    private fun newMemberRaw(
        workspaceId: Long,
        displayName: String,
        userId: Long? = null,
        email: String? = null,
        birthDate: LocalDate = LocalDate.of(1990, 5, 15),
    ): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                this.birthDate = birthDate
                this.userId = userId
                this.email = email
            }
        )

    private fun newEventRaw(
        workspaceId: Long,
        birthdayMemberId: Long,
        status: BirthdayEventStatus,
        expiresAt: Instant = Instant.now().plusSeconds(86_400), // дефолт: TTL не истёк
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
            }
        )

    /** Реальный логин через POST /login → серверная сессия (паттерн WorkspaceFlowTest). */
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

    companion object {
        private const val PASSWORD = "Str0ngPass!"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}