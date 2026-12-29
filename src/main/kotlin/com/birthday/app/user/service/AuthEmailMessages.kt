package com.birthday.app.user.service

/**
 * Темы и интро auth-писем (верификация email / сброс пароля / инвайт коллеги) — единый
 * источник для всех реализаций [EmailSender] (smtp-отправка и заглушки): при переключении
 * провайдера (env или БД-настройки админ-панели) текст и темы писем не расходятся.
 *
 * Ссылка в письме персональна (contains magic-токен) — в логах сырые ссылки не печатаются
 * под prod-профилем (см. [NoOpEmailSender]).
 */
internal object AuthEmailMessages {

    const val VERIFICATION_SUBJECT = "Birthday App — подтверждение email"
    const val PASSWORD_RESET_SUBJECT = "Birthday App — сброс пароля"
    const val MEMBER_INVITE_SUBJECT = "Birthday App — приглашение в команду"

    const val VERIFICATION_INTRO = "Подтвердите адрес вашей электронной почты, перейдя по ссылке:"
    const val PASSWORD_RESET_INTRO = "Для сброса пароля перейдите по ссылке:"
    const val MEMBER_INVITE_INTRO = "Вас приглашают в команду Birthday App. Перейдите по ссылке, чтобы присоединиться:"

    /** Текст письма: интро + персональная ссылка (единый формат для всех sender'ов). */
    fun body(intro: String, link: String): String = "$intro\n\n$link\n"
}
