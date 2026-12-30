package com.birthday.app.user.service

/**
 * Отправка писем со ссылками (верификация email, сброс пароля).
 *
 * До (реальный SMTP-провайдер: Unisender Go / DashaMail / Mailopost / Яндекс 360) реализована заглушка [LoggingEmailSender]. В к диспетчеру уведомлений
 * добавится канал Email + outbox в notification_logs.
 */
interface EmailSender {

    fun sendVerification(email: String, link: String)

    fun sendPasswordReset(email: String, link: String)

    /**
     * Инвайт коллеги на `/invite/{token}` (claim-flow).
     * Отправляется при добавлении colleague'а админом и при повторной отправке инвайта.
     */
    fun sendMemberInvite(email: String, link: String)
}
