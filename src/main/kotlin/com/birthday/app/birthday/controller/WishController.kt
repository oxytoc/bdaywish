package com.birthday.app.birthday.controller

import com.birthday.app.birthday.dto.WishForm
import com.birthday.app.birthday.dto.WishPageData
import com.birthday.app.birthday.model.WishType
import com.birthday.app.birthday.service.EventService
import com.birthday.app.birthday.service.InvalidWishTokenException
import com.birthday.app.birthday.service.WishFormClosedException
import com.birthday.app.birthday.service.WishLinkResendException
import com.birthday.app.birthday.service.WishTextRequiredException
import com.birthday.app.birthday.service.WishTokenConsumedException
import jakarta.validation.Valid
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.Authentication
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
 * ФРАГМЕНТОМ `public/wish :: content` (hx-target `#wish-content`, hx-swap outerHTML) — success-блок
 * «Спасибо! Пожелание сохранено», ошибки валидации (перерисовка формы с сохранением введённого),
 * страницы «Ссылка недействительна или устарела» / «Приём пожеланий закрыт» и consumed-состояние
 * «Пожелание уже сохранено. Ссылка больше не действует» (§13.15, M7.3 — токен одноразовый)
 * с кнопкой «Запросить новую ссылку» (`POST /wish/{token}/request-new` — self-service-перевыпуск:
 * новый magic_token + TTL, письмо имениннику). CSRF — скрипт `htmx:configRequest` в
 * layouts/base.html (маскированное значение из meta, правило 3 AGENTS.md).
 *
 * Путь публичный (SecurityConfig permitAll для префикса `/wish/`) и под rate-limit по IP
 * (config/RateLimitFilter, `app.rate-limit.wish-per-minute`) — перебор токенов идёт через GET,
 * ключ бакета только IP; под-эндпоинт `/wish/{token}/request-new` попадает в тот же бакет
 * (isWishPath — префикс `/wish/`).
 *
 * Валидация на сервере: wishType ∈ {GIFT, MONEY} (NONE отклоняется — §13.2, значение крона M4);
 * GIFT требует текст ([WishTextRequiredException] из сервиса → ошибка формы).
 */
