plugins {
    // Автоматическая загрузка JDK 21 (toolchain + Gradle-демон), если его нет на машине.
    // 1.0.0 — совместимость с Gradle 9 (0.8.0 падает на удалённом JvmVendorSpec.IBM_SEMERU).
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "birthday-app"