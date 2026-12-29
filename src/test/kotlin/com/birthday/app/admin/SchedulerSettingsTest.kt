package com.birthday.app.admin

import com.birthday.app.admin.dto.SchedulerSettingsForm
import com.birthday.app.admin.repository.AppSettingRepository
import com.birthday.app.admin.service.SchedulerSettingsService
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.scheduler.BirthdayCron
import com.birthday.app.birthday.scheduler.BirthdayCronScheduler
import com.birthday.app.config.MutableClock
import com.birthday.app.notification.repository.NotificationLogRepository
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpSession
import org.springframework.test.context.TestPropertySource
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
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
import java.time.ZoneId
import java.util.UUID
import javax.sql.DataSource

/**
 * Интеграционные тесты настроек планировщика (`/admin/scheduler`, только супер-админ):
 * - GET: форма предзаполнена эффективными значениями (дефолты env — cron каждый час);
 * - POST: сохранение в `app_settings` (at-rest шифрование единым паттерном таблицы),
 *   аудит updated_at/updated_by и **перепланирование триггера без рестарта**
 *   ([BirthdayCronScheduler.activeCron()] — новый cron после сохранения);
 * - валидация: невалидный cron → ошибка поля `cron` (CronExpression), час утра вне 0..23 → ошибка поля;
 * - гейты триггера: настройка БД `scheduler.enabled=false` глушит прогон, `true` возвращает
 *   (env kill-switch в этом контексте принудительно true — @TestPropertySource, поэтому
 *   проверяется именно UI-флаг); morning-hour из БД влияет на «утреннее» окно прогона;
 * - права: не-супер-админ → 403.
 *
 * Часы — @Primary [MutableClock] (паттерн BirthdayCronTest): детерминированное «утро» MSK.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = ["app.scheduler.enabled=true"])
@Testcontainers
class SchedulerSettingsTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var userRepository: UserRepository
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var notificationLogRepository: NotificationLogRepository
    @Autowired private lateinit var appSettingRepository: AppSettingRepository
    @Autowired private lateinit var schedulerSettingsService: SchedulerSettingsService
    @Autowired private lateinit var cronScheduler: BirthdayCronScheduler
    @Autowired private lateinit var cron: BirthdayCron
    @Autowired private lateinit var passwordEncoder: PasswordEncoder
    @Autowired private lateinit var clock: MutableClock
    @Autowired private lateinit var dataSource: DataSource

    private lateinit var jdbc: JdbcTemplate

    /**
     * Часы — управляемые (утро MSK без sleep), паттерн BirthdayCronTest.
     *
     * env kill-switch `app.scheduler.enabled` ПРИНУДИТЕЛЬНО true в этом контексте
     * (@TestPropertySource): иначе гейт из test-yml глушил бы scheduledRun раньше проверки
     * UI-флага, и поведение прогона определялось бы не настройкой БД. С env=true поведение
     * прогона определяется ТОЛЬКО настройкой БД `scheduler.enabled` / `scheduler.morning-hour`
     * (что и проверяется ниже). Авто-триггер крона (ежечасно) в этом контексте активен, но
     * гейтнут настройкой БД и мутации идемпотентны (dedup-карта + уникаты БД) — на проверки
     * не влияет.
     */
    @TestConfiguration
    class Config {
        @Bean @Primary fun schedulerTestClock(): MutableClock = MutableClock(BASE_INSTANT)
    }

    @BeforeEach
    fun cleanDb() {
        jdbc = JdbcTemplate(dataSource)
        clock.setTo(BASE_INSTANT)
        appSettingRepository.deleteAll()
        notificationLogRepository.deleteAll()
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    @AfterEach
    fun cleanSettings() {
        // Настройки не должны протекать между тестами класса (общая БД контекста)
        appSettingRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // GET: форма и дефолты
    // ------------------------------------------------------------------

    @Test
    fun `GET - форма предзаполнена дефолтами env — cron каждый час, час утра 10, включен`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(get("/admin/scheduler").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/scheduler"))
            .andExpect(model().attributeExists("form"))
            .andExpect(content().string(Matchers.containsString("0 0 * * * *")))
    }

    // ------------------------------------------------------------------
    // POST: сохранение + перепланирование + аудит
    // ------------------------------------------------------------------

    @Test
    fun `POST - сохраняет настройки, перепланирует триггер без рестарта, пишет аудит`() {
        val superadmin = createSuperadmin()
        val session = login(superadmin.email)

        mockMvc.perform(
            post("/admin/scheduler").with(csrf()).session(session)
                .param("cron", "0 30 2 * * *")
                .param("morningHour", "9")
                .param("enabled", "on"),
        )
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/admin/scheduler"))

        // Значения в app_settings (at-rest — шифрование единым паттерном таблицы)
        assertThat(storedValue(SchedulerSettingsService.KEY_CRON)).startsWith("ENC:v1:")
        assertThat(schedulerSettingsService.cron()).isEqualTo("0 30 2 * * *")
        assertThat(schedulerSettingsService.morningHour()).isEqualTo(9)
        assertThat(schedulerSettingsService.enabled()).isTrue()

        // Перепланирование БЕЗ рестарта: триггер зарегистрирован на новый cron
        assertThat(cronScheduler.activeCron()).isEqualTo("0 30 2 * * *")

        // Аудит: кто и когда менял
        val audit = jdbc.queryForMap(
            "SELECT updated_by, updated_at FROM app_settings WHERE key = ?",
            SchedulerSettingsService.KEY_CRON,
        )
        assertThat(audit["updated_by"]).isEqualTo(superadmin.email)
        assertThat(audit["updated_at"]).isNotNull()
    }

    @Test
    fun `POST - невалидный cron ошибка поля, настройки и триггер не меняются`() {
        val session = login(createSuperadmin().email)
        // Интент теста — «триггер НЕ ПЕРЕПЛАНИРУЕТСЯ при невалидном cron»: снимок текущего
        // расписания берём до POST (триггер не сбрасывается cleanup'ом @BeforeEach/@AfterEach —
        // утверждение против ДЕФОЛТА делало бы тест хрупким к порядку выполнения)
        val cronBefore = cronScheduler.activeCron()

        mockMvc.perform(
            post("/admin/scheduler").with(csrf()).session(session)
                .param("cron", "раз-два-три")
                .param("morningHour", "10")
                .param("enabled", "on"),
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/scheduler"))
            .andExpect(model().attributeHasFieldErrors("form", "cron"))

        // Ничего не сохранено и не перепланировано
        assertThat(storedValue(SchedulerSettingsService.KEY_CRON)).isNull()
        assertThat(cronScheduler.activeCron()).isEqualTo(cronBefore)
    }

    @Test
    fun `POST - час утра вне 0-23 ошибка поля`() {
        val session = login(createSuperadmin().email)

        mockMvc.perform(
            post("/admin/scheduler").with(csrf()).session(session)
                .param("cron", "0 0 * * * *")
                .param("morningHour", "24"),
        )
            .andExpect(status().isOk())
            .andExpect(view().name("admin/scheduler"))
            .andExpect(model().attributeHasFieldErrors("form", "morningHour"))

        mockMvc.perform(
            post("/admin/scheduler").with(csrf()).session(session)
                .param("cron", "0 0 * * * *")
                .param("morningHour", "-1"),
        )
            .andExpect(model().attributeHasFieldErrors("form", "morningHour"))
    }

    // ------------------------------------------------------------------
    // Гейты триггера: enabled и morning-hour из БД
    // ------------------------------------------------------------------

    @Test
    fun `enabled=false глушит триггер, enabled=true возвращает`() {
        val ws = createWorkspace()
        createMember(ws.id!!, month = 12, day = 20) // ДР вне окна вишлиста — при обработке создастся только UPCOMING
        // Часы: 10:00 MSK (BASE_INSTANT) — «утро» наступило, morning-hour=10 (дефолт)

        // UI-флаг выключен → scheduledRun глушится, прогона нет
        schedulerSettingsService.save(
            SchedulerSettingsForm(cron = DEFAULT_CRON, morningHour = 10, enabled = false),
            actorEmail = "admin@test.local",
        )
        cron.scheduledRun()
        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).isEmpty()

        // UI-флаг включен → триггер снова работает, событие автосоздано
        schedulerSettingsService.save(
            SchedulerSettingsForm(cron = DEFAULT_CRON, morningHour = 10, enabled = true),
            actorEmail = "admin@test.local",
        )
        assertThat(schedulerSettingsService.enabled()).isTrue() // DB-гейт открыт
        cron.scheduledRun()
        val events = birthdayEventRepository.findByWorkspaceId(ws.id!!)
        assertThat(events).hasSize(1)
        assertThat(events.single().eventDate).isEqualTo(LocalDate.of(2026, 12, 20))
    }

    @Test
    fun `morning-hour из БД влияет на утреннее окно прогона`() {
        val ws = createWorkspace()
        createMember(ws.id!!, month = 12, day = 20)
        // 13:00 MSK — между morning-hour=20 (не наступило) и morning-hour=10 (наступило)
        val moscowAfternoon = LocalDate.of(2026, 6, 15).atTime(13, 0).atZone(ZoneId.of("Europe/Moscow"))
        clock.setTo(moscowAfternoon.toInstant())
        schedulerSettingsService.save(
            SchedulerSettingsForm(cron = DEFAULT_CRON, morningHour = 10, enabled = true),
            actorEmail = "admin@test.local",
        )

        // morning-hour=20: 13:00 < 20 → утро не наступило → прогон no-op
        schedulerSettingsService.save(
            SchedulerSettingsForm(cron = DEFAULT_CRON, morningHour = 20, enabled = true),
            actorEmail = "admin@test.local",
        )
        cron.scheduledRun()
        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).isEmpty()

        // morning-hour=10: 13:00 >= 10 → утро наступило → обработка (автосоздание события)
        schedulerSettingsService.save(
            SchedulerSettingsForm(cron = DEFAULT_CRON, morningHour = 10, enabled = true),
            actorEmail = "admin@test.local",
        )
        cron.scheduledRun()
        assertThat(birthdayEventRepository.findByWorkspaceId(ws.id!!)).hasSize(1)
    }

    // ------------------------------------------------------------------
    // Права
    // ------------------------------------------------------------------

    @Test
    fun `не-супер-админ получает 403 на GET и POST настроек планировщика`() {
        val session = login(createUser().email)

        mockMvc.perform(get("/admin/scheduler").session(session))
            .andExpect(status().isForbidden())
        mockMvc.perform(
            post("/admin/scheduler").with(csrf()).session(session)
                .param("cron", "0 0 * * * *")
                .param("morningHour", "10"),
        ).andExpect(status().isForbidden())
        // Настройки не изменены не-супер-админом
        assertThat(storedValue(SchedulerSettingsService.KEY_CRON)).isNull()
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    private fun storedValue(key: String): String? =
        jdbc.queryForList("SELECT value_encrypted FROM app_settings WHERE key = ?", String::class.java, key)
            .firstOrNull()

    private fun createSuperadmin(): User = createUser(superadmin = true)

    private fun createUser(superadmin: Boolean = false): User {
        val email = "user-${UUID.randomUUID().toString().take(8)}@example.com"
        return userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
                isSuperadmin = superadmin
            },
        )
    }

    private fun login(email: String): MockHttpSession {
        val result = mockMvc.perform(
            post("/login").with(csrf())
                .param("username", email)
                .param("password", PASSWORD),
        )
            .andExpect(status().is3xxRedirection())
            .andReturn()
        return result.request.getSession(false) as MockHttpSession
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

    companion object {
        private const val PASSWORD = "password123"
        private const val DEFAULT_CRON = "0 0 * * * *"
        val BASE_INSTANT: Instant = Instant.parse("2026-06-15T07:00:00Z") // 10:00 MSK

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
