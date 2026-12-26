package com.birthday.app.payment

import com.birthday.app.birthday.model.BirthdayEvent
import com.birthday.app.birthday.repository.BirthdayEventRepository
import com.birthday.app.birthday.service.EventService
import com.birthday.app.common.EncryptedPaymentDetailsConverter
import com.birthday.app.config.FieldEncryption
import com.birthday.app.config.SecurityProperties
import com.birthday.app.tenant.model.PaymentMethodType
import com.birthday.app.tenant.model.Workspace
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.model.User
import com.birthday.app.user.repository.UserRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.env.MockEnvironment
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/**
 * Интеграционные тесты шифрования реквизитов at-rest (PLAN.md §5 M6, §4.2/§7, MINOR-5 ревью M5):
 * - `workspaces.payment_account`/`payment_bank_name` — AES-256-GCM (`ENC:v1:`-префикс) в БД,
 *   plaintext только через JPA-конвертер (dual-read legacy);
 * - `birthday_events.custom_payment_details` — jsonb-конверт `{"__enc": "ENC:v1:…"}`,
 *   схема jsonb сохранена (миграция не потребовалась);
 * - legacy plaintext (строки до M6) читается как есть и шифруется при СЛЕДУЮЩЕМ сохранении;
 * - [FieldEncryption]: round-trip, повреждённый шифртекст, невалидный ключ (base64/размер),
 *   fail-fast пустого ключа под prod, passthrough без ключа вне prod.
 *
 * Ключ шифрования — тестовый ([com.birthday.app] test application.yml `app.security.encryption-key`);
 * at-rest-проверки идут сырым JDBC (минует JPA-конвертеры).
 */
@SpringBootTest
@Testcontainers
class PaymentEncryptionTest {

    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var workspaceRepository: WorkspaceRepository
    @Autowired private lateinit var workspaceMemberRepository: WorkspaceMemberRepository
    @Autowired private lateinit var birthdayEventRepository: BirthdayEventRepository
    @Autowired private lateinit var eventService: EventService
    @Autowired private lateinit var userRepository: UserRepository

    private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun cleanDb() {
        jdbc = JdbcTemplate(dataSource)
        birthdayEventRepository.deleteAll()
        workspaceMemberRepository.deleteAll()
        workspaceRepository.deleteAll()
    }

    // ------------------------------------------------------------------
    // workspaces.payment_account / payment_bank_name — at-rest
    // ------------------------------------------------------------------

