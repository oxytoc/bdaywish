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
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * CRUD round-trip JPA-сущности [BirthdayEvent] (PLAN.md §4.4, миграция V5) на реальном
 * PostgreSQL из Testcontainers — по образцу TenantPersistenceTest.
 *
 * Проверяет маппинг нативных PG enum (`birthday_event_status`, `wish_type`) через
 * ddl-auto: validate + round-trip чтение/запись, UNIQUE magic_token и уникат
 * `(birthday_member_id, event_date)` (DataIntegrityViolationException на дубль),
 * nullable wish_type/wish_text/treasurer_member_id и @UpdateTimestamp.
 * @Transactional откатывает каждую тестовую транзакцию.
 */
@SpringBootTest
@Testcontainers
@Transactional
class BirthdayEventPersistenceTest {

    @Autowired
    private lateinit var birthdayEventRepository: BirthdayEventRepository

    @Autowired
    private lateinit var workspaceMemberRepository: WorkspaceMemberRepository

    @Autowired
    private lateinit var workspaceRepository: WorkspaceRepository

    @Autowired
    private lateinit var entityManager: EntityManager

    @Test
    fun `BirthdayEvent - round-trip всех статусов и wish_type enum, nullable поля`() {
        val workspace = newWorkspace()
        val member = newMember(workspace.id!!)

        // все значения birthday_event_status (разные event_date — уникат (member, date) V5)
        val statuses = BirthdayEventStatus.entries
        statuses.forEachIndexed { index, status ->
            val saved = saveEvent(workspace.id!!, member.id!!, status, eventDate = LocalDate.of(2026, 1, 1).plusDays(index.toLong()))
            assertThat(saved.id).isNotNull()
            assertThat(saved.createdAt).isNotNull()
        }
        entityManager.clear()

        statuses.forEachIndexed { index, status ->
            val loaded = birthdayEventRepository
                .findByBirthdayMemberIdAndEventDate(member.id!!, LocalDate.of(2026, 1, 1).plusDays(index.toLong()))!!
            assertThat(loaded.status).isEqualTo(status) // нативный PG enum round-trip
            // nullable поля по умолчанию пустые
            assertThat(loaded.wishType).isNull()
            assertThat(loaded.wishText).isNull()
            assertThat(loaded.treasurerMemberId).isNull()
            assertThat(loaded.magicTokenExpiresAt).isNotNull()
        }

        // все значения wish_type (GIFT/MONEY/NONE) + текст
        val wishTypes = WishType.entries
        wishTypes.forEachIndexed { index, wishType ->
            val event = saveEvent(workspace.id!!, member.id!!, BirthdayEventStatus.WISH_RECEIVED, eventDate = LocalDate.of(2027, 1, 1).plusDays(index.toLong()))
            event.wishType = wishType
            event.wishText = "Пожелание $wishType"
            birthdayEventRepository.saveAndFlush(event)
        }
        entityManager.clear()

        wishTypes.forEachIndexed { index, wishType ->
            val loaded = birthdayEventRepository
                .findByBirthdayMemberIdAndEventDate(member.id!!, LocalDate.of(2027, 1, 1).plusDays(index.toLong()))!!
            assertThat(loaded.wishType).isEqualTo(wishType) // нативный PG enum round-trip
            assertThat(loaded.wishText).isEqualTo("Пожелание $wishType")
        }

        // finders: по workspace / статусу (+1 WISH_RECEIVED из цикла статусов)
        assertThat(birthdayEventRepository.findByWorkspaceId(workspace.id!!)).hasSize(statuses.size + wishTypes.size)
        assertThat(birthdayEventRepository.findByWorkspaceIdAndStatus(workspace.id!!, BirthdayEventStatus.WISH_RECEIVED))
            .hasSize(wishTypes.size + 1)
    }

    @Test
    fun `BirthdayEvent - treasurer_member_id round-trip (Long? без ассоциации)`() {
        val workspace = newWorkspace()
        val member = newMember(workspace.id!!)
        val treasurer = newMember(workspace.id!!, "Казначей")

        val event = saveEvent(workspace.id!!, member.id!!, BirthdayEventStatus.UPCOMING)
        assertThat(event.treasurerMemberId).isNull()

        event.treasurerMemberId = treasurer.id
        birthdayEventRepository.saveAndFlush(event)
        entityManager.clear()

        val loaded = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(loaded.treasurerMemberId).isEqualTo(treasurer.id)
        // treasurer — голый FK, не WorkspaceMember-ассоциация (паттерн Workspace.defaultTreasurerMemberId)
    }

