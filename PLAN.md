# PLAN.md — Birthday App: план разработки

> Документ-план для написания кода. В репозитории сейчас только заглушка (M0):
> сборка, конфиги, Docker, структура пакетов и минимальная точка входа.
> Вся бизнес-логика пишется вручную по этапам M1–M6 ниже.

---

## 0. Что уже готово (M0 — каркас)

- `build.gradle.kts` / `settings.gradle.kts` — Kotlin 2.2.0, Spring Boot 3.5.3, Java 21 (toolchain + авто-загрузка JDK через foojay), Gradle wrapper 8.14.
- `docker-compose.yml` — три контейнера: **Caddy** (HTTPS, порты 80/443) + **app** (внутренний HTTP :8080) + **PostgreSQL** (только внутренняя сеть).
- `docker/Caddyfile` — reverse_proxy на `app:8080`, security-заголовки, авто-TLS (локально `localhost`, в проде домен через `$DOMAIN`).
- `docker/Dockerfile` — multi-stage сборка (temurin JDK → JRE).
- `application.yml` — datasource/Flyway/JPA/Mail/сессии (`forward-headers-strategy: native`, Secure+HttpOnly куки).
- Структура пакетов (package-by-feature) — каталоги заведены, пока пустые.
- `BirthdayAppApplication.kt` — минимальная точка входа (единственный .kt-файл).

**Цель M0 → M1:** убедиться, что проект компилируется и стартовал (с поднятым Postgres).

---

## 1. Продукт и цели

Мультитенантный сервис учёта дней рождения коллег:

- Админ создаёт **workspace** (команду) и список **members** (колег с ДР, контактами и каналами связи).
- За `ask_wish_days_before` (по умолч. 21) имениннику отправляется вопрос «что хочешь» (VK / Email / Webhook) со ссылкой на вишлист-форму по `magic_token` (без логина).
- За `start_fundraising_days_before` (по умолч. 7) запускается сбор: создаются `contributions` для всех, кроме именинника; всем уходит памятка с реквизитами ответственного.
- Коллеги жмут «Я перевёл» (HTMX), ответственный за сбор подтверждает → статус `CONFIRMED`.
- После ДР событие завершается (`COMPLETED`) и в следующем году создаётся заново.

Ключевые свойства: полная изоляция данных по `workspace_id`, **anti-spoiler** (именинник не видит сбор на себя), сбор средств через ручного ответственного (treasurer) с реквизитами, соответствие 152-ФЗ.

---

## 2. Технологический стек (подтверждён)

| Слой | Технологии |
|---|---|
| Язык / рантайм | Kotlin 2.2.0, Java 21 (LTS) |
| Фреймворк | Spring Boot 3.5.3 (Web, Data JPA, Security, Mail, Validation, Thymeleaf, Actuator) |
| БД | PostgreSQL 17 + Flyway (SQL-миграции) |
| Авторизация | Серверные сессии + встроенный CSRF Spring Security (без JWT/CORS) |
| Фронтенд | Thymeleaf + HTMX + Tailwind CSS + DaisyUI (через CDN) |
| Планировщик | `@Scheduled` (ежедневная проверка ДР) |
| Интеграции | Email (SMTP), VK (Bot/Community API), Webhook (опц.) |
| Инфраструктура | Docker Compose: Caddy + app + PostgreSQL |

---

## 3. Структура проекта (package-by-feature)

```
com.birthday.app
├── BirthdayAppApplication.kt   # точка входа (готово)
├── config/        # SecurityConfig, WebConfig, ThymeleafConfig, SchedulerConfig, свойства (@ConfigurationProperties)
├── common/        # исключения, утилиты, базовые DTO, генератор токенов, enum'ы
├── user/          # User (учётка), регистрация, вход, подтверждение email, согласия (152-ФЗ)
├── tenant/        # Workspace, Membership, invite_code, роли, изоляция по workspace_id
├── colleague/     # WorkspaceMember (коллеги): CRUD, контакты, каналы, привязка user_id
├── birthday/      # BirthdayEvent, циклы, magic_token, вишлист-формы, статусы
├── payment/       # Contribution, статусы взносов, «Я перевёл», подтверждение ответственным
└── notification/  # Диспетчер уведомлений + каналы: EmailChannel, VkChannel, WebhookChannel, NotificationLog
```

