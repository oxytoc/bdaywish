package com.birthday.app.user

import com.birthday.app.user.service.UserSessionRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.web.session.HttpSessionDestroyedEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit-тесты thread-safety [UserSessionRegistry] (MINOR-2 ревью M6a — не-thread-safe сеты):
 * - параллельная регистрация сессий одного пользователя НЕ теряет записи
 *   (`ConcurrentHashMap.newKeySet()` вместо `mutableSetOf()`) — [UserSessionRegistry.invalidateAllForUser]
 *   гасит ВСЕ живые сессии;
 * - опустевший сет удаляет ключ карты (без утечек ключей: `trackedUserCount` ≤ числа пользователей);
 * - конкурентный smoke: добавление/удаление из разных потоков, затем полная инвалидация —
 *   все сессии, которые точно были в реестре, гасятся.
 *
 * Чистый unit (без Spring-контекста/БД): реестр — обычный класс, сессии — [MockHttpSession].
 */
class UserSessionRegistryTest {

    @Test
    fun `параллельная регистрация — ни одна сессия не потеряна, invalidateAllForUser гасит все`() {
        val registry = UserSessionRegistry()
        val userId = 42L
        val threadCount = 8
        val perThread = 100
        val sessions = (1..threadCount * perThread).map { MockHttpSession() }
        val executor = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)
        repeat(threadCount) { t ->
            executor.submit {
                try {
                    start.await()
                    sessions.subList(t * perThread, (t + 1) * perThread).forEach { registry.register(userId, it) }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertThat(done.await(15, TimeUnit.SECONDS)).isTrue()
        executor.shutdown()
        assertThat(failure.get()).isNull()

        registry.invalidateAllForUser(userId)

        // Ни одна из 800 сессий не потеряна — каждая инвалидирована (старый mutableSetOf мог потерять записи)
        sessions.forEach { assertThat(it.isInvalid).isTrue() }
        // Инвалидация удалила ключ пользователя (remove) — утечки ключей нет
        assertThat(registry.trackedUserCount).isEqualTo(0)
    }

    @Test
    fun `onSessionDestroyed — опустевший сет удаляет ключ, другие пользователи не затрагнуты`() {
        val registry = UserSessionRegistry()
        val user1 = 1L
        val user2 = 2L
        val user1Sessions = (1..10).map { MockHttpSession() }
        val user2Session = MockHttpSession()
        user1Sessions.forEach { registry.register(user1, it) }
        registry.register(user2, user2Session)
        assertThat(registry.trackedUserCount).isEqualTo(2)

        // Все сессии user1 «уничтожены» контейнером (logout/истечение)
        user1Sessions.forEach { registry.onSessionDestroyed(destroyEvent(it)) }

        // Ключ user1 удалён (сет опустел — без утечек ключей); user2 не затронут
        assertThat(registry.trackedUserCount).isEqualTo(1)
        assertThat(user2Session.isInvalid).isFalse()

        // Повторная регистрация user1 работает; инвалидация гасит только его сессии
        val newUser1Session = MockHttpSession()
        registry.register(user1, newUser1Session)
        registry.invalidateAllForUser(user1)
        assertThat(newUser1Session.isInvalid).isTrue()
        assertThat(user2Session.isInvalid).isFalse()
        assertThat(registry.trackedUserCount).isEqualTo(1) // остался только user2
    }

    @Test
    fun `конкурентный smoke — добавление и удаление из разных потоков, затем полная инвалидация`() {
        val registry = UserSessionRegistry()
        val userId = 7L
        val threadCount = 6
        val iterations = 50
        val registered = CopyOnWriteArrayList<MockHttpSession>()
        val destroyed = ConcurrentHashMap.newKeySet<MockHttpSession>()
        val executor = Executors.newFixedThreadPool(threadCount)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val failure = AtomicReference<Throwable?>(null)
        repeat(threadCount) { t ->
            executor.submit {
                try {
                    start.await()
                    repeat(iterations) { i ->
                        val session = MockHttpSession()
                        registry.register(userId, session)
                        registered.add(session)
                        // «Уничтожаем» сессию из других итераций (destroy до её регистрации — no-op,
                        // сессия останется живой; destroy после — удалит из реестра)
                        val victim = registered.getOrNull((i * 7 + t * 13) % registered.size)
                        if (victim != null && destroyed.add(victim)) {
                            registry.onSessionDestroyed(destroyEvent(victim))
                        }
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertThat(done.await(20, TimeUnit.SECONDS)).isTrue()
        executor.shutdown()
        assertThat(failure.get()).isNull()

        // Сессии, для которых destroy НЕ вызывался ни одним потоком, точно находятся в реестре
        // (register вернул управление, remove по ним не выполнялся) → инвалидация обязана погасить их.
        val liveSessions = registered.filter { it !in destroyed }
        assertThat(liveSessions).isNotEmpty()

        registry.invalidateAllForUser(userId)

        liveSessions.forEach { assertThat(it.isInvalid).isTrue() }
        // Все ключи удалены — утечки ключей нет
        assertThat(registry.trackedUserCount).isEqualTo(0)
    }

    private fun destroyEvent(session: MockHttpSession): HttpSessionDestroyedEvent =
        HttpSessionDestroyedEvent(session)
}
