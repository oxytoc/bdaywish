package com.birthday.app.common

/**
 * Нормализация номера телефона СБП к каноничному виду `+7XXXXXXXXXX` (11 цифр: код страны + 10).
 *
 * Применяется ДО валидацией формы (`@Pattern("\\+7\\d{10}")` на поле paymentAccount — настройки
 * команды и override события): пользователь может ввести номер в любом привычном виде, а в БД
 * и в уведомлениях уходит один каноничный формат.
 *
 * Правила:
 * - пробелы, скобки и дефисы удаляются;
 * - `8XXXXXXXXXX` (11 цифр, начинается с 8) → `+7XXXXXXXXXX` (замена кода 8 → 7);
 * - `7XXXXXXXXXX` / `+7XXXXXXXXXX` (11 цифр, начинается с 7) → `+7XXXXXXXXXX` (нормализация префикса);
 * - пустое/пробельное значение → null (поле опционально: пустой телефон = реквизиты не заданы);
 * - прочий «мусор» (меньше 10–11 цифр, буквы, странные префиксы) → возвращается как есть,
 *   и серверная валидация формы отклоняет его с ошибкой поля.
 */
object PhoneNormalizer {

    private const val PHONE_PATTERN = "^\\+7\\d{10}$"

    /** Нормализует телефон; null/пусто → null (опциональное поле), мусор → как есть. */
    fun normalizeOrNull(raw: String?): String? {
        val trimmed = raw?.trim()
        if (trimmed.isNullOrEmpty()) return null
        return normalize(trimmed)
    }

    /** Нормализация непустого значения (см. [normalizeOrNull]). */
    fun normalize(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        val hadPlus = raw.trimStart().startsWith("+")
        return when {
            digits.length == 11 && digits[0] == '8' -> "+7${digits.drop(1)}"
            digits.length == 11 && digits[0] == '7' -> "+$digits"
            hadPlus && digits.isNotEmpty() -> "+$digits"
            else -> raw.trim()
        }
    }

    /** Валиден ли уже каноничный вид `+7XXXXXXXXXX` (для проверок вне формы). */
    fun isValid(value: String?): Boolean = value != null && Regex(PHONE_PATTERN).matches(value)
}
