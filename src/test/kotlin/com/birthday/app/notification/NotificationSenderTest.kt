package com.birthday.app.notification

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/**
 * Юнит-тест backoff-последовательности sender'а outbox'а (PLAN.md §4.6, §5 M4): 1м/5м/15м/60м/240м,
 * с cap на последней (для попыток за пределами последовательности). Чистая функция
 * [NotificationSender.backoffFor] — без Spring-контекста и БД.
 */
class NotificationSenderTest {

    @Test
    fun `backoff — 1м, 5м, 15м, 60м, 240м по номеру попытки`() {
        assertThat(NotificationSender.backoffFor(1)).isEqualTo(Duration.ofMinutes(1))
        assertThat(NotificationSender.backoffFor(2)).isEqualTo(Duration.ofMinutes(5))
        assertThat(NotificationSender.backoffFor(3)).isEqualTo(Duration.ofMinutes(15))
        assertThat(NotificationSender.backoffFor(4)).isEqualTo(Duration.ofMinutes(60))
        assertThat(NotificationSender.backoffFor(5)).isEqualTo(Duration.ofMinutes(240))
    }

    @Test
    fun `backoff — за пределами последовательности cap на последней (240м)`() {
        assertThat(NotificationSender.backoffFor(6)).isEqualTo(Duration.ofMinutes(240))
        assertThat(NotificationSender.backoffFor(100)).isEqualTo(Duration.ofMinutes(240))
    }
}
