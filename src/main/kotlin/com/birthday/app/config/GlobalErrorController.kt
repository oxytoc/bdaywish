package com.birthday.app.config

import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.web.servlet.error.ErrorController
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.RequestMapping

/**
 * Кастомная обработка `/error` (error dispatch контейнера): заменяет дефолтный Whitelabel/JSON
 * ([org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration]
 * откатывает [org.springframework.boot.autoconfigure.web.servlet.error.BasicErrorController]
 * при наличии своего бина [ErrorController]).
 *
 * Покрывает: 404 на несуществующие URL (в т.ч. зонды Chrome DevTools
 * `/.well-known/...`), 500 на необработанные исключения контроллеров (доменные исключения
 * ловятся @ExceptionHandler контроллеров и до `/error` не доходят), а также прочие статусы,
 * выставленные через `response.sendError`.
 *
 * Рендеринг (HTML/JSON/HTMX-фрагмент, выбор шаблона по статусу) — в [ErrorResponder];
 * контроллер только извлекает статус и делегирует. Возврат `ResponseEntity<Void>` после
 * прямой записи в response — детерминированный способ сказать Spring MVC «ответ обработан
 * вручную, view не рендерить» (status продублируется тем же значением — идемпотентно).
 */
@Controller
@RequestMapping("/error")
class GlobalErrorController(
    private val errorResponder: ErrorResponder,
) : ErrorController {

    /**
     * Обработка любого метода (error dispatch сохраняет метод исходного запроса — POST-форма,
     * упавшая с 500, диспатчится на `/error` как POST; поэтому без ограничения метода).
     */
    @RequestMapping
    fun handleError(request: HttpServletRequest, response: HttpServletResponse): ResponseEntity<Void> {
        val status = resolveStatus(request, response)
        errorResponder.respond(request, response, status)
        return ResponseEntity.status(status).build()
    }

    /**
     * Статус из request-атрибута, который контейнер ставит при error dispatch
     * (`jakarta.servlet.error.status_code`); fallback — текущий статус response;
     * если и его нет (прямой вызов без атрибутов) — 500.
     */
    private fun resolveStatus(request: HttpServletRequest, response: HttpServletResponse): Int {
        val attribute = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE)
        if (attribute is Int && attribute in 400..599) {
            return attribute
        }
        val responseStatus = response.status
        return if (responseStatus in 400..599) {
            responseStatus
        } else {
            HttpStatus.INTERNAL_SERVER_ERROR.value()
        }
    }
}
