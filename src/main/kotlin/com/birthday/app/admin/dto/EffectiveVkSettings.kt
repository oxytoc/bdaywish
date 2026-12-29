package com.birthday.app.admin.dto

/**
 * Эффективные настройки VK-интеграции: значение из БД (`app_settings`) перекрывает env
 * (`vk.*`), если оно задано; иначе берётся env. См.
 * [com.birthday.app.admin.service.IntegrationSettingsService.vk].
 *
 * [token] — токен сообщества (секрет): write-only в UI, шифрованный at-rest, в HTML/логах
 * не рендерится. Пустой токен — VK-канал работает как заглушка (реальная отправка выключена).
 */
data class EffectiveVkSettings(

    /** Токен сообщества VK (DB / env `vk.community-token`); пусто — заглушка. */
    val token: String,

    /** Версия VK API (DB / env `vk.api-version`), дефолт `5.199`. */
    val apiVersion: String,
)
