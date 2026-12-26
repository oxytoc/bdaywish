# PLAN.md — Birthday App: план разработки

> Документ-план для написания кода. В репозитории сейчас только заглушка (M0):
> сборка, конфиги, Docker, структура пакетов и минимальная точка входа.
> Вся бизнес-логика пишется вручную по этапам M1–M6 ниже.
>
> **Версия плана: 3** — учтено критичное ревью архитектуры **и зафиксированы все решения из §13**
> (claim-flow, статусная модель, payment_token, bcrypt, отказ от RLS, per-workspace TZ, общее
> сообщество VK, провайдеры email, audit взносов, логика удаления и бэкапов, активный workspace).
> Каналы уведомлений MVP: **Email + VK** (вебхук отложен). Все открытые вопросы закрыты — можно стартовать.

---

## 0. Что уже готово (M0 — каркас)

- `build.gradle.kts` / `settings.gradle.kts` — Kotlin 2.2.0, Spring Boot 3.5.3, Java 21 (toolchain + авто-загрузка JDK через foojay), Gradle wrapper 8.14.
- `docker-compose.yml` — три контейнера: **Caddy** (HTTPS, порты 80/443) + **app** (внутренний HTTP :8080) + **PostgreSQL** (только внутренняя сеть).
- `docker/Caddyfile` (прод, авто Let's Encrypt) и `docker/Caddyfile.dev` (локальная разработка, явные сертификаты из `certs/`).
- `docker/Dockerfile` — multi-stage сборка (temurin JDK → JRE).
- `certs/` + `scripts/generate-dev-certs.sh` — локальные dev TLS-сертификаты; пути к ним в `.env` (`TLS_CERT_FILE`/`TLS_KEY_FILE`).
- `application.yml` — datasource/Flyway/JPA/Mail/сессии (`forward-headers-strategy: native`); `secure`-кука вынесена в `${SESSION_COOKIE_SECURE:true}`.
- Структура пакетов (package-by-feature) — каталоги заведены, пока пустые.
- `BirthdayAppApplication.kt` — минимальная точка входа (единственный .kt-файл).

**Цель M0 → M1:** убедиться, что проект компилируется и стартовал (с поднятым Postgres).
**Задача M0:** добавить smoke-тест `contextLoads()` (иначе «проект стартовал» ничем не подтверждено).

---

## 1. Продукт и цели

Мультитенантный сервис учёта дней рождения коллег:

- Админ создаёт **workspace** (команду) и заводит **members** (колег) с минимальным набором данных: имя, ДР, рабочий email.
- Коллеге уходит инвайт `/invite/{token}`: он ставит пароль, опционально подключает VK и **сам даёт согласие на обработку ПДн** (claim-flow, 152-ФЗ).
- За `ask_wish_days_before` (по умолч. 21) именинника спрашивают «что хочешь» (**VK или Email**) ссылкой на вишлист-форму по `magic_token` (без логина).
- За `start_fundraising_days_before` (по умолч. 7) запускается сбор: создаются `contributions` для всех, кроме именинника; всем уходит памятка с реквизитами ответственного и персональной ссылкой `/pay/{payment_token}`.
- Коллеги жмут «Я перевёл» (по `/pay/{token}` — **без регистрации**), ответственный за сбор подтверждает → `CONFIRMED`.
- После ДР событие завершается (`COMPLETED`), в следующем году создаётся заново.

Ключевые свойства: изоляция данных по `workspace_id` (на уровне репозиториев), **anti-spoiler**
(именинник не видит сбор на себя, в т.ч. если залогинен), сбор через ответственного (treasurer) с
реквизитами, минимизация ПДн, соответствие 152-ФЗ.

**Статусная модель события:** `UPCOMING → WISH_REQUESTED → WISH_RECEIVED (опц.) → FUNDRAISING → COMPLETED`.

> **Каналы уведомлений в MVP: Email + VK.** Вебхук отложен — не реализовывать в M1–M6.

---

## 2. Технологический стек (подтверждён)

| Слой | Технологии |
|---|---|
| Язык / рантайм | Kotlin 2.2.0, Java 21 (LTS) |
| Фреймворк | Spring Boot 3.5.z (Web, Data JPA, Security, Mail, Validation, Thymeleaf, Actuator) |
| БД | PostgreSQL 17 + Flyway (SQL-миграции) |
| Авторизация | Серверные сессии + CSRF Spring Security (без JWT/CORS); пароли — **BCrypt** |
| Сессии | in-memory (M1) → `spring-session-jdbc` при нескольких инстансах (M6) |
| Фронтенд | Thymeleaf + HTMX + Tailwind CSS + DaisyUI |
| Планировщик | `@Scheduled` **ежечасно** + per-workspace TZ (+ ShedLock при нескольких инстансах) |
| Интеграции | Email (SMTP: Unisender Go / DashaMail / Mailopost / Яндекс 360), VK (единое сообщество сервиса) |
| Изоляция данных | На уровне репозиториев (обязательный `workspaceId`), **без RLS**; проверка интеграционными тестами |
| Инфраструктура | Docker Compose: Caddy + app + PostgreSQL |

> **Версии:** зафиксировать актуальный патч Spring Boot 3.5.z на старте и спланировать миграцию на
> 4.0.x; добавить CI (compile+test) и dependabot (renovate осознанно исключён для MVP —
> см. примечания M6b3a) — см. §5 M6 и §11.

---

## 3. Структура проекта (package-by-feature)

```
com.birthday.app
├── BirthdayAppApplication.kt   # точка входа (готово)
├── config/        # SecurityConfig, WebConfig, ThymeleafConfig, SchedulerConfig, свойства (@ConfigurationProperties)
├── common/        # исключения, утилиты, базовые DTO, генератор токенов, enum'ы
├── user/          # User, регистрация, вход, подтверждение email, password reset, согласия, активный workspace
├── tenant/        # Workspace, Membership, invite_code, роли, timezone, активный workspace, изоляция
├── colleague/     # WorkspaceMember: CRUD, invite_token (claim-flow /invite/{token}), контакты, каналы, «Подключить VK»
├── birthday/      # BirthdayEvent, статусная модель, magic_token (+expiry), вишлист-форма /wish/{token}
├── payment/       # Contribution (+payment_token, audit-поля), /pay/{token}, «Я перевёл», подтверждение treasurer'ом, права на сумму
└── notification/  # Диспетчер + каналы EmailChannel, VkChannel (интерфейс NotificationChannel), NotificationLog (outbox)
```

В каждом пакете (по мере реализации): `controller/`, `service/`, `repository/`, `model/` (entity), `dto/`.
Ресурсы: `templates/` (Thymeleaf), `static/` (css/js), `db/migration/` (Flyway SQL).

---

## 4. База данных (Flyway-миграции)

Каталог: `src/main/resources/db/migration/`. Разбивка миграций:

- `V1__users.sql`
- `V2__workspaces.sql` — **без FK на `workspace_members`** (см. примечание о цикле)
- `V3__workspace_members.sql` — создаёт таблицу и **в конце** добавляет FK `workspaces.default_treasurer_member_id`
- `V4__auth_tokens.sql` — токены email-верификации и сброса пароля
- `V5__birthday_events.sql`
- `V6__contributions.sql`
- `V7__notification_logs.sql`
- `V8__workspace_members_email_unique.sql` — частичный UNIQUE-индекс `(workspace_id, email) WHERE email IS NOT NULL` (защита от TOCTOU-дублей, см. §4.3)

> **Разрыв циклического FK.** `workspaces.default_treasurer_member_id → workspace_members`, а
> `workspace_members.workspace_id → workspaces`. В `V2` колонка `default_treasurer_member_id`
> создаётся как `bigint null` **без** FK; сам FK добавляется `ALTER TABLE` **в конце `V3`**. На уровне
> приложения проверять, что treasurer принадлежит тому же workspace.

> После `V1` переключить `spring.jpa.hibernate.ddl-auto` с `none` на `validate` — **отдельная задача в M1**.

### 4.1. `users` — учётные записи
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| email | varchar unique not null | логин |
| password_hash | varchar not null | **BCrypt** (`BCryptPasswordEncoder`, встроен в Spring Security) |
| full_name | varchar | |
| email_verified | boolean default false | подтверждение email |
| consent_given_at | timestamptz | согласие на обработку ПДн (152-ФЗ) — ставит сам пользователь |
| last_active_workspace_id | bigint null | выбранный активный workspace (дублирует сессию) |
| created_at | timestamptz default now() | |

> Пароль — **BCrypt** (решение §13): надёжен, не требует сторонних крипто-библиотек (Bouncy Castle не нужен).

### 4.2. `workspaces` — команды
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| name | varchar not null | |
| invite_code | varchar unique not null | код/ссылка приглашения в команду |
| default_amount | integer default 500 | сумма сбора, ₽ |
| ask_wish_days_before | integer default 21 | за сколько дней спрашивать wish |
| start_fundraising_days_before | integer default 7 | за сколько дней запускать сбор |
| **timezone** | varchar default 'Europe/Moscow' | **пер-workspace TZ** для расчёта «за N дней» и запуска крона |
| default_treasurer_member_id | bigint null | FK добавляется в конце V3 (разрыв цикла) |
| payment_method_type | enum (PHONE_SBP, CARD) | |
| payment_account | varchar | телефон СБП **или маска карты** (без полного PAN) |
| payment_bank_name | varchar | банк + получатель |
| created_at | timestamptz default now() | |

> **Реквизиты = чувствительные ПДн.** Не хранить полный номер карты (PAN) — это втягивает в **PCI DSS**.
> Для `CARD` — только последние 4 цифры + банк; для `PHONE_SBP` — телефон. `payment_account` /
> `payment_bank_name` / `custom_payment_details` — **шифровать at-rest** (§7). Реквизиты задаются только
> в настройках команды или конкретного сбора для ответственного. Вебхук-поле в MVP убрано.

### 4.3. `workspace_members` — коллеги
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| workspace_id | bigint FK→workspaces not null **ON DELETE CASCADE** | изоляция |
| user_id | bigint FK→users null | null до активации (claim-flow) |
| display_name | varchar not null | имя (минимальный набор ПДн) |
| role | enum (ADMIN, MEMBER) default MEMBER | |
| birth_date | date not null | |
| email | varchar null | рабочий email (канал Email + инвайт) |
| **invite_token** | varchar unique null | токен для `/invite/{token}` (активация/claim); генерится при добавлении |
| **invite_sent_at** | timestamptz null | когда отправлен инвайт |
| vk_user_id | bigint null | канал VK (заполняется при «Подключить VK») |
| vk_messages_allowed | boolean default false | разрешил ли сообщения от сообщества |
| notify_channels | text[] default '{}' | выбор каналов (EMAIL/VK), валидировать по наличию контактов; **резерв M4** — на диспетчеризацию НЕ влияет (авто-правило `vk_user_id`+`vk_messages_allowed`), см. примечание M4 |
| created_at | timestamptz default now() | |

Индексы: `(workspace_id)`, частичный `(workspace_id, user_id) where user_id not null`, `unique(invite_token)`,
частичный UNIQUE `(workspace_id, email) WHERE email IS NOT NULL` (V8) — **защита от TOCTOU-дублей**:
application-проверка `existsByWorkspaceIdAndEmail` не закрывает гонку двух админов между проверкой
и INSERT, финальный guard — индекс БД (дубль → `MemberEmailDuplicateException` / ошибка строки импорта).

> **Claim-flow + 152-ФЗ (решение §13.1).** Админ заводит member с минимальным набором (имя, ДР, рабочий
> email) и **подтверждает галочкой, что коллега не против** (аттестация админа при добавлении).
> Коллеге уходит `/invite/{token}`: он ставит пароль, опционально жмёт «Подключить VK» и **сам ставит
> галочку согласия** с Политикой ПДн (→ `users.consent_given_at`). Лишних данных (адреса, паспорта и т.п.)
> не храним. Точка дачи согласия коллегой — активация по инвайту.

### 4.4. `birthday_events` — конкретный ДР в году
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| workspace_id | bigint FK→workspaces not null **ON DELETE CASCADE** | |
| birthday_member_id | bigint FK→workspace_members not null **ON DELETE CASCADE** | именинник |
| treasurer_member_id | bigint FK→workspace_members null | ответственный за сбор |
| custom_payment_details | jsonb null | реквизиты этого сбора (переопределение, шифровать) |
| event_date | date not null | дата ДР этого года |
| status | enum (**UPCOMING**, WISH_REQUESTED, WISH_RECEIVED, FUNDRAISING, COMPLETED) | |
| wish_type | enum (GIFT, MONEY, NONE) null | NONE = именинник не ответил → при старте сбора трактуется как MONEY |
| wish_text | text null | описание подарка/ссылка |
| magic_token | varchar unique not null | секретный токен вишлист-формы |
| magic_token_expires_at | timestamptz not null | **обязательный TTL** |
| created_at / updated_at | timestamptz | |

Уникальность: `(birthday_member_id, event_date)`. Индексы: `(workspace_id)`, `(event_date)`, `(status)`.

> **Примечания реализации M3 (§4.4):**
> - **29 февраля → 28 февраля (конвенция):** `event_date` именинника с ДР 29 февраля в
>   невисокосный год = **28 февраля** (последний день февраля; альтернатива 1 марта не выбрана).
>   Расчёт — `EventService.computeEventDate`.
> - **TTL `magic_token`:** `magic_token_expires_at` = `event_date` + 3 дня (UTC-полночь + 3 дня).
>   Бизнес-гейт вишлист-формы — статус события (WISH_REQUESTED/WISH_RECEIVED); TTL —
>   defense-in-depth (§7). Истёкший токен → «Ссылка недействительна или устарела».
> - **`custom_payment_details` (jsonb):** в M3 не маппится в сущность (маппинг jsonb — M5,
>   вместе с реквизитами treasurer'а); остальные колонки V5 замаплены полностью.

> **Статусная модель (решение §13.2):** `UPCOMING` (event создан на год) → `WISH_REQUESTED` (отправлен
> опрос) → `WISH_RECEIVED` (отвил — **опционально**, может не наступить) → `FUNDRAISING` → `COMPLETED`.
> Если к старту сбора статус ещё `WISH_REQUESTED` (нет ответа) — система переводит в `FUNDRAISING` и
> ставит `wish_type = MONEY` («Пожелание не указано — собираем деньгами»).

> **treasurer_member_id может быть null.** Поведение: запретить запуск `FUNDRAISING` без treasurer'а с
> понятной ошибкой админу (не «тихо» блокировать сбор). Зафиксировать в M5.

### 4.5. `contributions` — взносы
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| event_id | bigint FK→birthday_events not null **ON DELETE CASCADE** | |
| payer_member_id | bigint FK→workspace_members not null **ON DELETE CASCADE** | кто сдаёт |
| amount | integer not null | |
| **payment_token** | varchar unique not null | персональная одноразовая ссылка `/pay/{payment_token}` (без регистрации) |
| status | enum (PENDING, SENT, CONFIRMED) default PENDING | |
| **sent_at** | timestamptz null | время клика «Я перевёл» |
| **confirmed_at** | timestamptz null | время проверки ответственным |
| **confirmed_by_member_id** | bigint FK→workspace_members null | кто подтвердил платёж |
| updated_at | timestamptz | |

Уникальность: `(event_id, payer_member_id)`, `unique(payment_token)`. Индекс `(event_id)`.

> **Audit без отдельной таблицы (решение §13.11):** достаточно полей `status`, `sent_at`,
> `confirmed_at`, `confirmed_by_member_id` прямо в `contributions`. Отдельная таблица истории не нужна.

> **Flow без регистрации (решение §13.10):** у каждого взноса свой `payment_token`; ссылка
> `/pay/{payment_token}` приходит в Email/VK — коллега видит реквизиты treasurer'а и жмёт «Я перевёл»
> без аккаунта. Токен одноразовый (после `SENT`/`CONFIRMED` не даёт менять статус), + rate-limit.

### 4.6. `notification_logs` — outbox + защита от дублей
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| event_id | bigint FK→birthday_events | |
| member_id | bigint FK→workspace_members | получатель |
| channel | enum (EMAIL, VK) | вебхук отложен |
| type | varchar | WISH_REQUEST / FUNDRAISING_START / PAYMENT_REMINDER |
| remind_no | integer default 0 | 0 — первичная, 1..N — повторы-напоминания |
| status | enum (PENDING, SENT, ERROR) | outbox: PENDING в той же транзакции → отправка |
| attempts | integer default 0 | счётчик попыток |
| next_retry_at | timestamptz null | следующая попытка (backoff) |
| error_message | text null | |
| created_at / sent_at | timestamptz | |

**Ключ идемпотентности:** unique `(event_id, member_id, type, remind_no)`. Первичное уведомление
`remind_no=0`, каждое следующее напоминание — следующий номер; дубли одного напоминания невозможны,
а серия напоминаний работает.

> **Outbox:** запись `PENDING` — в той же транзакции, что и событие/взнос; отдельный sender читает
> PENDING/ERROR с `next_retry_at <= now()` и отправляет с ретраями/backoff.

### 4.7. `auth_tokens` — email-верификация и сброс пароля
| поле | тип | примечания |
|---|---|---|
| id | bigserial PK | |
| user_id | bigint FK→users not null **ON DELETE CASCADE** | |
| type | enum (EMAIL_VERIFY, PASSWORD_RESET) | |
| token_hash | varchar not null | **хэш токена**, не открытый |
| expires_at | timestamptz not null | TTL |
| used_at | timestamptz null | одноразовость |
| created_at | timestamptz default now() | |

Индекс: `(user_id, type)`. Открытый токен — только в письме; в БД хэш.

> **Каскады (сводно):** `workspaces → workspace_members → birthday_events → contributions` и
> `users → auth_tokens` — `ON DELETE CASCADE`. Удаление workspace сносит все данные команды.
> **Судьба `users` (решение §13.12):** учётка остаётся (пользователь может быть в других командах);
> для полного удаления — кнопка «Удалить аккаунт» в профиле. Бэкапы — шифрованные, авто-удаление
> старых копий через 14–30 дней (срок фиксируется в Политике конфиденциальности).

---

## 5. Этапы разработки (M1–M6)

### M0 — дообязать каркас
- [x] Smoke-тест `contextLoads()` в `src/test` (Testcontainers `postgres:17-alpine` + `@ServiceConnection`, зелёный).
- [ ] (опц.) ktlint/detekt + `.editorconfig`.

### M1 — Авторизация + Workspace + изоляция данных
- [x] `config/SecurityConfig`: серверные сессии, CSRF, логин/выход, `/login`; пароли — **BCrypt**.
- [x] **CSRF для HTMX:** `CookieCsrfTokenRepository` → cookie `XSRF-TOKEN` хранит RAW-токен, но заголовок **`X-XSRF-TOKEN`** должен нести **маскированное** значение из `meta[name="_csrf"]` / hidden `_csrf` (дефолт Security 6.x — `XorCsrfTokenRequestAttributeHandler`, BREACH-защита; raw из cookie в заголовке → 403). Не `X-CSRF-TOKEN`.
- [x] При появлении deep links (M1.3): переключить `defaultSuccessUrl("/dashboard", true)` → `false` (логин возвращает на сохранённый запрос; rate-limit публичных форм — см. пункт ниже, не дублировать).
- [x] `user/`: регистрация (email + пароль + галочка согласия 152-ФЗ), `email_verified`, подтверждение email (токен из `auth_tokens`).
- [x] **Password reset** — токен из `auth_tokens`, форма сброса.
- [x] `tenant/`: `Workspace` (+`timezone`, по умолч. Europe/Moscow), `Membership`, создание команды, `invite_code`, роли ADMIN/MEMBER.
- [x] **Активный workspace:** `activeWorkspaceId` в `HttpSession` (ключ `ACTIVE_WORKSPACE_ID`) + дубль в `users.last_active_workspace_id`; выпадающий список переключения в Navbar для нескольких команд.
- [x] Обработка dangling `last_active_workspace_id`: сброс/валидация при удалении workspace или переключении (FK намеренно нет — см. примечание ревьюера к миграциям); fallback на первый доступный workspace или CTA создания.
- [x] **Изоляция — на уровне репозиториев** (обязательная передача `workspaceId` во все запросы); **RLS НЕ используем** (плохо дружит с Hibernate и фоновыми `@Scheduled` без веб-сессии). Проверка — интеграционными тестами.
- [x] **Rate limiting** (фильтр) на регистрацию, логин, публичные формы. M1 закрыт: `/register`, `/login`, `/forgot-password` — in-memory sliding-window (`config/RateLimitFilter`, свойства `app.rate-limit.*`; single-instance, при нескольких инстансах M6 — внешний стор). `/wish/{token}`, `/pay/{token}`, `/invite/{token}` — в своих этапах (M3/M5/M2).
- [x] Переключить `ddl-auto: none → validate` после первых миграций.
- [x] Тесты: регистрация, вход, password reset, создание workspace, переключение workspace, доступ к чужому workspace → 403 (+ dangling last_active_workspace_id, rate-limit, defaultSuccessUrl(false)).

### M2 — Коллеги + claim-flow
- [x] `colleague/`: CRUD коллеги — **минимальный набор** (имя, ДР, рабочий email); аттестация админа «коллега не против» при добавлении.
- [x] **Claim-flow:** генерация `invite_token` при добавлении → отправка `/invite/{token}` на email; по ссылке коллега ставит пароль, опционально «Подключить VK», **сам даёт согласие на ПДн** → связывается `user_id`, пишется `users.consent_given_at`.
- [x] **«Подключить VK»:** кнопка в профиле — коллега разрешает сообщения от единого сообщества сервиса → `vk_user_id`, `vk_messages_allowed=true` (см. §8). *(VK-стаб: ручной ввод VK ID до M4, реальный VK ID OAuth — M4.)*
- [x] Импорт из CSV — формат, валидация, лимиты. *(Частичный импорт: валидные строки создаются, битые — отчёт с номерами строк; лимиты `app.members.csv-max-rows`/`csv-max-bytes`.)*
- [x] Валидация ДР (в т.ч. 29 февраля), нормализация контактов.
- [x] Тесты: CRUD, claim-flow (инвайт → пароль → согласие → привязка), «Подключить VK», изоляция.

### M3 — Birthday events + вишлист-формы
- [x] `birthday/`: событие на текущий год со статусом **UPCOMING**; расчёт `event_date`.
- [x] Генерация `magic_token` (криптостойкий, ≥128 бит) + **`magic_token_expires_at` (обязательно)**.
- [x] Публичный `/wish/{token}` (БЕЗ логина): выбор `wish_type` (GIFT/MONEY) + `wish_text`, HTMX; проверка срока токена; **rate-limit**.
- [x] Переходы статусов: UPCOMING → WISH_REQUESTED (крон отправил опрос) → WISH_RECEIVED (отвил).
- [x] **Anti-spoiler (оба пути):** (a) по `magic_token` — только своя форма; (b) **залогиненный именинник не видит своё активное событие** в дашборде/списках — исключать на уровне сервисного слоя.
- [x] Тесты: доступ по токену, истечение токена, сохранение вишлиста, anti-spoiler (оба пути).

> **Примечания реализации M3:**
> - **Ручной UPCOMING→WISH_REQUESTED** (админ-действие «Запросить вишлист» в списке событий) —
>   нужен для e2e-тестируемости UI-потока до M4 (крон отправит опрос автоматически и разослает
>   ссылку `/wish/{token}` через notification-каналы). Ссылка вишлиста в UI **не** показывается —
>   доставка имениннику через уведомления (M4).
> - **Rate-limit `/wish/{token}` — по IP** (GET и POST делят бакет `IP|wish`, как у /invite:
>   перебор magic-токенов идёт через GET). Свойство `app.rate-limit.wish-per-minute` (дефолт 10).
> - **Anti-spoiler (b) — семантика:** скрываются только **не-COMPLETED** события именинника
>   (COMPLETED видно — событие больше не «активно»). Фильтрация — на уровне сервиса
>   (`EventService.listEventsForUser`).
> - **Редактирование вишлиста:** разрешено, пока статус WISH_REQUESTED или WISH_RECEIVED
>   (до FUNDRAISING); после — форма закрыта («Приём пожеланий закрыт»). Повторный сабмит —
>   last-write-wins (pessimistic-лок строки, токен НЕ гасится).
> - **wish_type на форме:** только GIFT и MONEY (NONE = «нет ответа» — проставляется логикой
>   крона в M4, §13.2, не человеком). wish_text обязателен при GIFT, опционален при MONEY.
> - **HTMX-сабмит вишлиста:** сервер отвечает ФРАГМЕНТОМ `wish :: content` (hx-target
>   `#wish-content`, hx-swap outerHTML) — success-блок, ошибки валидации (перерисовка формы
>   с сохранением введённого) и страницы «недействительна/устарела» / «приём закрыт».
>   На закрытом статусе ошибки валидации POST тоже рендерят closed-состояние, а не форму
>   (MINOR-3 ревью M3).
> - **Ширина `/wish/**` permitAll (MINOR-4 ревью M3):** безопасен, пока под `/wish/` нет
>   защищённых эндпоинтов (сейчас матчит только публичную `/wish/{token}`). При добавлении
>   админ-путей под `/wish/` — сузить матчер (напр. `/wish/{token:[A-Za-z0-9_-]+}`),
>   иначе новые эндпоинты молча станут публичными (KDoc в SecurityConfig).

### M4 — Уведомления (Email + VK) + крон
- [x] `notification/`: `NotificationDispatcher` + `EmailChannel`, `VkChannel` (интерфейс `NotificationChannel`). **Вебхук не реализуем.**
- [x] `notification_logs` как **outbox**: PENDING в той же транзакции → sender с ретраями/backoff. Идемпотентность по `(event_id, member_id, type, remind_no)`.
- [x] `config/SchedulerConfig` + `@EnableScheduling`: **ежечасный** запуск (`0 0 * * * *`); обрабатывает только те команды, у которых сейчас наступило утро (напр. 10:00) по их локальному `timezone` (см. §10).
- [x] **Оконная логика** переходов статусов (см. §10): UPCOMING→WISH_REQUESTED, →FUNDRAISING (с MONEY при отсутствии ответа).
- [x] VK: `messages.send` в единое сообщество, проверка `vk_messages_allowed`, fallback на Email (§8).
- [x] Верификация email: **resend-flow** — кнопка «Отправить письмо повторно» на дашборде (для залогиненного, свой email); новый EMAIL_VERIFY-токен гасит старый; rate-limit (`app.rate-limit.resend-verification-per-minute`); **общий ответ** (без раскрытия статуса/существования email). POST-подтверждение вместо GET-потребления токена — НЕ делали (resend достаточен; prefetch-риск смягчён TTL + одноразовостью + гашением старого токена при resend).
- [x] Полный e2e register→verify — **с in-memory тест-двойником `EmailSender`** (`@TestConfiguration` `@Primary`, захватывает ссылку; БЕЗ `@MockitoBean`). *Live-e2e с реальным SMTP — **отложено до появления кредшелов** (нет тестового SMTP-сервера); транспорт SMTP покрыт юнит-тестом с моком `JavaMailSender`.*
- [x] Замена `LoggingEmailSender` реальным SMTP-sender'ом: `SmtpEmailSender` (auth-письма) + `SmtpNotificationDelivery` (уведомления), включение через `app.email.provider=smtp`; `LoggingEmailSender`/`NoOpEmailSender` — dev/prod-дефолт (`provider=stub`), бины взаимно исключаются (`@ConditionalOnProperty`).
      **Под prod-профилем не логировать полные токены** инвайтов/верификации/сброса (`LoggingEmailSender`/`StubNotificationDelivery` — только `!prod`; под prod ссылка/токен не логируются).
- [x] Тесты: диспетчер, окно/идемпотентность крона с учётом TZ, выбор канала, fallback, ретраи (+ backoff-последовательность, терминальный ERROR, VK→Email fallback, resend-flow, e2e register→verify, RealVkApi URL/параметры, SmtpEmailSender формирование письма).

> **Примечания реализации M4:**
> - **VK→Email fallback (§8) через ПЕРЕЗАПИСЬ записи:** unique-ключ `(event_id, member_id, type, remind_no)`
>   не позволяет вторую запись, поэтому при исчерпании `max-attempts` на VK-канале sender **перезаписывает
>   ТУ ЖЕ строку** (`NotificationLogRepository.fallbackToEmail`): channel→EMAIL, status→PENDING, attempts→0,
>   `next_retry_at`=null (сразу готова), причина VK-неудачи — в `error_message` (аудит). Ключ сохранён.
>   **Атомарно (ревью M4, MINOR-1):** единственный условный UPDATE (`status <> 'SENT'`), БЕЗ
>   предшествующего терминального ERROR — crash между двумя раздельными вызовами оставил бы
>   терминальный ERROR без fallback (нарушение §8).
> - **`notify_channels` — резерв, НЕ участвует в диспетчеризации M4 (бонус ревью M4):** поле пишут
>   админские UI'ы (M2, валидация по наличию контактов), но канал выбирается АВТО-правилом
>   ([NotificationDispatcher.chooseChannel]: `vkUserId != null && vkMessagesAllowed` → VK, иначе
>   Email) — `notify_channels` в выборе НЕ участвует. Учёт поля при диспетчеризации — отдельный
>   milestone (см. KDoc `WorkspaceMember.notifyChannels`), чтобы не было ложных ожиданий от UI.
> - **Реконструкция контента без payload:** в `notification_logs` НЕТ колонки текста/ссылки — контент
>   восстанавливается при отправке по `type` (`NotificationContentBuilder`): WISH_REQUEST → текст с именем/датой
>   именинника + ссылка `{app.notification.base-url}/wish/{event.magicToken}`. Экономит место, исключает
>   рассинхрон outbox ↔ актуальное состояние события. FUNDRAISING_START/PAYMENT_REMINDER зарезервированы под M5.
> - **Sender (`NotificationSender`):** `@Scheduled(fixedRate = app.notification.poll-seconds, default 60)`.
>   Забирает PENDING или ERROR с `next_retry_at <= now` (терминальный ERROR `next_retry_at=null` — НЕ перечитывается).
>   Перед доставкой — условный **claim** (`claimForProcessing`: атомарный `attempts++` + lock-окно `next_retry_at`),
>   возвращает 0 если запись уже захвачена → защита от двойной отправки. Backoff: 1м/5м/15м/60м/240м.
>   **Single-instance assumption** → при нескольких инстансах нужен distributed lock — **M6: ShedLock**.
> - **Крон (`BirthdayCron` + `BirthdayWorkspaceProcessor`):** ежечасно (`0 0 * * * *`); для каждого workspace
>   `localNow = ZonedDateTime.ofInstant(clock.instant(), ZoneId.of(workspace.timezone))`; если `hour >= app.scheduler.morning-hour`
>   (10) и workspace ещё не обработан сегодня — обработка (в транзакции): (1) автосоздание события на ближайший год
>   (этот год, если `event_date` не в прошлом, иначе следующий) через `EventService.createEventInternal` (системный
>   актор, без admin-контекста); (2) оконные переходы `days_until <= ask_wish_days_before` UPCOMING→WISH_REQUESTED
>   (+ enqueue WISH_REQUEST в той же транзакции), `days_until <= start_fundraising_days_before` WISH_REQUESTED/WISH_RECEIVED
>   →FUNDRAISING (WISH_REQUESTED→wish_type=MONEY). Переходы за прогон взаимно исключены (`else if`) — событие не
>   «перепрыгивает» из UPCOMING сразу в FUNDRAISING, минуя окно вишлиста. **M5-хук** (contributions + FUNDRAISING_START)
>   оставлен комментарием в `BirthdayWorkspaceProcessor.applyTransitionForEvent`. Дедуп «утра» — in-memory
>   `workspaceId→LocalDate` (single-instance, **M6: ShedLock**); идемпотентность при повторе/сбое — уникаты БД + гейт статусов.
> - **Internal-варианты `EventService`** (крон — системный актор, без admin-пути): `createEventInternal`,
>   `markWishRequestedInternal`, `startFundraisingInternal`; admin-пути (`createEvent`/`markWishRequested`) не сломаны
>   (общее ядро + `requireAdmin` только в admin-обёртке). `computeEventDate` → `internal` (для крона).
> - **Включение RealVkApi/SMTP:** `RealVkApi` — при непустом `vk.community-token` (кастомный `Condition`, т.к.
>   `@ConditionalOnProperty` матчит и пустое значение, а SpEL `${...}` внутри `@ConditionalOnExpression` ненадёжен);
>   `StubVkApi` — при пустом (взаимное исключение). `SmtpEmailSender`/`SmtpNotificationDelivery` — при
>   `app.email.provider=smtp`; stub-реализации — при `stub`/отсутствии (`matchIfMissing`). Ровно один бин каждого
>   типа в контексте при любом значении.
> - **Native-queries для статусных выборок/mутаций outbox'а:** `channel`/`status` — нативные PG enum'ы
>   (`notification_channel`/`notification_status`). JPQL enum-литералы с NAMED_ENUM генерируют некорректный каст
>   (`::NotificationStatus` вместо `::notification_status`) → запросы на `notification_logs` по статусу — native SQL
>   со строковыми литералами (PG сам приводит `'PENDING'`/`'SENT'`/… к типу колонки). Derived-методы (existsBy/findBy) — параметр-биндинг, корректны.
> - **Тестовый shadow-config:** `src/test/resources/application.yml` (зеркало main) выставляет `app.scheduler.enabled=false`
>   — триггеры `@Scheduled` (крон + sender) НЕ авто-запускаются в тестах (иначе фоновый cron мутировал бы данные,
>   оставшиеся от предыдущих тестов, и ломал базовые). Бины создаются — тесты дёргают `run()`/`sendDue()` вручную
>   с `MutableClock`. **При изменении main application.yml синхронизировать test-зеркало.**
> - **Live-SMTP / live-VK e2e отложены** до появления кредшелов (нет тестового SMTP-сервера / токена сообщества);
>   транспорт покрыт юнит-тестами (мок `JavaMailSender` для SmtpEmailSender/SmtpNotificationDelivery; чистые функции
>   URL/параметры/разбор ответа для RealVkApi).

### M5 — Сборы (contributions)
- [x] Хук в кроновский переход FUNDRAISING (M4): создание взносов + первичное уведомление о сборе (§6 сценарий 3: сумма, реквизиты treasurer'а, ссылка `/pay/{payment_token}`, remind_no=0).
- [x] `payment/`: создание взносов для всех членов команды, кроме именинника, на `default_amount` (или кастом события); генерация `payment_token` на взнос.
- [x] Поведение при `treasurer_member_id = null` — понятная ошибка админу.
- [x] Публичный `/pay/{payment_token}` (БЕЗ логина): реквизиты treasurer'а + кнопка «Я перевёл» → PENDING → SENT (+ `sent_at`); **rate-limit**.
- [x] Подтверждение treasurer'ом: SENT → CONFIRMED (+ `confirmed_at`, `confirmed_by_member_id`).
- [x] **Права на сумму (решение §13.7):** MEMBER сумму не меняет; редактировать сумму взноса на конкретный ДР могут только **ADMIN команды и treasurer этого сбора**.
- [x] Таблица сбора для treasurer, бейджи статусов (DaisyUI).
- [x] Напоминания несдавшим — повторные `PAYMENT_REMINDER` с увеличением `remind_no`.
- [x] Тесты: создание взносов, `/pay` без регистрации, переходы статусов, права на сумму, права на подтверждение, audit-поля.

> **Примечания реализации M5:**
> - **Хук крона (§6 сценарий 3):** в `BirthdayWorkspaceProcessor.applyTransitionForEvent` после
>   `startFundraisingInternal` → `STARTED`: `PaymentService.createContributionsForEvent` (идемпотентно —
>   уникат `(event_id, payer_member_id)` V6; повторный запуск не дублирует) + `FUNDRAISING_START`
>   каждому плательщику (remind_no=0, канал по VK-правилу) — **в той же транзакции**, что и статусный
>   переход (атомарность: статус + взносы + outbox). Имениннику взносы и `/pay`-ссылки НЕ создаются
>   (anti-spoiler: ссылок на него нет).
> - **treasurer == null (§4.4):** `startFundraisingInternal` возвращает `SKIPPED_NO_TREASURER`
>   (результат, НЕ исключение): событие остаётся в WISH_*, кроном — skip + `log.warn` (не роняет
>   обработку остальных событий/команд). Админ видит предупреждение: warning-бейдж «нет treasurer'а»
>   в списке событий (ADMIN) + алерт на странице события («назначьте ответственного за сбор»).
>   `createEvent`/`createEventInternal` проставляют `treasurer_member_id` из
>   `workspaces.default_treasurer_member_id` (с проверкой членства workspace); переназначение —
>   страница события (ADMIN), допустимо до и после FUNDRAISING.
> - **Эффективные реквизиты:** `BirthdayEvent.customPaymentDetails` (jsonb, `SqlTypes.JSON`,
>   `Map<String, Any>?`) — формат `{method: PHONE_SBP|CARD, account, bank}`, per-field override
>   реквизитов workspace (`payment_method_type`/`payment_account`/`payment_bank_name`); разрешение —
>   `PaymentDetailsResolver` (чистый компонент): один и тот же resolver для страницы `/pay` и контента
>   уведомлений FUNDRAISING_START/PAYMENT_REMINDER (реквизиты не разъезжаются). Partial-override:
>   отсутствующий/невалидный ключ → fallback на workspace. Реквизиты — чувствительные ПДн (PAN не
>   храним, §4.2/§7). **Долг (MINOR-5 ревью M5):** реквизиты (workspace `payment_account`/
>   `payment_bank_name`, event `custom_payment_details`) хранятся **открытым текстом**; шифрование
>   at-rest на уровне приложения — единая задача M6 (см. чек-лист §5 M6).
> - **Формулировка пожелания в контенте сбора (§13.2):** GIFT → «подарок — {текст}»; MONEY С текстом →
>   «деньги — {текст}»; иначе (в т.ч. принудительный MONEY именинника БЕЗ ответа) → «Пожелание не
>   указано — собираем деньгами». **Компромисс реконструкции без payload:** принудительный MONEY
>   (нет ответа) при отправке неразличим от явного WISH_RECEIVED+MONEY без текста (wish_text у MONEY
>   опционален) — обе ветки получают формулировку «собираем деньгами» (итог для плательщика тот же).
> - **`/pay` идемпотентность и гонки (§13.10):** `markSent` — условный native UPDATE
>   `WHERE status='PENDING'` (`ContributionRepository.markSentIfPending`): параллельные POST'ы —
>   ровно один переход PENDING→SENT (+`sent_at`), остальные получают «уже отмечено» БЕЗ изменения
>   `sent_at`; CONFIRMED через `/pay` НЕ отменяется («уже подтверждено», кнопка отсутствует).
>   Контент страницы — только ДАННЫЕ ЭТОГО плательщика (`PayPageData`: имя именинника, дата, сумма,
>   реквизиты, свой статус) — статусы других плательщиков/treasurer-личные/настройки workspace
>   структурно не попадают в модель.
> - **Rate-limit `/pay/*`:** ключ бакета — ТОЛЬКО IP (`$ip|pay`, как /invite и /wish: перебор
>   РАЗНЫХ payment-токенов с одного IP делит один бакет); GET И POST лимитируются; свойство
>   `app.rate-limit.pay-per-minute` (дефолт 10). Путь permitAll в SecurityConfig (префикс `/pay/`
>   покрывает только публичную страницу — KDoc в SecurityConfig о сужении матчера при расширении).
> - **Права на сумму и подтверждение (§13.7):** «ADMIN команды» = роль **ADMIN в конкретном
>   workspace** (`WorkspaceMemberRole.ADMIN`, не системная). Менять сумму/подтверждать могут только
>   ADMIN workspace или treasurer ЭТОГО события; MEMBER и treasurer ДРУГОГО события → 403
>   (`PaymentService.requireCollectionManager`; чужой workspace → 403 — изоляция раньше рендера).
>   **Anti-spoiler (b) (MINOR-1 ревью M5):** залогиненный именинник своего АКТИВНОГО события → 403
>   на всех collection-путях (list/confirm/amount), даже если он ADMIN (предикат `EventSpoilerGuard`
>   — общий с `EventService.listEventsForUser`/`getEventDetail`; COMPLETED — видно). Плюс
>   `updateEventSettings` запрещает treasurer == именинник (`BirthdayMemberTreasurerException` →
>   ошибка поля формы). Сумма > 0: форма (`AmountForm` @Min(1)) + defensive `require` в сервисе.
>   Audit (§13.11): без отдельной таблицы — `status`/`sent_at`/`confirmed_at`/`confirmed_by_member_id`
>   + `updated_at` (в точечных conditional native UPDATE проставляется явно). Повторный confirm на
>   CONFIRMED — no-op с сообщением; confirm PENDING — ошибка («платёж ещё не отмечен»).
>   **Гонки мутаций менеджеров (MINOR-2 ревью M5):** confirm и смена суммы — ТОЧЕЧНЫЕ conditional
>   UPDATE (`ContributionRepository.confirmIfSent` / `updateAmount` по образцу `markSentIfPending`),
>   а не запись всей строки из устаревшего чтения Hibernate — параллельная правка суммы не
>   откатывается подтверждением; 0 строк на confirm — `ConfirmResult.STATUS_CONFLICT` («Статус уже
>   изменился, обновите страницу»). Без `@Version`/миграции (схема не менялась).
> - **Напоминания (§5):** ежедневная обработка в `BirthdayWorkspaceProcessor.applyPaymentReminders`
>   (после переходов): для событий FUNDRAISING с `days_until >= 0` — плательщикам со статусом взноса
>   PENDING enqueue `PAYMENT_REMINDER`, `remind_no = 1 + count(PAYMENT_REMINDER пары (event, member))`
>   (серия через разные remind_no не блокируется уникатом outbox). **Частота — ежедневно до
>   event_date** (решение MVP; COMPLETED/очистка прошлых событий — M6). **Дедуп того же локального
>   дня** — дедуп-карта «утра» крона (`BirthdayCron.processedToday`: команда обрабатывается один раз
>   за локальный день) + уникат `(event_id, member_id, type, remind_no)`; останов — взнос
>   SENT/CONFIRMED (вне выборки PENDING) или событие COMPLETED/прошлое. Ограничение single-instance:
>   после рестарта в тот же день дедуп-карта пуста → возможен повторный enqueue напоминания со
>   следующим remind_no (уникат outbox от этого не защищает) — см. M6 (ShedLock).
>   **День перехода (MINOR-3 ревью M5):** события, перешедшие в FUNDRAISING **в текущем прогоне**,
>   из напоминаний ИСКЛЮЧЕНЫ (id собираются в `applyWindowTransitions` и передаются в
>   `applyPaymentReminders`): в день перехода плательщик получает только FUNDRAISING_START
>   (remind 0), PAYMENT_REMINDER «вы ещё не отметили перевод» в тот же день был бы сбивающим
>   дублем — напоминания начинаются со следующего локального дня.
> - **«Через N дн.» в контенте FUNDRAISING_START — по дате в TZ workspace (MINOR-6 ревью M5):**
>   `NotificationContentBuilder` считает `daysUntil` в `workspaces.timezone` (не UTC — для не-UTC
>   команд у полночи UTC-дата давала расхождение на 1 день; невалидный TZ — defensive fallback UTC).
> - **UI:** страница события `/workspaces/{id}/events/{eventId}` (treasurer-select + кастомные
>   реквизиты, форма — ADMIN; anti-spoiler (b): именинник не видит детали своего активного события —
>   403, COMPLETED видно); длина реквизитов формы — не более 200 символов (`@Size`, MINOR-8 ревью
>   M5); treasurer == именинник → ошибка поля `treasurerMemberId` (MINOR-1); таблица сбора
>   `/workspaces/{id}/events/{eventId}/collections`
>   (treasurer/ADMIN; MEMBER → 403; именинник своего активного события → 403 — MINOR-1): бейджи
>   статусов PENDING «не сдал» / SENT «перевёл» / CONFIRMED «сдал», sent_at/confirmed audit, кнопки
>   «Подтвердить» (для SENT) и inline-форма суммы.
>   Публичная `/pay/{token}` — HTMX-фрагмент `pay :: content` (паттерн /wish), CSRF masked-script
>   layout/base. Время в таблице форматится в DTO (`CollectionRow.sentAtText/confirmedAtText`, UTC) —
>   `#temporals` (thymeleaf-extras-java8time) в проекте не подключён (зависимости не расширяли).

### M6 — Циклы, надёжность, удаление, деплой
- [x] После `event_date` → COMPLETED; новый event (UPCOMING) на следующий год.
- [x] `invite_token`: `invite_token_expires_at` (~7 дней, resend обновляет) и/или хранение хэша — миграция V9 (§13.13, долг M2/MINOR-4 ревью M5).
- [x] Шифрование реквизитов at-rest (workspace `payment_account`/`payment_bank_name` + event `custom_payment_details`) — единая задача (§4.2/§7, MINOR-5 ревью M5).
- [x] **ShedLock / advisory lock** (или явный single-instance) — иначе гонки при нескольких инстансах.
- [x] `spring-session-jdbc` (или осознанный отказ от persistence сессий) — **осознанный отказ** (см. примечания M6).
- [x] **Инвалидация живых сессий после смены/сброса пароля** (через session registry spring-session-jdbc — см. пункт выше; в M1.2 сессии после сброса НЕ инвалидируются).
- [x] **SRI (subresource integrity)** для CDN-ресурсов — M6b1: sha384 + crossorigin для DaisyUI/HTMX (cdn.jsdelivr.net, отдаёт ACAO *); Tailwind — пин versioned URL `/3.4.17` БЕЗ SRI (cdn.tailwindcss.com не отдаёт ACAO, SRI требует CORS-режим — недостижим, доказано в браузере; долг: сборка Tailwind на билде) (см. примечания M6b1).
- [x] **Удаление (решение §13.12):** удаление workspace → cascade всех данных команды; `users` остаются; кнопка **«Удалить аккаунт»** в профиле для полного удаления себя.
- [x] **Бэкапы:** шифрованные, авто-удаление старых копий через 14–30 дней (срок в Политике конфиденциальности); тест восстановления. (M6b2: `scripts/backup.sh` — backup/restore/restore-test; см. примечания M6b2.)
- [x] **CI** (compile+test на PR) + dependabot; обновить Boot до актуального патча, план на 4.0.x. (M6b3a: `.github/workflows/ci.yml` + `.github/dependabot.yml` подготовлены — **активация при пуше на GitHub remote** (сейчас репозиторий локальный, remote пуст); Boot 3.5.3 → **3.5.16** (suite 313/313 зелёный); план на 4.0.x — долг ниже, см. примечания M6b3a.)
- [x] Политику конфиденциальности + условия использования; **РФ-хостинг** (локализация ПДн, §12). (M6b3b: публичные страницы `/privacy` и `/terms` — `legal/LegalController`, точные permitAll-матчеры в SecurityConfig; документы — **ЧЕРНОВИКИ с плейсхолдерами [УКАЗАТЬ: ...]** (реквизиты оператора, провайдер хостинга, email-провайдер, контактный email, дата редакции) — **юрэкспертиза и заполнение плейсхолдеров до прода — ДОЛГ**; ссылки: /privacy рядом с чекбоксом согласия на /register + мини-футер на /login и /register; README — раздел «РФ-хостинг и правовые документы». См. примечания M6b3b.)
- [x] Инфра-гигиена: non-root в Dockerfile, `restart: unless-stopped`, split сетей (frontend/backend), healthcheck app, `certs/` в `.dockerignore`, fail-fast на пустой `DOMAIN`. (M6b2: см. примечания M6b2.)
- [x] **CSP-заголовок** — на уровне приложения (SecurityConfig headers), а не Caddy — тестуемо MockMvc (M6b1; см. примечания M6b1).
- [x] Нагрузочное/интеграционное тестирование ключевых сценариев. (M6b3a: **smoke-уровень** — `scripts/load-test.py` (stdlib, без зависимостей), живой прогон на demo-БД: anonymous N=100 C=5 — 100/100 ok, rps≈630; authenticated (POST /login ×1 с CSRF → 100× GET /dashboard) — 100/100 ok, p95≈23 мс; token-страница /wish/{token} — 8/8 ok (бюджет в пределах rate-limit 10/мин); /pay — пропущена (в demo-БД нет взносов). Полноценное нагрузочное тестирование (k6/JMeter, длительные прогоны, profiling) — **вне scope MVP**, возможный следующий шаг; README «Нагрузочное тестирование».)

> **Примечания реализации (M6a — backend/безопасность):**
> - **Жизненный цикл:** `EventService.completeEventInternal` — любой статус кроме COMPLETED →
>   COMPLETED, идемпотентен (повторный вызов — no-op; cron мог отработать событие дважды); системный
>   актор (admin-путь не нужен). Шаг крона `completePastEvents` (`eventDate < localToday`) — ПОСЛЕ
>   оконных переходов, ДО напоминаний: завершённые события не получают PAYMENT_REMINDER. Событие
>   следующего года уже покрывает существующий `autoCreateEvents` (UPCOMING, ближайший ДР).
>   Anti-spoiler: COMPLETED больше не «активно» → видно имениннику (списки/детали).
> - **TTL инвайт-токена (V9):** решение по §13.13 «TTL и/или хэш» — **TTL на RAW-токене, без хэша**
>   (одноразовость + короткий TTL + rate-limit + ручной отзыв resend'ом — той же модели, что у
>   magic_token/payment_token; хэш добавил бы lookup-flow без выигрыша в модели угроз).
>   `invite_token_expires_at` timestamptz NULLABLE (у погашенных инвайтов `invite_token = null` —
>   TTL не нужен; V9 backfill выставляет expiry строкам с токеном). TTL ≈ 7 дней ставится при
>   создании member'а / CSV-импорте / resend'е (resend обновляет токен И TTL). TTL-гейт — в
>   `MemberClaimService.claim` (до мутаций: отказ без погашения токена) + pre-check в
>   `InviteController` (GET/POST → понятное сообщение `EXPIRED_INVITE_MESSAGE`, а не общее
>   «не найден или устарел»); `InviteExpiredException : InvalidInviteException` (база `open` —
>   общие catch-блоки не ломаются). Legacy-строки без expiry (null) claim не блокируют (defensive).
> - **Шифрование реквизитов at-rest:** AES-256-GCM (`FieldEncryption`; ключ — 32 байта base64,
>   `openssl rand -base64 32`); формат `ENC:v1:` + base64url(iv12||ct||tag16). Конвертеры:
>   `EncryptedStringConverter` (workspace `payment_account`/`payment_bank_name`),
>   `EncryptedPaymentDetailsConverter` (event `custom_payment_details` — **схема jsonb сохранена**,
>   конверт `{"__enc": "ENC:v1:…"}`, миграция не потребовалась). Dual-read: legacy plaintext
>   читается как есть; конвертер шифрует ВСЕГДА, поэтому строка мигрирует на шифртекст при первом
>   РЕАЛЬНОМ UPDATE — при неизменном атрибуте dirty-check UPDATE не выполняет, и plaintext
>   останется в БД до первого реального изменения поля (функционально безопасно: dual-read
>   покрывает чтение; нюанс ревью M6a). Ключ — env `APP_ENCRYPTION_KEY`
>   (`.env.example`/README): prod — fail-fast на пустом/невалидном ключе; dev/test — пустой ключ =
>   passthrough + `log.warn` (шифрование выключено); невалидный ключ (не base64 / не 32 байта) —
>   fail-fast в любом профиле. Статический holder `FieldEncryption.active` — для Hibernate-конвертеров
>   (создаются вне Spring-контекста). Тестовый ключ — в test application.yml.
> - **Advisory lock:** `PgAdvisoryLock` — PostgreSQL session-level `pg_try_advisory_lock` на
>   выделенном соединении пула (удерживается на время блока, освобождение в finally); фиксированные
>   ключи CRON=815401 / SENDER=815402. Try-lock: лок занят другим инстансом — цикл пропускается
>   (без ожидания/очереди). Интегрирован в `BirthdayCron.run()` и `NotificationSender.sendDue()`
>   (claim-окно outbox'а остаётся second-line-of-defence внутри инстанса). ShedLock не принят —
>   новая зависимость не нужна (PG уже есть), семантика для одного лока на цикл эквивалентна.
>   `pg_advisory_unlock` проверяет boolean-результат (false = лок не принадлежал сессии — warn);
>   при SQLException на unlock соединение прерывается (`Connection.abort`), чтобы лок не «уехал»
>   в пул вместе с сессией (MINOR-3 ревью M6a).
> - **Долг: PAYMENT_REMINDER кросс-инстанс (MINOR-1 ревью M6a).** Уникат outbox'а
>   `(event_id, member_id, type, remind_no)` закрывает дубли ОДНОГО remind_no, но `remind_no =
>   1 + count(...)` инкрементится каждым прогоном: второй инстанс, выигравший advisory-лок позже
>   в тот же локальный день, поставит дубль PAYMENT_REMINDER (уникат не коллидирует). БД-дедуп по
>   `created_at >= начало локального дня` НЕ введён: `created_at` пишется `@CreationTimestamp`
>   (реальное время JVM), а тесты крона используют backdated `MutableClock` (июнь 2026) — любой
>   «created today»-гейт либо всегда срабатывает (ломает ежедневный инкремент remind_no в
>   ContributionFlowTest — проверено экспериментально), либо никогда (регресс-тест на два прогона
>   в один день становится невыразимым). Для single-node MVP (advisory-лок + dedup-карта) сценарий
>   недостижим; при переходе на несколько нод — либо clock-driven `created_at` в outbox, либо
>   ShedLock-стиль дедупа по `(key, day)` в отдельной таблице.
> - **spring-session-jdbc — осознанный отказ:** персистентность сессий между рестартами не является
>   продуктовым требованием (single-instance, advisory lock); таблица + сериализация сессий — оверхед
>   без выгоды. In-memory реестр `UserSessionRegistry` (userId → сессии) закрывает требование M6 —
>   инвалидацию живых сессий при смене/сбросе пароля и удалении аккаунта.
> - **Инвалидация сессий:** `UserSessionTrackingFilter` (order `DEFAULT_FILTER_ORDER+10` — после
>   security-цепи) регистрирует сессии на аутентифицированных запросах; очистка реестра —
>   `HttpSessionEventPublisher`-бин + слушатель `HttpSessionDestroyedEvent` (нет утечек при
>   истечении/инвалидации сессии). `PasswordResetService.resetPassword` и `UserService.deleteAccount`
>   гасят ВСЕ сессии пользователя (изоляция: чужие сессии не затрагиваются).
> - **Удаление (§13.12):** workspace — только ADMIN (иначе `AccessDenied`):
>   `WorkspaceService.deleteWorkspace` чистит `users.last_active_workspace_id` (указывает на удалённый
>   ws) → `deleteById` (каскады БД: members → events → contributions/notification_logs); `users` НЕ
>   удаляются (мультикомандность). Аккаунт — `UserService.deleteAccount`: учётка + `auth_tokens`
>   (CASCADE), `workspace_members.user_id → NULL` (SET NULL — запись-коллега остаётся данными
>   команды), сессии гасятся. Роуты: POST `/workspaces/{id}/delete` (→ `/dashboard`), POST
>   `/profile/delete` (→ `/login?account-deleted`); кнопки в dashboard.html (ADMIN-gated через
>   `activeRole`) и profile.html, с JS-confirm.
> - **Тесты:** EventLifecycleTest, AdvisoryLockTest, InviteTokenTtlTest, PaymentEncryptionTest,
>   SessionInvalidationTest, WorkspaceDeletionTest, AccountDeletionTest; FlywaySchemaTest дополнен
>   проверкой V9 (9 миграций, `invite_token_expires_at` timestamptz nullable); BirthdayCronTest —
>   обновлённое ожидание: прошедшее событие теперь COMPLETED (изменение поведения M6).

> **Примечания реализации (M6b1 — frontend-безопасность: SRI/пиннинг CDN + CSP):**
> - **Inline-скрипт CSRF → `static/js/csrf-htmx.js`** (дословный перенос, комментарии про
>   raw/masked и X-XSRF-TOKEN сохранены); фрагмент `layout/base :: scripts` подключает его
>   `<script th:src>` в конце body БЕЗ defer (порядок после HTMX сохранён). Все шаблоны
>   подключают фрагмент `scripts` — покрываются автоматически.
> - **onsubmit-confirm → `static/js/confirm-forms.js` + `data-confirm`** (dashboard «Удалить
>   команду», profile «Удалить аккаунт», members/list «Удалить коллегу»): inline-атрибуты
>   governed `script-src` (level 3: script-src-attr → fallback script-src) → CSP без
>   'unsafe-inline' их заблокировала бы. Делегированный listener на document отменяет submit
>   при отказе confirm — поведение эквивалентно `onsubmit="return confirm(...)"`.
> - **SRI:** DaisyUI 4.12.24 + HTMX 2.0.4 (cdn.jsdelivr.net) — `integrity` sha384 от реального
>   контента CDN (`curl | openssl dgst -sha384 -binary | openssl base64 -A`),
>   `crossorigin="anonymous"` — работают: jsdelivr отдаёт `Access-Control-Allow-Origin: *`.
>   **Tailwind Play CDN — SRI НЕДОСТИЖИМ (исправление после живой браузерной верификации):**
>   браузер требует CORS-режим для проверки SRI кросс-доменного скрипта, а
>   `cdn.tailwindcss.com` НЕ отдаёт `Access-Control-Allow-Origin` — обе конфигурации
>   блокируются (проверено в браузере): `integrity`+`crossorigin` → «blocked by CORS policy:
>   No 'Access-Control-Allow-Origin' header»; `integrity` без `crossorigin` → «resource
>   requires the request to be CORS enabled to check the integrity» → скрипт заблокирован,
>   Tailwind-утилиты (max-w-md, mx-auto, p-4…) не применяются. **Митигация:** пин
>   versioned URL `https://cdn.tailwindcss.com/3.4.17` (bare-URL 302-редиректит на `/3.4.17`
>   — канонический артефакт, контент стабилен). Failure-mode при отзыве версии с CDN —
>   потеря Tailwind-CSS (страница функциональна, DaisyUI-классы целы). **ДОЛГ:** сборка
>   Tailwind на билде / self-hosting (отдельный раунд, НЕ реализован).
> - **CSP (SecurityConfig `headers().contentSecurityPolicy`, app-level — НЕ в Caddyfile;
>   тестуемо MockMvc):** `script-src 'self' https://cdn.tailwindcss.com https://cdn.jsdelivr.net`
>   (inline-скриптов нет — 'unsafe-inline' НЕ добавлен); `style-src 'self' 'unsafe-inline'
>   https://cdn.jsdelivr.net` ('unsafe-inline' нужен: Play CDN инъектирует `<style>` рантаймом);
>   `img-src 'self' data:`; `font-src 'self' data:`; `connect-src 'self'` (HTMX same-origin);
>   `frame-ancestors 'none'`; `base-uri 'self'`; `form-action 'self'`; `object-src 'none'`.
>   Дефолтные заголовки Spring Security (nosniff, X-Frame-Options DENY, cache) не тронуты;
>   edge-заголовки Caddy (HSTS/nosniff/X-Frame-Options/Referrer-Policy) не дублируются
>   намеренно (следующие раунды).
> - **Тесты:** SecurityHeadersTest (CSP на /login и /dashboard, статик 200, SRI-атрибуты
>   DaisyUI/HTMX + reverse-guard для Tailwind: src=`/3.4.17`, integrity/crossorigin отсутствуют,
>   регрессия «нет inline-`<script>`/on*-обработчиков»); HtmxCsrfTest — без изменений
>   (поведение HTMX/CSRF не менялось).

> **Примечания реализации (M6b2 — инфра-гигиена Docker + бэкапы):**
> - **Dockerfile non-root:** рантайм-база `eclipse-temurin:21-jre` (Ubuntu) — минимальный
>   риск против alpine/musl. curl УЖЕ присутствует в базовом образе (эмпирически проверено:
>   `/usr/bin/curl` в temurin:21-jre из коробки, базовый слой сам ставит curl/wget/gnupg)
>   — healthcheck в compose работает без доустановки. Первичная доустановка curl через
>   apt-get была избыточной и УДАЛЕНА по ревью (минус ~10 МБ и минута сборки).
>   Непивилегированный пользователь `app` (system, nologin), `COPY --chown`, `USER app`.
>   Живая проверка: `docker compose exec app id` → `uid=999(app)`; после удаления apt-слоя —
>   `docker run --rm --entrypoint sh <образ> -c 'command -v curl && id'` → curl найден,
>   uid=999(app). Build-стадия и кэширование слоёв зависимостей не тронуты.
> - **compose:** `restart: unless-stopped` всем трём сервисам; split сетей
>   `frontend` (caddy+app) / `backend` (app+postgres) — БД и Caddy не видят друг друга;
>   healthcheck app — `curl -fsS /actuator/health` (interval 10s, timeout 5s, retries 10,
>   start_period 60s — JVM-старт); caddy `depends_on: app: condition: service_healthy`
>   (было просто `- app`). Пробросы env добавлены: `APP_ENCRYPTION_KEY` (M6a),
>   `MAIL_SSL_ENABLE`/`MAIL_STARTTLS` (SMTP-TLS, коммит 1503b77), `SESSION_COOKIE_SECURE`
>   (дефолт true — за Caddy/HTTPS). **Отклонение от ТЗ:** MAIL_* проброшены с явными
>   дефолтами `false`/`true`, а НЕ пустой строкой — пустое значение переопределило бы
>   дефолт application.yml и выключило бы STARTTLS (порт 587 — Gmail и т.п.).
> - **.dockerignore:** добавлены `certs/` (КРИТИЧНО — dev-сертификаты/ключи не должны
>   ехать в контекст и слои образа), `.tools/`, `.opencode/`, `.playwright-mcp/`,
>   `opencode.json`, `backups/`; существующие записи сохранены.
> - **Fail-fast DOMAIN (2 эшелона):** (1) `scripts/run.sh` prod — ОБЕ ветки (стек и
>   `--host`): `require_domain()` после загрузки `.env`, пусто → понятная ошибка + exit 1
>   (проверено: exit=1 в обоих вариантах; dev не тронут). (2) `docker/Caddyfile` (prod) —
>   site-address `{$DOMAIN}` БЕЗ дефолта `:localhost` + в compose DOMAIN для caddy
>   `${DOMAIN:-}` (без дефолта): пустой DOMAIN → пустой site-address → Caddy падает на
>   старте (живая проверка: контейнер ушёл в Restarting; после восстановления — 200).
>   Caddyfile.dev имеет собственный дефолт `{$DOMAIN:localhost}` — dev-путь не затронут.
>   Нюанс: ошибка Caddy при пустом DOMAIN звучит как «unrecognized global option»
>   (парсинг-артефакт пустого site-address) — важно сам факт падения, а не формулировка.
> - **ACME-хаpденинг (M6b2, доработка по ревью):** (1) `docker/Caddyfile` —
>   `email {$ACME_EMAIL:admin@localhost}`: раньше `{$ACME_EMAIL:}` при пустой
>   ACME_EMAIL ронял ПАРСЕР Caddy («wrong argument count after 'email'») ещё до
>   site-блоков — ломался даже localhost-старт; fallback лишь защищает парсер.
>   (2) `scripts/run.sh` prod-СТЕК — `require_acme_email()`: DOMAIN задан, НЕ
>   localhost, ACME_EMAIL пуста → fail-fast с понятным сообщением (по образцу
>   require_domain); для localhost local CA — email не нужен; prod --host не
>   тронут (Caddy не запускает). Проверено: `caddy validate` с пустым ACME_EMAIL
>   для DOMAIN=localhost и DOMAIN=example.com → Valid configuration; harness
>   ветки require_acme_email (4 кейса). Caddyfile.dev НЕ тронут.
> - **Бэкапы (`scripts/backup.sh`):** режимы `backup` / `restore <file>` /
>   `restore-test [file]`. Шифрование: `openssl enc -aes-256-cbc -pbkdf2 -salt -md sha256
>   -iter 20000` — явные `-md`/`-iter`, т.к. дефолты различаются у реализаций openssl
>   (LibreSSL/OpenSSL 1.x/3.x); `-pbkdf2` эмпирически проверен на macOS (LibreSSL 3.3.6 —
>   поддерживается). Доступ к PG: контейнер резолвится через `docker compose ps -q
>   postgres`, переопределение `BACKUP_PG_CONTAINER` (smoke-тесты, dev-db compose).
>   Retention: `find -mtime +BACKUP_RETENTION_DAYS` (дефолт 30; вне 14–30 — warning;
>   PLAN §13.12). Файлы: `backups/birthday-<timestamp>.dump.enc`; запись через `.part`
>   (перенос только при успехе пайплайна). `restore-test`: scratch-БД
>   (`birthday_restore_test`) — drop/create/restore/проверка читаемости (таблицы в public
>   схеме)/drop — боевые данные не затрагиваются. `.env` загружается с приоритетом
>   явного env (иначе нельзя переопределить POSTGRES_DB/контейнер без правки .env).
>   Доработки по ревью (MINOR): (a) guard `BACKUP_SCRATCH_DB != POSTGRES_DB` СРАЗУ
>   после резолва переменных, до любых обращений к БД — опечатка в .env (scratch =
>   боевая БД) больше не снесёт боевые данные DROP'ом; (b) `.part`-обрубки: trap EXIT
>   в do_backup удаляет временный файл при любом выходе (ошибка/SIGINT/SIGTERM),
>   retention дополнительно матчит `*.dump.enc.part` — страховка от SIGKILL (не
>   ловится ничем); (c) trap EXIT в do_restore_test — best-effort `drop_scratch_db`
>   при любом выходе из функции (падение psql-проверки под set -e раньше осиротело бы
>   scratch-БД); explicit drop happy path сохранён для точности сообщения.
>   Makefile: цели `backup` / `backup-restore-test` (секция «Бэкапы»); README — раздел
>   «Бэкапы» (пользование, пример cron — сам cron НЕ устанавливается, retention,
>   восстановление); `.env.example` — BACKUP_ENCRYPTION_KEY/BACKUP_DIR/BACKUP_RETENTION_DAYS;
>   `.gitignore` — `backups/`.
> - **Smoke бэкапов (эмпирически, изолированно):** временный контейнер
>   `bday-backup-smoke` (postgres:17-alpine, БЕЗ host-портов): таблица+строки → backup →
>   маркер НЕ найден в шифртексте (`grep -a`) → дешифровка = валидный PGDMP
>   (`pg_restore --list`) → неверный ключ → ошибка дешифровки → retention удалил фейковый
>   «старый» файл (touch -t, mtime 45 дн.) → restore-test (scratch восстановлена, 1
>   таблица, удалена; боевая БД не тронута) → restore в боевую (строка с маркером
>   восстановлена). Дополнительно: backup дефолтного пути на живом стеке (compose-резолв +
>   `.env`): 8 таблиц реальной схемы, restore-test OK. Контейнер и артефакты удалены.
> - **Живой стек (Colima):** `docker compose build` OK (build-стадия закэширована,
>   runtime пересобран); `up -d --build --wait` → все healthy; app `uid=999(app)`;
>   split сетей подтверждён `docker network inspect` (frontend: caddy+app; backend:
>   app+postgres); postgres без host-портов (`docker port` пусто); `curl -sk
>   https://localhost/login` → 200 (+ HTTP→HTTPS 308, edge-заголовки HSTS/nosniff/XFO/
>   Referrer-Policy); в конце `docker compose down` БЕЗ `-v` (тома сохранены).
> - **Исправлено по итогам верификации:** в backup.sh был двойной `dirname`
>   (`SCRIPT_DIR` уже содержал путь к корню проекта, `PROJECT_DIR` поднимался на уровень
>   выше) → `.env` и compose-проект не находились; исправлено на канонический паттерн
>   (`generate-dev-certs.sh`). Smoke-тест изначально проходил только благодаря явным
>   env-переопределениям — после исправления перепрогон зелёный.

> **Примечания реализации (M6b3a — CI/dependabot + Boot-патч + нагрузочный smoke):**
> - **CI (`.github/workflows/ci.yml`):** триггеры `pull_request` (branches: main) +
>   `push` (main); раннер ubuntu-latest (Docker для Testcontainers из коробки —
>   env-костыли Colima НЕ нужны); JDK 21 Temurin через setup-java — совпадает с
>   toolchain build.gradle.kts и `gradle/gradle-daemon-jvm.properties` (toolchainVersion=21):
>   демон стартует сразу на 21, foojay-скачивание на раннере не требуется. Кэш
>   `~/.gradle/caches` + `~/.gradle/wrapper` (actions/cache, ключ по хэшу
>   *.gradle.kts + wrapper/daemon-пропертей, restore-keys по префиксу ОС). Команда —
>   **`./gradlew build`** (обоснование: build = assemble + check, check включает test —
>   одна команда покрывает «compile+test» из плана И проверку упаковки bootJar;
>   тесты — обязательная часть quality gate). concurrency: group per ref,
>   cancel-in-progress только для PR; `permissions: contents: read`; timeout 20 мин.
>   **ВАЖНО: репозиторий пока ЛОКАЛЬНЫЙ (git remote пуст) — workflow/dependabot НЕ
>   активны; активируются автоматически при первом пуше на GitHub** (шапка workflow
>   дублирует это предупреждение). Реальная валидация workflow возможна только на
>   раннере GitHub — до первого пуша файл остаётся заделом.
> - **Dependabot (`.github/dependabot.yml`):** ecosystems `gradle` (directory /,
>   weekly, open-pull-requests-limit 5) + `github-actions` (weekly). **Без renovate** —
>   для MVP достаточно dependabot (пометка: renovate окупается group-режимами/dashboard
>   на больших репозиториях — вернуться к вопросу при росте зависимостей).
> - **Boot-патч 3.5.3 → 3.5.16:** источник — Maven Central metadata
>   (`spring-boot-starter-parent/maven-metadata.xml`, lastUpdated 2026-12-17):
>   последний патч ветки 3.5.x — **3.5.16**; ветки 3.6.x в metadata НЕТ (сразу после
>   3.5.16 идут 4.0.0-M1+), т.е. «3.5.x EOL + есть 3.6.x» — не подтвердилось, переход
>   на 4.x не выполнялся (по ТЗ — unilateral-прыжок запрещён). Разрешённые версии после
>   апгрейда (проверено `gradlew dependencies`): spring-boot 3.5.16, spring-framework
>   6.2.19. **Полный suite: 313 тестов, 0 failures/0 errors — зелёный** (Testcontainers,
>   `./gradlew test --rerun`, ~2м40с). Testcontainers-пины 1.21.4 в build.gradle.kts
>   не тронуты (комментарий про Docker Engine 29 актуален). src/main и src/test НЕ
>   менялись — патч биндинги не сломали.
> - **План на Spring Boot 4.x (изначально — 4.0.x) — ДОЛГ (НЕ реализован):**
>   *Целевая версия:* metadata на 26.12.2026 уже содержит 4.1.x/4.2.x (latest 4.2.1) —
>   при наступлении триггеров пересмотреть цель перед миграцией (не целиться слепо в 4.0.x).
>   *Триггеры для миграции:* (1) выход 3.5.x из OSS-поддержки (дальше — платная
>   коммерческая поддержка VMware Tanzu, для MVP не нужна); (2) 4.0.x стабилен ≥6 мес
>   и принят экосистемой (Thymeleaf/Testcontainers/Kotlin-плагины); (3) потребность в
>   virtual threads/Jakarta EE 11-фичах.
>   *Шаги миграции:* (1) мажор-апгрейд плагина `org.springframework.boot` +
>   `io.spring.dependency-management` (проверить совместимость с Gradle 9.x);
>   (2) **Spring Framework 7 / Jakarta EE 11** — javax→jakarta уже выполнен в 3.x,
>   смотреть: удалённые deprecated API (deprecated в Spring 6.x удалены в 7), смену
>   дефолтов (e.g. `server.forward-headers-strategy`, поведение CSRF-обработчиков);
>   (3) **Spring Security 7** — пересмотреть SecurityConfig (lambda DSL уже используется;
>   проверить CookieCsrfTokenRepository/XorCsrfTokenRequestAttributeHandler, formLogin-
>   дефолты, интеграцию UserSessionRegistry); (4) **Thymeleaf** — совместимость шаблонов
>   (extras java8time не подключён — не затронут); (5) **Testcontainers** — минор-апгрейд
>   под BOM 4.0.x (пины 1.21.4 пересмотреть); (6) Hibernate 7.x (Boot 4) — проверить
>   native-queries (enum-касты), конвертеры шифрования (FieldEncryption), ddl-auto=validate;
>   (7) Kotlin-плагины 2.2.x — совместимость с Boot 4 BOM; (8) полный suite + smoke
>   (load-test.py) на живой БД; (9) бамп зафиксированных версий в docs.
>   Ориентир: 4.0.x уже GA (4.0.11 в metadata на 2026-12) — миграция выполнима, но это
>   отдельный раунд с ревью, не патч.
> - **Нагрузочный smoke (`scripts/load-test.py`):** stdlib-only (urllib +
>   concurrent.futures + statistics — без numpy/внешних зависимостей). Фазы: anonymous
>   (дефолтный микс /login, /js/csrf-htmx.js, /js/confirm-forms.js, /verify-email — без
>   токена рендерит страницу ошибки, HTTP 200 = успех; свой микс через --endpoints);
>   authenticated (--authenticated: ОДИН POST /login с CSRF — masked-значение из скрытого
>   поля _csrf формы, fallback meta[name="_csrf"]; сессия из cookie jar; затем N×
>   GET /dashboard с session-cookie; POST НЕ повторяется — rate-limit 10/мин);
>   token-страницы (--wish-token/--pay-token или env LOAD_WISH_TOKEN/LOAD_PAY_TOKEN —
>   бюджет --token-requests default 8 НА эндпоинт, в пределах rate-limit 10/мин на IP;
>   без токенов фаза пропускается с пометкой). Метрики: total/ok/errors по фазе и
>   эндпоинту, rps, min/avg/p95 (nearest-rank). Quality gate: exit 1 при error-rate >
>   --max-error-rate (default 5%); exit 2 — ошибка запуска (health не отвечает/логин не
>   прошёл). Дефолты умеренные: N=100, C=5, duration-cap 120с. Makefile-цель `load-test`
>   (URL/REQUESTS/CONCURRENCY переопределяются); README — раздел «Нагрузочное
>   тестирование» (назначение, запуск, пример вывода, честная пометка про k6/JMeter —
>   вне scope MVP).
> - **Живой smoke (demo-БД bday-pg :5433, bootRun, планировщик APP_SCHEDULER_ENABLED=false):**
>   anonymous N=100 C=5 — **100/100 ok, errors=0, rps≈630, min/avg/p95 ≈ 1/8/6 мс**
>   (хвосты по /login и /verify-email ~100+ мс — холодный старт: первая рендер-итерация
>   Thymeleaf); token /wish/{magic_token} (валидный токен UPCOMING-события, страница
>   «приём закрыт», GET — только чтение) — **8/8 ok, p95≈70 мс**; authenticated
>   (admin@live-test.ru) — **POST /login → 302 (138 мс, сессия установлена), 100/100
>   GET /dashboard ok, rps≈330, min/avg/p95 = 7/15/23 мс**. Итог: 208/208 ok,
>   error-rate 0% → PASS (exit 0). /pay-фаза пропущена — в demo-БД 0 взносов
>   (payment-токенов нет). Демо-БД НЕ мутирована (счётчики до/после: users=1,
>   events=4, contributions=0, notification_logs=0; Flyway: «Schema is up to date,
>   no migration necessary»). bootRun убит после smoke (порт 8080 освобождён,
>   graceful shutdown).
> - **Сопутствующее:** README — раздел «Нагрузочное тестирование» + стек-строка
>   3.5.3→3.5.16; Makefile — цель `load-test` (+.PHONY); остальной Makefile/скрипты
>   (run.sh/setup.sh/jdk.sh/backup.sh), docker/, Caddyfile*, compose, .env.example —
>   НЕ тронуты. AGENTS.md stack-строка (3.5.3) оставлена как исторический снимок M0
>   (вне объёма раунда — синхронизировать при следующем контакте с документом).

> **Примечания реализации (M6b3b — правовые документы + публичные страницы):**
> - **Контроллер — новый пакет `com.birthday.app.legal` (`LegalController`):** package-by-feature,
>   но НЕ внутри `user/` — страницы не принадлежат домену пользователей: это публичные документы
>   сервиса, доступные до авторизации (consent-ссылка с /register даётся ДО создания аккаунта).
>   GET /privacy → "privacy", GET /terms → "terms"; бизнес-логики нет, статические шаблоны.
> - **SecurityConfig:** `/privacy` и `/terms` добавлены в permitAll ТОЧНЫМИ матчерами (не
>   wildcards — под путями нет защищённых эндпоинтов; KDoc цепочки фильтров дополнен: почему
>   permitAll + предупреждение о расширении на подпути). Порядок матчеров не менялся — новые
>   пути добавлены рядом с `/error`, до `/css/**`; существующие matcher'ы (включая ширину
>   `/wish/**`, `/pay/**`, `/invite/**` — MINOR-4 ревью M3) не тронуты. RateLimitFilter на эти
>   пути не распространяется (ограничивает только /register, /login, /forgot-password и
>   токен-страницы) — 429 на правовые страницы не приходит.
> - **Шаблоны `privacy.html` / `terms.html`:** публичные — layout-фрагменты `head`/`navbar`/
>   `scripts` как у login/register (navbar на публичных страницах сам скрывает блок авторизации —
>   `th:if="${isAuthenticated}"`). Стиль: карточка DaisyUI, читаемая ширина `max-w-3xl`,
>   оглавление-якоря на /privacy (`#operator`, `#data`, ... — обычные `#`-ссылки, CSP-safe).
>   **БЕЗ inline-скриптов и обработчиков** (CSP script-src без 'unsafe-inline') — регрессию
>   ловит LegalPagesTest тем же regex-паттерном, что SecurityHeadersTest M6b1. Дисклеймер
>   «Документ — черновик; до боевой эксплуатации требуется юридическая экспертиза» — alert-баннером
>   в шапке и подписью в подвале каждой страницы.
> - **Содержание (ЧЕСТНЫЙ черновик по фактам кода, без выдуманных реквизитов):**
>   политика — оператор (плейсхолдеры), состав данных (пароли — только BCrypt-хэши; vk_user_id —
>   субъект указывает сам при активации по /invite/{token} или в профиле «Подключить VK», либо
>   админ вносит при CSV-импорте как контакт без разрешения на сообщения; реквизиты at-rest
>   AES-256-GCM), цели, основания 152-ФЗ
>   (согласие регистрации + claim-flow /invite/{token} + аттестация админа «не против»),
>   локализация (ч. 5 ст. 18 152-ФЗ, серверы в РФ, трансграничной передачи нет), защита
>   (изоляция workspace, HTTPS/HSTS, rate-limit, CSRF, минимизация), cookie ТОЛЬКО технические
>   (сессия + XSRF-TOKEN; аналитика/трекинг НЕ используются), сроки/удаление (workspace →
>   каскад; «Удалить аккаунт» — членства с user_id→NULL, данные команд сохраняются; бэкапы
>   шифрованные, авто-удаление = BACKUP_RETENTION_DAYS (по умолчанию 30; рекомендуемый
>   диапазон 14–30), права субъекта,
>   изменения политики; условия — предмет (платежи НЕ обрабатываются — переводы напрямую по
>   реквизитам treasurer'а), аккаунт, роли (админ/участник + claim-flow), допустимое использование,
>   сборы (Сервис не сторона переводов), «как есть» без SLA, ответственность в пределах права,
>   изменения условий, удаление, применимое право РФ.
> - **Плейсхолдеры [УКАЗАТЬ: ...] (заполнить + юрэкспертиза ДО прода):** наименование/ИП +
>   ИНН/ОГРН + адрес оператора; провайдер хостинга (РФ-датацентр); email-провайдер (Unisender Go /
>   DashaMail / Mailopost / Яндекс 360 — §9 PLAN); email для запросов субъектов ПДн; дата редакции
>   обоих документов.
> - **UI-ссылки:** /register — ссылка «политике конфиденциальности» (target=_blank, rel=noopener)
>   ОТДЕЛЬНЫМ абзацем рядом с чекбоксом согласия (вне `<label>` — клик по ссылке внутри label
>   переключал бы чекбокс); /login и /register — мини-футер «Политика конфиденциальности ·
>   Условия использования» (одна строка, без inline-JS). Остальные шаблоны НЕ тронуты.
> - **Тесты:** `legal/LegalPagesTest` (6 тестов): публичность /privacy и /terms без аутентификации
>   → 200 + ключевые фрагменты («152-ФЗ», «черновик», «юрэкспертиза», «НЕ обрабатывает платежи»,
>   «[УКАЗАТЬ»); CSP-заголовок на правовых страницах; CSP-регрессия (нет inline-скриптов/
>   обработчиков); ссылка /privacy на /register; мини-футер на /login и /register. Класс делит
>   default-контекст (GET-only, rate-limit не применяется) — новый контекст не плодит.
> - **README:** раздел «РФ-хостинг и правовые документы» (§12): РФ-датацентр (локализация ПДн),
>   email-провайдер РФ + SPF/DKIM/DMARC (§9 PLAN), APP_ENCRYPTION_KEY, бэкапы retention
>   (по умолчанию 30; рекомендуемый диапазон 14–30),
>   правовые документы — черновики с [УКАЗАТЬ], юрэкспертиза до прода, /privacy и /terms публичны.
> - **Ограничения соблюдены:** docker/, .github/, scripts/, Makefile, build.gradle.kts, gradle/,
>   миграции, static/js/*, compose, Caddyfile*, .env.example — НЕ тронуты; SecurityConfig —
>   только два точных permitAll-пути + KDoc. Коммиты не выполнялись (по задаче).
> - **ДОЛГ (ревью M6b3b — зафиксировано, НЕ реализовывать в этом раунде):** `payment_token` —
>   нет TTL и инвалидации: PLAN §4/§7 заявляли «одноразовый», фактически V6 без колонки expires —
>   `/pay/{token}` работает, пока взнос существует (гибнет каскадно при удалении команды/
>   плательщика), действие «Я перевёл» возможно только до подтверждения treasurer'ом (markSent
>   идемпотентен PENDING→SENT). Единая задача на будущий раунд: TTL или явная инвалидация токена.
> - **QUESTION ревью:** внутреннее противоречие privacy §5/§6 про хранение данных колеги до
>   активации (хранение до активации — тоже обработка ПДн) — текст документов НЕ менять
>   (покрывается дисклеймером черновика), согласовать при юрэкспертизе.
> - **Правки после ревью M6b3b (NEEDS_REWORK → устранено):** CRITICAL-1 — vk_user_id приведён к
>   фактическим источникам (субъект сам: активация /invite/{token} + профиль «Подключить VK»;
>   админ: CSV-импорт как контакт без разрешения на сообщения); CRITICAL-2 — payment_token без
>   TTL: формулировка по факту кода (страница валидна, пока взнос существует; «Я перевёл» — до
>   подтверждения treasurer'ом; гасится каскадом); MINOR-1 — оговорка treasurer'а в terms;
>   MINOR-2 — retention «по умолчанию 30, рекомендуемый диапазон 14–30» (вне диапазона скрипт
>   предупреждает, но продолжает); MINOR-3 — пароль передаётся по HTTPS (не хранится открыто).
>   Примечания PLAN синхронизированы с исправленными формулировками. Suite 319/319.

---

## 6. Ключевые сценарии (data flows)

### Сценарий 1: настройка команды и заведение коллег
- `WorkspaceService.create()` → workspace (+`timezone`), `invite_code`.
- Админ заводит members (имя, ДР, рабочий email) с аттестацией «коллега не против» → генерится `invite_token`, уходит инвайт `/invite/{token}`.
- Админ выбирает `default_treasurer_member_id`, заполняет реквизиты (`payment_method_type`, `payment_account` — без PAN, `payment_bank_name`).
- Если у treasurer'а скоро ДР — в карточке события переопределить `treasurer_member_id` и `custom_payment_details`.

### Сценарий 2: активация колеги и опрос именинника
1. **Claim-flow:** коллега открывает `/invite/{token}` → ставит пароль, опц. «Подключить VK», даёт согласие на ПДн → `user_id` связся, `consent_given_at`.
2. Cron по **окну** (`days_until <= ask_wish_days_before` в локальном TZ команды) переводит event UPCOMING → WISH_REQUESTED, генерит `magic_token` + expiry.
3. Отправляет (**VK если `vk_messages_allowed`, иначе Email**) ссылку `https://{domain}/wish/{magic_token}` (outbox).
4. Именинник открывает `/wish/{token}` без логина, выбирает GIFT (текст/ссылка) или MONEY → WISH_RECEIVED. Проверка срока токена.

### Сценарий 3: сбор средств
1. Cron по окну (`days_until <= start_fundraising_days_before`) переводит в FUNDRAISING; если статус ещё WISH_REQUESTED (нет ответа) — ставит `wish_type = MONEY`. Создаёт `contributions` для всех кроме именинника (с `payment_token`).
2. Уведомление всем (кроме именинника): «Через неделю ДР у X. [Пожелание: ... / Пожелание не указано — собираем деньгами]. Скидываемся по {amount} ₽. Реквизиты: {payment_details}. Отметить перевод: `/pay/{payment_token}`».
3. Коллега (в т.ч. **без регистрации**) открывает `/pay/{payment_token}`, видит реквизиты и жмёт «Я перевёл» → status=SENT (+`sent_at`).
4. Treasurer видит таблицу, жмёт «Подтвердить» → CONFIRMED (+`confirmed_at`, `confirmed_by_member_id`). Сумму взноса меняют только ADMIN/treasurer этого сбора.

---

## 7. Безопасность (чеклист)

- **Сессии + CSRF:** серверные сессии; `CookieCsrfTokenRepository`: cookie `XSRF-TOKEN` хранит **RAW**-токен, но заголовок **`X-XSRF-TOKEN`** должен нести **маскированное** значение из `meta[name="_csrf"]` / hidden `_csrf` (дефолт Security 6.x — `XorCsrfTokenRequestAttributeHandler`, BREACH-защита; raw из cookie в заголовке → 403). HTMX-скрипт читает meta (layout/base.html).
- **CSP + SRI (M6b1):** `Content-Security-Policy` выставляется SecurityConfig (app-level, тестуемо MockMvc), не Caddy. script-src **без** 'unsafe-inline' (inline-скрипты/обработчики вынесены в static/js); style-src с 'unsafe-inline' (Play CDN Tailwind инъектирует `<style>` рантаймом). CDN-ресурсы — только cdn.tailwindcss.com (versioned `/3.4.17`) + cdn.jsdelivr.net. SRI (sha384) + crossorigin — для DaisyUI/HTMX (jsdelivr, ACAO *); Tailwind — пин версии БЕЗ SRI (cdn.tailwindcss.com без `Access-Control-Allow-Origin`, SRI требует CORS-режим — недостижим, доказано в браузере; долг: сборка Tailwind на билде).
- **Изоляция workspace (решение §13.8 — без RLS):** обязательная передача `workspaceId` во все запросы к
  репозиториям; проверка на уровне сервисов. RLS **не используем** (конфликт с Hibernate и фоновыми
  `@Scheduled` без веб-сессии). Изоляцию покрывают **интеграционные тесты** (доступ к чужим данным → 403/пусто).
- **Anti-spoiler (оба пути):** (a) `/wish/{token}` — только своя форма; (b) **залогиненный именинник не
  видит своё активное событие** в дашборде/списках/статусах взносов. На уровне сервисов и шаблонов + тесты.
- **Токены (magic_token, payment_token, invite_token, auth_tokens):** криптостойкие (≥128 бит), уникальные;
  **TTL обязателен**; в БД — хэши там, где это уместно (auth_tokens); публичные эндпоинты
  `/wish`, `/pay`, `/invite` — под **rate-limit**; payment_token одноразовый.
- **Пароли:** **BCrypt** (`BCryptPasswordEncoder`), никогда в открытом виде.
- **Password reset:** через `auth_tokens` (хэш, TTL, одноразовость).
- **Реквизиты/платежи:** не хранить полный PAN карты (PCI DSS) — маска/последние 4 + банк или телефон СБП;
  `payment_account`/`payment_bank_name`/`custom_payment_details` шифровать at-rest.
- **152-ФЗ (ПДн) — решения §13.1/13.12:**
  - минимизация: храним только имя, ДР, рабочий email (+ vk_user_id при подключении); ничего лишнего;
  - **основание обработки ПДн коллег:** аттестация админа при добавлении + **самостоятельное согласие
    коллеги при активации по `/invite/{token}`** (`users.consent_given_at`);
  - **локализация:** ПДн граждан РФ — на серверах в РФ (ст. 18 152-ФЗ) → РФ-хостинг (§12);
  - удаление: workspace → cascade данных команды; `users` остаются (мультикомандность); кнопка
    «Удалить аккаунт» для полного удаления; **шифрованные бэкапы с авто-удалением через 14–30 дней**;
  - отзыв согласия, уточнение/блокировка ПДн, маскирование ПДн в логах.
- **Rate limiting:** Bucket4j/фильтр на регистрацию, логин, `/wish`, `/pay`, `/invite` (задача в M1).
- **Валидация:** все входные данные на бэкенде (`jakarta.validation`).
- **Секреты:** токены VK/SMTP — только через env; при хранении в БД шифровать.
- **Webhook/SSRF:** вебхук из MVP убран — вектор не актуален. Если вернёте: только https, блокировка
  приватных диапазонов и metadata `169.254.169.254`, HMAC-подпись payload.

---

## 8. Интеграция VK (решение §13.3 — общее сообщество)

- **Одно общее официальное сообщество сервиса** для всех команд (своё сообщество на команду не заводим —
  ради 17 человек это неоправданно). Токен сообщества с правами `community` + `messages` — в env.
- Коллега в профиле жмёт **«Подключить VK»** и разрешает сообщения от единого бота сервиса →
  сохраняем `vk_user_id`, `vk_messages_allowed=true`.
- Отправка: `messages.send` с `user_id` и текстом (ссылка на форму).
- **Ограничение VK:** сообщество не может писать пользователю без его разрешения → пока
  `vk_messages_allowed=false` или отправка не удалась — **fallback на Email**.
- API-версию хранить в конфиге (`vk.api-version`).

---

## 9. Интеграция Email (решение §13.4)

- **Провайдеры с хорошей доставляемостью в РФ:** Unisender Go, DashaMail, Mailopost или Яндекс 360 для
  бизнеса (транзакционные SMTP/API).
- Для домена обязательно **SPF, DKIM, DMARC** — иначе письма со ссылками уходят в спам на Mail.ru/Яндексе.
- `spring.mail.*` через env (`MAIL_HOST/PORT/USERNAME/PASSWORD`) + явный `MAIL_FROM`.
- Шаблоны писем (Thymeleaf email): инвайт/активация, подтверждение email, сброс пароля, вишлист-приглашение,
  памятка о сборе, напоминания.
- Письма содержат персональные ссылки: `/invite/{token}`, `/wish/{magic_token}`, `/pay/{payment_token}`.
- Логировать отправку в `notification_logs` (channel=EMAIL, outbox).

---

## 10. Планировщик (@Scheduled) (решение §13.5 — per-workspace TZ)

- `@EnableScheduling`; запуск **ежечасно** (`0 0 * * * *`). Время в БД храним в **UTC**.
- В каждом часовом запуске обрабатываем **только те команды, у которых сейчас наступило утро**
  (напр. 10:00) по их локальному `workspaces.timezone` (по умолчанию `Europe/Moscow`) — так «за N дней»
  считается корректно в TZ каждой команды, без рассинхрона UTC/МСК.
- Для каждого обработанного workspace: вычислить `event_date` на текущий год для каждого member.
- **Оконная логика вместо равенства** (иначе при падении/деплое в «тот день» переход не состоится):
  - `days_until <= ask_wish_days_before` и статус UPCOMING → WISH_REQUESTED + отправить вишлист;
  - `days_until <= start_fundraising_days_before` и статус WISH_REQUESTED/WISH_RECEIVED → FUNDRAISING
    (если ещё WISH_REQUESTED — поставить `wish_type = MONEY`). Contributions и первичное уведомление о сборе
    добавляются в M5 (зависимость: `payment_token` генерируется при создании взноса, §13.10).
- **Идемпотентность:** `notification_logs` по `(event_id, member_id, type, remind_no)`; event один на `(member, year)`.
- **Несколько инстансов:** ShedLock / advisory lock или явный single-instance (см. M6).

---

## 11. Тестирование

- **Unit**: сервисы (оконная логика крона с учётом TZ, расчёт взносов, выбор канала/fallback, anti-spoiler
  оба пути, идемпотентность, outbox/ретраи, права на сумму и подтверждение).
- **Интеграционные**: Testcontainers + PostgreSQL, репозитории, контроллеры (MockMvc), Flyway-миграции,
  **изоляция workspace (без RLS — подтверждается именно этими тестами)**: доступ к чужим данным → 403/пусто.
- **E2E ключевых сценариев**: claim-flow → опрос именинника → сбор → «Я перевёл» по `/pay` → подтверждение.
- Безопасность: anti-spoiler (залогиненный именинник), CSRF (X-XSRF-TOKEN), истечение токенов, rate-limit публичных форм.
- **CI**: compile + test на PR; dependabot (renovate осознанно исключён — см. примечания M6b3a).
- Smoke-тест `contextLoads()` — в M0.

---

## 12. Деплой

- Локально: `docker compose up` (Caddy + app + Postgres на localhost) или `./gradlew bootRun` с отдельным Postgres.
  > Для `bootRun` по **HTTP** Secure-куки не ставятся — задайте `SESSION_COOKIE_SECURE=false`
  > (в Docker за Caddy/HTTPS остаётся `true`).
- Прод: облако с управляемым PostgreSQL; **РФ-датацентр (локализация ПДн, ст. 18 152-ФЗ)**; домен;
  `$DOMAIN` + `$ACME_EMAIL` для Caddy/Let's Encrypt; секреты (DB, Mail, VK) через env/secret-manager.
- `forward-headers-strategy: native` — приложение понимает HTTPS за Caddy и ставит Secure-куки.
- **Бэкапы:** шифрованные, регулярные дампы, **авто-удаление старых копий через 14–30 дней** (срок в
  Политике конфиденциальности); тест восстановления.
- Мониторинг: `/actuator/health`, логи, опционально метрики.

---

## 13. Решения (ВСЕ зафиксированы — версия плана 3)

> Все открытые вопросы закрыты. Ниже — принятые решения (источник для кода).

1. **Claim-flow + согласие коллег (152-ФЗ):** админ заводит member (имя, ДР, рабочий email) с аттестацией
   «не против»; коллеге `/invite/{token}` → ставит пароль, опц. подключает VK, **сам даёт согласие**;
   лишних данных не храним; реквизиты — только в настройках команды/сбора для treasurer'а.
2. **wish_type = NONE / статусная модель:** сбор идёт по расписанию; по умолчанию — **деньгами**
   («Пожелание не указано — собираем деньгами»). Статусы: UPCOMING → WISH_REQUESTED → WISH_RECEIVED
   (опц.) → FUNDRAISING → COMPLETED; WISH_REQUESTED на старте сбора → FUNDRAISING + MONEY.
3. **VK:** **одно общее сообщество сервиса** + fallback на Email; «Подключить VK» в профиле коллегии.
4. **Email-провайдер:** Unisender Go / DashaMail / Mailopost / Яндекс 360 для бизнеса; обязательны SPF/DKIM/DMARC.
5. **Часовой пояс:** **per-workspace `timezone`** (по умолчанию Europe/Moscow); время в БД — UTC; крон
   ежечасно, обрабатывает команды, у которых сейчас утро по их локальному TZ.
6. **Несколько workspace:** активный — в `HttpSession` + дубль `users.last_active_workspace_id`;
   переключение — выпадающий список в Navbar.
7. **Сумма сбора:** MEMBER не меняет; редактируют только **ADMIN команды и treasurer этого сбора**.
8. **RLS:** **не включаем** (конфликт с Hibernate/фоновыми задачами); изоляция — на уровне репозиториев
   (`workspaceId` в каждом запросе) + интеграционные тесты.
9. **Пароли:** **BCrypt** (`BCryptPasswordEncoder`) — встроен, без Bouncy Castle.
10. **Незарегистрированные в сборе:** персональный одноразовый `payment_token` на взнос → ссылка
    `/pay/{payment_token}` → «Я перевёл» без регистрации.
11. **Audit взносов:** без отдельной таблицы — поля `status`, `sent_at`, `confirmed_at`, `confirmed_by_member_id`.
12. **Удаление/бэкапы (152-ФЗ):** workspace → cascade данных команды; `users` остаются (мультикомандность);
    кнопка «Удалить аккаунт»; **шифрованные бэкапы с авто-удалением через 14–30 дней**.
13. **Долг по `invite_token` (запись ревью M2 — ОТЛОЖЕНО ДО M6, MINOR-4 ревью M5):** `invite_token` хранится открыто
     и без TTL (схема §4.3 закоммичена). **Решение:** TTL/хэш — **отложены до M6**; обоснование: токены
     одноразовые (гасятся после claim — `MemberClaimService`: `invite_token → null`), resend — ручной
     отзыв старого токена (`MemberService.resendInvite`: токен заменяется, поиск только по текущему),
     публичный `/invite/{token}` под rate-limit — имеющихся мер достаточно для MVP; `invite_token_expires_at` —
     это schema-миграция, группируем с M6 (V9). В следующей миграции добавить `invite_token_expires_at`
     (~7 дней, resend обновляет) и/или хранение хэша по образцу `auth_tokens` (§4.7) — см. чек-лист M6.
     **РЕШЕНО В M6 (V9):** добавлен `invite_token_expires_at` (timestamptz, NULLABLE, ~7 дней,
     resend обновляет); **хранение хэша НЕ принято** — RAW-токен + TTL закрывают риск (одноразовость,
     короткий срок жизни, rate-limit, ручной отзыв resend'ом); см. примечания M6.

Дополнительно зафиксировано ранее: каналы MVP — Email + VK (вебхук отложен); CSRF — `X-XSRF-TOKEN`;
anti-spoiler для обоих путей; `magic_token` — обязательный TTL + rate-limit; крон — оконная логика;
`notification_logs` — outbox + `remind_no`; не храним полный PAN; `notify_channels` — `text[]`.

---

### Порядок действий для старта кода
1. **M0:** smoke-тест `contextLoads()`.
2. Написать миграции `V1__users … V7__notification_logs` (с разрывом циклического FK: FK treasurer'а — в конце V3).
3. **M1:** auth (BCrypt) + workspace (+timezone, активный workspace) + изоляция на уровне репозиториев + password reset + rate limiting.
4. **M2 → M6** строго по порядку (claim-flow → events/вишлист → уведомления+крон → сборы+/pay → циклы/удаление/деплой).

> Все решения зафиксированы — можно начинать кодить M1 без дополнительных согласований.