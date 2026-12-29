package com.birthday.app.admin.dto

/**
 * Эффективные (применимые к отправке) настройки email: значение из БД (`app_settings`)
 * перекрывает env (`app.email.*` / `spring.mail.*`), если оно задано; иначе берётся env.
 * См. [com.birthday.app.admin.service.IntegrationSettingsService.email].
 *
 * [password] — секрет: используется только для соединения с SMTP, в HTML/модели/логах
 * не рендерится и не логируется.
 */
data class EffectiveEmailSettings(

    /** Провайдер доставки: `stub` (заглушка) или `smtp` (реальная отправка). */
    val provider: String,

    /** SMTP-хост (env `spring.mail.host` / env `MAIL_HOST`). */
    val host: String,

    /** SMTP-порт (env `spring.mail.port` / env `MAIL_PORT`), дефолт 587. */
    val port: Int,

    /** Логин SMTP (env `spring.mail.username` / env `MAIL_USERNAME`). */
    val username: String,

    /** Пароль SMTP (env `spring.mail.password` / env `MAIL_PASSWORD`) — секрет, write-only. */
    val password: String,

    /** Адрес отправителя (DB / env `app.email.from` / env `MAIL_FROM`); пусто → username. */
    val from: String,

    /** STARTTLS (явная настройка БД; иначе env `spring.mail.properties.mail.smtp.starttls.enable`). */
    val starttls: Boolean,

    /** Implicit SSL при подключении (явная настройка БД; иначе env `...smtp.ssl.enable`). */
    val ssl: Boolean,
) {

    /**
     * Отпечаток конфигурации соединения — ключ кэша [com.birthday.app.notification.delivery.SmtpTransport]
     * (смена любого параметра строит новый JavaMailSender). Секреты в отпечаток не хэшируются
     * отдельно — значение и так живёт в памяти процесса (расшифрованные настройки).
     */
    fun connectionFingerprint(): String =
        "smtp|$host|$port|$username|$password|starttls=$starttls|ssl=$ssl"
}
