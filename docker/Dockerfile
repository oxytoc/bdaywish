# ---- Сборка ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app

# Сначала файлы сборки — для кэширования слоёв зависимостей
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle ./gradle
RUN ./gradlew dependencies --no-daemon || true

# Затем исходники и сборка bootJar
COPY src ./src
RUN ./gradlew bootJar --no-daemon

# ---- Рантайм ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]