    @Test
    fun `payment_account и payment_bank_name хранятся зашифрованными (ENC-v1 в БД, plaintext в JPA)`() {
        val account = "+7 900 ${UUID.randomUUID().toString().take(3)}-12-34"
        val bank = "Т-Банк ${UUID.randomUUID().toString().take(4)}"
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
                paymentAccount = account
                paymentBankName = bank
            }
        )

        // JPA-чтение — расшифрованный plaintext (конвертер transparent'ен для домена)
        val loaded = workspaceRepository.findById(ws.id!!).orElseThrow()
        assertThat(loaded.paymentAccount).isEqualTo(account)
        assertThat(loaded.paymentBankName).isEqualTo(bank)

        // Сырой JDBC (минует конвертеры) — шифртекст, plaintext отсутствует
        val raw = jdbc.queryForMap("SELECT payment_account, payment_bank_name FROM workspaces WHERE id = ?", ws.id!!)
        assertThat(raw["payment_account"] as String).startsWith("ENC:v1:")
        assertThat(raw["payment_account"] as String).doesNotContain(account)
        assertThat(raw["payment_bank_name"] as String).startsWith("ENC:v1:")
        assertThat(raw["payment_bank_name"] as String).doesNotContain(bank)
    }

    @Test
    fun `legacy plaintext строка читается как есть и шифруется при следующем сохранении (dual-read)`() {
        // Legacy-строка: plaintext в БД (как до M6) — вставляем сырым JDBC
        val wsId = jdbc.queryForObject(
            """
            INSERT INTO workspaces (name, invite_code, payment_method_type, payment_account, payment_bank_name)
            VALUES (?, ?, 'PHONE_SBP', ?, ?) RETURNING id
            """.trimIndent(),
            Long::class.java,
            "Legacy ${UUID.randomUUID()}",
            "ws-${UUID.randomUUID()}",
            "**** 1234",
            "Сбер",
        )!!

        // JPA-чтение legacy plaintext — dual-read: значение КАК ЕСТЬ (не падает, не «мусор»)
        val legacy = workspaceRepository.findById(wsId).orElseThrow()
        assertThat(legacy.paymentAccount).isEqualTo("**** 1234")
        assertThat(legacy.paymentBankName).isEqualTo("Сбер")

        // Любое сохранение строки миграет её на шифртекст (конвертер шифрует ВСЕГДА)
        legacy.name = "Legacy ${UUID.randomUUID()}" // touch
        workspaceRepository.saveAndFlush(legacy)

        val raw = jdbc.queryForMap("SELECT payment_account FROM workspaces WHERE id = ?", wsId)
        assertThat(raw["payment_account"] as String).startsWith("ENC:v1:")
        // И после миграции JPA-чтение по-прежнему отдаёт plaintext
        assertThat(workspaceRepository.findById(wsId).orElseThrow().paymentAccount).isEqualTo("**** 1234")
    }

    // ------------------------------------------------------------------
    // birthday_events.custom_payment_details — jsonb-конверт
    // ------------------------------------------------------------------

    @Test
    fun `custom_payment_details — jsonb-конверт __enc в БД, map в JPA, plaintext отсутствует`() {
        val (ws, member, admin) = createWorkspaceWithMember()
        val details = mapOf<String, Any>(
            "method" to "CARD",
            "account" to "**** 7777",
            "bank" to "Альфа-Банк",
        )
        val event = createEvent(ws.id!!, member.id!!)
        eventService.updateEventSettings(ws.id!!, event.id!!, admin.id!!, null, details)

        // JPA-чтение — исходная map (round-trip через конвертер)
        val loaded = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(loaded.customPaymentDetails).isEqualTo(details)

        // Сырой JDBC — jsonb-конверт {"__enc": "ENC:v1:…"}; plaintext реквизитов отсутствует
        val raw = jdbc.queryForObject(
            "SELECT custom_payment_details::text FROM birthday_events WHERE id = ?",
            String::class.java,
            event.id!!,
        )!!
        assertThat(raw).contains(EncryptedPaymentDetailsConverter.ENVELOPE_KEY)
        assertThat(raw).contains("ENC:v1:")
        assertThat(raw).doesNotContain("**** 7777")
        assertThat(raw).doesNotContain("Альфа-Банк")
    }

    @Test
    fun `legacy plaintext jsonb карта читается как есть и шифруется при сохранении`() {
        val (ws, member, admin) = createWorkspaceWithMember()
        val event = createEvent(ws.id!!, member.id!!)

        // Legacy jsonb: plaintext-карта (формат до M6) — сырой SQL
        jdbc.update(
            "UPDATE birthday_events SET custom_payment_details = ?::jsonb WHERE id = ?",
            """{"method":"CARD","account":"**** 9999","bank":"Россельхоз"}""",
            event.id!!,
        )

        // Dual-read: map как есть
        val legacy = birthdayEventRepository.findById(event.id!!).orElseThrow()
        assertThat(legacy.customPaymentDetails).containsEntry("account", "**** 9999")

        // Сохранение через сервис (перезапись настроек) мигрирует на конверт.
        // ВАЖНО: карта обязана ОТЛИЧАТЬСЯ от legacy-значения — Hibernate dirty-check по equals
        // пропускает UPDATE при равной карте (конвертер срабатывает только на реально изменившемся атрибуте).
        eventService.updateEventSettings(
            ws.id!!, event.id!!, admin.id!!, null,
            mapOf("method" to "CARD", "account" to "**** 9999", "bank" to "Россельхозбанк"),
        )
        val raw = jdbc.queryForObject(
            "SELECT custom_payment_details::text FROM birthday_events WHERE id = ?",
            String::class.java,
            event.id!!,
        )!!
        assertThat(raw).contains(EncryptedPaymentDetailsConverter.ENVELOPE_KEY)
        assertThat(raw).doesNotContain("**** 9999")
        // JPA-чтение после миграции — decrypted map с новым значением
        assertThat(birthdayEventRepository.findById(event.id!!).orElseThrow().customPaymentDetails)
            .containsEntry("account", "**** 9999")
            .containsEntry("bank", "Россельхозбанк")
    }

    // ------------------------------------------------------------------
    // FieldEncryption — unit-кейсы (без Spring-контекста)
    // ------------------------------------------------------------------

    @Test
    fun `FieldEncryption — encrypt-decrypt round-trip и IV-уникальность`() {
        val encryption = newEncryption(TEST_KEY)
        val plaintext = "секретные реквизиты ${UUID.randomUUID()}"

        val ciphertext = encryption.encrypt(plaintext)
        assertThat(ciphertext).startsWith("ENC:v1:")
        assertThat(ciphertext).doesNotContain(plaintext)
        assertThat(encryption.decrypt(ciphertext)).isEqualTo(plaintext)

        // Уникальный IV на каждое шифрование → разные шифртексты одной и той же открытки
        assertThat(encryption.encrypt(plaintext)).isNotEqualTo(ciphertext)
        assertThat(encryption.isCiphertext(ciphertext)).isTrue()
        assertThat(encryption.isCiphertext("legacy plaintext")).isFalse()
        assertThat(encryption.isCiphertext(null)).isFalse()
    }

    @Test
    fun `FieldEncryption — dual-read, значение без префикса возвращается как есть`() {
        val encryption = newEncryption(TEST_KEY)
        assertThat(encryption.decrypt("**** 1234")).isEqualTo("**** 1234") // legacy plaintext — как есть
    }

    @Test
    fun `FieldEncryption — повреждённый шифртекст отклоняется (GCM-tag)`() {
        val encryption = newEncryption(TEST_KEY)
        val ciphertext = encryption.encrypt("данные")
        // Инвалидируем GCM-tag: меняем символ В СЕРЕДИНЕ base64url-хвоста (последний символ
        // может кодировать только padding-биты — alteration не гарантирована)
        val mid = ciphertext.length / 2
        val tampered = ciphertext.substring(0, mid) +
            (if (ciphertext[mid] == 'A') 'B' else 'A') +
            ciphertext.substring(mid + 1)

        assertThatThrownBy { encryption.decrypt(tampered) }
            .isInstanceOf(Exception::class.java) // AEADBadTagException — аутентификация не прошла
    }

    @Test
    fun `FieldEncryption — повреждённый base64url и слишком короткие payload отклоняются`() {
        val encryption = newEncryption(TEST_KEY)
        assertThatThrownBy { encryption.decrypt("ENC:v1:!!!not-base64url!!!") }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { encryption.decrypt("ENC:v1:c2hvcnQ=") } // < IV (12 байт)
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `FieldEncryption — невалидный ключ (не-base64 и неверный размер) → fail-fast`() {
        assertThatThrownBy { newEncryption("не-base64-ключ!!!") }
            .isInstanceOf(IllegalStateException::class.java)
        // 16 байт вместо 32 (AES-128 вместо AES-256 — конфигурация отвергается)
        val shortKey = java.util.Base64.getEncoder().encodeToString(ByteArray(16))
        assertThatThrownBy { newEncryption(shortKey) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `FieldEncryption — пустой ключ, prod → fail-fast, dev → passthrough (шифрование выключено)`() {
        // prod: реквизиты — чувствительные ПДн, тихий plaintext-режим недопустим
        val prodEnv = MockEnvironment().apply { setActiveProfiles("prod") }
        assertThatThrownBy { FieldEncryption(SecurityProperties().apply { encryptionKey = "" }, prodEnv).init() }
            .isInstanceOf(IllegalStateException::class.java)

        // dev (без профиля): ключ пуст → шифрование выключено, enabled=false
        val devEncryption = FieldEncryption(SecurityProperties().apply { encryptionKey = "" }, MockEnvironment())
        devEncryption.init()
        assertThat(devEncryption.enabled).isFalse()

        // валидный ключ → включено
        assertThat(newEncryption(TEST_KEY).enabled).isTrue()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun newEncryption(key: String): FieldEncryption {
        val encryption = FieldEncryption(SecurityProperties().apply { encryptionKey = key }, MockEnvironment())
        encryption.init()
        return encryption
    }

    /** Workspace + именинник-member + ADMIN-аккаунт (acting для updateEventSettings — requireAdmin). */
    private fun createWorkspaceWithMember(): Triple<Workspace, WorkspaceMember, User> {
        val ws = workspaceRepository.saveAndFlush(
            Workspace().apply {
                name = "Команда ${UUID.randomUUID()}"
                inviteCode = "ws-${UUID.randomUUID()}"
                paymentMethodType = PaymentMethodType.PHONE_SBP
            }
        )
        val member = workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                displayName = "Именинник"
                role = WorkspaceMemberRole.MEMBER
                birthDate = LocalDate.of(1990, 5, 15)
                email = "member-${UUID.randomUUID().toString().take(6)}@example.com"
            }
        )
        val admin = userRepository.saveAndFlush(
            User().apply {
                email = "admin-${UUID.randomUUID().toString().take(8)}@example.com"
                passwordHash = "bcrypt-hash"
                emailVerified = true
                consentGivenAt = java.time.Instant.now()
            }
        )
        workspaceMemberRepository.saveAndFlush(
            WorkspaceMember().apply {
                workspaceId = ws.id
                userId = admin.id
                displayName = "Админ"
                role = WorkspaceMemberRole.ADMIN
                birthDate = LocalDate.of(1985, 3, 10)
                email = admin.email
            }
        )
        return Triple(ws, member, admin)
    }

    private fun createEvent(workspaceId: Long, memberId: Long): BirthdayEvent =
        eventService.createEventInternal(workspaceId, memberId, 2027)

    companion object {
        /** Тестовый ключ (дублирует test application.yml; 32 байта base64). */
        const val TEST_KEY = "S3XK2lBxpzD+uTqTQ/xo+agLVkAq7SKc5OB3N4fGICw="

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}