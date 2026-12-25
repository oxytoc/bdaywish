package com.birthday.app.notification.vk

import com.birthday.app.notification.SendResult
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Conditional
import org.springframework.stereotype.Component

/**
 * Dev-заглушка VK-отправки (пустой `vk.community-token` — PLAN.md §5 M4, §8): НЕ шлёт реально,
 * а логирует факт отправки. Активна через [VkTokenAbsentCondition] (взаимное исключение с
 * [RealVkApi]).
 *
 * **Тело сообщения НЕ логируется** — в нём содержит ссылка вишлист-формы с `magic_token`
 * (правило 4 AGENTS.md / PLAN §7): логируются только `vkUserId` и факт заглушки. Это безопасно
 * в любом профиле (полные токены не утекают в логи ни при dev, ни при prod).
 */
@Component
@Conditional(VkTokenAbsentCondition::class)
class StubVkApi : VkApi {

    private val log = LoggerFactory.getLogger(StubVkApi::class.java)

    override fun send(vkUserId: Long, message: String): SendResult {
        log.info("VK (stub): сообщение user_id={} НЕ отправлено (заглушка; реальная отправка — при заданном vk.community-token)", vkUserId)
        return SendResult.Success("stub")
    }
}