    @Test
    fun `BirthdayEvent - дубликат magic_token отклоняется UNIQUE-констрейнтом БД`() {
        val workspace = newWorkspace()
        val member = newMember(workspace.id!!)
        val token = "magic-${UUID.randomUUID()}"

        saveEvent(workspace.id!!, member.id!!, BirthdayEventStatus.UPCOMING, magicToken = token)

        // другой member, ТОТ ЖЕ токен → DataIntegrityViolationException (magic_token UNIQUE, V5)
        val member2 = newMember(workspace.id!!, "Второй")
        assertThatExceptionOfType(DataIntegrityViolationException::class.java)
            .isThrownBy {
                saveEvent(workspace.id!!, member2.id!!, BirthdayEventStatus.UPCOMING, magicToken = token)
            }
        // После нарушения констрейнта транзакция БД помечена aborted — данные откатит
        // @Transactional теста; сам факт исключения доказывает работу UNIQUE magic_token.
    }

    @Test
    fun `BirthdayEvent - дубликат (birthday_member_id, event_date) отклоняется констрейнтом БД`() {
        val workspace = newWorkspace()
        val member = newMember(workspace.id!!)
        val date = LocalDate.of(2026, 5, 15)

        saveEvent(workspace.id!!, member.id!!, BirthdayEventStatus.UPCOMING, eventDate = date)

        // тот же member + та же дата (другой токен) → uq_birthday_events_member_date (V5)
        assertThatExceptionOfType(DataIntegrityViolationException::class.java)
            .isThrownBy {
                saveEvent(workspace.id!!, member.id!!, BirthdayEventStatus.UPCOMING, eventDate = date)
            }
    }

    @Test
    fun `BirthdayEvent - updatedAt проставляется при UPDATE (@UpdateTimestamp)`() {
        val workspace = newWorkspace()
        val member = newMember(workspace.id!!)
        val event = saveEvent(workspace.id!!, member.id!!, BirthdayEventStatus.UPCOMING)
        // Примечание: Hibernate 6 ставит @UpdateTimestamp и при INSERT — фиксируем начальное значение
        assertThat(event.updatedAt).isNotNull()
        val initialUpdatedAt = event.updatedAt!!

        val managed = birthdayEventRepository.findById(event.id!!).orElseThrow()
        managed.status = BirthdayEventStatus.WISH_REQUESTED
        birthdayEventRepository.saveAndFlush(managed)

        entityManager.clear()
        val reloaded = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(reloaded.updatedAt).isNotNull()
        // UPDATE перезаписывает updated_at (не старше начального; Instant — Comparable)
        assertThat(reloaded.updatedAt!! >= initialUpdatedAt).isTrue()
        assertThat(reloaded.status).isEqualTo(BirthdayEventStatus.WISH_REQUESTED)
        assertThat(reloaded.createdAt).isNotNull()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun saveEvent(
        workspaceId: Long,
        birthdayMemberId: Long,
        status: BirthdayEventStatus,
        eventDate: LocalDate = LocalDate.of(2026, 5, 15),
        magicToken: String = "magic-${UUID.randomUUID()}",
    ): BirthdayEvent =
        birthdayEventRepository.saveAndFlush(
            BirthdayEvent().apply {
                this.workspaceId = workspaceId
                this.birthdayMemberId = birthdayMemberId
                this.status = status
                this.eventDate = eventDate
                this.magicToken = magicToken
                this.magicTokenExpiresAt = eventDate.atStartOfDay(ZoneOffset.UTC).plus(3, ChronoUnit.DAYS).toInstant()
            }
        )

    private fun newWorkspace(): Workspace =
        workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Team ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )

    private fun newMember(workspaceId: Long, displayName: String = "Коллега"): WorkspaceMember =
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                this.workspaceId = workspaceId
                this.displayName = displayName
                birthDate = LocalDate.of(1990, 5, 15)
            }
        )

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}