В каждом пакете (по мере реализации): `controller/`, `service/`, `repository/`, `model/` (entity), `dto/`.
Ресурсы: `templates/` (Thymeleaf), `static/` (css/js), `db/migration/` (Flyway SQL).

---

## 4. База данных (Flyway-миграции)

Каталог: `src/main/resources/db/migration/`. Предложная разбивка миграций:

- `V1__users.sql`
- `V2__workspaces.sql`
- `V3__workspace_members.sql`
- `V4__birthday_events.sql`
- `V5__contributions.sql`
- `V6__notification_logs.sql`

> После V1 переключить `spring.jpa.hibernate.ddl-auto` с `none` на `validate`.

### 4.1. `users` — учётные записи
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| email | varchar unique not null | логин |
| password_hash | varchar not null | argon2id/bcrypt |
| full_name | varchar | |
| email_verified | boolean default false | подтверждение email |
| consent_given_at | timestamptz | согласие на обработку ПДн (152-ФЗ) |
| created_at | timestamptz default now() | |

### 4.2. `workspaces` — команды
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| name | varchar not null | |
| invite_code | varchar unique not null | код/ссылка приглашения |
| default_amount | integer default 500 | сумма сбора, ₽ |
| ask_wish_days_before | integer default 21 | за сколько дней спрашиватьwish |
| start_fundraising_days_before | integer default 7 | за сколько дней запускать сбор |
| default_treasurer_member_id | bigint FK→workspace_members | ответственный по умолчанию |
| payment_method_type | enum (PHONE_SBP, CARD) | |
| payment_account | varchar | телефон/номер карты |
| payment_bank_name | varchar | банк + получатель |
| webhook_url | varchar null | опц. дублирование в чат |
| created_at | timestamptz default now() | |

### 4.3. `workspace_members` — коллеги
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| workspace_id | bigint FK→workspaces not null | изоляция |
| user_id | bigint FK→users null | null, если завели до регистрации |
| display_name | varchar not null | |
| role | enum (ADMIN, MEMBER) default MEMBER | |
| birth_date | date not null | |
| email | varchar null | канал Email |
| vk_user_id | bigint null | канал VK |
| vk_messages_allowed | boolean default false | разрешил ли сообщения от сообщества |
| notify_channels | varchar[] / jsonb | какие каналы использовать |
| created_at | timestamptz default now() | |

Индексы: `(workspace_id)`, частичный `(workspace_id, user_id) where user_id not null`.

### 4.4. `birthday_events` — конкретный ДР в году
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| workspace_id | bigint FK not null | |
| birthday_member_id | bigint FK→workspace_members not null | именинник |
| treasurer_member_id | bigint FK→workspace_members | ответственный за сбор |
| custom_payment_details | jsonb null | реквизиты для этого сбора (переопределение) |
| event_date | date not null | дата ДР этого года |
| status | enum (WISH_REQUESTED, WISH_RECEIVED, FUNDRAISING, COMPLETED) | |
| wish_type | enum (GIFT, MONEY, NONE) null | |
| wish_text | text null | описание подарка/ссылка |
| magic_token | varchar unique not null | секретный токен вишлист-формы |
| created_at / updated_at | timestamptz | |

Уникальность: `(birthday_member_id, event_date)` — один event на ДР в год.
Индексы: `(workspace_id)`, `(event_date)`, `(status)`.

### 4.5. `contributions` — взносы
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| event_id | bigint FK→birthday_events not null | |
| payer_member_id | bigint FK→workspace_members not null | кто сдаёт |
| amount | integer not null | |
| status | enum (PENDING, SENT, CONFIRMED) default PENDING | |
| updated_at | timestamptz | |

Уникальность: `(event_id, payer_member_id)`. Индекс `(event_id)`.

### 4.6. `notification_logs` — история и защита от дублей
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| event_id | bigint FK→birthday_events | |
| member_id | bigint FK→workspace_members | получатель |
| channel | enum (EMAIL, VK, WEBHOOK) | |
| type | varchar | напр. WISH_REQUEST / FUNDRAISING_START / PAYMENT_REMINDER |
| status | enum (SUCCESS, ERROR) | |
| error_message | text null | |
| sent_at | timestamptz default now() | |

