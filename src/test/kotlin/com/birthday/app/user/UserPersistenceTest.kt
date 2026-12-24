package com.birthday.app.user

import com.birthday.app.user.model.AuthToken
import com.birthday.app.user.model.AuthTokenType
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.AuthTokenRepository
import com.birthday.app.user.repository.UserRepository
import jakarta.persistence.EntityManager
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.dao.DataIntegrityViolationException
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * CRUD round-trip JPA-сущностей пакета user (PLAN.md §4.1, §4.7) на реальном
 * PostgreSQL из Testcontainers — по образцу FlywaySchemaTest.
 *
 * Контекст стартует с ddl-auto: validate (миграции V1–V7 уже применены Flyway),
 * так что сам старт контекста — проверка маппинга User/AuthToken на схему БД.
 * @Transactional откатывает каждую тестовую транзакцию — данные не накапливаются.
 */
@SpringBootTest
@Testcontainers
@Transactional
class UserPersistenceTest {

    @Autowired
    private lateinit var userRepository: UserRepository

    @Autowired
    private lateinit var authTokenRepository: AuthTokenRepository

    @Autowired
    private lateinit var entityManager: EntityManager

    @Test
    fun `User - сохранение и чтение round-trip`() {
        val email = "user-${UUID.randomUUID()}@example.com"
        val saved = userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = "\$2a\$10\$bcrypt-hash-placeholder"
                fullName = "Иванов Иван"
                lastActiveWorkspaceId = 42L // bigint БЕЗ FK — произвольное значение (set → read)
            }
        )
        assertThat(saved.id).isNotNull()

        // читаем заново из БД (кэш persistence context сброшен)
        entityManager.clear()
        val loaded = userRepository.findById(saved.id!!).orElseThrow()
        assertThat(loaded.email).isEqualTo(email)
        assertThat(loaded.passwordHash).isEqualTo("\$2a\$10\$bcrypt-hash-placeholder")
        assertThat(loaded.fullName).isEqualTo("Иванов Иван")
        assertThat(loaded.emailVerified).isFalse()
        assertThat(loaded.consentGivenAt).isNull()
        assertThat(loaded.lastActiveWorkspaceId).isEqualTo(42L)
        assertThat(loaded.createdAt).isNotNull()

        // finder-методы
        assertThat(userRepository.findByEmail(email)).isNotNull()
        assertThat(userRepository.existsByEmail(email)).isTrue()
        assertThat(userRepository.existsByEmail("нет-такого@example.com")).isFalse()
    }

    @Test
    fun `User - дубликат email отклоняется unique-констрейнтом БД`() {
        val email = "dup-${UUID.randomUUID()}@example.com"
        userRepository.saveAndFlush(
            User().apply {
                this.email = email
                passwordHash = "hash-1"
            }
        )

        org.assertj.core.api.Assertions.assertThatExceptionOfType(DataIntegrityViolationException::class.java)
            .isThrownBy {
                userRepository.saveAndFlush(
                    User().apply {
                        this.email = email
                        passwordHash = "hash-2"
                    }
                )
            }
        // После нарушения констрейнта транзакция БД помечена aborted — любые последующие
        // запросы в ней невозможны; сами данные откатит @Transactional теста.
        // Сам факт DataIntegrityViolationException уже доказывает работу unique-констрейнта.
    }

    @Test
    fun `AuthToken - round-trip с enum-типом и finders по user_id+type и token_hash`() {
        val user = userRepository.saveAndFlush(
            User().apply {
                email = "tokens-${UUID.randomUUID()}@example.com"
                passwordHash = "hash"
            }
        )

        val tokenHash = "hash-${UUID.randomUUID()}"
        val expiresAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        val saved = authTokenRepository.saveAndFlush(
            AuthToken().apply {
                userId = user.id!!
                type = AuthTokenType.EMAIL_VERIFY
                this.tokenHash = tokenHash
                this.expiresAt = expiresAt
            }
        )
        assertThat(saved.id).isNotNull()

        entityManager.clear()
        val loaded = authTokenRepository.findByTokenHash(tokenHash)
        assertThat(loaded).isNotNull()
        assertThat(loaded!!.id).isEqualTo(saved.id)
        assertThat(loaded.userId).isEqualTo(user.id)
        assertThat(loaded.type).isEqualTo(AuthTokenType.EMAIL_VERIFY)
        assertThat(loaded.tokenHash).isEqualTo(tokenHash)
        assertThat(loaded.expiresAt).isEqualTo(expiresAt)
        assertThat(loaded.usedAt).isNull()
        assertThat(loaded.createdAt).isNotNull()

        // findByUserIdAndType: EMAIL_VERIFY есть, PASSWORD_RESET — нет
        assertThat(authTokenRepository.findByUserIdAndType(user.id!!, AuthTokenType.EMAIL_VERIFY))
            .hasSize(1)
        assertThat(authTokenRepository.findByUserIdAndType(user.id!!, AuthTokenType.PASSWORD_RESET))
            .isEmpty()
    }

    @Test
    fun `AuthToken - used_at и consent_given_at сохраняются и читаются обратно`() {
        val user = userRepository.saveAndFlush(
            User().apply {
                email = "used-${UUID.randomUUID()}@example.com"
                passwordHash = "hash"
                consentGivenAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            }
        )

        val usedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val tokenHash = "used-${UUID.randomUUID()}"
        authTokenRepository.saveAndFlush(
            AuthToken().apply {
                userId = user.id!!
                type = AuthTokenType.PASSWORD_RESET
                this.tokenHash = tokenHash
                expiresAt = Instant.now().plus(1, ChronoUnit.HOURS)
                this.usedAt = usedAt
            }
        )

        entityManager.clear()
        val loadedToken = authTokenRepository.findByTokenHash(tokenHash)
        assertThat(loadedToken).isNotNull()
        assertThat(loadedToken!!.type).isEqualTo(AuthTokenType.PASSWORD_RESET)
        assertThat(loadedToken.usedAt).isEqualTo(usedAt)

        val loadedUser = userRepository.findById(user.id!!).orElseThrow()
        assertThat(loadedUser.consentGivenAt).isEqualTo(user.consentGivenAt)
    }

    @Test
    fun `User - Update round-trip (изменение fullName сохраняется в БД)`() {
        val saved = userRepository.saveAndFlush(
            User().apply {
                email = "update-${UUID.randomUUID()}@example.com"
                passwordHash = "hash"
                fullName = "Иванов Иван"
            }
        )

        val managed = userRepository.findById(saved.id!!).orElseThrow()
        managed.fullName = "Петров Пётр"
        userRepository.saveAndFlush(managed)

        // persistence context сброшен — читаем обновлённое значение из БД
        entityManager.clear()
        val reloaded = userRepository.findById(saved.id!!).orElseThrow()
        assertThat(reloaded.fullName).isEqualTo("Петров Пётр")
    }

    @Test
    fun `User - Delete round-trip`() {
        val saved = userRepository.saveAndFlush(
            User().apply {
                email = "delete-${UUID.randomUUID()}@example.com"
                passwordHash = "hash"
            }
        )
        val id = saved.id!!

        entityManager.clear()
        userRepository.deleteById(id)
        entityManager.flush() // гарантируем отправку DELETE в БД до detach кэша
        entityManager.clear()

        assertThat(userRepository.findById(id)).isEmpty()
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}