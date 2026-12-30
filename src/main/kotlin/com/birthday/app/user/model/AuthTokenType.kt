package com.birthday.app.user.model

/**
 * Тип токена аутентификации — нативный PG enum `auth_token_type` (V4).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 */
enum class AuthTokenType {
    EMAIL_VERIFY,
    PASSWORD_RESET,
}