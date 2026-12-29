package com.birthday.app.tenant

import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceJoinEmailTakenException
import com.birthday.app.tenant.service.WorkspaceJoinResult
import com.birthday.app.tenant.service.WorkspaceJoinService
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Интеграционные тесты гонки двух одновременных присоединений к команде с одним email:
 * проигравший INSERT отклоняется частичным уникальным индексом `(workspace_id, email)`, а
 * пользователь получает дружелюбную ошибку формы, а не 500.
 *
 * Три уровня проверки:
 * - сервис: приманка-репозиторий (`save` для «гоночного» email бросает
 *   `DataIntegrityViolationException`) — из-под `@Transactional` уходит доменное
 *   [WorkspaceJoinEmailTakenException], а не `UnexpectedRollbackException` и не DIV наружу;
 * - контроллер: тот же сценарий через `POST /join` — 200 + сообщение «email уже занят»,
 *   в БД дублей нет;
 * - живая гонка: два потока присоединяются одновременно к реальному PostgreSQL — победитель
 *   создаёт member, проигравший получает либо доменное исключение, либо дружелюбный результат;
 *   в БД ровно один member, `UnexpectedRollbackException` не возникает ни в одном потоке.
 *
 * Приманка объявляется только здесь (отдельный контекст), чтобы не влиять на остальные тесты
 * join-flow: все остальные методы репозитория делегируются настоящему бину.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(
    properties = [
        "app.rate-limit.login-per-minute=1000",
    ],
)
class WorkspaceJoinRaceTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    /** Приманка: делегирует настоящему репозиторию, кроме `save` для [BaitWorkspaceMemberRepository.rejectEmail]. */
    @Autowired
    private lateinit var baitRepository: BaitWorkspaceMemberRepository

    @Autowired
    private lateinit var memberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var joinService: WorkspaceJoinService

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var passwordEncoder: PasswordEncoder

    @TestConfiguration
    class BaitConfig {

        @Bean
        @Primary
        fun baitWorkspaceMemberRepository(
            @Qualifier("workspaceMemberRepository") real: WorkspaceMemberRepository,
        ): BaitWorkspaceMemberRepository = BaitWorkspaceMemberRepository(real)
    }

    /**
     * Приманка гонки: `save` для «гоночного» email бросает `DataIntegrityViolationException` —
     * как если бы параллельная транзакция уже закоммитила такой же `(workspace_id, email)`.
     * Остальные методы (включая `saveAndFlush`, которым тесты чистят БД) делегируются настоящему
     * репозиторию; сервис присоединения использует именно `save`.
     */
    class BaitWorkspaceMemberRepository(
        private val real: WorkspaceMemberRepository,
    ) : WorkspaceMemberRepository by real {

        /** Email, вставку для которого имитируем отклонённой; null — всё проходит по-настоящему. */
        var rejectEmail: String? = null

        override fun <S : WorkspaceMember> save(entity: S): S {
            val rejected = rejectEmail
            if (rejected != null && entity.email == rejected) {
                throw DataIntegrityViolationException(
                    "duplicate key value violates unique constraint \"ux_workspace_members_ws_email\"",
                )
            }
            return real.save(entity)
        }
    }

    @BeforeEach
    fun cleanDb() {
        baitRepository.rejectEmail = null
        memberRepository.deleteAll()
        workspaceRepository.deleteAll()
        userRepository.deleteAll()
    }

    @Test
    fun `гонка на сервисе — отклонённая вставка бросает доменное исключение, а не UnexpectedRollbackException`() {
        val s = setup()
        val user = createUser()
        baitRepository.rejectEmail = user.email

        // assertThrows падает и на UnexpectedRollbackException (это не подкласс доменного),
        // так что успех означает: из-под @Transactional ушло именно доменное исключение.
        val thrown = assertThrows(
            WorkspaceJoinEmailTakenException::class.java,
        ) {
            joinService.join(s.ws.inviteCode, user.id!!, BIRTH_DATE)
        }
        assertThat(thrown).hasMessage("В команде уже есть участник с таким email")

        // Транзакция откатилась: участника в БД нет.
        assertThat(memberRepository.findByUserId(user.id!!)).isEmpty()
        assertThat(memberRepository.findByWorkspaceId(s.ws.id!!)).hasSize(1) // только админ
    }

    @Test
    fun `гонка на контроллере — POST отрисовывает дружелюбную ошибку, member не создан`() {
        val s = setup()
        val user = createUser()
        baitRepository.rejectEmail = user.email

        mockMvc.perform(
            post("/join").session(login(user.email)).with(csrf())
                .param("inviteCode", s.ws.inviteCode)
                .param("birthDate", "1990-01-01")
                .param("consent", "on"),
        )
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("уже есть участник с вашим email")))

        assertThat(memberRepository.findByUserId(user.id!!)).isEmpty()
        assertThat(memberRepository.findByWorkspaceId(s.ws.id!!)).hasSize(1) // только админ
    }

    @Test
    fun `живая гонка на реальном PostgreSQL — один member на пользователя, проигравший без 500`() {
        // Раундов несколько: какая именно дружелюбная ветка срабатывает у проигравшего
        // (доменное исключение от уникального индекса либо ALREADY_MEMBER/EMAIL_TAKEN от
        // prelim-проверки, увидевшей вставу победителя) — вопрос тайминга; инварианты
        // одинаковы для всех исходов.
        val pool = Executors.newFixedThreadPool(4)
        val outcomes = mutableListOf<String>()
        try {
            repeat(ROUNDS) {
                val s = setup()
                val user = createUser()
                val barrier = CyclicBarrier(2)
                val futures = List(2) {
                    pool.submit<Outcome> {
                        barrier.await(30, TimeUnit.SECONDS)
                        try {
                            Outcome.Result(joinService.join(s.ws.inviteCode, user.id!!, BIRTH_DATE))
                        } catch (e: WorkspaceJoinEmailTakenException) {
                            Outcome.Rejected()
                        }
                    }
                }
                // Любое иное исключение (в том числе UnexpectedRollbackException или DIV
                // наружу) уронило бы Future и уронило тест — 500-ветка здесь невозможна.
                val round = futures.map { it.get(60, TimeUnit.SECONDS) }
                outcomes += round.map { outcomeToString(it) }

                // Ровно один member на пользователя (дублей уникальный индекс не допускает)
                // и не больше одного победителя в раунде.
                assertThat(memberRepository.findByUserId(user.id!!)).hasSize(1)
                assertThat(round.count { it is Outcome.Result && it.result.status == WorkspaceJoinResult.Status.JOINED })
                    .isLessThanOrEqualTo(1)
            }
        } finally {
            pool.shutdownNow()
        }
        println("гонка: исходы за $ROUNDS раундов = " + outcomes.groupingBy { it }.eachCount())
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Исходы потока-участника гонки. */
    private sealed class Outcome {
        class Result(val result: WorkspaceJoinResult) : Outcome()
        class Rejected : Outcome()
    }

    private fun outcomeToString(outcome: Outcome): String = when (outcome) {
        is Outcome.Result -> "RESULT:${outcome.result.status}"
        is Outcome.Rejected -> "REJECTED"
    }

    private class Setup(val ws: Workspace)

    private fun setup(): Setup {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда-${UUID.randomUUID()}"
                inviteCode = "code-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                timezone = "Europe/Moscow"
            },
        )
        val adminUser = createUser()
        memberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = adminUser.id
                displayName = "Админ команды"
                birthDate = LocalDate.of(1990, 1, 10)
                role = WorkspaceMemberRole.ADMIN
                email = adminUser.email
            },
        )
        return Setup(ws)
    }

    private fun createUser(): User =
        userRepository.saveAndFlush(
            User().apply {
                email = "user-${UUID.randomUUID().toString().take(8)}@example.com"
                fullName = "Участник Гонки"
                passwordHash = passwordEncoder.encode(PASSWORD)
                emailVerified = true
                consentGivenAt = Instant.now()
            },
        )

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

    companion object {
        const val PASSWORD = "password123"

        /** День рождения участника гонки (одинаков у обоих потоков). */
        val BIRTH_DATE: LocalDate = LocalDate.of(1990, 1, 1)

        /** Число раундов живой гонки (по два параллельных присоединения в каждом). */
        const val ROUNDS = 10

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}
