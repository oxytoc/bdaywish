package com.birthday.app.common

/**
 * Нормализация email (M1.2, пункт ревью «c»): trim + lowercase.
 *
 * Email — идентификатор, регистронезависимый для пользователя, но сравнение в PostgreSQL
 * регистрозависимо: без нормализации `User@X.com` и `user@x.com` дали бы две учётки.
 * Применяется при регистрации, запросе сброса пароля и логине (UserDetailsService).
 *
 * [String.lowercase] в Kotlin не зависит от локали (Locale.ROOT) — Turkish-I проблема исключена.
 */
object EmailNormalizer {

    fun normalize(email: String): String = email.trim().lowercase()
}