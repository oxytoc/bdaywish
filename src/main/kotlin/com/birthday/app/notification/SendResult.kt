package com.birthday.app.notification

/**
 * Результат отправки уведомления через канал ([NotificationChannel]).
 *
 * Успех ([Success]) → sender помечает запись SENT (+`sent_at`). Ошибка ([Error] с сообщением) →
 * sender ретраит с backoff (attempts++), а при исчерпании max-attempts на VK-канале выполняет
 * fallback-переписывание на Email (§8). Сообщение ошибки попадает в `error_message` (аудит).
 */
sealed interface SendResult {
    /** Доставка успешна. [detail] — произвольная заметка (напр. id сообщения VK) для логов. */
    data class Success(val detail: String? = null) : SendResult

    /** Доставка не удалась; [message] — причина (пишется в `error_message`). */
    data class Error(val message: String) : SendResult
}