Индекс/уникальность для идемпотентности: `(event_id, member_id, type)` — чтобы крон не отправил одно и то же дважды.

> Все таблицы привязаны к `workspace_id` (через прямое поле или через event/member). Это основа изоляции.

---

## 5. Этапы разработки (M1–M6)

### M1 — Авторизация + Workspace + изоляция данных
- [ ] `config/SecurityConfig`: серверные сессии, CSRF (Spring Security по умолчанию для форм), логин/выход, страницы `/login`.
- [ ] `user/`: регистрация (email + пароль + галочка согласия 152-ФЗ), `email_verified`, подтверждение email (токен).
- [ ] `tenant/`: `Workspace`, `Membership`, создание команды, генерация `invite_code`, роли ADMIN/MEMBER.
- [ ] Изоляция: во всех запросах проверить принадлежность к `workspace_id` текущего пользователя. Опционально — PostgreSQL RLS как второй слой защиты.
- [ ] Хранение текущего workspace в сессии (или выбор workspace для пользователя с несколькими командами).
- [ ] Тесты: регистрация, вход, создание workspace, попытка доступа к чужому workspace → 403.

### M2 — Коллеги (workspace_members)
- [ ] `colleague/`: CRUD коллеги (имя, ДР, email, vk_user_id, каналы).
- [ ] Привязка `user_id`: flow «коллега заведён до регистрации» → он регистрируется по `invite_code` и «забирает» свою запись (claim).
- [ ] Импорт списка из CSV (опционально, удобно для 17+ человек).
- [ ] Валидация ДР, нормализация контактов.
- [ ] Тесты: CRUD, claim-flow, изоляция.

### M3 — Birthday events + вишлист-формы
- [ ] `birthday/`: создание `BirthdayEvent` (cron или вручную), расчёт `event_date` на текущий год.
- [ ] Генерация `magic_token` (криптостойкий случайный, уникальный).
- [ ] Публичный контроллер вишлиста по токену: `/wish/{token}` (БЕЗ логина), выбор `wish_type` (GIFT/MONEY/NONE) + `wish_text`, сохранение через HTMX.
- [ ] Статусы события: WISH_REQUESTED → WISH_RECEIVED.
- [ ] Anti-spoiler: именинник по токену видит только свою форму, не видит сбор/статусы/ответственного (см. §7).
- [ ] Тесты: доступ по токену, сохранение вишлиста, anti-spoiler.

### M4 — Уведомления (Email + VK + Webhook) + крон
- [ ] `notification/`: диспетчер `NotificationDispatcher` + каналы `EmailChannel`, `VkChannel`, `WebhookChannel` (общий интерфейс `NotificationChannel`).
- [ ] Запись в `notification_logs`, защита от дублей по `(event_id, member_id, type)`.
- [ ] `config/SchedulerConfig` + `@EnableScheduling`: ежедневная задача.
- [ ] Логика крона:
  - за `ask_wish_days_before` → создать event (если нет), статус WISH_REQUESTED, отправить вишлист-ссылку;
  - за `start_fundraising_days_before` → статус FUNDRAISING, создать `contributions`, разослать памятку со сбором.
- [ ] VK: отправка через `messages.send`, проверка `vk_messages_allowed`, fallback на Email (см. §8).
- [ ] Ретраи при ошибках отправки (учитывать `status=ERROR` в логах).
- [ ] Тесты: диспетчер, идемпотентность крона, выбор канала, fallback.

### M5 — Сборы (contributions)
- [ ] `payment/`: создание взносов для всех членов команды, кроме именинника, на `default_amount` (или кастомную сумму события).
- [ ] HTMX-кнопка «Я перевёл» → статус PENDING → SENT (мгновенное обновление таблицы).
- [ ] Подтверждение ответственным (treasurer): SENT → CONFIRMED.
- [ ] Таблица сбора для treasurer (кто сдал / кто нет), бейджи статусов (DaisyUI).
- [ ] Напоминания несдавшим (опц., за N дней до ДР).
- [ ] Тесты: создание взносов, переходы статусов, права (только treasurer подтверждает).

