import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.0"
    kotlin("plugin.spring") version "2.2.0"
    kotlin("plugin.jpa") version "2.2.0"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.birthday"
version = "0.0.1-SNAPSHOT"

// build-info.properties (META-INF/) для нижнего футера (M10.6): версия сборки берётся
// из PROJECT-версии (единый источник — build.gradle.kts). Задача bootBuildInfo пишёт файл
// в ресурсы main source set и привязана к classes — файл доступен и в тестах.
springBoot {
    buildInfo()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // Web / шаблоны / валидация
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-thymeleaf")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // БД: JPA + Flyway + PostgreSQL
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql") // Flyway 10+ для Postgres
    runtimeOnly("org.postgresql:postgresql")

    // Безопасность (сессии + CSRF) и почта
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-mail")

    // Health-эндпоинт /actuator/health
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // Kotlin + JSON
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    // Тесты
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    // Testcontainers 1.21.4+ совместим с Docker Engine 29 (мин. API 1.40);
    // версия 1.21.2 из BOM Spring Boot шлёт API 1.32 и получает HTTP 400.
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("org.testcontainers:junit-jupiter:1.21.4")
    // Прямые объявления пинят транзитивные артефакты (jdbc/database-commons)
    // на 1.21.4 — иначе BOM Spring Boot опустит их на 1.21.2.
    testImplementation("org.testcontainers:jdbc:1.21.4")
    testImplementation("org.testcontainers:database-commons:1.21.4")
    testImplementation("org.springframework.boot:spring-boot-testcontainers") // @ServiceConnection
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}