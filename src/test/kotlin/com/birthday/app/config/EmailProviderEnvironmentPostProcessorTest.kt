package com.birthday.app.config

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.core.env.StandardEnvironment

/**
 * Unit-тесты [EmailProviderEnvironmentPostProcessor]: валидация `app.email.provider`
 * ДО создания бинов (см. KDoc — защита от опечатки типа 'smpt', которая роняла контекст
 * загадочным «No qualifying bean of type NotificationDelivery»).
 */
class EmailProviderEnvironmentPostProcessorTest {

    private val processor = EmailProviderEnvironmentPostProcessor()

    @Test
    fun `валидный provider строчными — без изменений, лишних property sources не добавляет`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(mapSource("test", mapOf("app.email.provider" to "smtp")))

        processor.postProcessEnvironment(env, null)

        assertThat(env.getProperty("app.email.provider")).isEqualTo("smtp")
        assertThat(sourceNames(env)).doesNotContain("emailProviderNormalized")
    }

    @Test
    fun `provider в верхнем регистре — нормализуется в нижний с наивысшим приоритетом`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(mapSource("test", mapOf("app.email.provider" to "SMTP")))

        processor.postProcessEnvironment(env, null)

        // Условие @ConditionalOnProperty(havingValue="smtp") видит нормализованное значение
        assertThat(env.getProperty("app.email.provider")).isEqualTo("smtp")
        assertThat(env.propertySources.first().name).isEqualTo("emailProviderNormalized")
    }

    @Test
    fun `Stub с заглавной буквы — валиден, нормализуется`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(mapSource("test", mapOf("app.email.provider" to "Stub")))

        processor.postProcessEnvironment(env, null)

        assertThat(env.getProperty("app.email.provider")).isEqualTo("stub")
    }

    @Test
    fun `опечатка smpt — fail-fast с внятным сообщением (до создания бинов)`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(mapSource("test", mapOf("app.email.provider" to "smpt")))

        assertThatThrownBy { processor.postProcessEnvironment(env, null) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("smpt")
            .hasMessageContaining("stub")
            .hasMessageContaining("smtp")
    }

    @Test
    fun `произвольное мусорное значение — fail-fast`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(mapSource("test", mapOf("app.email.provider" to "true")))

        assertThatThrownBy { processor.postProcessEnvironment(env, null) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `пропущенное значение — дефолт stub, без изменений и без лишних sources`() {
        val env = StandardEnvironment()

        processor.postProcessEnvironment(env, null)

        assertThat(env.getProperty("app.email.provider", "stub")).isEqualTo("stub")
        assertThat(sourceNames(env)).doesNotContain("emailProviderNormalized")
    }

    private fun mapSource(name: String, map: Map<String, Any>) =
        org.springframework.core.env.MapPropertySource(name, map)

    private fun sourceNames(env: StandardEnvironment): List<String> =
        env.propertySources.map { it.name }
}