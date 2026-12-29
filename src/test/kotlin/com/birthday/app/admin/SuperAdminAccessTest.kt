package com.birthday.app.admin

import com.birthday.app.config.SuperAdminBootstrap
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.mock.web.MockHttpSession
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
import java.util.UUID

/**
 * Интеграционные тесты роли SUPERADMIN (админ-панель проекта):
 * - пути админ-панели `/admin/` с wildcards закрыты ролевой проверкой: MEMBER/ADMIN
 *   команды → 403, супер-админ → 200, аноним → редирект на логин;
 * - ссылка «Админ-панель» в navbar видна только супер-админу (NavbarModelAdvice + layouts/base);
 * - startup-компонент [SuperAdminBootstrap]: `app.superadmin.email` проставляет
 *   `users.is_superadmin` существующей учётке (идемпотентно), отсутствующая учётка — не ошибка.
 *
 * Паттерн — как WorkspaceSettingsTest: реальный PostgreSQL (Testcontainers), MockMvc, логин
 * через POST /login → серверная сессия. Роли команды (workspace_members.role ADMIN/MEMBER)
 * НЕ дают доступа к админ-панели — это роли уровня сервиса (users.is_superadmin).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class SuperAdminAccessTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @Autowired
    private lateinit var superAdminBootstrap: SuperAdminBootstrap

    @BeforeEach
    fun cleanDb() {
        // Порядок важен из-за FK: workspace_members → workspaces → users
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `MEMBER команды получает 403 на все страницы админ-панели`() {
        val session = login(createUser(role = WorkspaceMemberRole.MEMBER).email)

        for (path in ADMIN_PATHS) {
            mockMvc.perform(get(path).session(session))
                .andExpect(status().isForbidden())
        }
    }

    @Test
    fun `ADMIN команды получает 403 на все страницы админ-панели`() {
        val session = login(createUser(role = WorkspaceMemberRole.ADMIN).email)

        for (path in ADMIN_PATHS) {
            mockMvc.perform(get(path).session(session))
                .andExpect(status().isForbidden())
        }
    }

    @Test
    fun `супер-админ получает 200 на все страницы админ-панели`() {
        val session = login(createUser(superadmin = true).email)

        mockMvc.perform(get("/admin").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/index"))
        mockMvc.perform(get("/admin/email").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/email"))
            .andExpect(model().attributeExists("form"))
        mockMvc.perform(get("/admin/vk").session(session))
            .andExpect(status().isOk())
            .andExpect(view().name("admin/vk"))
            .andExpect(model().attributeExists("form"))
    }

    @Test
    fun `аноним на страницы админ-панели — редирект на логин`() {
        mockMvc.perform(get("/admin/email"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("http://localhost/login"))
    }

    @Test
    fun `navbar — ссылка админ-панели видна только супер-админу`() {
        // Супер-админ: ссылка в navbar + атрибут модели isSuperadmin=true
        val adminSession = login(createUser(superadmin = true).email)
        mockMvc.perform(get("/dashboard").session(adminSession))
            .andExpect(status().isOk())
            .andExpect(model().attribute("isSuperadmin", true))
            .andExpect(content().string(Matchers.containsString("href=\"/admin\"")))

        // Обычный пользователь: ссылки нет + атрибут модели isSuperadmin=false
        val userSession = login(createUser().email)
        mockMvc.perform(get("/dashboard").session(userSession))
            .andExpect(status().isOk())
            .andExpect(model().attribute("isSuperadmin", false))
            .andExpect(content().string(Matchers.not(Matchers.containsString("href=\"/admin\""))))
    }

    @Test
    fun `startup-компонент — проставляет флаг существующей учётке идемпотентно и не падает на отсутствующей`() {
        val user = createUser()
        assertThat(userRepository.findByEmail(user.email)!!.isSuperadmin).isFalse()

        // Существующая учётка — флаг проставляется (нормализация email: регистр/пробелы)
        superAdminBootstrap.apply("  ${user.email.uppercase()}  ")
        assertThat(userRepository.findByEmail(user.email)!!.isSuperadmin).isTrue()

        // Идемпотентность: повторный вызов не ломает данные
        superAdminBootstrap.apply(user.email)
        assertThat(userRepository.findByEmail(user.email)!!.isSuperadmin).isTrue()

        // Отсутствующая учётка — не ошибка (только warn в лог), учётки не создаются
        val usersBefore = userRepository.count()
        superAdminBootstrap.apply("net-takogo-polzovatelya@example.com")
        assertThat(userRepository.count()).isEqualTo(usersBefore)

        // Пустое значение — no-op
        superAdminBootstrap.apply("")
        assertThat(userRepository.count()).isEqualTo(usersBefore)
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    private fun createUser(role: WorkspaceMemberRole? = null, superadmin: Boolean = false): User {
        val email = "user-${UUID.randomUUID().toString().take(8)}@example.com"
        val user = userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
                isSuperadmin = superadmin
            },
        )
        if (role != null) {
            val workspace = workspaceRepository.saveAndFlush(
                Workspace().apply {
                    name = "Команда-${UUID.randomUUID()}"
                    inviteCode = "code-${UUID.randomUUID()}"
                    paymentMethodType = PaymentMethodType.PHONE_SBP
                    timezone = "Europe/Moscow"
                },
            )
            workspaceMemberRepository.saveAndFlush(
                WorkspaceMember().apply {
                    workspaceId = workspace.id
                    userId = user.id
                    displayName = "Участник-${role.name}"
                    birthDate = LocalDate.of(1990, 1, 10)
                    this.role = role
                },
            )
        }
        return user
    }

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

    companion object {
        private const val PASSWORD = "password123"
        private val ADMIN_PATHS = listOf("/admin", "/admin/email", "/admin/vk")

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
