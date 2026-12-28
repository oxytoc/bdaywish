package com.birthday.app.user

import com.birthday.app.user.controller.AuthController
import com.birthday.app.user.service.PasswordResetService
import com.birthday.app.user.service.UserService
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.Mockito.mock
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.model
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.view
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean
import org.springframework.web.servlet.View
import org.springframework.web.servlet.view.AbstractView
import org.springframework.web.servlet.view.InternalResourceViewResolver
import java.util.UUID

/**
 * Unit-тест ветки гонки дубля email в AuthController.register (M5):
 * `existsByEmail → save` не атомарен, и параллельная регистрация того же email
 * упирается в UNIQUE-констрейнт `users.email` → DataIntegrityViolationException.
 * Контроллер обязан превратить её в ошибку поля `email` формы, а не 500.
 *
 * Гонку через HTTP детерминированно воспроизвести нельзя, поэтому UserService
 * мокается default-answer'ом: он перехватывает РЕАЛЬНЫЙ вызов контроллера с реальной
 * формой и бросает ровно то исключение, которое выбросит констрейнт. Матчеры `any()`
 * не используем: они возвращают null, а Kotlin-параметр `register(form)` — non-null.
 *
 * standaloneSetup — без Spring-контекста и контейнера: быстро и детерминированно.
 */
class AuthControllerRegisterTest {

    private val userService = mock(UserService::class.java) { invocation ->
        if (invocation.method.name == "register") {
            throw DataIntegrityViolationException(
                "duplicate key value violates unique constraint \"users_email_key\""
            )
        }
        Answers.RETURNS_DEFAULTS.answer(invocation)
    }

    private val passwordResetService = mock(PasswordResetService::class.java)

    private val validator = LocalValidatorFactoryBean().apply { afterPropertiesSet() }

    private val mockMvc: MockMvc = MockMvcBuilders
        .standaloneSetup(AuthController(userService, passwordResetService))
        .setValidator(validator)
        // No-op view resolver: вью резолвится в пустую View (рендер — no-op), иначе
        // InternalResourceViewResolver форвардит на /register → Circular view path.
        // Проверяем только model/status/view-name.
        .setViewResolvers(object : InternalResourceViewResolver() {
            override fun resolveViewName(viewName: String, locale: java.util.Locale): View? =
                object : AbstractView() {
                    override fun renderMergedOutputModel(
                        model: Map<String, Any>,
                        request: jakarta.servlet.http.HttpServletRequest,
                        response: jakarta.servlet.http.HttpServletResponse,
                    ) {
                        // no-op: рендер не нужен
                    }
                }
        })
        .build()

    @Test
    fun `register - DataIntegrityViolationException (гонка дубля) становится ошибкой поля email`() {
        mockMvc.perform(
            post("/register")
                .param("email", "race-${UUID.randomUUID()}@example.com")
                .param("password", "supersecret1")
                .param("passwordConfirm", "supersecret1")
                .param("consent", "true")
        )
            .andExpect(status().isOk())
            .andExpect(view().name("auth/register"))
            .andExpect(model().attributeHasFieldErrors("form", "email"))
    }
}