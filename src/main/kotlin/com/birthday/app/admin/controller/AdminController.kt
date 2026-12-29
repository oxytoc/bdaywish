package com.birthday.app.admin.controller

import com.birthday.app.admin.dto.EmailSettingsForm
import com.birthday.app.admin.dto.SchedulerSettingsForm
import com.birthday.app.admin.dto.VkSettingsForm
import com.birthday.app.admin.service.AdminOverviewService
import com.birthday.app.admin.service.IntegrationSettingsService
import com.birthday.app.admin.service.NotificationJournalService
import com.birthday.app.admin.service.SchedulerSettingsService
import com.birthday.app.notification.EmailNotificationChannel
import com.birthday.app.notification.NotificationContent
import com.birthday.app.notification.NotificationRecipient
import com.birthday.app.notification.SendResult
import com.birthday.app.notification.VkNotificationChannel
import jakarta.validation.Valid
import org.springframework.scheduling.support.CronExpression
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.servlet.mvc.support.RedirectAttributes
import org.springframework.web.util.UriUtils
import java.nio.charset.StandardCharsets

/**
 * Админ-панель проекта: настройки интеграций email и VK, планировщика, журнал уведомлений
 * и обзор со счётчиками/аудитом (пути `/admin/` с wildcards — доступ только у супер-админа,
 * role-gating `ROLE_SUPERADMIN` в [com.birthday.app.config.SecurityConfig]).
 *
 * Формы — стандартный паттерн проекта: `@ModelAttribute` + `@Valid` + `BindingResult`,
 * ошибки валидации → перерисовка страницы с submitted-значениями; успех/результат тестовой
 * отправки — flash-сообщения (shared/alerts). Секреты (пароль SMTP, токен VK) — write-only:
 * в модель/HTML не кладутся, пустое поле при сохранении = «без изменения»
 * ([IntegrationSettingsService.saveEmail]/[IntegrationSettingsService.saveVk]).
 *
 * «Тестовое письмо» / «Тестовое сообщение» шлются через штатные каналы доставки
 * ([EmailNotificationChannel]/[VkNotificationChannel]) — то есть проверяют РЕАЛЬНЫЙ путь
 * отправки с эффективными настройками (БД перекрывает env), а не отдельную реализацию.
 *
 * Настройки планировщика ([SchedulerSettingsService]) применяются без рестарта: сохранение
 * публикует событие, [com.birthday.app.birthday.scheduler.BirthdayCronScheduler] перепланирует
 * триггер. Журнал уведомлений ([NotificationJournalService]) — чтение outbox'а с фильтрами
 * и ручной переотправкой ERROR-записей; обзор ([AdminOverviewService]) — счётчики, статусы
 * интеграций, последние ошибки и аудит настроек (без значений).
 */
