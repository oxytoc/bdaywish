package com.birthday.app.notification.vk

import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * Условие включения бина при НЕПУСТОМ `vk.community-token` (для [RealVkApi]).
 *
 * Реализовано явным [Condition], а не `@ConditionalOnExpression`: SpEL-выражение с `${...}`
 * внутри строкового литерала надёжно не резолвится, а `@ConditionalOnProperty` матчит и пустое
 * значение (токен "" дал бы ложный успех). Читаем свойство из [ConditionContext.environment]
 * и проверяем непустоту — однозначно и без сюрпризов.
 */
class VkTokenPresentCondition : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
        context.environment.getProperty("vk.community-token", "").isNotBlank()
}

/**
 * Условие включения бина при ПУСТОМ/отсутствующем `vk.community-token` (для [StubVkApi]) —
 * инверсия [VkTokenPresentCondition]; две реализации [VkApi] взаимно исключаются.
 */
class VkTokenAbsentCondition : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
        context.environment.getProperty("vk.community-token", "").isBlank()
}
