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
# База: eclipse-temurin:21-jre (Ubuntu). curl УЖЕ присутствует в базовом образе
# (эмпирически проверено: /usr/bin/curl в temurin:21-jre из коробки) — healthcheck
# в compose (CMD-SHELL curl -fsS /actuator/health) работает без доустановки,
# отдельный apt-слой не нужен (минус ~10 МБ и минута сборки).
FROM eclipse-temurin:21-jre

# Непивилегированный пользователь (без root): минимум прав для процесса приложения.
RUN groupadd --system app \
    && useradd --system --gid app --home /app --shell /usr/sbin/nologin app

WORKDIR /app
COPY --from=build --chown=app:app /app/build/libs/*.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
