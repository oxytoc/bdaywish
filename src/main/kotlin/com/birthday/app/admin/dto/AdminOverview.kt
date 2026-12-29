package com.birthday.app.admin.dto

/**
 * Данные обзора админ-панели (`/admin`): счётчики сущностей, эффективные статусы интеграций
 * (БД перекрывает env — [com.birthday.app.admin.service.IntegrationSettingsService]),
 * последние ошибки доставки outbox'а и аудит изменений настроек (без значений).
 *
 * Статусы интеграций намеренно «обобщены»: провайдер email (`stub`/`smtp`), факт наличия
 * VK-токена и версия API — хосты/логины/порт/секреты на обзоре НЕ рендерятся
 * (детали — на страницах `/admin/email` и `/admin/vk`).
 */
data class AdminOverview(

    /** Количество пользователей сервиса. */
    val userCount: Long,

    /** Количество команд (workspace). */
    val workspaceCount: Long,

    /** Количество событий дней рождения. */
    val eventCount: Long,

    /** Количество взносов. */
    val contributionCount: Long,

    /** Эффективный провайдер email: `stub` (заглушка) или `smtp`. */
    val emailProvider: String,

    /** Эффективный адрес отправителя (from, пусто → username); для отображения в обзоре. */
    val emailFrom: String,

    /** VK-токен задан (БД или env) — реальная отправка включена; иначе канал работает заглушкой. */
    val vkConfigured: Boolean,

    /** Эффективная версия VK API. */
    val vkApiVersion: String,

    /** Последние ERROR-записи outbox'а (топ-N) — со ссылкой на журнал уведомлений. */
    val recentErrors: List<NotificationJournalRow>,

    /** Последние изменения настроек (ключ/когда/кем — БЕЗ значений). */
    val settingsAudit: List<SettingsAuditEntry>,
)