### M6 — Завершение циклов, полировка, деплой
- [ ] После `event_date` → статус COMPLETED; в следующем году создать новый event (или по требованию).
- [ ] Удаление workspace и всех данных (152-ФЗ: право на удаление).
- [ ] Бэкапы БД, мониторинг (Actuator health + логи).
- [ ] Политику конфиденциальности + условия использования (публичный сервис).
- [ ] Деплой в облако: домен, `$DOMAIN`/`$ACME_EMAIL` в Caddy, секреты через env.
- [ ] Нагрузочное/интеграционное тестирование ключевых сценариев.

---

## 6. Ключевые сценарии (data flows) — реализация

### Сценарий 1: настройка команды админом
- `WorkspaceService.create()` → создать workspace, сгенерировать `invite_code`.
- Админ добавляет members, выбирает `default_treasurer_member_id`, заполняет реквизиты (`payment_method_type`, `payment_account`, `payment_bank_name`).
- Если у самого treasurer скоро ДР — в карточке события можно переопределить `treasurer_member_id` и `custom_payment_details`.

### Сценарий 2: опрос именинника (за 2–3 недели)
1. Cron находит именинников с `event_date - now() == ask_wish_days_before`.
2. Создаёт `birthday_event` (status=WISH_REQUESTED), генерит `magic_token`.
3. Отправляет сообщение (VK если `vk_messages_allowed`, иначе Email) со ссылкой `https://{domain}/wish/{magic_token}`.
4. Именинник открывает ссылку без логина, выбирает GIFT (текст/ссылка) или MONEY, сохраняет → status=WISH_RECEIVED.

### Сценарий 3: сбор средств (за неделю)
1. Cron переводит event в FUNDRAISING, создаёт `contributions` для всех members кроме именинника.
2. Уведомление всем (кроме именинника): «Через неделю ДР у X. Он выбрал: [подарок/деньгами]. Скидываемся по {amount} ₽. Реквизиты: {payment_details}. Отметить перевод: [ссылка]».
3. Коллега жмёт HTMX «Я перевёл» → contribution.status=SENT.
4. Treasurer видит таблицу, жмёт «Подтвердить» → status=CONFIRMED (зелёный бейдж).

---

## 7. Безопасность (чеклист)

- **Сессии + CSRF**: серверные сессии, CSRF-токен в Thymeleaf-формах; для HTMX-запросов передавать CSRF в заголовке `X-CSRF-TOKEN` (настроить `CookieCsrfTokenRepository` + мета-тег / HTMX-конфиг).
- **Изоляция workspace**: каждый запрос к event/member/contribution проверяет `workspace_id` текущего пользователя. Рекомендую второй слой — PostgreSQL Row-Level Security (RLS), чтобы баг в коде не протекал данные чужой команды.
- **Anti-spoiler**: именинник (доступ по `magic_token`) изолирован от своего активного события — не видит карточку сбора, статусы взносов, treasurer. Проверять на уровне сервисов и шаблонов, а не только UI.
- **magic_token**: криптостойкий случайный (≥128 бит), уникальный, только для вишлист-формы; не раскрывать другие сущности. Опционально — истечение по времени.
- **Пароли**: argon2id (или bcrypt), никогда в открытом виде.
- **152-ФЗ (ПДн)**: галочка согласия при регистрации (`consent_given_at`), хранение минимально необходимого, удаление по запросу (workspace + все данные коллег).
- **Rate limiting**: на регистрацию, логин, отправку уведомлений, публичные формы.
- **Валидация**: все входные данные валидировать на бэкенде (`jakarta.validation`), не доверять фронту.
- **Секреты**: токены VK/SMTP только через env, не в репозитории; при хранении в БД — шифровать.

---

## 8. Интеграция VK

- Создать сообщество (паблик) ВКонтакте, получить **token сообщества** с правами на сообщения (`community` + `messages`).
- Отправка: метод `messages.send` с `user_id` получателя и текстом (содержит ссылку на вишлист-форму).
- **Важное ограничение VK**: сообщество не может писать пользователю, если тот не разрешил сообщения от сообщества. Поэтому:
  - хранить флаг `vk_messages_allowed` у member;
  - в онбординге Коллеги — шаг «разрешить сообщения от сообщества» (ссылка-приглашение + инструкция);
  - если отправка не удалась (или флаг false) — **fallback на Email**.
