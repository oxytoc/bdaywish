import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.bundling.Compression

plugins {
    kotlin("jvm") version "2.2.0"
    kotlin("plugin.spring") version "2.2.0"
    kotlin("plugin.jpa") version "2.2.0"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.birthday"
version = "0.0.1-SNAPSHOT"

// build-info.properties (META-INF/) для нижнего футера: версия сборки берётся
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

// ============================================================
// Дистрибутив для развёртывания (облако / локальный сервер).
//
// bootJar сам по себе НЕ содержит скрипты запуска (scripts/run.sh, backup.sh,
// jdk.sh), docker-файлы и compose-конфигурацию — на сервере без репозитория
// их нечем запускать. Задача `dist` (make dist) собирает один архив
// build/distribution/bdaywish-dist-<версия>.tgz со всем необходимым:
//   * build/libs/*.jar        — готовый bootJar (запуск jar'ом на хосте:
//                               scripts/run.sh prod --host);
//   * scripts/ docker/ src/ gradle/ gradlew* build-файлы
//                              — полный стек в Docker на сервере
//                               (scripts/run.sh prod: образ собирается внутри);
//   * docker-compose.yml Makefile .env.example README.md AGENTS.md.
// Exec-биты scripts/* и gradlew проставляются явно (Tar по умолчанию их не
// сохраняет — на сервере скрипты должны запускаться напрямую).
// ============================================================
val dist by tasks.registering(Tar::class) {
    group = "distribution"
    description = "Деплой-архив: bootJar + scripts/ + docker/ + compose/конфиги (cloud/server)"
    dependsOn("bootJar")
    archiveBaseName.set("bdaywish-dist")
    archiveVersion.set(project.version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("distribution"))
    // Gradle 9: compression — свойство значением (не Property)
    compression = Compression.GZIP
    into("bdaywish-${project.version}") {
        // Готовый bootJar — для запуска jar'ом на хосте без пересборки
        from(tasks.named("bootJar")) { into("build/libs") }
        // Исполняемые файлы — явно проставляем exec-бит (Tar по умолчанию его
        // не сохраняет: на сервере run.sh/backup.sh должны запускаться напрямую)
        from(layout.projectDirectory) {
            include("scripts/**", "gradlew")
            filePermissions { unix("rwxr-xr-x") }
        }
        // Всё остальное — для docker-стека на сервере и хостовых скриптов
        from(layout.projectDirectory) {
            include(
                "docker/**",
                "src/**",
                "gradle/**",
                "gradlew.bat",
                "build.gradle.kts",
                "settings.gradle.kts",
                "gradle.properties",
                "docker-compose.yml",
                "Makefile",
                ".env.example",
                "README.md",
                "AGENTS.md",
            )
        }
    }
}

// ============================================================
// Деплой-бандл ГОТОВОГО образа (CI/CD: .github/workflows/release.yml).
//
// В отличие от `dist` (исходники + bootJar — пересборка на сервере), сюда
// входит ТОЛЬКО то, что нужно для запуска готового образа из GHCR БЕЗ
// пересборки из исходников:
//   * docker-compose.yml + .env.example + Makefile — конфигурация стека;
//   * docker/ КРОМЕ docker/Dockerfile — Caddyfile'ы и Dockerfile.backup
//     (sidecar бэкапов собирается на месте; app-образ приезжает из GHCR);
//   * scripts/ (run.sh, backup.sh, jdk.sh, ...) — с exec-битами.
// src/, gradle/, build/libs/*.jar НЕ входят. Архив
// build/distribution/bdaywish-deploy-<версия>.tar.gz публикуется CI как
// asset GitHub Release и скачивается на сервер (`gh release download`).
// ============================================================
val releaseBundle by tasks.registering(Tar::class) {
    group = "distribution"
    description = "Деплой-бандл готового образа GHCR: compose + scripts + docker-конфиги (без src/jar)"
    archiveBaseName.set("bdaywish-deploy")
    archiveVersion.set(project.version.toString())
    destinationDirectory.set(layout.buildDirectory.dir("distribution"))
    // Gradle 9: compression — свойство значением (не Property)
    compression = Compression.GZIP
    // Явное расширение (дефолт GZIP-архива — .tgz; релиз-артефакт — .tar.gz)
    archiveExtension.set("tar.gz")
    into("bdaywish-deploy-${project.version}") {
        // Скрипты — с exec-битами (Tar по умолчанию их не сохраняет)
        from(layout.projectDirectory) {
            include("scripts/**")
            filePermissions { unix("rwxr-xr-x") }
        }
        // docker-конфигурация, КРОМЕ app-Dockerfile (образ не пересобираем)
        from(layout.projectDirectory) {
            include("docker/**")
            exclude("docker/Dockerfile")
        }
        // Конфигурация стека и справка
        from(layout.projectDirectory) {
            include(
                "docker-compose.yml",
                ".env.example",
                "Makefile",
            )
        }
    }
}