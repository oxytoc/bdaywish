package com.birthday.app.birthday.model

/**
 * Тип вишлиста именинника — нативный PG enum `wish_type` (V5, PLAN.md §4.4).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 *
 * Решение M3: на публичной форме `/wish/{token}` доступны ТОЛЬКО GIFT и MONEY.
 * NONE = «нет ответа» именинника — проставляется логикой крона при старте сбора
 * (M4: WISH_REQUESTED → FUNDRAISING + wish_type=MONEY, §13.2), а не человеком.
 */
enum class WishType {
    GIFT,
    MONEY,
    NONE,
}