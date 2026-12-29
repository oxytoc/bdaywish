package com.birthday.app.common

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Unit-тесты нормализации телефона СБП: 8-префикс → +7, пробелы/скобки/дефисы удаляются,
 * готовый каноничный вид не меняется, мусор возвращается как есть (отклоняется валидацией
 * формы), пустое значение → null (опциональное поле).
 */
class PhoneNormalizerTest {

    @Test
    fun `нормализация — 8-префикс с пробелами, скобками и дефисами → +7XXXXXXXXXX`() {
        assertThat(PhoneNormalizer.normalize("8 (999) 123-45-67")).isEqualTo("+79991234567")
        assertThat(PhoneNormalizer.normalize("8-999-123-45-67")).isEqualTo("+79991234567")
        assertThat(PhoneNormalizer.normalize("89991234567")).isEqualTo("+79991234567")
    }

    @Test
    fun `нормализация — +7 и 7-префикс с разделителями → каноничный вид`() {
        assertThat(PhoneNormalizer.normalize("+7 (999) 123-45-67")).isEqualTo("+79991234567")
        assertThat(PhoneNormalizer.normalize("7 (999) 123-45-67")).isEqualTo("+79991234567")
        assertThat(PhoneNormalizer.normalize("+79991234567")).isEqualTo("+79991234567")
    }

    @Test
    fun `нормализация — мусор и короткие номера возвращаются как есть (отклоняются валидацией формы)`() {
        assertThat(PhoneNormalizer.normalize("abc")).isEqualTo("abc")
        assertThat(PhoneNormalizer.normalize("12345")).isEqualTo("12345")
        // 10 цифр без кода страны — не нормализуем (требование: только 8-префикс и +7/7)
        assertThat(PhoneNormalizer.normalize("9991234567")).isEqualTo("9991234567")
    }

    @Test
    fun `normalizeOrNull — пустое и пробельное значение → null`() {
        assertThat(PhoneNormalizer.normalizeOrNull(null)).isNull()
        assertThat(PhoneNormalizer.normalizeOrNull("")).isNull()
        assertThat(PhoneNormalizer.normalizeOrNull("   ")).isNull()
    }

    @Test
    fun `isValid — каноничный вид валиден, прочее нет`() {
        assertThat(PhoneNormalizer.isValid("+79991234567")).isTrue()
        assertThat(PhoneNormalizer.isValid("89991234567")).isFalse()
        assertThat(PhoneNormalizer.isValid("+7999123456")).isFalse()
        assertThat(PhoneNormalizer.isValid(null)).isFalse()
    }
}
