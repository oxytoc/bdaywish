package com.birthday.app.birthday.model

/**
 * Тип вишлиста именинника — нативный PG enum `wish_type` (V5).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 *
 * Решение: на публичной форме `/wish/{token}` доступны ТОЛЬКО GIFT и MONEY.
 * NONE = «нет ответа» именинника — проставляется логикой крона при старте сбора
 * (WISH_REQUESTED → FUNDRAISING + wish_type=MONEY), а не человеком.
 */
enum class WishType {
    GIFT,
    MONEY,
    NONE,
}