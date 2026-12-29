package com.birthday.app.config

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.thymeleaf.context.WebContext
import org.thymeleaf.spring6.SpringTemplateEngine
import org.thymeleaf.web.servlet.JakartaServletWebApplication

/**
 * Единая точка рендеринга ответов об ошибках: ErrorController (error dispatch контейнера),
 * [CustomAccessDeniedHandler] (403/CSRF) и [RateLimitFilter] (429) рисуют один и тот же набор
 * шаблонов каталога `public/error` и согласуют формат по типу клиента:
 *
 * - HTMX (`HX-Request: true`) — фрагмент ошибки (`public/error/fragment`), не полная страница;
 * - JSON-клиенты (`Accept: application/json` без text/html) — JSON `{error, status, message}`;
 * - остальное (браузеры; Accept «any» или отсутствует) — HTML-страница в общем layout.
 *
 * Страницы намеренно НЕ содержат стектрейсов, сообщений исключений и иных внутренних деталей:
 * только статус, понятный текст и навигацию. Статус ответа сохраняется фактический (например,
 * 502 рендерится шаблоном 500, но статус остаётся 502).
 *
 * Рендеринг HTML/фрагмента — через [SpringTemplateEngine] + [WebContext] (Thymeleaf 3.1:
 * переменные модели и request-атрибуты едины — `${_csrf}` в head-фрагменте резолвится из
 * request-атрибута, который ставит CsrfFilter; на 429-странице фильтр отрабатывает ДО
 * security-цепочки, meta `_csrf` будет пуста — это безопасно: на странице ошибок нет форм
 * и HTMX-запросов).
 */
