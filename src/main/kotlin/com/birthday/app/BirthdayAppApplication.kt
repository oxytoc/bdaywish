package com.birthday.app

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * Точка входа приложения.
 *
 * Это ЕДИНСТВЕННЫЙ файл с кодом в заглушке: минимальный каркас Spring Boot.
 * Вся бизнес-логика пишется отдельно от этого каркаса.
 *
 * Примечания для реализации:
 * - @EnableScheduling добавить при реализации крона.
 * - Кастомный SecurityFilterChain (сессии + CSRF).
 */
@SpringBootApplication
class BirthdayAppApplication

fun main(args: Array<String>) {
    runApplication<BirthdayAppApplication>(*args)
}