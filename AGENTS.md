# AGENTS.md

> Инструкции для AI-агентов (opencode и др.), работающих в этом репозитории.
> Прочитай этот файл перед внесением изменений в код.

## Проект

**Birthday App** — мультитенантный веб-сервис учёта дней рождения коллег.

Что делает:
- Админ создаёт команду (workspace) и список коллег с днями рождения и контактами.
- За N дней до ДР именинника спрашивают «что хочешь» (**VK или Email**) со ссылкой на вишлист-форму.
- За неделю до ДР запускается сбор: коллеги переводят деньги ответственному (treasurer), отмечают «Я перевёл», treasurer подтверждает.
- После ДР событие завершается, в следующем году создаётся новое.

## Текущий статус

**M0 (заглушка/каркас):** готовы сборка, Docker, конфиги, структура пакетов, минимальная точка входа.
Бизнес-логика НЕ реализована. Пошаговый план разработки — в **PLAN.md** (этапы M1–M6).
**Не перескакивай этапы** — каждый опирается на предыдущий.

## Технологический стек

- Kotlin 2.2.0 · Java 21 (LTS) · Spring Boot 3.5.3
- PostgreSQL 17 · Flyway (SQL-миграции в `src/main/resources/db/migration/`)
- Spring Security: **серверные сессии + CSRF** (без JWT, без CORS)
- Thymeleaf · HTMX · Tailwind CSS + DaisyUI (через CDN)
- Планировщик: `@Scheduled`
- Инфраструктура: Docker Compose — Caddy (HTTPS) + app + PostgreSQL

## Команды

```bash
./gradlew compileKotlin          # компиляция (БД не нужна)
./gradlew bootRun                # запуск (нужен PostgreSQL)
./gradlew test                   # тесты (нужен Docker-демон; см. заметку ниже)
docker compose up --build        # полный стек (Caddy + app + Postgres)
docker compose up -d postgres    # только БД для локального bootRun
./scripts/generate-dev-certs.sh  # регенерация dev TLS-сертификатов для localhost
```

> ⚠️ Голый `./gradlew` на JDK 26 (Homebrew) падает: Gradle 8.14 не парсит JavaVersion 26.
> Gradle-демон должен использовать JDK 21 (проект авто-ставит Temurin 21 через foojay
> в `~/.gradle/jdks/...`) — запускай с `JAVA_HOME=<путь к JDK21>`.
>
> Тесты (Testcontainers) на **Colima (macOS)** требуют два env-переменных:
> ```bash
> export DOCKER_HOST=unix:///Users/<user>/.colima/default/docker.sock
> export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
> ```
> Для Docker Desktop они не нужны.

## Структура (package-by-feature)

```
com.birthday.app
├── config/       # Security, Web, Scheduler, свойства (@ConfigurationProperties)
├── common/       # исключения, утилиты, генератор токенов, enum'ы
├── user/         # User, регистрация, вход, подтверждение email, согласия
├── tenant/       # Workspace, Membership, invite_code, роли, изоляция
├── colleague/    # WorkspaceMember (коллеги), контакты, каналы, claim-flow
├── birthday/     # BirthdayEvent, циклы, magic_token, вишлист-формы
├── payment/      # Contribution, статусы взносов, подтверждение treasurer'ом
└── notification/ # Диспетчер + каналы Email/VK, NotificationLog (outbox)
```

В каждом пакете по мере реализации: `controller/ service/ repository/ model/ dto/`.
Ресурсы: `templates/` (Thymeleaf), `static/`, `db/migration/` (Flyway).

## Ключевые архитектурные правила (не нарушать)

1. **Мультитенантность и изоляция.** Все данные привязаны к `workspace_id`. Любой запрос к
   сущности проверяет принадлежность к workspace текущего пользователя. Изоляция — на уровне
   репозиториев (обязательный `workspaceId` во всех запросах); **RLS не используем** (конфликт с
   Hibernate и фоновыми @Scheduled) — изоляцию покрывают интеграционные тесты.
2. **Anti-spoiler (оба пути).** (a) Именинник по `magic_token` изолирован от своего события;
   (b) **залогиненный именинник не видит своё активное событие** в дашборде/списках/статусах взносов.
   Проверять на уровне сервисов и шаблонов, а не только в UI.
3. **Auth — сессии + CSRF.** Без JWT. Дефолтный `CookieCsrfTokenRepository`: cookie `XSRF-TOKEN` хранит
   **RAW**-токен, но в заголовке **`X-XSRF-TOKEN`** нужно **маскированное** значение из
   `meta[name="_csrf"]` / hidden `_csrf` (дефолт Security 6.x — `XorCsrfTokenRequestAttributeHandler`,
   BREACH-защита; raw из cookie в заголовке → 403). HTMX-скрипт читает meta (layout/base.html).
   Не `X-CSRF-TOKEN` — иначе 403.
4. **magic_token** — криптостойкий случайный (≥128 бит), уникальный, только для вишлист-формы;
   **обязательный TTL** (`magic_token_expires_at`) + rate-limit на `/wish/{token}`.
5. **Идемпотентность уведомлений.** Ключ `notification_logs`: `(event_id, member_id, type, remind_no)`
   (с `remind_no`, иначе ломались бы повторные напоминания). Outbox: PENDING в той же транзакции →
   sender с ретраями. Event создаётся один на `(member, year)`.

## Безопасность

- **Никогда не коммитить** `.env`, сертификаты/ключи (`certs/*.pem`, `certs/*.key`) — они в `.gitignore`.
- Валидировать все входные данные на бэкенде (`jakarta.validation`), не доверять фронту.
- Пароли — **BCrypt** (`BCryptPasswordEncoder`), никогда в открытом виде.
- 152-ФЗ (ПДн): согласие при регистрации (`consent_given_at`); **основание обработки ПДн коллег**
  (claim-flow с согласием); удаление команды и всех данных по запросу; **РФ-хостинг** (локализация ПДн).
- Секреты (токены VK, SMTP) — только через переменные окружения; при хранении в БД шифровать.

## Разработка

- Следовать этапам **M1 → M6** из PLAN.md (§5) с чек-листами задач.
- Схема БД — PLAN.md §4 (таблицы, поля, миграции V1…V7 + `auth_tokens`).
- Сценарии — §6, безопасность — §7, интеграции VK/Email — §8–9.
- Все решения зафиксированы в §13 PLAN.md (версия 3): claim-flow, статусная модель, payment_token,
  BCrypt, отказ от RLS, per-workspace TZ, общее сообщество VK, провайдеры email, audit взносов,
  удаление/бэкапы. Можно стартовать M1 без дополнительных согласований.

## Соглашения

- Стиль кода Kotlin: official.
- DTO для внешних интерфейсов; не «свечать» JPA-сущности наружу.
- Тесты: unit для сервисов, интеграционные с Testcontainers (реальный PostgreSQL).
- Коммиты — атомарные, по задачам этапов.