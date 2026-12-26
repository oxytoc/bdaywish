package com.birthday.app.config

import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Шифрование реквизитов at-rest (PLAN.md §5 M6, §4.2/§7, MINOR-5 ревью M5): AES-256-GCM,
 * ключ — 32 байта base64 (`app.security.encryption-key` / `APP_ENCRYPTION_KEY`, [SecurityProperties]).
 *
 * Применяется JPA-конвертерами ([com.birthday.app.common.EncryptedStringConverter] —
 * `workspaces.payment_account` / `payment_bank_name`; [com.birthday.app.common.EncryptedPaymentDetailsConverter] —
 * `birthday_events.custom_payment_details`) — через статический [active]-холдер (конвертеры
 * создаёт Hibernate, не Spring; бин выставляет холдер при инициализации контекста).
 *
 * **Формат шифртекста:** `ENC:v1:` + base64url( iv(12 байт) || ciphertext || GCM-tag(16 байт) ).
 * Префикс — маркер «это шифртекст» для dual-read.
 *
 * **Dual-read (легаси-данные):** [decrypt] возвращает значение КАК ЕСТЬ, если оно не похоже на
 * шифртекст (legacy plaintext до M6). Конвертеры шифруют ВСЕГДА → строка мигрирует на шифртекст
 * при первом РЕАЛЬНОМ UPDATE; при неизменном атрибуте UPDATE не происходит (dirty-check) —
 * plaintext останется до первого изменения (функционально безопасно: dual-read покрывает чтение;
 * нюанс ревью M6a).
 *
 * **Без ключа:** prod — fail-fast на старте; dev — шифрование выключено (plaintext passthrough,
 * log.warn); невалидный ключ — fail-fast в любом профиле (см. [SecurityProperties]).
 *
 * **НИКОГДА не логируем** расшифрованные значения и шифртексты (PLAN §7: маскирование ПДн
 * в логах) — логируются только факт включения/выключения и ошибки конфигурации.
 */
@Component
class FieldEncryption(
    private val securityProperties: SecurityProperties,
    private val environment: Environment,
) {

    private val log = LoggerFactory.getLogger(FieldEncryption::class.java)

    /** AES-ключ; null — шифрование выключено (dev без ключа). */
    private var secretKey: javax.crypto.SecretKey? = null

    @PostConstruct
    fun init() {
        val material = securityProperties.encryptionKey.trim()
        if (material.isEmpty()) {
            if (environment.activeProfiles.contains(PROFILE_PROD)) {
                throw IllegalStateException(
                    "app.security.encryption-key (APP_ENCRYPTION_KEY) обязателен под профилем prod — " +
                        "шифрование реквизитов at-rest (PLAN §7 / M6). Сгенерируйте: openssl rand -base64 32"
                )
            }
            log.warn(
                "Шифрование реквизитов at-rest ВЫКЛЮЧЕНО (app.security.encryption-key пуст, профиль != prod) — " +
                    "значения хранятся открытым текстом (dev-режим). Для prod APP_ENCRYPTION_KEY обязателен (fail-fast)."
            )
            active = null
            return
        }
        val keyBytes = try {
            Base64.getDecoder().decode(material)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("app.security.encryption-key — некорректный base64", e)
        }
        if (keyBytes.size != KEY_BYTES) {
            throw IllegalStateException(
                "app.security.encryption-key должен быть $KEY_BYTES байт (AES-256, base64), получено ${keyBytes.size} байт"
            )
        }
        secretKey = SecretKeySpec(keyBytes, "AES")
        active = this
        log.info("Шифрование реквизитов at-rest включено (AES-256-GCM)")
    }

    /**
     * Шифрует значение → `ENC:v1:` + base64url(iv || ciphertext || tag). Вызывается конвертерами
     * при каждом РЕАЛЬНОМ UPDATE строки (legacy plaintext шифруется при первом реальном изменении;
     * при неизменном атрибуте dirty-check UPDATE не выполняет — нюанс ревью M6a).
     */
    fun encrypt(plaintext: String): String {
        val key = requireKey()
        val iv = ByteArray(IV_BYTES).also(secureRandom::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(iv + ciphertext)
    }

    /**
     * Расшифровывает значение. **Dual-read:** если значение не похоже на шифртекст (нет префикса
     * `ENC:v1:`) — legacy plaintext, возвращается КАК ЕСТЬ (шифруется при первом реальном UPDATE
     * строки). Если шифртекст, но ключ отсутствует (конфиг убрали после шифрования) — fail loud.
     */
    fun decrypt(stored: String): String {
        if (!isCiphertext(stored)) return stored // legacy plaintext — как есть
        val key = requireKey()
        val payload = try {
            Base64.getUrlDecoder().decode(stored.removePrefix(PREFIX))
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("Повреждённый шифртекст реквизитов (не base64url)", e)
        }
        if (payload.size <= IV_BYTES) {
            throw IllegalStateException("Повреждённый шифртекст реквизитов (слишком короткий)")
        }
        val iv = payload.copyOfRange(0, IV_BYTES)
        val ciphertext = payload.copyOfRange(IV_BYTES, payload.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    /** `true` если значение — наш шифртекст (префикс `ENC:v1:`); иначе legacy plaintext/пустое. */
    fun isCiphertext(value: String?): Boolean = value != null && value.startsWith(PREFIX)

    /** Шифрование активно (ключ задан и валиден) — для тестов/диагностики. */
    val enabled: Boolean get() = secretKey != null

    private fun requireKey(): javax.crypto.SecretKey =
        secretKey ?: throw IllegalStateException(
            "Шифрование реквизитов выключено (ключ не задан), но запрошена операция с шифртекстом — " +
                "задайте app.security.encryption-key (APP_ENCRYPTION_KEY)"
        )

    companion object {
        private const val PROFILE_PROD = "prod"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BYTES = 32 // AES-256
        private const val IV_BYTES = 12 // стандарт GCM nonce
        private const val TAG_BITS = 128 // GCM tag
        private const val PREFIX = "ENC:v1:"

        private val secureRandom = SecureRandom()

        /**
         * Активный экземпляр для JPA-конвертеров (создаются Hibernate, не Spring). Выставляется
         * [FieldEncryption.init] при старте контекста; null — шифрование выключено (dev без ключа)
         * → конвертеры пропускают значения как есть. В тестах ключ задаётся в test application.yml
         * (единый для всех контекстов) — холдер консистентен.
         */
        @Volatile
        var active: FieldEncryption? = null
            private set
    }
}
