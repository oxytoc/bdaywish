package com.birthday.app.birthday.model

/**
 * Статус события дня рождения — нативный PG enum `birthday_event_status` (V5).
 * Метки ВЕРХНИМ регистром — как в pg_enum.
 *
 * Статусная модель: UPCOMING → WISH_REQUESTED → WISH_RECEIVED (опц.) →
 * FUNDRAISING → COMPLETED. Событие создаётся в UPCOMING; переходы: ручной
 * UPCOMING→WISH_REQUESTED (admin-override до крона) и WISH_RECEIVED при сохранении
 * вишлиста; FUNDRAISING/COMPLETED — логика (крон).
 */
enum class BirthdayEventStatus {
    UPCOMING,
    WISH_REQUESTED,
    WISH_RECEIVED,
    FUNDRAISING,
    COMPLETED,
}