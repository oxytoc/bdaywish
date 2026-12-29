package com.birthday.app.admin.service

import com.birthday.app.admin.dto.EffectiveEmailSettings
import com.birthday.app.admin.dto.EffectiveVkSettings
import com.birthday.app.admin.dto.EmailSettingsForm
import com.birthday.app.admin.dto.VkSettingsForm
import com.birthday.app.admin.model.AppSetting
import com.birthday.app.admin.repository.AppSettingRepository
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Настройки интеграций (email/VK): единая точка резолва «БД → env» и сохранения.
 *
 * **Переопределение env:** каждая настройка хранится в `app_settings` (ключ → значение,
 * секреты шифруются at-rest — [com.birthday.app.common.EncryptedStringConverter] на
 * `value_encrypted`). При чтении ([email]/[vk]) значение из БД ПЕРЕКРЫВАЕТ env
 * (`app.email.*`, `spring.mail.*`, `vk.*`), если строка настройки существует (в т.ч.
 * пустая строка — явное переопределение «пусто»); если строки нет — берётся env.
 * Резолв выполняется при КАЖДОЙ отправке — изменение настроек в админ-панели вступает
 * в силу без рестарта (доставка читает актуальные значения на каждый вызов).
 *
 * **Write-only секреты:** пароли/токены (`email.password`, `vk.token`) не рендерятся в
 * формы ([emailForm]/[vkForm] возвращают их пустыми) и при сохранении с пустым значением
 * НЕ изменяются (пустое поле = «без изменения»).
 *
 * **Аудит:** каждый upsert проставляет `updated_at`/`updated_by` (email пользователя,
 * вносившего изменение) — минимум аудита изменений настроек (значения секретов в аудит
 * не заносятся).
 *
 * Сервис используется слоями доставки ([com.birthday.app.notification.delivery.SmtpTransport],
 * каналы уведомлений) и админ-панелью ([com.birthday.app.admin.controller.AdminController]).
 */
