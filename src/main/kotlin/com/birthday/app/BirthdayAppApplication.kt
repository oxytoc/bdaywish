package com.birthday.app

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * Точка входа приложения.
 *
 * Это ЕДИНСТВЕННЫЙ файл с кодом в заглушке: минимальный каркас Spring Boot.
 * Вся бизнес-логика описана в PLAN.md и пишется отдельно по этапам M1–M6.
 *
 * Примечания для реализации (см. PLAN.md):
 *  - @EnableScheduling добавить при реализации крона (этап M4).
 *  - Кастомный SecurityFilterChain (сессии + CSRF) — этап M1.
 */
@SpringBootApplication
class BirthdayAppApplication

fun main(args: Array<String>) {
    runApplication<BirthdayAppApplication>(*args)
}