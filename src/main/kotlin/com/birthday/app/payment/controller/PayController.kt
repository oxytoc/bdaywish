package com.birthday.app.payment.controller

import com.birthday.app.payment.service.InvalidPayTokenException
import com.birthday.app.payment.service.MarkSentResult
import com.birthday.app.payment.service.PaymentService
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping

/**
 * Публичная страница взноса `/pay/{payment_token}` (PLAN.md §5 M5, §6 сценарий 3, решение
 * §13.10) — БЕЗ логина: коллега видит имя именинника, дату, сумму, ЭФФЕКТИВНЫЕ реквизиты
 * treasurer'а (override сбора, иначе реквизиты workspace) и жмёт «Я перевёл» → PENDING → SENT.
 *
 * **Anti-spoiler для `/pay`** (§5 M5): в модели ТОЛЬКО данные этого плательщика
 * ([com.birthday.app.payment.dto.PayPageData]) — статусов других плательщиков, treasurer-личных
 * данных и настроек workspace на странице нет (гарантия DTO). Взносов на именинника не существует
 * (создаются для всех КРОМЕ него) — именинник не получает ссылок `/pay`.
 *
 * **HTMX-сабмит (паттерн /wish, M3):** форма `hx-post` на тот же путь, сервер отвечает ФРАГМЕНТОМ
 * `public/pay :: content` (hx-target `#pay-content`, hx-swap outerHTML). CSRF — скрипт
 * `htmx:configRequest` в layouts/base.html (маскированное значение из meta, правило 3 AGENTS.md).
 *
 * **Идемпотентность** ([PaymentService.markSent]): условный UPDATE PENDING → SENT от гонок;
 * повторный POST на SENT — без изменения статуса/`sent_at` (сообщение «уже отмечено»);
 * CONFIRMED — «уже подтверждено», кнопка отсутствует (treasurer не отменяет через `/pay`).
 *
 * Путь публичный (SecurityConfig permitAll для префикса `/pay/`) и под rate-limit по IP
 * (config/RateLimitFilter, `app.rate-limit.pay-per-minute`, ключ бакета только IP — перебор
 * payment-токенов идёт через GET, как у /wish). Невалидный токен → «Ссылка недействительна»
 * (единое сообщение — без уточнений, §7).
 */
@Controller
class PayController(
    private val paymentService: PaymentService,
) {

    /** Страница взноса: данные плательщика + реквизиты, ошибка токена. */
    @GetMapping("/pay/{token}")
    fun payPage(@PathVariable token: String, model: Model): String {
        model.addAttribute("token", token)
        return try {
            model.addAttribute("data", paymentService.getPayPageData(token))
            PAGE_VIEW
        } catch (e: InvalidPayTokenException) {
            model.addAttribute("error", e.message)
            PAGE_VIEW
        }
    }

    /**
     * HTMX-сабмит «Я перевёл»: PENDING → SENT (фрагмент успеха со СВЕЖИМ статусом), повтор на
     * SENT / CONFIRMED / невалидный токен — соответствующий статус-фрагмент без изменения данных.
     * После успешного markSent перечитываем [com.birthday.app.payment.dto.PayPageData] (статус
     * SENT/CONFIRMED) — фрагмент показывает актуальное состояние взноса и скрывает кнопку.
     */
    @PostMapping("/pay/{token}")
    fun submitPay(@PathVariable token: String, model: Model): String {
        model.addAttribute("token", token)
        return try {
            val result = paymentService.markSent(token)
            model.addAttribute("data", paymentService.getPayPageData(token))
            when (result) {
                MarkSentResult.MARKED -> model.addAttribute("success", true)
                MarkSentResult.ALREADY_SENT -> model.addAttribute("alreadySent", true)
                MarkSentResult.ALREADY_CONFIRMED -> model.addAttribute("alreadyConfirmed", true)
            }
            CONTENT_VIEW
        } catch (e: InvalidPayTokenException) {
            model.addAttribute("error", e.message)
            CONTENT_VIEW
        }
    }

    companion object {
        /** Целая страница (GET). */
        const val PAGE_VIEW = "public/pay"

        /** HTMX-фрагмент (hx-swap outerHTML в `#pay-content`) — не целая страница. */
        const val CONTENT_VIEW = "public/pay :: content"
    }
}