@Controller
class WishController(
    private val eventService: EventService,
) {

    /**
     * Страница вишлиста: форма (открыт), ошибка токена, «приём закрыт» или «пожелание уже
     * сохранено» (токен погашен, §13.15/M7.3 — с кнопкой «Запросить новую ссылку»).
     *
     * §13.16 (M7.4): на всех GET-ветках с валидным токеном (форма / consumed / closed) —
     * предупреждающий баннер «чужой сессии» (НЕ блокировка; аноним — без баннера).
     */
    @GetMapping("/wish/{token}")
    fun wishPage(
        @PathVariable token: String,
        model: Model,
        authentication: Authentication?,
    ): String {
        model.addAttribute("token", token)
        // §13.16 (M7.4): email аутентифицированного пользователя для проверки «чужой сессии» —
        // передаётся в getWishPageData, проверка выполняется там же с переиспользованием уже
        // загруженных события и claimed-члена (MINOR-1 ревью M7.4: без дублирующих запросов).
        val authenticatedEmail = authentication
            ?.takeIf { it.isAuthenticated && it !is AnonymousAuthenticationToken }
            ?.name
        return try {
            val data = eventService.getWishPageData(token, authenticatedEmail)
            if (data.formOpen) {
                model.addAttribute("birthdayMemberName", data.birthdayMemberName)
                model.addAttribute("eventDate", data.eventDate)
                // Предзаполнение при повторном редактировании (статус WISH_RECEIVED — решение M3;
                // возможно только для НЕпогашенных токенов — legacy-строки до V10).
                if (!model.containsAttribute("form")) {
                    model.addAttribute("form", WishForm(wishType = data.wishType, wishText = data.wishText))
                }
            } else if (data.consumed) {
                // §13.15 (M7.3): вишлист сохранён, токен погашен — форма закрыта, именинник
                // может запросить новую ссылку (self-service-перевыпуск). Спойлеров нет:
                // ни имени, ни вишлист-данных в consumed-состоянии не рендерим.
                model.addAttribute("consumed", true)
            } else {
                model.addAttribute("closed", true)
            }
            // §13.16 (M7.4): баннер «чужой сессии» — на всех ветках с валидным токеном
            // (консистентно: форма / consumed / closed); аноним — блок не рендерится.
            addForeignSessionWarning(authenticatedEmail, data, model)
            "public/wish"
        } catch (e: InvalidWishTokenException) {
            model.addAttribute("error", e.message)
            "public/wish"
        }
    }

    /**
     * HTMX-сабмит формы: валидное сохранение → success-фрагмент; невалидный токен / закрытый
     * статус / погашенный токен / GIFT без текста → соответствующий фрагмент (перерисовка формы
     * сохраняет введённое; если к моменту POST форма уже закрыта — closed-состояние вместо
     * перерисовки, MINOR-3 ревью M3; если токен погашен (§13.15/M7.3) — consumed-состояние
     * «Пожелание уже сохранено» с кнопкой перевыпуска).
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
        } catch (e: WishTokenConsumedException) {
            // §13.15 (M7.3): токен погашен — «Пожелание уже сохранено. Ссылка больше не
            // действует» + кнопка «Запросить новую ссылку» (данные вишлиста не меняются).
            model.addAttribute("consumed", true)
            CONTENT_VIEW
        }
    }

    /**
     * Self-service-запрос новой вишлист-ссылки (§13.15, M7.3): публичный
     * `POST /wish/{token}/request-new` с погашенного токена — новый magic_token + TTL,
     * consumed → NULL, письмо имениннику с новой ссылкой (outbox WISH_REQUEST, remind_no + 1).
     * Rate-limit — существующий бакет префикса `/wish/` (RateLimitFilter.isWishPath); CSRF — скрытое
     * поле через th:action (правило 3 AGENTS.md). Ответ — HTMX-фрагмент (паттерн сабмита формы).
     */
    @PostMapping("/wish/{token}/request-new")
    fun requestNewLink(@PathVariable token: String, model: Model): String {
        model.addAttribute("token", token)
        return try {
            eventService.requestNewWishLink(token)
            model.addAttribute("linkRequested", true)
            CONTENT_VIEW
        } catch (e: InvalidWishTokenException) {
            model.addAttribute("error", e.message)
            CONTENT_VIEW
        } catch (e: WishFormClosedException) {
            model.addAttribute("closed", true)
            CONTENT_VIEW
        } catch (e: WishLinkResendException) {
            // Токен не погашен (форма открыта) — defensive-гейт crafted-запроса.
            model.addAttribute("error", e.message)
            CONTENT_VIEW
        }
    }

    /**
     * Перерисовка формы с ошибкой: подгружает имя/дату для фрагмента; если токен уже
     * недействителен (истёк между GET и POST) — показывает ошибку токена вместо формы;
     * если токен погашен (§13.15/M7.3: конкурентный сабмит успел сохранить вишлист между
     * GET и POST, либо crafted POST) — consumed-состояние ВМЕСТО перерисовки формы;
     * если форма уже ЗАКРЫТА (статус сменился между GET и POST, либо crafted POST с
     * невалидным wishType на закрытое событие — MINOR-3 ревью M3) — показывает closed-состояние
     * («Приём пожеланий закрыт») ВМЕСТО перерисовки формы. Шаблон public/wish :: content рендерит
     * форму только при `closed == null and consumed == null`, поэтому радиокнопки/textarea
     * в ответе отсутствуют.
     */
    private fun rerenderFormWithError(token: String, model: Model, error: String): String {
        return try {
            val data = eventService.getWishPageData(token)
            if (!data.formOpen) {
                if (data.consumed) {
                    model.addAttribute("consumed", true)
                } else {
                    model.addAttribute("closed", true)
                }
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

    /**
     * §13.16 (M7.4): атрибуты баннера «чужой сессии» на публичной вишлист-странице.
     *
     * Баннер рендерится ТОЛЬКО если: (1) запрос аутентифицирован (не анонимный —
     * [AnonymousAuthenticationToken] отброшен), и (2) пользователь не является привязанным
     * user'ом именинника события — проверка выполнена в [EventService.getWishPageData]
     * (результат — [WishPageData.foreignSessionMemberName]). Публичность magic-link
     * сохраняется (коллега может быть не зарегистрирован) — ничего не блокируется:
     * авторизация POST — сам токен; баннер ставится только на GET.
     */
    private fun addForeignSessionWarning(email: String?, data: WishPageData, model: Model) {
        val memberName = data.foreignSessionMemberName ?: return
        model.addAttribute("foreignSessionWarning", true)
        model.addAttribute("foreignSessionEmail", email)
        model.addAttribute("foreignSessionMemberName", memberName)
    }

    companion object {
        /** HTMX-фрагмент (hx-swap outerHTML в `#wish-content`) — не целая страница. */
        const val CONTENT_VIEW = "public/wish :: content"
        const val SELECT_WISH_TYPE_MESSAGE = "Выберите вариант пожелания"
        const val WISH_TEXT_REQUIRED_MESSAGE = "Опишите подарок или укажите ссылку"
    }
}