@Component
class ErrorResponder(
    private val templateEngine: SpringTemplateEngine,
    private val objectMapper: ObjectMapper,
) {

    /** Ответ об ошибке [status]: HTML-страница / JSON / HTMX-фрагмент по типу клиента. */
    fun respond(request: HttpServletRequest, response: HttpServletResponse, status: Int) {
        render(request, response, status, titleFor(status), messageFor(status), errorCodeFor(status))
    }

    /**
     * Протухший/отсутствующий CSRF-токен: дружелюбное сообщение «сессия истекла» (403).
     * Для HTML-браузеров редирект на `/login?expired` делает [CustomAccessDeniedHandler] —
     * этот метод рассчитан на HTMX/JSON-клиентов (defensively рендерит и HTML).
     */
    fun respondSessionExpired(request: HttpServletRequest, response: HttpServletResponse) {
        render(
            request, response, HttpStatus.FORBIDDEN.value(),
            SESSION_EXPIRED_TITLE, SESSION_EXPIRED_MESSAGE, SESSION_EXPIRED_CODE,
        )
    }

    /** HTMX-запрос (`HX-Request: true`). */
    fun isHtmx(request: HttpServletRequest): Boolean =
        request.getHeader(HX_REQUEST_HEADER).equals("true", ignoreCase = true)

    /**
     * JSON-клиент: Accept содержит application/json и НЕ содержит text/html
     * (браузерный Accept всегда содержит text/html — он не должен уходить в JSON).
     */
    fun isJson(request: HttpServletRequest): Boolean {
        val accept = request.getHeader(HttpHeaders.ACCEPT) ?: return false
        return accept.contains(MediaType.APPLICATION_JSON_VALUE) &&
            !accept.contains(MediaType.TEXT_HTML_VALUE)
    }

    private fun render(
        request: HttpServletRequest,
        response: HttpServletResponse,
        status: Int,
        title: String,
        message: String,
        code: String,
    ) {
        response.status = status
        when {
            isHtmx(request) -> renderFragment(request, response, title, message)
            isJson(request) -> renderJson(response, status, code, message)
            else -> renderHtml(request, response, templateFor(status), status)
        }
    }

    private fun renderHtml(request: HttpServletRequest, response: HttpServletResponse, template: String, status: Int) {
        response.contentType = "text/html;charset=UTF-8"
        val context = webContext(request, response)
        context.setVariable("isAuthenticated", isAuthenticated())
        context.setVariable("errorStatus", status)
        templateEngine.process(template, context, response.writer)
    }

    private fun renderFragment(request: HttpServletRequest, response: HttpServletResponse, title: String, message: String) {
        response.contentType = "text/html;charset=UTF-8"
        val context = webContext(request, response)
        context.setVariable("errorTitle", title)
        context.setVariable("errorMessage", message)
        templateEngine.process(FRAGMENT_TEMPLATE, context, response.writer)
    }

    private fun renderJson(response: HttpServletResponse, status: Int, code: String, message: String) {
        // Charset ЯВНО: без него реальный Tomcat ставит ISO-8859-1 и response.writer
        // необратимо теряет кириллицу («?»). MockMvc этого НЕ ловит — он сам подставляет
        // UTF-8 для application/json (MockHttpServletResponse.setContentType); guard —
        // ассерт полного Content-Type в ErrorPagesTest.
        response.contentType = "application/json;charset=UTF-8"
        val body = linkedMapOf(
            "error" to code,
            "status" to status,
            "message" to message,
        )
        response.writer.write(objectMapper.writeValueAsString(body))
    }

    private fun webContext(request: HttpServletRequest, response: HttpServletResponse): WebContext {
        val webApplication = JakartaServletWebApplication.buildApplication(request.servletContext)
        val exchange = webApplication.buildExchange(request, response)
        return WebContext(exchange, request.locale)
    }

    private fun isAuthenticated(): Boolean {
        val authentication = SecurityContextHolder.getContext().authentication
        return authentication != null &&
            authentication.isAuthenticated &&
            authentication !is AnonymousAuthenticationToken
    }

    /** Шаблон страницы: 403/404/429 — точечно; 5xx — 500; прочие 4xx — обобщённая страница. */
    private fun templateFor(status: Int): String = when {
        status == HttpStatus.FORBIDDEN.value() -> "public/error/403"
        status == HttpStatus.NOT_FOUND.value() -> "public/error/404"
        status == HttpStatus.TOO_MANY_REQUESTS.value() -> "public/error/429"
        status in 500..599 -> "public/error/500"
        else -> "public/error/generic"
    }

    private fun titleFor(status: Int): String = when {
        status == HttpStatus.FORBIDDEN.value() -> "Доступ запрещён"
        status == HttpStatus.NOT_FOUND.value() -> "Страница не найдена"
        status == HttpStatus.TOO_MANY_REQUESTS.value() -> "Слишком много запросов"
        status in 500..599 -> "Внутренняя ошибка сервера"
        else -> "Запрос не может быть обработан"
    }

    private fun messageFor(status: Int): String = when {
        status == HttpStatus.FORBIDDEN.value() ->
            "У вас нет прав для доступа к этой странице или выполнения этого действия."
        status == HttpStatus.NOT_FOUND.value() ->
            "Запрошенная страница не существует или была перемещена."
        status == HttpStatus.TOO_MANY_REQUESTS.value() ->
            "Превышен лимит запросов. Повторите попытку позже."
        status in 500..599 ->
            "Произошла непредвиденная ошибка. Попробуйте позже."
        else ->
            "Не удалось обработать запрос (код $status)."
    }

    /** Машинный код ошибки для JSON: FORBIDDEN → forbidden, NOT_FOUND → not-found и т.д. */
    private fun errorCodeFor(status: Int): String =
        HttpStatus.resolve(status)?.name?.lowercase()?.replace('_', '-') ?: "error"

    companion object {
        private const val HX_REQUEST_HEADER = "HX-Request"
        private const val FRAGMENT_TEMPLATE = "public/error/fragment"
        private const val SESSION_EXPIRED_TITLE = "Сессия истекла"
        private const val SESSION_EXPIRED_MESSAGE = "Сессия истекла. Войдите заново и повторите попытку."
        private const val SESSION_EXPIRED_CODE = "session_expired"
    }
}