- API-версию хранить в конфиге (`vk.api-version`).
- Для мультитенантности решить: общее сообщество сервиса (маршрутизация по workspace) или своё сообщество на команду (свой токен). Для старта — общее сообщество + fallback на Email проще.

---

## 9. Интеграция Email

- SMTP через провайдера с хорошей доставляемостью в РФ (или свой SMTP с SPF/DKIM/DMARC).
- Настроить `spring.mail.*` через env (`MAIL_HOST/PORT/USERNAME/PASSWORD`).
- Шахты писем (Thymeleaf email-шаблоны): вишлист-приглашение, памятка о сборе, напоминания.
- Письмо содержит персональную ссылку `https://{domain}/wish/{magic_token}`.
- Логировать отправку в `notification_logs` (channel=EMAIL).

---

## 10. Планировщик (@Scheduled)

- `@EnableScheduling` + ежедневная задача (напр. cron `0 0 9 * * *`, 09:00).
- Для каждого workspace: найти members, у которых ДР ближайший; вычислить `event_date` на текущий год.
- Если `days_until == ask_wish_days_before` и нет active event → создать event + отправить вишлист.
- Если `days_until == start_fundraising_days_before` и статус не FUNDRAISING → перевести + создать contributions + разослать.
- **Идемпотентность**: проверять `notification_logs` по `(event_id, member_id, type)`, чтобы не дублировать; event создаётся один на `(member, year)`.
- consider timezone (учитывать часовой пояс команды при расчёте дат) — вынести в настройки workspace (опционально).

---

## 11. Тестирование

- **Unit**: сервисы (циклы event, расчёт взносов, выбор канала, anti-spoiler, идемпотентность крона).
- **Интеграционные**: Testcontainers + PostgreSQL (реальная БД), репозитории, контроллеры (MockMvc), Flyway-миграции.
- **E2E ключевых сценариев**: настройка команды → опрос именинника → сбор → подтверждение.
- Безопасность: тесты изоляции workspace (доступ к чужим данным → 403), anti-spoiler, CSRF.

---

## 12. Деплой

- Локально: `docker compose up` (Postgres + app + Caddy на localhost) или `./gradlew bootRun` с отдельным Postgres.
- Прод: облако с управляемым PostgreSQL; домен; `$DOMAIN` + `$ACME_EMAIL` для Caddy/Let's Encrypt; секреты (DB, Mail, VK) через env/secret-manager.
- `forward-headers-strategy: native` уже настроен — приложение корректно понимает HTTPS за Caddy и ставит Secure-куки.
- Бэкапы: volume PostgreSQL + регулярные дампы.
- Мониторинг: `/actuator/health`, логи, опционально метрики.

---

## 13. Открытые вопросы / решения (зафиксировать до кода)

1. **invite_code / claim-flow**: точный сценарий, как заранее заведённый member (user_id=null) «забирает» себе запись при регистрации.
2. **wish_type = NONE**: что происходит — сбор не запускается? или собирается «на подарок-сюрприз»? уточнить поведение.
3. **VK**: общее сообщество сервиса vs своё на команду (для старта рекомендуется общее + fallback на Email).
4. **Email-провайдер**: выбрать с хорошей доставляемостью в РФ.
5. **Часовой пояс команд**: нужен ли per-workspace TZ для расчёта дат ДР.
6. **Несколько workspace на пользователя**: выбор активного workspace в сессии.
7. **Сумма сбора**: может ли member менять сумму для конкретного event (сейчас `default_amount` + опц. кастом).
8. **RLS**: включать ли PostgreSQL Row-Level Security сразу (рекомендуется) или позже.

---

### Порядок действий для старта кода
1. Прочитать §4 (схема БД) и написать `V1__users.sql` … `V6__notification_logs.sql`.
2. Выполнить M1 (auth + workspace + изоляция) — это фундамент безопасности.
3. Дальше строго по M2 → M6, не перескакивая этапы (каждый опирается на предыдущий).