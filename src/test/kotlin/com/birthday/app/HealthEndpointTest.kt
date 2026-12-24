package com.birthday.app

import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * Health-эндпоинт (M1.2, пункт ревью «a»): при пустом MAIL_HOST MailHealthIndicator
 * ронял health в DOWN → 503. Отключён через `management.health.mail.enabled: false`
 * (MAIL_HOST обретает смысл в M4) → GET /actuator/health анониму даёт 200 UP.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class HealthEndpointTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Test
    fun `GET actuator health - 200 UP (mail-индикатор отключён)`() {
        mockMvc.perform(get("/actuator/health"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString("\"status\":\"UP\"")))
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}