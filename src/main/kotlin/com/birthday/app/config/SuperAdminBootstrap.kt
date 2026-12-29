package com.birthday.app.config

import com.birthday.app.common.EmailNormalizer
import com.birthday.app.user.repository.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.stereotype.Component

/**
 * Выдача флага супер-администратора при старте приложения.
 *
 * Если задан `app.superadmin.email` (env `APP_SUPERADMIN_EMAIL`) и учётка с таким email
 * существует — проставляется `users.is_superadmin = true` (идемпотентно: повторный запуск
 * не меняет данные). Если учётки нет — только предупреждение в лог (создайте учётку и
 * перезапустите, либо проставьте флаг вручную в БД); регистрация нового пользователя через
 * env НЕ происходит (флаг не должен создавать учётки).
 *
 * Логинироваться под этой учёткой нужно ПОСЛЕ проставления флага: авторитеты
 * (`ROLE_SUPERADMIN`) загружаются при входе ([SecurityConfig.userDetailsService]) — уже
 * открытой сессии флаг не добавится, нужен повторный вход.
 *
 * Email в логах маскируется (ПДн). Полное удаление флага — только вручную в БД (env
 * проставляет флаг, но не снимает его).
 */
@Component
class SuperAdminBootstrap(
    private val userRepository: UserRepository,
    private val superAdminProperties: SuperAdminProperties,
) : ApplicationRunner {

    private val log = LoggerFactory.getLogger(SuperAdminBootstrap::class.java)

    override fun run(args: ApplicationArguments) {
        apply(superAdminProperties.email)
    }

    /**
     * Проставляет флаг супер-админа учётке [emailRaw] (нормализация: trim + lowercase).
     * Пустой email — no-op; учётка не найдена — предупреждение; флаг уже проставлен — no-op.
     * Выделенный метод — для интеграционных тестов (контекст стартует с пустым env-значением).
     */
    fun apply(emailRaw: String) {
        val email = EmailNormalizer.normalize(emailRaw)
        if (email.isEmpty()) return
        val user = userRepository.findByEmail(email)
        if (user == null) {
            log.warn(
                "app.superadmin.email: учётка {} не найдена — флаг супер-админа НЕ проставлен " +
                    "(создайте учётку и перезапустите приложение либо проставьте users.is_superadmin вручную)",
                maskEmail(email),
            )
            return
        }
        if (user.isSuperadmin) return
        user.isSuperadmin = true
        userRepository.save(user)
        log.info("Проставлен флаг супер-админа проекта: {}", maskEmail(email))
    }

    /** Маскирование email (ПДн в логах): `ivan@example.com` → `i***@example.com`. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return "***"
        return email.substring(0, 1) + "***" + email.substring(at)
    }
}
