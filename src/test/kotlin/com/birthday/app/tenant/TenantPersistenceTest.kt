package com.birthday.app.tenant

import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatExceptionOfType
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.annotation.Transactional
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * CRUD round-trip JPA-сущностей пакета tenant (PLAN.md §4.2, §4.3) на реальном
 * PostgreSQL из Testcontainers — по образцу FlywaySchemaTest.
 *
 * Проверяет маппинг нативных PG enum (payment_method_type, workspace_member_role)
 * и text[] (notify_channels) через ddl-auto: validate + round-trip чтение/запись.
 * @Transactional откатывает каждую тестовую транзакцию.
 */
@SpringBootTest
@Testcontainers
@Transactional
class TenantPersistenceTest {

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var entityManager: EntityManager

    @Test
    fun `Workspace - defaults 500-21-7-Europe-Moscow и enum round-trip`() {
        val inviteCode = "ws-${UUID.randomUUID()}"
        val saved = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда мечты"
                this.inviteCode = inviteCode
                paymentMethodType = PaymentMethodType.CARD
                paymentAccount = "**** 1234"
                paymentBankName = "Т-Банк"
            }
        )
        assertThat(saved.id).isNotNull()

        entityManager.clear()
        val loaded = workspaceRepository.findById(saved.id!!).orElseThrow()
        assertThat(loaded.name).isEqualTo("Команда мечты")
        assertThat(loaded.inviteCode).isEqualTo(inviteCode)
        // defaults из PLAN.md §4.2 / V2-миграции
        assertThat(loaded.defaultAmount).isEqualTo(500)
        assertThat(loaded.askWishDaysBefore).isEqualTo(21)
        assertThat(loaded.startFundraisingDaysBefore).isEqualTo(7)
        assertThat(loaded.timezone).isEqualTo("Europe/Moscow")
        assertThat(loaded.defaultTreasurerMemberId).isNull()
        // нативный PG enum round-trip
        assertThat(loaded.paymentMethodType).isEqualTo(PaymentMethodType.CARD)
        assertThat(loaded.paymentAccount).isEqualTo("**** 1234")
        assertThat(loaded.paymentBankName).isEqualTo("Т-Банк")
        assertThat(loaded.createdAt).isNotNull()

        // finder по invite-коду + второй enum round-trip (PHONE_SBP)
        assertThat(workspaceRepository.findByInviteCode(inviteCode)).isNotNull()
        val sbp = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "SBP Team"
                this.inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        entityManager.clear()
        assertThat(workspaceRepository.findById(sbp.id!!).orElseThrow().paymentMethodType)
            .isEqualTo(PaymentMethodType.PHONE_SBP)
    }

    @Test
    fun `WorkspaceMember - round-trip с text-array notify_channels и enum role`() {
        val workspace = newWorkspace()

        val inviteSentAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val saved = workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = workspace.id!!
                displayName = "Пётр Петров"
                birthDate = LocalDate.of(1990, 5, 15)
                email = "petr@example.com"
                inviteToken = "invite-${UUID.randomUUID()}"
                role = WorkspaceMemberRole.ADMIN
                vkUserId = 123456789L
                vkMessagesAllowed = true
                notifyChannels = listOf("EMAIL", "VK")
                this.inviteSentAt = inviteSentAt
            }
        )
        assertThat(saved.id).isNotNull()

        entityManager.clear()
        val loaded = workspaceMemberRepository.findByInviteToken(saved.inviteToken!!)
        assertThat(loaded).isNotNull()
        assertThat(loaded!!.displayName).isEqualTo("Пётр Петров")
        assertThat(loaded.birthDate).isEqualTo(LocalDate.of(1990, 5, 15))
        assertThat(loaded.email).isEqualTo("petr@example.com")
        // нативный PG enum round-trip
        assertThat(loaded.role).isEqualTo(WorkspaceMemberRole.ADMIN)
        assertThat(loaded.vkUserId).isEqualTo(123456789L)
        assertThat(loaded.vkMessagesAllowed).isTrue()
        // text[] round-trip
        assertThat(loaded.notifyChannels).containsExactly("EMAIL", "VK")
        assertThat(loaded.userId).isNull()
        assertThat(loaded.inviteSentAt).isEqualTo(inviteSentAt)
        assertThat(loaded.createdAt).isNotNull()

        // finders: по workspace, по user (пусто до claim-flow)
        assertThat(workspaceMemberRepository.findByWorkspaceId(workspace.id!!)).hasSize(1)
        assertThat(workspaceMemberRepository.findByUserId(999_999L)).isEmpty()
        assertThat(workspaceMemberRepository.existsByWorkspaceIdAndEmail(workspace.id!!, "petr@example.com"))
            .isTrue()
        assertThat(workspaceMemberRepository.existsByWorkspaceIdAndEmail(workspace.id!!, "net@example.com"))
            .isFalse()
    }

    @Test
    fun `WorkspaceMember - role default MEMBER, vk_messages_allowed default false, пустой массив каналов`() {
        val workspace = newWorkspace()

        val saved = workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = workspace.id!!
                displayName = "Анна"
                birthDate = LocalDate.of(1985, 1, 1)
            }
        )

        entityManager.clear()
        val loaded = workspaceMemberRepository.findById(saved.id!!).orElseThrow()
        assertThat(loaded.role).isEqualTo(WorkspaceMemberRole.MEMBER)
        assertThat(loaded.vkMessagesAllowed).isFalse()
        assertThat(loaded.notifyChannels).isEmpty()
        assertThat(loaded.email).isNull()
        assertThat(loaded.inviteToken).isNull()
    }

    @Test
    fun `WorkspaceMember - дубликат invite_token отклоняется unique-констрейнтом БД`() {
        val workspace = newWorkspace()
        val token = "invite-${UUID.randomUUID()}"

        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = workspace.id!!
                displayName = "Первый"
                birthDate = LocalDate.of(1990, 1, 1)
                inviteToken = token
            }
        )

        assertThatExceptionOfType(DataIntegrityViolationException::class.java)
            .isThrownBy {
                workspaceMemberRepository.saveAndFlush(
                    WorkspaceMember().apply {
                        workspaceId = workspace.id!!
                        displayName = "Второй"
                        birthDate = LocalDate.of(1991, 1, 1)
                        this.inviteToken = token
                    }
                )
            }
        // После нарушения констрейнта транзакция БД помечена aborted — последующие запросы
        // невозможны; данные откатит @Transactional теста. Сам факт исключения уже доказывает
        // работу unique-констрейнта invite_token.
    }

    @Test
    fun `Workspace - Update round-trip (изменение name сохраняется в БД)`() {
        val saved = newWorkspace()

        val managed = workspaceRepository.findById(saved.id!!).orElseThrow()
        managed.name = "Новое название команды"
        workspaceRepository.saveAndFlush(managed)

        // persistence context сброшен — читаем обновлённое значение из БД
        entityManager.clear()
        val reloaded = workspaceRepository.findById(saved.id!!).orElseThrow()
        assertThat(reloaded.name).isEqualTo("Новое название команды")
    }

    @Test
    fun `Workspace - Delete round-trip`() {
        val saved = newWorkspace()
        val id = saved.id!!

        entityManager.clear()
        workspaceRepository.deleteById(id)
        entityManager.flush() // гарантируем отправку DELETE в БД до detach кэша
        entityManager.clear()

        assertThat(workspaceRepository.findById(id)).isEmpty()
    }

    @Test
    fun `WorkspaceMember - findByUserId непустой кейс (member с userId)`() {
        val workspace = newWorkspace()
        val user = userRepository.saveAndFlush(
            User().apply {
                email = "claimed-${UUID.randomUUID()}@example.com"
                passwordHash = "hash"
            }
        )

        val member = workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = workspace.id!!
                userId = user.id
                displayName = "Завоёванный коллега"
                birthDate = LocalDate.of(1992, 3, 10)
            }
        )

        entityManager.clear()
        val found = workspaceMemberRepository.findByUserId(user.id!!)
        assertThat(found).hasSize(1)
        assertThat(found.single().id).isEqualTo(member.id)
        assertThat(found.single().userId).isEqualTo(user.id)
    }

    private fun newWorkspace(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Team ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}