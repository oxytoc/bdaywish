package com.birthday.app.user.repository

import com.birthday.app.user.model.User
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Репозиторий учётных записей (PLAN.md §4.1).
 * Минимальный набор finder-методов под M1.2 (регистрация/вход); остальное добавят
 * следующие подпункты плана.
 */
interface UserRepository : JpaRepository<User, Long> {

    fun findByEmail(email: String): User?

    fun existsByEmail(email: String): Boolean
}