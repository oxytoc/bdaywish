package com.birthday.app.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * Интеграционные тесты PostgreSQL advisory-локов ([PgAdvisoryLock], PLAN.md §5 M6):
 * захват/освобождение, пропуск при занятом локе (другая JDBC-сессия — «другой инстанс»),
 * освобождение после исключения в блоке.
 *
 * Ключ — тестовый ([TEST_KEY]), не пересекается с боевыми CRON_LOCK_KEY/SENDER_LOCK_KEY.
 * Блок, выполняющийся под локом, берёт ВТОРОЕ соединение пула (вложенный withTryLock) —
 * именно так проверяется «занятость» лога другой сессией.
 */
@SpringBootTest
@Testcontainers
class AdvisoryLockTest {

    @Autowired private lateinit var advisoryLock: PgAdvisoryLock

    @Test
    fun `withTryLock — выполняет блок, результат возвращается, лок освобождается`() {
        var executed = false
        val result = advisoryLock.withTryLock(TEST_KEY) {
            executed = true
            "ok"
        }
        assertThat(executed).isTrue()
        assertThat(result).isEqualTo("ok")

        // Лок освобождён после выхода — повторный захват проходит
        assertThat(advisoryLock.withTryLock(TEST_KEY) { "again" }).isEqualTo("again")
    }

    @Test
    fun `занятый лок — вложенный захват ДРУГОЙ сессией пропускается (null, блок не выполнен)`() {
        var innerExecuted = false
        val outerResult = advisoryLock.withTryLock(TEST_KEY) {
            // Внешний блок удерживает лок на своём соединении; вложенный withTryLock
            // берёт другое соединение пула → pg_try_advisory_lock=false → null.
            val inner = advisoryLock.withTryLock(TEST_KEY) {
                innerExecuted = true
                "inner"
            }
            assertThat(inner).isNull() // лок занят — второй захват отклонён
            "outer"
        }
        assertThat(innerExecuted).isFalse()
        assertThat(outerResult).isEqualTo("outer")

        // После освобождения внешнего лока лок снова доступен
        assertThat(advisoryLock.withTryLock(TEST_KEY) { "after" }).isEqualTo("after")
    }

    @Test
    fun `исключение в блоке — лок всё равно освобождается`() {
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException::class.java) {
            advisoryLock.withTryLock(TEST_KEY) { throw RuntimeException("boom") }
        }
        // finally-освобождение сработало — следующий захват проходит
        assertThat(advisoryLock.withTryLock(TEST_KEY) { "after-exception" }).isEqualTo("after-exception")
    }

    companion object {
        /** Тестовый ключ (не пересекается с боевыми CRON_LOCK_KEY=815401 / SENDER_LOCK_KEY=815402). */
        const val TEST_KEY = 999001L

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}