package com.birthday.app.notification.vk

import com.birthday.app.notification.SendResult
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Conditional
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient
import java.time.Duration

/**
 * Реальная VK-отправка через `messages.send` от лица единого сообщества сервиса
 * (PLAN.md §5 M4, §8, решение §13.3). Активна при непустом `vk.community-token`
 * ([VkTokenPresentCondition]); токен сообщества с правами `community` + `messages` — в env.
 *
 * Запрос: POST на endpoint `messages.send` (базовый URL — свойство `vk.api-url` / env
 * `VK_API_URL`, дефолт [DEFAULT_API_BASE_URL]) с form-параметрами `user_id`, `message`,
 * `access_token` (= `vk.community-token`), `v` (= `vk.api-version`). Ответ VK:
 * `{"response": <id>}` — успех; `{"error": {"error_code": N, "error_msg": "..."}}` — ошибка
 * (напр. пользователь не разрешил сообщения) → [SendResult.Error] (sender ретраит, после
 * max-attempts — fallback на Email, §8).
 *
 * **Токен не логируется.** Ошибки транспорта/парсинга → [SendResult.Error] (исключение
 * перехватывается на границе транспорта, чтобы цикл sender'а не падал).
 *
 * **Таймауты (ревью M4, MINOR-6):** connect [VK_CONNECT_TIMEOUT_SECONDS] / read
 * [VK_READ_TIMEOUT_SECONDS] секунд — зависший VK API не блокирует насовсем однопоточный
 * TaskScheduler (общий для крона дней рождения и poll'а outbox'а).
 *
 * **Живая VK-проверка отложена** (нет тестового токена сообщества) — юнит-тест проверяет
 * построение запроса (URL/параметры) и разбор ответа на чистых функциях ([buildParams],
 * [parseResponse]); HTTP-обвязка (`RestClient`) вынесена за пределы юнит-теста.
 */
@Component
@Conditional(VkTokenPresentCondition::class)
class RealVkApi(
    @Value("\${vk.community-token}") private val communityToken: String,
    @Value("\${vk.api-version:5.199}") private val apiVersion: String,
    /**
     * Базовый URL VK API (свойство `vk.api-url` / env `VK_API_URL`; дефолт — реальный VK).
     * Переопределяется в тестах на закрытый порт — детерминированная проверка реальной
     * отправки без сетевых зависимостей.
     */
    @Value("\${vk.api-url:" + DEFAULT_API_BASE_URL + "}")
    private val apiBaseUrl: String = DEFAULT_API_BASE_URL,
) : VkApi {

    private val log = LoggerFactory.getLogger(RealVkApi::class.java)

    /** RestClient с явными таймаутами транспорта (MINOR-6): default `RestClient.create()` — без таймаутов. */
    private val restClient: RestClient = RestClient.builder()
        .requestFactory(
            SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(Duration.ofSeconds(VK_CONNECT_TIMEOUT_SECONDS))
                setReadTimeout(Duration.ofSeconds(VK_READ_TIMEOUT_SECONDS))
            },
        )
        .build()
    private val objectMapper = ObjectMapper()

    override fun send(vkUserId: Long, message: String): SendResult {
        return try {
            val params = buildParams(vkUserId, message, communityToken, apiVersion)
            val form = LinkedMultiValueMap<String, String>().apply { params.forEach { (k, v) -> add(k, v) } }
            val body = restClient.post()
                .uri(messagesSendUrl())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(String::class.java)
            parseResponse(body)
        } catch (e: Exception) {
            // Транспортная/сетевая ошибка → Error (outbox ретраит); токен не логируем.
            log.warn("VK API request failed (user_id={}): {}", vkUserId, e.message)
            SendResult.Error(e.message ?: "VK API request failed")
        }
    }

    /** Endpoint `messages.send`: базовый URL ([apiBaseUrl], свойство `vk.api-url`) + путь. */
    private fun messagesSendUrl(): String = apiBaseUrl.trimEnd('/') + MESSAGES_SEND_PATH

    /** Разбор ответа VK: `error` → [SendResult.Error]; иначе [SendResult.Success] (id сообщения). */
    internal fun parseResponse(body: String?): SendResult {
        if (body.isNullOrBlank()) return SendResult.Error("VK API returned empty response")
        return try {
            val node = objectMapper.readTree(body)
            val errorNode = node.get("error")
            if (errorNode != null && !errorNode.isNull) {
                val code = errorNode.get("error_code")?.asInt()
                val msg = errorNode.get("error_msg")?.asText() ?: "Unknown VK error"
                SendResult.Error(if (code != null) "VK error $code: $msg" else msg)
            } else {
                SendResult.Success(node.get("response")?.toString())
            }
        } catch (e: Exception) {
            SendResult.Error("Failed to parse VK API response: ${e.message}")
        }
    }

    companion object {
        /** Базовый URL VK API по умолчанию (свойство `vk.api-url` / env `VK_API_URL` — override). */
        const val DEFAULT_API_BASE_URL = "https://api.vk.com"

        /** Путь endpoint `messages.send` VK API (единое сообщество, §8/§13.3). */
        private const val MESSAGES_SEND_PATH = "/method/messages.send"

        /** Endpoint `messages.send` при дефолтном базовом URL — константа для тестов/ссылок. */
        const val MESSAGES_SEND_URL = DEFAULT_API_BASE_URL + MESSAGES_SEND_PATH

        /**
         * Таймаут соединения с VK API, секунды (ревью M4, MINOR-6): однопоточный TaskScheduler
         * (крон + poll outbox'а) не должен блокироваться зависшим VK навсегда.
         */
        const val VK_CONNECT_TIMEOUT_SECONDS = 10L

        /** Таймаут чтения ответа VK API, секунды ([SimpleClientHttpRequestFactory] readTimeout, MINOR-6). */
        const val VK_READ_TIMEOUT_SECONDS = 30L

        /**
         * Форм-параметры запроса `messages.send` (чистая функция — юнит-тестируемость URL/параметтов):
         * `user_id`, `message`, `access_token` (токен сообщества), `v` (версия API).
         */
        fun buildParams(vkUserId: Long, message: String, accessToken: String, apiVersion: String): Map<String, String> = mapOf(
            "user_id" to vkUserId.toString(),
            "message" to message,
            "access_token" to accessToken,
            "v" to apiVersion,
        )
    }
}
