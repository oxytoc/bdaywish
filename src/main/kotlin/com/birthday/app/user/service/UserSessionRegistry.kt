package com.birthday.app.user.service

import jakarta.servlet.http.HttpSession
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.security.web.session.HttpSessionDestroyedEvent
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap

/**
 * Реестр живых пользовательских сессий (PLAN.md §5 M6: «Инвалидация живых сессий после
 * смены/сброса пароля»). In-memory `userId → сессии`: регистрация —
 * [com.birthday.app.config.UserSessionTrackingFilter] на аутентифицированных запросах;
 * инвалидация — [PasswordResetService.resetPassword] (сброс пароля),
 * [com.birthday.app.user.service.UserService.deleteAccount] (удаление аккаунта),
 * [com.birthday.app.user.service.UserService.changeEmail] (все сессии — email является
 * идентичностью логина) и [com.birthday.app.user.service.UserService.changePassword]
 * (все сессии КРОМЕ текущей — [invalidateAllForUserExcept]).
 *
 * **Почему in-memory (решение M6, PLAN.md §5 M6 — «spring-session-jdbc или осознанный отказ»):**
 * persistence-сессии (spring-session-jdbc) НЕ вводятся — приложение single-node (см.
 * [com.birthday.app.config.SchedulerConfig]: cron/sender под advisory-локами), а цель пункта
 * закрыта точечно: сброс пароля гасит сессии ДАННОГО пользователя, не требуя общей БД-сессии.
 * При переходе на несколько нод реестр заменяется на spring-session-jdbc +
 * `FindByIdentityRepository`-инвалидацию (отмечено в PLAN.md).
 *
 * **Очистка:** сессия, уничтоженная по любой причине (logout/истечение/invalidate), удаляется
 * из реестра по [HttpSessionDestroyedEvent] (публикует
 * [org.springframework.security.web.session.HttpSessionEventPublisher], бин в
 * [com.birthday.app.config.UserSessionConfig]); [invalidateAllForUser] дополнительно
 * пропускает уже невалидные сессии (защита от гонки «истекла между выбором и инвалидацией»).
 *
 * **Thread-safety (MINOR-2 ревью M6a):** сеты — `ConcurrentHashMap.newKeySet()`; параллельные
 * запросы одного пользователя не теряют записи сессии ([invalidateAllForUser] при сбросе
 * пароля гасит ВСЕ живые сессии). Когда сет опустеет — ключ карты удаляется ([onSessionDestroyed]
 * через атомарный `computeIfPresent`), утечки ключей нет.
 */
@Service
class UserSessionRegistry {

    private val log = LoggerFactory.getLogger(UserSessionRegistry::class.java)

    /** userId → живые сессии пользователя (регистрация — UserSessionTrackingFilter). */
    private val sessionsByUser = ConcurrentHashMap<Long, MutableSet<HttpSession>>()

    /** Число отслеживаемых пользователей (тесты/диагностика: утечки ключей — размер ≤ числа пользователей). */
    internal val trackedUserCount: Int get() = sessionsByUser.size

    /** Регистрирует сессию пользователя (идемпотентна: повторный вызов — тот же экземпляр в сете). */
    fun register(userId: Long, session: HttpSession) {
        sessionsByUser.computeIfAbsent(userId) { ConcurrentHashMap.newKeySet() }.add(session)
    }

    /**
     * Инвалидирует ВСЕ живые сессии пользователя (сброс пароля / удаление аккаунта — M6).
     * Пользователь должен войти заново. Ошибки инвалидации отдельной сессии (уже уничтожена/
     * истекла) — не фатальны: пропускаем, логируем.
     */
    fun invalidateAllForUser(userId: Long) {
        val sessions = sessionsByUser.remove(userId) ?: return
        for (session in sessions) {
            try {
                session.invalidate()
            } catch (e: IllegalStateException) {
                // Сессия уже уничтожена/истекла (MockHttpSession бросает; Tomcat идемпотентен) —
                // не ошибка (гонка с logout/истечением).
            } catch (e: Exception) {
                log.warn(
                    "UserSessionRegistry: не удалось инвалидировать сессию пользователя {}: {}",
                    userId, e.message,
                )
            }
        }
    }

    /**
     * Инвалидирует все живые сессии пользователя КРОМЕ [keep] (смена пароля — M10.2:
     * пользователь, сменивший пароль, остаётся в системе, остальные сессии гасятся).
     * Сравнение по [HttpSession.getId] — id сессии стабилен, в отличие от фасада запроса.
     * Если [keep] в реестре не окажется (гонка/истечение) — погасятся все сессии,
     * включая текущую (безопасное направление: лишний повторный вход вместо живых сессий).
     * Ошибки инвалидации отдельной сессии не фатальны — пропускаем, логируем (как в
     * [invalidateAllForUser]).
     */
    fun invalidateAllForUserExcept(userId: Long, keep: HttpSession) {
        val sessions = sessionsByUser[userId] ?: return
        val iterator = sessions.iterator()
        while (iterator.hasNext()) {
            val session = iterator.next()
            if (session.id == keep.id) continue
            iterator.remove()
            try {
                session.invalidate()
            } catch (e: IllegalStateException) {
                // Сессия уже уничтожена/истекла (MockHttpSession бросает; Tomcat идемпотентен) —
                // не ошибка (гонка с logout/истечением).
            } catch (e: Exception) {
                log.warn(
                    "UserSessionRegistry: не удалось инвалидировать сессию пользователя {}: {}",
                    userId, e.message,
                )
            }
        }
    }

    /**
     * Удаляет сессию из реестра при её уничтожении (logout/истечение/invalidate) —
     * публикация через [org.springframework.security.web.session.HttpSessionEventPublisher].
     * В MockMvc-тестах ([org.springframework.mock.web.MockHttpSession]) события контейнера
     * не публикуются — реестр чистится напрямую в [invalidateAllForUser].
     *
     * Опустевший сет удаляет ключ карты (без утечек ключей, MINOR-2 ревью M6a): атомарный
     * `computeIfPresent` выполняет remove + проверку isEmpty + удаление ключа в одной секции,
     * поэтому параллельный [register] (computeIfAbsent) не «оживит» удалённый ключ.
     */
    @EventListener
    fun onSessionDestroyed(event: HttpSessionDestroyedEvent) {
        val session = event.session
        sessionsByUser.keys.forEach { userId ->
            sessionsByUser.computeIfPresent(userId) { _, set ->
                set.remove(session)
                if (set.isEmpty()) null else set
            }
        }
    }
}
