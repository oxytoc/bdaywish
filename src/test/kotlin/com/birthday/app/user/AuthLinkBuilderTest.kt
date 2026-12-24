package com.birthday.app.user

import com.birthday.app.user.service.AuthLinkBuilder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

/**
 * Unit-тесты [AuthLinkBuilder] (M1.2, пункт ревью «b»): ссылка строится из контекста
 * ТЕКУЩЕГО запроса (схема/хост/порт/contextPath) + path + query-параметр token.
 *
 * Заменяем RequestContextHolder мок-запросом с известными.scheme/host/port —
 * от детерминированности ссылок в письмах зависит весь flow верификации/сброса.
 */
class AuthLinkBuilderTest {

    private val builder = AuthLinkBuilder()

    @AfterEach
    fun tearDown() {
        RequestContextHolder.resetRequestAttributes()
    }

    @Test
    fun `verification link - схема, хост, path и query token`() {
        setRequestContext(scheme = "https", serverName = "birthday.example", serverPort = 443)

        val link = builder.verificationLink("raw-token-123")

        assertThat(link).isEqualTo("https://birthday.example/verify-email?token=raw-token-123")
    }

    @Test
    fun `password reset link - path и query token`() {
        setRequestContext(scheme = "http", serverName = "localhost", serverPort = 8080)

        val link = builder.passwordResetLink("tok")

        assertThat(link).isEqualTo("http://localhost:8080/reset-password?token=tok")
    }

    @Test
    fun `ссылка включает contextPath запроса`() {
        setRequestContext(scheme = "https", serverName = "example.com", serverPort = 443, contextPath = "/app")

        assertThat(builder.verificationLink("t1")).isEqualTo("https://example.com/app/verify-email?token=t1")
        assertThat(builder.passwordResetLink("t2")).isEqualTo("https://example.com/app/reset-password?token=t2")
    }

    private fun setRequestContext(
        scheme: String,
        serverName: String,
        serverPort: Int,
        contextPath: String = "",
    ) {
        val request = MockHttpServletRequest("GET", "/")
        request.scheme = scheme
        request.serverName = serverName
        request.serverPort = serverPort
        request.contextPath = contextPath
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(request))
    }
}