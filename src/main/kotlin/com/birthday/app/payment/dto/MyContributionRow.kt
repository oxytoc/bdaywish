package com.birthday.app.payment.dto

import com.birthday.app.payment.model.PaymentStatus
import java.time.LocalDate

/**
 * Строка «Мои взносы» плательщика — блок дашборда (взносы по ВСЕМ
 * командам пользователя, событие не COMPLETED) и карточка «Ваш взнос» на детали события.
 * View-DTO: JPA-сущность [com.birthday.app.payment.model.Contribution] в шаблон не «свечается»
 * (соглашение AGENTS.md: DTO для внешних интерфейсов).
 *
 * **Anti-spoiler:** плательщик никогда не именинник — взносы создаются для всех КРОМЕ
 * именинника ([com.birthday.app.payment.service.PaymentService.createContributionsForEvent]),
 * поэтому блок структурно не раскрывает своё активное событие имениннику; wish-текст события
 * НЕ включается (только имя именинника и дату — их плательщик знает из FUNDRAISING_START-письма).
 *
 * [paymentToken] допустим в модели ТОЛЬКО самого плательщика (дашборд / карточка «Ваш взнос»);
 * ссылка `/pay/{token}` рендерится лишь при [canMarkSent] — после SENT/CONFIRMED токен
 * одноразовый, статус показывается без действия. inviteToken/magicToken сюда не
 * попадают никогда.
 *
 * Строится [com.birthday.app.payment.service.PaymentService.listMyContributions] (дашборд) и
 * [com.birthday.app.payment.service.PaymentService.getMyEventContribution] (деталь события).
 */
data class MyContributionRow(
    val contributionId: Long,
    val workspaceId: Long,
    val eventId: Long,
    /** Имя именинника для контекста «чей ДР»; wish-текст НЕ включается (anti-spoiler). */
    val birthdayMemberName: String,
    val eventDate: LocalDate,
    /** Сумма взноса (₽) — актуальная (могла быть изменена менеджером). */
    val amount: Int,
    val status: PaymentStatus,
    /** Персональный токен `/pay/{token}` — только для самого плательщика. */
    val paymentToken: String,
    /** true — только PENDING: кнопка «Отметить перевод» (одноразовость токена). */
    val canMarkSent: Boolean,
)