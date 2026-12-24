plugins {
    // Автоматическая загрузка JDK 21 (toolchain), если его нет на машине
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "birthday-app"