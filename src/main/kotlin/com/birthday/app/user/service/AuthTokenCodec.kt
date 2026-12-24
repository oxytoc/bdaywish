package com.birthday.app.user.service

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Генерация и хэширование auth-токенов (email-верификация, сброс пароля).
 *
 * Правило 4 AGENTS.md / PLAN §7: токен криптостойкий (32 байта = 256 бит ≥ 128 бит),
 * открытый токен существует только в письме; в БД — SHA-256 хэш в hex (64 символа).
 * [SecureRandom] потокобезопасен для параллельной генерации.
 */
object AuthTokenCodec {

    private const val TOKEN_BYTES = 32
    private const val SHA_256 = "SHA-256"

    private val secureRandom = SecureRandom()

    /** Открытый токен: 32 случайных байта → Base64-url без padding (43 символа). */
    fun newRawToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Хэш токена для хранения в БД: SHA-256 → нижний hex. */
    fun hash(rawToken: String): String =
        MessageDigest.getInstance(SHA_256)
            .digest(rawToken.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
