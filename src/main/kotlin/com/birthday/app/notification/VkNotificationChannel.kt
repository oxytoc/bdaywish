package com.birthday.app.notification

import com.birthday.app.admin.dto.EffectiveVkSettings
import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.notification.model.NotificationChannelType
import com.birthday.app.notification.vk.RealVkApi
import com.birthday.app.notification.vk.VkApi
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * VK-канал доставки уведомлений (PLAN.md §5 M4, §8).
 *
 * **Настройки — БД с fallback на env** ([IntegrationSettingsService.vk]): токен сообщества и
 * версия API читаются из `app_settings` (шифрованное хранение, настройка в админ-панели
 * вступает в силу без рестарта); если в БД настройки нет — используются env-значения
 * (`vk.community-token` / `vk.api-version`).
 *
 * Маршрутизация отправки:
 * - эффективный токен ПУСТ — делегирует бину [VkApi] (при пустом env-токене это [com.birthday.app.notification.vk.StubVkApi]
 *   — заглушка; при непустом env-токене — [com.birthday.app.notification.vk.RealVkApi] с env-токеном);
 * - эффективный токен задан — реальная отправка через [RealVkApi] с эффективным токеном/версией
 *   (экземпляр кэшируется и пересоздаётся при смене токена/версии — смена настройки в админ-панели
 *   вступает в силу без рестарта).
 *
 * Получателю нужен [NotificationRecipient.vkUserId]; если VK не подключён — [SendResult.Error].
 * VK не имеет отдельного поля темы, поэтому [NotificationContent.text] + [NotificationContent.link]
 * склеиваются в одно сообщение (ссылка вишлист-формы — в теле сообщения).
 *
 * Ошибка VK (пользователь не разрешил сообщения, API-ошибка) → [SendResult.Error]; sender после
 * max-attempts на VK-канале выполняет fallback-переписывание записи на Email (§8).
 */
@Component
class VkNotificationChannel(
    private val vkApi: VkApi,
    private val settingsService: IntegrationSettingsService,
    /**
     * Базовый URL VK API (свойство `vk.api-url` / env `VK_API_URL`) — передаётся в
     * [RealVkApi], конструируемый вручную по эффективным БД-настройкам (бин
     * [RealVkApi] активен только при непустом env-токене). В тестах переопределяется
     * на закрытый порт — детерминированная проверка реальной отправки без сети.
     */
    @Value("\${vk.api-url:" + RealVkApi.DEFAULT_API_BASE_URL + "}")
    private val apiBaseUrl: String = RealVkApi.DEFAULT_API_BASE_URL,
) : NotificationChannel {

    override val channelType: NotificationChannelType = NotificationChannelType.VK

    /** Кэш RealVkApi по эффективной конфигурации (токен + версия API). */
    @Volatile
    private var cachedRealApi: CachedRealApi? = null

    private data class CachedRealApi(val token: String, val apiVersion: String, val api: RealVkApi)

    override fun send(recipient: NotificationRecipient, content: NotificationContent): SendResult {
        val vkUserId = recipient.vkUserId
        if (vkUserId == null) {
            return SendResult.Error("У получателя (${recipient.displayName}) не подключён VK — VK-канал невозможен")
        }
        val message = buildString {
            append(content.text)
            if (!content.link.isNullOrBlank()) {
                append("\n\n")
                append(content.link)
            }
        }
        val effective = settingsService.vk()
        if (effective.token.isBlank()) {
            return vkApi.send(vkUserId, message)
        }
        return realApiFor(effective).send(vkUserId, message)
    }

    /** RealVkApi по эффективным настройкам (кэш; пересоздание при смене токена/версии). */
    private fun realApiFor(effective: EffectiveVkSettings): VkApi {
        val cached = cachedRealApi
        if (cached != null && cached.token == effective.token && cached.apiVersion == effective.apiVersion) {
            return cached.api
        }
        val api = RealVkApi(effective.token, effective.apiVersion, apiBaseUrl)
        cachedRealApi = CachedRealApi(effective.token, effective.apiVersion, api)
        return api
    }
}
