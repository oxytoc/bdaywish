package com.birthday.app.common

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Unit-тест нормализации email (M1.2, пункт ревью «c»): trim + lowercase,
 * независимо от локали (Kotlin `lowercase()` = Locale.ROOT, Turkish-I исключена).
 */
class EmailNormalizerTest {

    @Test
    fun `нормализация - trim и lowercase`() {
        assertThat(EmailNormalizer.normalize("  User@Example.COM  ")).isEqualTo("user@example.com")
        assertThat(EmailNormalizer.normalize("user@example.com")).isEqualTo("user@example.com")
        assertThat(EmailNormalizer.normalize("IVAN@EXAMPLE.COM")).isEqualTo("ivan@example.com")
    }
}