@Controller
@RequestMapping("/admin")
class AdminController(
    private val settingsService: IntegrationSettingsService,
    private val emailNotificationChannel: EmailNotificationChannel,
    private val vkNotificationChannel: VkNotificationChannel,
    private val schedulerSettingsService: SchedulerSettingsService,
    private val journalService: NotificationJournalService,
    private val overviewService: AdminOverviewService,
) {

    @GetMapping
    fun index(model: Model): String {
        model.addAttribute("overview", overviewService.overview())
        return "admin/index"
    }

    // ------------------------------------------------------------------
    // Email-интеграция
    // ------------------------------------------------------------------

    @GetMapping("/email")
    fun emailPage(model: Model): String {
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", settingsService.emailForm())
        }
        return "admin/email"
    }

    @PostMapping("/email")
    fun saveEmail(
        @ModelAttribute("form") @Valid form: EmailSettingsForm,
        binding: BindingResult,
        authentication: Authentication,
        model: Model,
        redirectAttributes: RedirectAttributes,
    ): String {
        validateEmail(form, binding)
        if (binding.hasErrors()) {
            return "admin/email"
        }
        settingsService.saveEmail(form, authentication.name)
        redirectAttributes.addFlashAttribute("settingsSaved", "Настройки email сохранены")
        return "redirect:/admin/email"
    }

    /**
     * Тестовое письмо — на email текущего супер-админа, через штатный email-канал
     * (эффективные настройки: БД перекрывает env). Результат — flash.
     */
    @PostMapping("/email/test")
    fun testEmail(authentication: Authentication, redirectAttributes: RedirectAttributes): String {
        val result = emailNotificationChannel.send(
            NotificationRecipient(email = authentication.name, vkUserId = null, displayName = "Супер-админ"),
            NotificationContent(
                subject = "Birthday App — тестовое письмо",
                text = "Тестовое письмо из админ-панели Birthday App. Если вы его получили — email-интеграция настроена верно.",
            ),
        )
        flashSendResult(redirectAttributes, result, "email", "Тестовое письмо")
        return "redirect:/admin/email"
    }

    // ------------------------------------------------------------------
    // VK-интеграция
    // ------------------------------------------------------------------

    @GetMapping("/vk")
    fun vkPage(model: Model): String {
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", settingsService.vkForm())
        }
        return "admin/vk"
    }

    @PostMapping("/vk")
    fun saveVk(
        @ModelAttribute("form") @Valid form: VkSettingsForm,
        binding: BindingResult,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        if (binding.hasErrors()) {
            return "admin/vk"
        }
        settingsService.saveVk(form, authentication.name)
        redirectAttributes.addFlashAttribute("settingsSaved", "Настройки VK сохранены")
        return "redirect:/admin/vk"
    }

    /**
     * Тестовое сообщение — пользователю VK с указанным id, через штатный VK-канал
     * (эффективные настройки: БД перекрывает env; пустой токен — заглушка). Результат — flash.
     */
    @PostMapping("/vk/test")
    fun testVk(
        @RequestParam("vkUserId") vkUserIdRaw: String?,
        redirectAttributes: RedirectAttributes,
    ): String {
        val vkUserId = vkUserIdRaw?.trim()?.toLongOrNull()
        if (vkUserId == null || vkUserId <= 0) {
            redirectAttributes.addFlashAttribute(
                "vkTestError",
                "Укажите корректный VK ID получателя (положительное число)",
            )
            return "redirect:/admin/vk"
        }
        val result = vkNotificationChannel.send(
            NotificationRecipient(email = null, vkUserId = vkUserId, displayName = "Супер-админ"),
            NotificationContent(
                subject = null,
                text = "Тестовое сообщение из админ-панели Birthday App. Если вы его получили — VK-интеграция настроена верно.",
            ),
        )
        flashSendResult(redirectAttributes, result, "vk", "Тестовое сообщение")
        return "redirect:/admin/vk"
    }

    // ------------------------------------------------------------------
    // Планировщик
    // ------------------------------------------------------------------

    @GetMapping("/scheduler")
    fun schedulerPage(model: Model): String {
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", schedulerSettingsService.form())
        }
        return "admin/scheduler"
    }

    /**
     * Сохранение настроек планировщика: валидность cron проверяется [CronExpression]
     * (ошибка → rejectValue поля `cron` + перерисовка формы); успех → событие перепланирования
     * ([SchedulerSettingsService.save]) — новый cron применяется СРАЗУ, без рестарта.
     */
    @PostMapping("/scheduler")
    fun saveScheduler(
        @ModelAttribute("form") @Valid form: SchedulerSettingsForm,
        binding: BindingResult,
        authentication: Authentication,
        redirectAttributes: RedirectAttributes,
    ): String {
        if (!CronExpression.isValidExpression(form.cron.trim())) {
            binding.rejectValue(
                "cron",
                "scheduler.cron.invalid",
                "Невалидное cron-выражение: формат Spring CronExpression — 6 полей с секундами " +
                    "(например 0 0 * * * * — каждый час)",
            )
        }
        if (binding.hasErrors()) {
            return "admin/scheduler"
        }
        schedulerSettingsService.save(form, authentication.name)
        redirectAttributes.addFlashAttribute("settingsSaved", "Настройки планировщика сохранены — новое расписание применяется сразу")
        return "redirect:/admin/scheduler"
    }

    // ------------------------------------------------------------------
    // Журнал уведомлений
    // ------------------------------------------------------------------

    /**
     * Журнал outbox'а: фильтры (статус/тип/канал — select + submit, серверная отрисовка без JS),
     * последние [NotificationJournalService.JOURNAL_LIMIT] записей. Получатель — маскированный
     * email (конвенция ПДн в журналах).
     */
    @GetMapping("/notifications")
    fun notificationsPage(
        @RequestParam("status") status: String? = null,
        @RequestParam("channel") channel: String? = null,
        @RequestParam("type") type: String? = null,
        model: Model,
    ): String {
        model.addAttribute("rows", journalService.journal(status, channel, type))
        model.addAttribute("statusFilter", status)
        model.addAttribute("channelFilter", channel)
        model.addAttribute("typeFilter", type)
        return "admin/notifications"
    }

    /**
     * Ручная переотправка ERROR-записи: status→PENDING, `next_retry_at`=now — sender подхватит
     * её на ближайшем poll'е; остальные поля (attempts/error_message) не меняются (история
     * доставки сохраняется — семантика в KDoc [NotificationJournalService.retry]).
     * Фильтры журнала сохраняются в redirect (оператор остаётся в своём срезе записей).
     */
    @PostMapping("/notifications/{id}/retry")
    fun retryNotification(
        @PathVariable("id") id: Long,
        @RequestParam("status") status: String? = null,
        @RequestParam("channel") channel: String? = null,
        @RequestParam("type") type: String? = null,
        redirectAttributes: RedirectAttributes,
    ): String {
        val retried = journalService.retry(id)
        if (retried) {
            redirectAttributes.addFlashAttribute("retrySuccess", "Уведомление поставлено в очередь повторной отправки")
        } else {
            redirectAttributes.addFlashAttribute("retryError", "Переотправка не выполнена: запись не найдена или не в статусе ERROR")
        }
        val query = buildString {
            if (!status.isNullOrBlank()) append("status=${UriUtils.encodeQueryParam(status, StandardCharsets.UTF_8)}&")
            if (!channel.isNullOrBlank()) append("channel=${UriUtils.encodeQueryParam(channel, StandardCharsets.UTF_8)}&")
            if (!type.isNullOrBlank()) append("type=${UriUtils.encodeQueryParam(type, StandardCharsets.UTF_8)}")
            if (isNotEmpty() && endsWith("&")) setLength(length - 1)
        }
        return if (query.isEmpty()) "redirect:/admin/notifications" else "redirect:/admin/notifications?$query"
    }

    // ------------------------------------------------------------------
    // Валидация и flash
    // ------------------------------------------------------------------

    /**
     * Кросс-проверки email-формы (вне jakarta-аннотаций — зависят от provider):
     * при `smtp` хост и порт обязательны; STARTTLS и implicit SSL взаимоисключающие.
     */
    private fun validateEmail(form: EmailSettingsForm, binding: BindingResult) {
        if (form.provider == IntegrationSettingsService.PROVIDER_SMTP) {
            if (form.host.trim().isEmpty()) {
                binding.rejectValue("host", "email.host.blank", "Укажите SMTP-хост при провайдере smtp")
            }
            val port = form.port
            if (port == null || port < MIN_PORT || port > MAX_PORT) {
                binding.rejectValue("port", "email.port.invalid", "Укажите SMTP-порт от 1 до 65535")
            }
        }
        if (form.starttls && form.ssl) {
            binding.rejectValue("ssl", "email.tls.conflict", "STARTTLS и SSL при подключении взаимоисключающие — выберите один режим")
        }
    }

    /** Flash результата тестовой отправки: успех (отправлено / заглушка) или ошибка. */
    private fun flashSendResult(
        redirectAttributes: RedirectAttributes,
        result: SendResult,
        channel: String,
        thing: String,
    ) {
        when (result) {
            is SendResult.Success -> {
                val stub = result.detail == STUB_DETAIL
                val message = if (stub) {
                    "$thing обработано заглушкой ($channel-провайдер) — реальная отправка выключена"
                } else {
                    "$thing отправлено"
                }
                redirectAttributes.addFlashAttribute("${channel}TestSuccess", message)
            }
            is SendResult.Error -> {
                redirectAttributes.addFlashAttribute("${channel}TestError", "$thing не отправлено: ${result.message}")
            }
        }
    }

    companion object {
        private const val MIN_PORT = 1
        private const val MAX_PORT = 65535
        private const val STUB_DETAIL = "stub"
    }
}
