package com.birthday.app.notification.vk

import com.birthday.app.notification.SendResult
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Юнит-тесты [RealVkApi] (PLAN.md §5 M4, §8): построение запроса `messages.send` — endpoint URL
 * и form-параметры (`user_id`, `message`, `access_token`, `v`) через чистую функцию
 * [RealVkApi.buildParams], и разбор ответа VK (`{"response":...}` → Success; `{"error":{...}}` →
 * Error с `error_msg`; пустой/битый ответ → Error) через [RealVkApi.parseResponse].
 *
 * HTTP-обвязка ([org.springframework.web.client.RestClient], создаётся внутри [RealVkApi]) за
 * пределами юнит-теста: живой VK-вызов отложен до появления тестового токена сообщества, а моки
 * RestClient/MockWebServer потребовали бы новой зависимости (вне scope M4). Минимум «URL/параметры»
 * (по задаче) покрыт [RealVkApi.buildParams] + константой [RealVkApi.MESSAGES_SEND_URL].
 */
class RealVkApiTest {

    private val api = RealVkApi("test-token", "5.199")

    @Test
    fun `buildParams — user_id, message, access_token, v`() {
        val params = RealVkApi.buildParams(12345L, "Привет!", "secret-token", "5.199")

        assertThat(params).hasSize(4)
        assertThat(params).containsEntry("user_id", "12345")
        assertThat(params).containsEntry("message", "Привет!")
        assertThat(params).containsEntry("access_token", "secret-token")
        assertThat(params).containsEntry("v", "5.199")
    }

    @Test
    fun `MESSAGES_SEND_URL — endpoint messages send сообщества`() {
        assertThat(RealVkApi.MESSAGES_SEND_URL).isEqualTo("https://api.vk.com/method/messages.send")
    }

    @Test
    fun `parseResponse — успех (response id) даёт Success`() {
        val result = api.parseResponse("""{"response":42}""")

        assertThat(result).isInstanceOf(SendResult.Success::class.java)
    }

    @Test
    fun `parseResponse — VK error (error_msg) даёт Error с сообщением`() {
        val result = api.parseResponse("""{"error":{"error_code":27,"error_msg":"User permission denied"}}""")

        assertThat(result).isInstanceOf(SendResult.Error::class.java)
        assertThat((result as SendResult.Error).message).contains("User permission denied")
        assertThat(result.message).contains("27") // error_code в сообщении
    }

    @Test
    fun `parseResponse — пустой или битый ответ даёт Error`() {
        assertThat(api.parseResponse(null)).isInstanceOf(SendResult.Error::class.java)
        assertThat(api.parseResponse("")).isInstanceOf(SendResult.Error::class.java)
        assertThat(api.parseResponse("not json")).isInstanceOf(SendResult.Error::class.java)
    }
}
