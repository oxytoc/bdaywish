package com.birthday.app.user.service

/**
 * Отправка писем со ссылками (верификация email, сброс пароля).
 *
 * До M4 (реальный SMTP-провайдер: Unisender Go / DashaMail / Mailopost / Яндекс 360,
 * PLAN §9) реализована заглушка [LoggingEmailSender]. В M4 к диспетчеру уведомлений
 * добавится канал Email + outbox в notification_logs.
 */
interface EmailSender {

    fun sendVerification(email: String, link: String)

    fun sendPasswordReset(email: String, link: String)
}
