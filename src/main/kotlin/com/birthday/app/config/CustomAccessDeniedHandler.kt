package com.birthday.app.config

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.security.web.csrf.CsrfException
import org.springframework.stereotype.Component

/**
 * Обработка [org.springframework.security.access.AccessDeniedException]:
 *
 * - Обычный отказ в доступе (аутентифицированный пользователь без прав — сервисы бросают
 *   AccessDeniedException, ExceptionTranslationFilter доставляет его сюда): branded-страница
 *   403 / JSON / HTMX-фрагмент — через [ErrorResponder]. Анонимы до хендлера не доходят:
 *   ExceptionTranslationFilter редиректит их на `/login` (AuthenticationEntryPoint не тронут).
 *
 * - Протухший/отсутствующий CSRF ([CsrfException]: [org.springframework.security.web.csrf.MissingCsrfTokenException],
 *   [org.springframework.security.web.csrf.InvalidCsrfTokenException]) — CsrfFilter 6.x
 *   доставляет их в этот же хендлер (бин, настроенный через
 *   `exceptionHandling().accessDeniedHandler()`, подхватывается и CsrfConfigurer-ом):
 *   дружелюбный редирект на `/login?expired` для
 *   HTML-браузеров (паттерн проекта — query-параметр + алерт на целевой странице) и
 *   «сессия истекла» (403) для HTMX/JSON-клиентов, которым редирект бессмысленен.
 *
 * Статус ответа — фактический (403); внутренние детали исключения наружу не отдаются.
 */
@Component
class CustomAccessDeniedHandler(
    private val errorResponder: ErrorResponder,
) : AccessDeniedHandler {

    override fun handle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        accessDeniedException: AccessDeniedException,
    ) {
        if (accessDeniedException is CsrfException) {
            handleCsrfFailure(request, response)
        } else {
            errorResponder.respond(request, response, HttpStatus.FORBIDDEN.value())
        }
    }

    private fun handleCsrfFailure(request: HttpServletRequest, response: HttpServletResponse) {
        if (errorResponder.isHtmx(request) || errorResponder.isJson(request)) {
            errorResponder.respondSessionExpired(request, response)
        } else {
            response.sendRedirect("${request.contextPath}/login?expired")
        }
    }
}