@Service
class IntegrationSettingsService(
    private val appSettingRepository: AppSettingRepository,
    private val environment: Environment,
) {

    /** Эффективные настройки email (БД перекрывает env — см. KDoc класса). */
    fun email(): EffectiveEmailSettings {
        val provider = dbOrEnv(EMAIL_PROVIDER, environment.getProperty(P_APP_EMAIL_PROVIDER, PROVIDER_STUB))
        val host = dbOrEnv(EMAIL_HOST, environment.getProperty("spring.mail.host", ""))
        val port = stored(EMAIL_PORT)?.toIntOrNull()
            ?: environment.getProperty("spring.mail.port")?.toIntOrNull()
            ?: DEFAULT_SMTP_PORT
        val username = dbOrEnv(EMAIL_USERNAME, environment.getProperty("spring.mail.username", ""))
        val password = dbOrEnv(EMAIL_PASSWORD, environment.getProperty("spring.mail.password", ""))
        val from = dbOrEnv(EMAIL_FROM, environment.getProperty(P_APP_EMAIL_FROM, ""))
        val starttls = dbOrEnv(EMAIL_STARTTLS, environment.getProperty("spring.mail.properties.mail.smtp.starttls.enable", "true")) == "true"
        val ssl = dbOrEnv(EMAIL_SSL, environment.getProperty("spring.mail.properties.mail.smtp.ssl.enable", "false")) == "true"
        return EffectiveEmailSettings(
            provider = provider,
            host = host,
            port = port,
            username = username,
            password = password,
            from = from,
            starttls = starttls,
            ssl = ssl,
        )
    }

    /** Эффективные настройки VK (БД перекрывает env — см. KDoc класса). */
    fun vk(): EffectiveVkSettings = EffectiveVkSettings(
        token = dbOrEnv(VK_TOKEN, environment.getProperty("vk.community-token", "")),
        apiVersion = dbOrEnv(VK_API_VERSION, environment.getProperty("vk.api-version", DEFAULT_API_VERSION)),
    )

    /**
     * Форма для GET `/admin/email`: не-секретные поля предзаполнены эффективными значениями;
     * [EmailSettingsForm.password] ВСЕГДА пуст (write-only — сохранённый пароль не рендерится).
     */
    fun emailForm(): EmailSettingsForm {
        val eff = email()
        return EmailSettingsForm(
            provider = eff.provider,
            host = eff.host,
            port = eff.port,
            username = eff.username,
            password = "",
            from = eff.from,
            starttls = eff.starttls,
            ssl = eff.ssl,
        )
    }

    /** Форма для GET `/admin/vk`: api-version предзаполнен; токен ВСЕГДА пуст (write-only). */
    fun vkForm(): VkSettingsForm = VkSettingsForm(
        token = "",
        apiVersion = vk().apiVersion,
    )

    /**
     * Сохраняет настройки email. Пустой [EmailSettingsForm.password] — «без изменения»
     * (ранее сохранённый пароль остаётся); остальные поля пишутся как введены (пустая
     * строка — явное значение). [actorEmail] — для аудита (updated_by).
     */
    @Transactional
    fun saveEmail(form: EmailSettingsForm, actorEmail: String) {
        upsert(EMAIL_PROVIDER, form.provider.trim().lowercase(), actorEmail)
        upsert(EMAIL_HOST, form.host.trim(), actorEmail)
        upsert(EMAIL_PORT, form.port?.toString() ?: "", actorEmail)
        upsert(EMAIL_USERNAME, form.username.trim(), actorEmail)
        if (form.password.isNotBlank()) {
            upsert(EMAIL_PASSWORD, form.password, actorEmail)
        }
        upsert(EMAIL_FROM, form.from.trim(), actorEmail)
        upsert(EMAIL_STARTTLS, form.starttls.toString(), actorEmail)
        upsert(EMAIL_SSL, form.ssl.toString(), actorEmail)
    }

    /**
     * Сохраняет настройки VK. Пустой [VkSettingsForm.token] — «без изменения» (ранее
     * сохранённый токен остаётся); api-version пишется как введён. [actorEmail] — аудит.
     */
    @Transactional
    fun saveVk(form: VkSettingsForm, actorEmail: String) {
        if (form.token.isNotBlank()) {
            upsert(VK_TOKEN, form.token.trim(), actorEmail)
        }
        upsert(VK_API_VERSION, form.apiVersion.trim(), actorEmail)
    }

    /** Значение из БД (расшифрованное конвертером) или null — строки настройки нет. */
    private fun stored(key: String): String? =
        appSettingRepository.findById(key).orElse(null)?.valueEncrypted

    /** Значение БД (если строка существует — даже пустая) иначе env-значение. */
    private fun dbOrEnv(key: String, envValue: String): String = stored(key) ?: envValue

    /** Upsert настройки с аудит-полями (updated_at/updated_by — на каждом изменении). */
    private fun upsert(key: String, value: String, actorEmail: String) {
        val setting = appSettingRepository.findById(key).orElseGet { AppSetting().apply { this.key = key } }
        setting.valueEncrypted = value
        setting.updatedAt = Instant.now()
        setting.updatedBy = actorEmail
        appSettingRepository.save(setting)
    }

    companion object {
        const val EMAIL_PROVIDER = "email.provider"
        const val EMAIL_HOST = "email.host"
        const val EMAIL_PORT = "email.port"
        const val EMAIL_USERNAME = "email.username"
        const val EMAIL_PASSWORD = "email.password"
        const val EMAIL_FROM = "email.from"
        const val EMAIL_STARTTLS = "email.starttls"
        const val EMAIL_SSL = "email.ssl"
        const val VK_TOKEN = "vk.token"
        const val VK_API_VERSION = "vk.api-version"

        const val PROVIDER_STUB = "stub"
        const val PROVIDER_SMTP = "smtp"

        private const val P_APP_EMAIL_PROVIDER = "app.email.provider"
        private const val P_APP_EMAIL_FROM = "app.email.from"
        private const val DEFAULT_SMTP_PORT = 587
        private const val DEFAULT_API_VERSION = "5.199"
    }
}
