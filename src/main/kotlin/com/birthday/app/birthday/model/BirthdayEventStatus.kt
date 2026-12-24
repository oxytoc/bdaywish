package com.birthday.app.birthday.model

/**
 * Статус события дня рождения — нативный PG enum `birthday_event_status` (V5, PLAN.md §4.4).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 *
 * Статусная модель (§13.2): UPCOMING → WISH_REQUESTED → WISH_RECEIVED (опц.) →
 * FUNDRAISING → COMPLETED. Событие создаётся в UPCOMING; переходы в M3: ручной
 * UPCOMING→WISH_REQUESTED (admin-override до крона M4) и WISH_RECEIVED при сохранении
 * вишлиста; FUNDRAISING/COMPLETED — логика M4/M6 (крон).
 */
enum class BirthdayEventStatus {
    UPCOMING,
    WISH_REQUESTED,
    WISH_RECEIVED,
    FUNDRAISING,
    COMPLETED,
}