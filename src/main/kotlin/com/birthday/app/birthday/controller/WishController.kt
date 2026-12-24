package com.birthday.app.birthday.controller

import com.birthday.app.birthday.dto.WishForm
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.InvalidWishTokenException
import com.birthday.app.birthday.service.WishFormClosedException
import com.birthday.app.birthday.service.WishTextRequiredException
import jakarta.validation.Valid
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping

/**
 * Публичная вишлист-форма `/wish/{token}` (PLAN.md §5 M3, §6 сценарий 2) — БЕЗ логина.
 *
 * Именинник открывает персональную ссылку из уведомления (Email/VK — доставка в M4):
 * видит только имя + дату события и форму (radio GIFT/MONEY + текст пожелания) —
 * **anti-spoiler путь (a)** (§7): в модели страницы нет treasurer'а, взносов и настроек
 * workspace (гарантировано [com.birthday.app.birthday.dto.WishPageData] структурно).
 *
 * **HTMX-сабмит (решение M3):** форма отправляется `hx-post` на тот же путь, сервер отвечает
 * ФРАГМЕНТОМ `wish :: content` (hx-target `#wish-content`, hx-swap outerHTML) — success-блок
 * «Спасибо! Пожелание сохранено», ошибки валидации (перерисовка формы с сохранением введённого)
 * и страницы «Ссылка недействительна или устарела» / «Приём пожеланий закрыт». CSRF — скрипт
 * `htmx:configRequest` в layout/base.html (маскированное значение из meta, правило 3 AGENTS.md).
 *
 * Путь публичный (SecurityConfig permitAll) и под rate-limit по IP (config/RateLimitFilter,
 * `app.rate-limit.wish-per-minute`) — перебор токенов идёт через GET, ключ бакета только IP.
 *
 * Валидация на сервере: wishType ∈ {GIFT, MONEY} (NONE отклоняется — §13.2, значение крона M4);
 * GIFT требует текст ([WishTextRequiredException] из сервиса → ошибка формы).
 */
@Controller
class WishController(
    private val eventService: EventService,
) {

    /** Страница вишлиста: форма (открыт), ошибка токена или «приём закрыт». */
    @GetMapping("/wish/{token}")
    fun wishPage(@PathVariable token: String, model: Model): String {
        model.addAttribute("token", token)
        return try {
            val data = eventService.getWishPageData(token)
            if (data.formOpen) {
                model.addAttribute("birthdayMemberName", data.birthdayMemberName)
                model.addAttribute("eventDate", data.eventDate)
                // Предзаполнение при повторном редактировании (статус WISH_RECEIVED — решение M3).
                if (!model.containsAttribute("form")) {
                    model.addAttribute("form", WishForm(wishType = data.wishType, wishText = data.wishText))
                }
            } else {
                model.addAttribute("closed", true)
            }
            "wish"
        } catch (e: InvalidWishTokenException) {
            model.addAttribute("error", e.message)
            "wish"
        }
    }

    /**
     * HTMX-сабмит формы: валидное сохранение → success-фрагмент; невалидный токен / закрытый
     * статус / GIFT без текста → соответствующий фрагмент (перерисовка формы сохраняет введённое;
     * если к моменту POST форма уже закрыта — closed-состояние вместо перерисовки, MINOR-3 ревью M3).
     */
    @PostMapping("/wish/{token}")
    fun submitWish(
        @PathVariable token: String,
        @ModelAttribute("form") @Valid form: WishForm,
        binding: BindingResult,
        model: Model,
    ): String {
        model.addAttribute("token", token)
        if (binding.hasErrors() || form.wishType == WishType.NONE) {
            // Пустой/некорректный выбор или NONE (значение крона M4, не человека) — ошибка формы.
            return rerenderFormWithError(token, model, SELECT_WISH_TYPE_MESSAGE)
        }
        return try {
            eventService.saveWish(token, form.wishType!!, form.wishText)
            model.addAttribute("success", true)
            CONTENT_VIEW
        } catch (e: WishTextRequiredException) {
            // GIFT без текста — перерисовка формы с ошибкой (текст не теряется: th:object ${form}).
            rerenderFormWithError(token, model, e.message ?: WISH_TEXT_REQUIRED_MESSAGE)
        } catch (e: InvalidWishTokenException) {
            model.addAttribute("error", e.message)
            CONTENT_VIEW
        } catch (e: WishFormClosedException) {
            model.addAttribute("closed", true)
            CONTENT_VIEW
        }
    }

    /**
     * Перерисовка формы с ошибкой: подгружает имя/дату для фрагмента; если токен уже
     * недействителен (истёк между GET и POST) — показывает ошибку токена вместо формы;
     * если форма уже ЗАКРЫТА (статус сменился между GET и POST, либо crafted POST с
     * невалидным wishType на закрытое событие — MINOR-3 ревью M3) — показывает closed-состояние
     * («Приём пожеланий закрыт») ВМЕСТО перерисовки формы. Шаблон wish :: content рендерит
     * форму только при `closed == null`, поэтому радиокнопки/textarea в ответе отсутствуют.
     */
    private fun rerenderFormWithError(token: String, model: Model, error: String): String {
        return try {
            val data = eventService.getWishPageData(token)
            if (!data.formOpen) {
                model.addAttribute("closed", true)
                return CONTENT_VIEW
            }
            model.addAttribute("birthdayMemberName", data.birthdayMemberName)
            model.addAttribute("eventDate", data.eventDate)
            model.addAttribute("formError", error)
            CONTENT_VIEW
        } catch (e: InvalidWishTokenException) {
            model.addAttribute("error", e.message)
            CONTENT_VIEW
        }
    }

    companion object {
        /** HTMX-фрагмент (hx-swap outerHTML в `#wish-content`) — не целая страница. */
        const val CONTENT_VIEW = "wish :: content"
        const val SELECT_WISH_TYPE_MESSAGE = "Выберите вариант пожелания"
        const val WISH_TEXT_REQUIRED_MESSAGE = "Опишите подарок или укажите ссылку"
    }
}