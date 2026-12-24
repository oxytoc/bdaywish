package com.birthday.app

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * M0 smoke-тест: проверяет, что контекст Spring Boot стартует
 * (вместе с Flyway на пустой БД и JPA при ddl-auto: validate).
 *
 * БД — реальный PostgreSQL из Testcontainers (та же image, что в docker-compose.yml);
 * @ServiceConnection публикует connection details контейнера, которые имеют приоритет
 * над spring.datasource.* из application.yml.
 */
@SpringBootTest
@Testcontainers
class BirthdayAppApplicationTests {

    @Test
    fun contextLoads() {
    }

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}