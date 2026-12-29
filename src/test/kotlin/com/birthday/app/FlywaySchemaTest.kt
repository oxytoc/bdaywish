package com.birthday.app

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.Date
import java.sql.Timestamp
import java.time.LocalDateTime
import java.util.UUID
import javax.sql.DataSource

/**
 * Интеграционный тест Flyway-миграций V1–V12 (PLAN.md §4).
 *
 * На свежем Testcontainers postgres:17-alpine Spring Boot сам прогоняет Flyway
 * (@ServiceConnection + spring.flyway.enabled=true из application.yml), после чего
 * проверка идёт напрямую через information_schema / pg_catalog:
 * - история миграций: 12 записей, все success;
 * - все 8 таблиц и нативные enum-типы (с ожидаемыми labels);
 * - ключевые unique-констрейнты;
 * - FK workspaces.default_treasurer_member_id → workspace_members(id) (ALTER из V3);
 * - правила ON DELETE всех FK (§4.7/§13.12): каскады владения и логов ('c'),
 *   SET NULL для treasurer/confirmed_by/default_treasurer/user_id ('n'), NO ACTION не осталось;
 * - поведенческие тесты удалений: workspace сносит всю цепочку каскадно (страж CRITICAL-1),
 *   удаление treasurer-коллеги и аккаунта не блокируется (SET NULL);
 * - NOT NULL ключевых колонок и значения DEFAULT при явном пропуске колонок;
 * - индексы, включая частичный idx_workspace_members_workspace_user, частичный UNIQUE
 *   ux_workspace_members_ws_email (V8 — защита от TOCTOU-дублей email, MINOR-4) и частичный
 *   idx_workspace_members_invite_email (V11 — запрос входящих приглашений дашборда, M10.4);
 * - notify_channels — text[], custom_payment_details — jsonb,
 *   magic_token_expires_at — NOT NULL, invite_token_expires_at — timestamptz nullable (V9, M6),
 *   magic_token_consumed_at — timestamptz nullable (V10, M7.3/§13.15 — одноразовость токена),
 *   enum-колонки — нативные типы.
 */
@SpringBootTest
@Testcontainers
class FlywaySchemaTest {

    @Autowired
    private lateinit var dataSource: DataSource

    private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun setUp() {
        jdbc = JdbcTemplate(dataSource)
    }

    // ------------------------------------------------------------------
    // Структура: история, таблицы, enum'ы, unique-констрейнты
    // ------------------------------------------------------------------

    @Test
    fun `flyway history содержит все 12 миграций и все применены успешно`() {
        val rows = jdbc.queryForList(
            "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank"
        )
        assertThat(rows).hasSize(12)
        assertThat(rows.map { it["version"] })
            .containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12")
        assertThat(rows).allSatisfy { row ->
            assertThat(row["success"] as Boolean).isTrue()
            assertThat(row["description"] as String).isNotBlank()
        }
    }

    @Test
    fun `созданы все 8 таблиц`() {
        val tables = jdbc.queryForList(
            """
            SELECT table_name
            FROM information_schema.tables
            WHERE table_schema = current_schema()
            """.trimIndent(),
            String::class.java
        )
        assertThat(tables).contains(
            "users",
            "workspaces",
            "workspace_members",
            "auth_tokens",
            "birthday_events",
            "contributions",
            "notification_logs",
            "app_settings"
        )
    }

    @Test
    fun `созданы нативные enum-типы с ожидаемыми значениями`() {
        val rows = jdbc.queryForList(
            """
            SELECT t.typname AS name,
                   string_agg(e.enumlabel, ',' ORDER BY e.enumsortorder) AS labels
            FROM pg_type t
            JOIN pg_enum e ON e.enumtypid = t.oid
            GROUP BY t.typname
            """.trimIndent()
        )
        val enums = rows.associate { it["name"] as String to (it["labels"] as String) }

        assertThat(enums).containsEntry("payment_method_type", "PHONE_SBP,CARD")
        assertThat(enums).containsEntry("workspace_member_role", "ADMIN,MEMBER")
        assertThat(enums).containsEntry("auth_token_type", "EMAIL_VERIFY,PASSWORD_RESET")
        assertThat(enums).containsEntry(
            "birthday_event_status",
            "UPCOMING,WISH_REQUESTED,WISH_RECEIVED,FUNDRAISING,COMPLETED"
        )
        assertThat(enums).containsEntry("wish_type", "GIFT,MONEY,NONE")
        assertThat(enums).containsEntry("contribution_status", "PENDING,SENT,CONFIRMED")
        assertThat(enums).containsEntry("notification_channel", "EMAIL,VK")
        assertThat(enums).containsEntry("notification_status", "PENDING,SENT,ERROR")
    }

    @Test
    fun `ключевые unique-констрейнты на месте`() {
        val uniqueDefs = jdbc.queryForList(
            """
            SELECT c.conrelid::regclass::text || ' (' ||
                   (SELECT string_agg(a.attname, ',' ORDER BY k.ord)
                      FROM unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord)
                      JOIN pg_attribute a
                        ON a.attrelid = c.conrelid AND a.attnum = k.attnum) || ')' AS def
            FROM pg_constraint c
            WHERE c.contype = 'u'
              AND c.conrelid::regclass::text IN
                  ('users', 'workspaces', 'workspace_members',
                   'birthday_events', 'contributions', 'notification_logs')
            """.trimIndent(),
            String::class.java
        )
        assertThat(uniqueDefs).contains(
            "users (email)",
            "workspaces (invite_code)",
            "workspace_members (invite_token)",
            "birthday_events (magic_token)",
            "birthday_events (birthday_member_id,event_date)",
            "contributions (payment_token)",
            "contributions (event_id,payer_member_id)",
            "notification_logs (event_id,member_id,type,remind_no)"
        )
    }

    @Test
    fun `FK workspaces default_treasurer_member_id на workspace_members добавлен в V3`() {
        val row = jdbc.queryForMap(
            """
            SELECT c.conrelid::regclass::text AS child_table,
                   c.confrelid::regclass::text AS parent_table,
                   (SELECT string_agg(a.attname, ',' ORDER BY k.ord)
                      FROM unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord)
                      JOIN pg_attribute a
                        ON a.attrelid = c.conrelid AND a.attnum = k.attnum) AS fk_columns
            FROM pg_constraint c
            WHERE c.contype = 'f' AND c.conname = 'fk_workspaces_treasurer'
            """.trimIndent()
        )
        assertThat(row["child_table"]).isEqualTo("workspaces")
        assertThat(row["parent_table"]).isEqualTo("workspace_members")
        assertThat(row["fk_columns"]).isEqualTo("default_treasurer_member_id")
    }

    // ------------------------------------------------------------------
    // Правила ON DELETE (§4.7 сводка каскадов + §13.12 удаление команды)
    // ------------------------------------------------------------------

    @Test
    fun `правила ON DELETE у всех FK - каскады владения и логов и SET NULL для treasurer и аккаунта`() {
        val rules = jdbc.queryForList(
            """
            SELECT conname, confdeltype
            FROM pg_constraint
            WHERE contype = 'f'
            """.trimIndent()
        ).associate { it["conname"] as String to (it["confdeltype"] as String) }

        // ровно 12 FK — ничего не потерялось и не появилось случайно
        assertThat(rules.keys).containsExactlyInAnyOrder(
            "fk_workspace_members_workspace",
            "fk_workspace_members_user",
            "fk_workspaces_treasurer",
            "fk_auth_tokens_user",
            "fk_birthday_events_workspace",
            "fk_birthday_events_birthday_member",
            "fk_birthday_events_treasurer_member",
            "fk_contributions_event",
            "fk_contributions_payer_member",
            "fk_contributions_confirmed_by_member",
            "fk_notification_logs_event",
            "fk_notification_logs_member"
        )

        // 'c' — каскады: ownership-цепочка workspaces → workspace_members → birthday_events →
        // contributions, users → auth_tokens и логи уведомлений (§4.7, §13.12: удаление
        // workspace сносит все данные команды, включая outbox-логи)
        assertThat(rules).containsAllEntriesOf(
            mapOf(
                "fk_workspace_members_workspace" to "c",
                "fk_auth_tokens_user" to "c",
                "fk_birthday_events_workspace" to "c",
                "fk_birthday_events_birthday_member" to "c",
                "fk_contributions_event" to "c",
                "fk_contributions_payer_member" to "c",
                "fk_notification_logs_event" to "c",
                "fk_notification_logs_member" to "c"
            )
        )

        // 'n' — SET NULL: точечные удаления не блокируются (ревью CRITICAL-1 / MINOR-2):
        // событие и взнос переживают удаление колеги-treasurer / confirmed_by,
        // «Удалить аккаунт» не блокируется (политикой чистки займётся M6)
        assertThat(rules).containsAllEntriesOf(
            mapOf(
                "fk_birthday_events_treasurer_member" to "n",
                "fk_contributions_confirmed_by_member" to "n",
                "fk_workspaces_treasurer" to "n",
                "fk_workspace_members_user" to "n"
            )
        )

        // NO ACTION ('a') не осталось ни одного — удаление не блокируется FK
        assertThat(rules.values).doesNotContain("a")
    }

    // ------------------------------------------------------------------
    // NOT NULL / DEFAULT / индексы / типы колонок
    // ------------------------------------------------------------------

    @Test
    fun `ключевые колонки NOT NULL`() {
        assertNotNullColumns("users", "email", "password_hash", "email_verified", "is_superadmin")
        assertNotNullColumns(
            "workspaces",
            "name", "invite_code",
            "default_amount", "ask_wish_days_before", "start_fundraising_days_before",
            "timezone", "payment_method_type"
        )
        assertNotNullColumns(
            "workspace_members",
            "workspace_id", "display_name", "birth_date", "role", "vk_messages_allowed"
        )
        assertNotNullColumns(
            "birthday_events",
            "workspace_id", "birthday_member_id", "event_date",
            "magic_token", "magic_token_expires_at", "status"
        )
        assertNotNullColumns(
            "contributions",
            "event_id", "payer_member_id", "amount", "payment_token", "status"
        )
        assertNotNullColumns("auth_tokens", "user_id", "type", "token_hash", "expires_at")
        // event_id/member_id NOT NULL — ключ идемпотентности не «дырит» из-за NULL
        assertNotNullColumns(
            "notification_logs",
            "event_id", "member_id", "type", "channel", "status", "remind_no", "attempts"
        )
    }

    @Test
    fun `колонки с DEFAULT проставляют значения при явном пропуске`() {
        val workspaceId = jdbc.queryForObject(
            "INSERT INTO workspaces (name, invite_code, payment_method_type) VALUES (?, ?, 'PHONE_SBP') RETURNING id",
            Long::class.java,
            "Defaults Team",
            "ws-${UUID.randomUUID()}"
        )!!

        // workspaces: 500 / 21 / 7 / Europe/Moscow
        val workspace = jdbc.queryForMap("SELECT * FROM workspaces WHERE id = ?", workspaceId)
        assertThat(workspace["default_amount"]).isEqualTo(500)
        assertThat(workspace["ask_wish_days_before"]).isEqualTo(21)
        assertThat(workspace["start_fundraising_days_before"]).isEqualTo(7)
        assertThat(workspace["timezone"]).isEqualTo("Europe/Moscow")

        // workspace_members: role=MEMBER, vk_messages_allowed=false
        val memberId = jdbc.queryForObject(
            "INSERT INTO workspace_members (workspace_id, display_name, birth_date) VALUES (?, ?, ?) RETURNING id",
            Long::class.java,
            workspaceId,
            "Default Member",
            Date.valueOf("1990-05-15")
        )!!
        val member = jdbc.queryForMap(
            "SELECT role::text AS role, vk_messages_allowed FROM workspace_members WHERE id = ?",
            memberId
        )
        assertThat(member["role"]).isEqualTo("MEMBER")
        assertThat(member["vk_messages_allowed"]).isEqualTo(false)

        // birthday_events: status=UPCOMING (стат-машина §13.2)
        val eventId = jdbc.queryForObject(
            """
            INSERT INTO birthday_events
                (workspace_id, birthday_member_id, event_date, magic_token, magic_token_expires_at)
            VALUES (?, ?, ?, ?, ?)
            RETURNING id
            """.trimIndent(),
            Long::class.java,
            workspaceId,
            memberId,
            Date.valueOf("2027-06-01"),
            "magic-${UUID.randomUUID()}",
            Timestamp.valueOf(LocalDateTime.now().plusDays(30))
        )!!
        val event = jdbc.queryForMap(
            "SELECT status::text AS status FROM birthday_events WHERE id = ?",
            eventId
        )
        assertThat(event["status"]).isEqualTo("UPCOMING")

        // contributions: status=PENDING
        val contributionId = jdbc.queryForObject(
            "INSERT INTO contributions (event_id, payer_member_id, amount, payment_token) VALUES (?, ?, ?, ?) RETURNING id",
            Long::class.java,
            eventId,
            memberId,
            500,
            "pay-${UUID.randomUUID()}"
        )!!
        val contribution = jdbc.queryForMap(
            "SELECT status::text AS status FROM contributions WHERE id = ?",
            contributionId
        )
        assertThat(contribution["status"]).isEqualTo("PENDING")

        // notification_logs: remind_no=0, attempts=0, status=PENDING
        val logId = jdbc.queryForObject(
            "INSERT INTO notification_logs (event_id, member_id, channel, type) VALUES (?, ?, 'EMAIL', 'WISH_REQUEST') RETURNING id",
            Long::class.java,
            eventId,
            memberId
        )!!
        val log = jdbc.queryForMap(
            "SELECT remind_no, attempts, status::text AS status FROM notification_logs WHERE id = ?",
            logId
        )
        assertThat(log["remind_no"]).isEqualTo(0)
        assertThat(log["attempts"]).isEqualTo(0)
        assertThat(log["status"]).isEqualTo("PENDING")

        // users: is_superadmin=false (V12 — флаг супер-админа проекта по умолчанию выключен)
        val userId = jdbc.queryForObject(
            "INSERT INTO users (email, password_hash) VALUES (?, ?) RETURNING id",
            Long::class.java,
            "defaults-${UUID.randomUUID()}@example.com",
            "bcrypt-hash"
        )!!
        val user = jdbc.queryForMap("SELECT is_superadmin FROM users WHERE id = ?", userId)
        assertThat(user["is_superadmin"]).isEqualTo(false)
        jdbc.update("DELETE FROM users WHERE id = ?", userId)

        jdbc.update("DELETE FROM workspaces WHERE id = ?", workspaceId)
    }

    @Test
    fun `созданы все индексы включая частичный workspace_user, частичный UNIQUE ws_email и partial invite-email`() {
        val indexes = jdbc.queryForList(
            """
            SELECT indexname, indexdef
            FROM pg_indexes
            WHERE schemaname = current_schema()
            """.trimIndent()
        ).associate { it["indexname"] as String to (it["indexdef"] as String) }

        assertThat(indexes).containsKeys(
            "idx_workspace_members_workspace_id",
            "idx_workspace_members_workspace_user",
            "ux_workspace_members_ws_email",
            "idx_workspace_members_invite_email",
            "idx_birthday_events_workspace_id",
            "idx_birthday_events_event_date",
            "idx_birthday_events_status",
            "idx_contributions_event_id",
            "idx_auth_tokens_user_type"
        )

        // частичный индекс: только привязанные к аккаунту участники
        assertThat(indexes.getValue("idx_workspace_members_workspace_user"))
            .contains("WHERE (user_id IS NOT NULL)")

        // частичный UNIQUE-индекс (V8, MINOR-4): email уникален в пределах workspace —
        // финальный guard от TOCTOU-дублей (гонка двух админов между exists-проверкой и INSERT)
        val wsEmailIndex = indexes.getValue("ux_workspace_members_ws_email")
        assertThat(wsEmailIndex).contains("UNIQUE")
        assertThat(wsEmailIndex).contains("(workspace_id, email)")
        assertThat(wsEmailIndex).contains("WHERE (email IS NOT NULL)")

        // частичный индекс входящих приглашений (V11, M10.4): email непривязанных к аккаунту
        // member'ов с живым invite_token — запрос блока «Приглашения в команду» дашборда
        val inviteEmailIndex = indexes.getValue("idx_workspace_members_invite_email")
        assertThat(inviteEmailIndex).contains("(email)")
        assertThat(inviteEmailIndex).contains("user_id IS NULL")
        assertThat(inviteEmailIndex).contains("invite_token IS NOT NULL")
        assertThat(inviteEmailIndex).doesNotContain("UNIQUE")

        // составные индексы по нужным колонкам
        assertThat(indexes.getValue("idx_auth_tokens_user_type")).contains("(user_id, type)")
        assertThat(indexes.getValue("idx_birthday_events_event_date")).contains("(event_date)")
        assertThat(indexes.getValue("idx_birthday_events_status")).contains("(status)")
        assertThat(indexes.getValue("idx_contributions_event_id")).contains("(event_id)")
    }

    @Test
    fun `специальные типы колонок и NOT NULL у magic_token_expires_at`() {
        val notifyChannelsType = columnType("workspace_members", "notify_channels")
        assertThat(notifyChannelsType).isEqualTo("text[]")

        val customPaymentDetailsType = columnType("birthday_events", "custom_payment_details")
        assertThat(customPaymentDetailsType).isEqualTo("jsonb")

        // enum-колонки — нативные типы PostgreSQL, не varchar
        assertThat(columnType("birthday_events", "status")).isEqualTo("birthday_event_status")
        assertThat(columnType("workspaces", "payment_method_type")).isEqualTo("payment_method_type")

        val expiresNotNull = jdbc.queryForObject(
            """
            SELECT attnotnull
            FROM pg_attribute
            WHERE attrelid = 'birthday_events'::regclass AND attname = 'magic_token_expires_at'
            """.trimIndent(),
            Boolean::class.java
        )
        assertThat(expiresNotNull).isTrue()

        // V9 (M6, §13.13): TTL инвайт-токена — timestamptz, NULLABLE (у погашенных инвайтов
        // invite_token = null — TTL не нужен; backfill V9 выставляет expiry строкам с токеном).
        // format_type отдаёт полное имя типа — «timestamp with time zone».
        assertThat(columnType("workspace_members", "invite_token_expires_at"))
            .isEqualTo("timestamp with time zone")
        val inviteTtlNullable = jdbc.queryForObject(
            """
            SELECT attnotnull
            FROM pg_attribute
            WHERE attrelid = 'workspace_members'::regclass AND attname = 'invite_token_expires_at'
            """.trimIndent(),
            Boolean::class.java
        )
        assertThat(inviteTtlNullable).isFalse()

        // V10 (M7.3, §13.15): одноразовость вишлист-токена — magic_token_consumed_at
        // timestamptz, NULLABLE (NULL — токен активен; NOT NULL — вишлист сохранён, форма
        // закрыта; magic_token при этом НЕ обнуляется — NOT NULL UNIQUE сохраняется для аудита).
        assertThat(columnType("birthday_events", "magic_token_consumed_at"))
            .isEqualTo("timestamp with time zone")
        val consumedAtNullable = jdbc.queryForObject(
            """
            SELECT attnotnull
            FROM pg_attribute
            WHERE attrelid = 'birthday_events'::regclass AND attname = 'magic_token_consumed_at'
            """.trimIndent(),
            Boolean::class.java
        )
        assertThat(consumedAtNullable).isFalse()
    }

    @Test
    fun `app_settings - key PRIMARY KEY, шифрованное значение и аудит-поля (V12)`() {
        // key — единственный столбец PRIMARY KEY
        val pkColumn = jdbc.queryForObject(
            """
            SELECT a.attname
            FROM pg_constraint c
            JOIN LATERAL unnest(c.conkey) WITH ORDINALITY AS k(attnum, ord) ON true
            JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
            WHERE c.contype = 'p' AND c.conrelid = 'app_settings'::regclass
            """.trimIndent(),
            String::class.java
        )
        assertThat(pkColumn).isEqualTo("key")

        // типы: значение — TEXT (шифртекст переменной длины), аудит — timestamptz / varchar
        assertThat(columnType("app_settings", "value_encrypted")).isEqualTo("text")
        assertThat(columnType("app_settings", "updated_at")).isEqualTo("timestamp with time zone")
        assertThat(columnType("app_settings", "updated_by")).isEqualTo("character varying")

        // NOT NULL: key (PK) и updated_at; value_encrypted и updated_by — nullable
        // (строка может существовать до значения; updated_by null — изменение вне UI)
        val notNullColumns = jdbc.queryForList(
            """
            SELECT attname
            FROM pg_attribute
            WHERE attrelid = 'app_settings'::regclass AND attnotnull AND attnum > 0
            """.trimIndent(),
            String::class.java
        )
        assertThat(notNullColumns).containsExactlyInAnyOrder("key", "updated_at")

        // DEFAULT now() у updated_at проставляется при вставке без него
        val key = "schema-test-${UUID.randomUUID()}"
        jdbc.update("INSERT INTO app_settings (key) VALUES (?)", key)
        val row = jdbc.queryForMap("SELECT value_encrypted, updated_at, updated_by FROM app_settings WHERE key = ?", key)
        assertThat(row["value_encrypted"]).isNull()
        assertThat(row["updated_at"]).isNotNull()
        assertThat(row["updated_by"]).isNull()
        jdbc.update("DELETE FROM app_settings WHERE key = ?", key)
    }

    // ------------------------------------------------------------------
    // Поведенческие тесты удалений (страж регрессии ревью)
    // ------------------------------------------------------------------

    @Test
    fun `удаление workspace каскадно очищает всю цепочку данных`() {
        val userId = jdbc.queryForObject(
            "INSERT INTO users (email, password_hash) VALUES (?, ?) RETURNING id",
            Long::class.java,
            "cascade-${UUID.randomUUID()}@example.com",
            "bcrypt-hash"
        )!!

        val workspaceId = jdbc.queryForObject(
            "INSERT INTO workspaces (name, invite_code, payment_method_type) VALUES (?, ?, 'CARD') RETURNING id",
            Long::class.java,
            "Cascade Team",
            "ws-${UUID.randomUUID()}"
        )!!

        // treasurer (ADMIN), привязан к аккаунту и назначен default_treasurer команды
        val treasurerId = jdbc.queryForObject(
            """
            INSERT INTO workspace_members (workspace_id, user_id, display_name, role, birth_date)
            VALUES (?, ?, ?, 'ADMIN', ?)
            RETURNING id
            """.trimIndent(),
            Long::class.java,
            workspaceId,
            userId,
            "Treasurer",
            Date.valueOf("1985-03-10")
        )!!
        jdbc.update(
            "UPDATE workspaces SET default_treasurer_member_id = ? WHERE id = ?",
            treasurerId,
            workspaceId
        )

        // второй участник — именинник и плательщик взноса
        val birthdayMemberId = jdbc.queryForObject(
            "INSERT INTO workspace_members (workspace_id, display_name, birth_date) VALUES (?, ?, ?) RETURNING id",
            Long::class.java,
            workspaceId,
            "Birthday Boy",
            Date.valueOf("1990-07-20")
        )!!

        // событие: treasurer заполнен, статус, magic_token и обязательный TTL
        val eventId = jdbc.queryForObject(
            """
            INSERT INTO birthday_events
                (workspace_id, birthday_member_id, treasurer_member_id, event_date, status,
                 magic_token, magic_token_expires_at)
            VALUES (?, ?, ?, ?, 'UPCOMING', ?, ?)
            RETURNING id
            """.trimIndent(),
            Long::class.java,
            workspaceId,
            birthdayMemberId,
            treasurerId,
            Date.valueOf("2027-06-01"),
            "magic-${UUID.randomUUID()}",
            Timestamp.valueOf(LocalDateTime.now().plusDays(30))
        )!!

        // взнос: CONFIRMED с полным audit-набором (§13.11), подтвердил treasurer
        val paymentToken = "pay-${UUID.randomUUID()}"
        val now = Timestamp.valueOf(LocalDateTime.now())
        jdbc.update(
            """
            INSERT INTO contributions
                (event_id, payer_member_id, amount, payment_token, status,
                 sent_at, confirmed_at, confirmed_by_member_id)
            VALUES (?, ?, ?, ?, 'CONFIRMED', ?, ?, ?)
            """.trimIndent(),
            eventId,
            birthdayMemberId,
            500,
            paymentToken,
            now,
            now,
            treasurerId
        )

        // лог уведомления (outbox)
        jdbc.update(
            "INSERT INTO notification_logs (event_id, member_id, channel, type) VALUES (?, ?, 'EMAIL', 'WISH_REQUEST')",
            eventId,
            birthdayMemberId
        )

        // auth_token пользователя
        jdbc.update(
            "INSERT INTO auth_tokens (user_id, type, token_hash, expires_at) VALUES (?, 'EMAIL_VERIFY', ?, ?)",
            userId,
            "hash-${UUID.randomUUID()}",
            Timestamp.valueOf(LocalDateTime.now().plusDays(1))
        )

        // === удаление workspace ===
        jdbc.update("DELETE FROM workspaces WHERE id = ?", workspaceId)

        assertThat(count("SELECT count(*) FROM workspaces WHERE id = ?", workspaceId)).isZero()
        assertThat(count("SELECT count(*) FROM workspace_members WHERE workspace_id = ?", workspaceId)).isZero()
        assertThat(count("SELECT count(*) FROM birthday_events WHERE workspace_id = ?", workspaceId)).isZero()
        assertThat(count("SELECT count(*) FROM contributions WHERE payment_token = ?", paymentToken)).isZero()
        assertThat(count("SELECT count(*) FROM notification_logs WHERE event_id = ?", eventId)).isZero()

        // §13.12: users и их auth_tokens переживают удаление workspace —
        // чистятся отдельно через «Удалить аккаунт» (users → auth_tokens CASCADE)
        assertThat(count("SELECT count(*) FROM auth_tokens WHERE user_id = ?", userId)).isEqualTo(1)
        jdbc.update("DELETE FROM users WHERE id = ?", userId)
        assertThat(count("SELECT count(*) FROM auth_tokens WHERE user_id = ?", userId)).isZero()
    }

    @Test
    fun `удаление treasurer-участника не блокируется - treasurer confirmed_by default_treasurer обнуляются SET NULL`() {
        val workspaceId = jdbc.queryForObject(
            "INSERT INTO workspaces (name, invite_code, payment_method_type) VALUES (?, ?, 'PHONE_SBP') RETURNING id",
            Long::class.java,
            "Set Null Team",
            "ws-${UUID.randomUUID()}"
        )!!

        val treasurerId = jdbc.queryForObject(
            "INSERT INTO workspace_members (workspace_id, display_name, role, birth_date) VALUES (?, ?, 'ADMIN', ?) RETURNING id",
            Long::class.java,
            workspaceId,
            "Treasurer",
            Date.valueOf("1985-03-10")
        )!!

        val birthdayMemberId = jdbc.queryForObject(
            "INSERT INTO workspace_members (workspace_id, display_name, birth_date) VALUES (?, ?, ?) RETURNING id",
            Long::class.java,
            workspaceId,
            "Birthday Boy",
            Date.valueOf("1990-07-20")
        )!!

        val eventId = jdbc.queryForObject(
            """
            INSERT INTO birthday_events
                (workspace_id, birthday_member_id, treasurer_member_id, event_date, magic_token, magic_token_expires_at)
            VALUES (?, ?, ?, ?, ?, ?)
            RETURNING id
            """.trimIndent(),
            Long::class.java,
            workspaceId,
            birthdayMemberId,
            treasurerId,
            Date.valueOf("2027-06-01"),
            "magic-${UUID.randomUUID()}",
            Timestamp.valueOf(LocalDateTime.now().plusDays(30))
        )!!

        val paymentToken = "pay-${UUID.randomUUID()}"
        jdbc.update(
            "INSERT INTO contributions (event_id, payer_member_id, amount, payment_token, confirmed_by_member_id) VALUES (?, ?, ?, ?, ?)",
            eventId,
            birthdayMemberId,
            500,
            paymentToken,
            treasurerId
        )

        jdbc.update(
            "UPDATE workspaces SET default_treasurer_member_id = ? WHERE id = ?",
            treasurerId,
            workspaceId
        )

        // === удаление treasurer-коллеги ===
        jdbc.update("DELETE FROM workspace_members WHERE id = ?", treasurerId)

        // событие живо, treasurer обнулён (§4.4 допускает null treasurer'а)
        val event = jdbc.queryForMap(
            "SELECT treasurer_member_id FROM birthday_events WHERE id = ?",
            eventId
        )
        assertThat(event["treasurer_member_id"]).isNull()

        // взнос и audit-запись живы, confirmed_by обнулён (§13.11)
        val contribution = jdbc.queryForMap(
            "SELECT confirmed_by_member_id FROM contributions WHERE payment_token = ?",
            paymentToken
        )
        assertThat(contribution["confirmed_by_member_id"]).isNull()

        // default_treasurer команды обнулён
        val workspace = jdbc.queryForMap(
            "SELECT default_treasurer_member_id FROM workspaces WHERE id = ?",
            workspaceId
        )
        assertThat(workspace["default_treasurer_member_id"]).isNull()

        jdbc.update("DELETE FROM workspaces WHERE id = ?", workspaceId)
    }

    @Test
    fun `удаление аккаунта не блокируется - user_id участника обнуляется SET NULL`() {
        val userId = jdbc.queryForObject(
            "INSERT INTO users (email, password_hash) VALUES (?, ?) RETURNING id",
            Long::class.java,
            "account-${UUID.randomUUID()}@example.com",
            "bcrypt-hash"
        )!!

        val workspaceId = jdbc.queryForObject(
            "INSERT INTO workspaces (name, invite_code, payment_method_type) VALUES (?, ?, 'PHONE_SBP') RETURNING id",
            Long::class.java,
            "Account Team",
            "ws-${UUID.randomUUID()}"
        )!!

        val memberId = jdbc.queryForObject(
            "INSERT INTO workspace_members (workspace_id, user_id, display_name, birth_date) VALUES (?, ?, ?, ?) RETURNING id",
            Long::class.java,
            workspaceId,
            userId,
            "Linked Member",
            Date.valueOf("1992-01-01")
        )!!

        // === «Удалить аккаунт» ===
        jdbc.update("DELETE FROM users WHERE id = ?", userId)

        // участник жив, user_id обнулён (политикой чистки ПДн займётся M6)
        val member = jdbc.queryForMap("SELECT user_id FROM workspace_members WHERE id = ?", memberId)
        assertThat(member["user_id"]).isNull()

        jdbc.update("DELETE FROM workspaces WHERE id = ?", workspaceId)
    }

    // ------------------------------------------------------------------
    // Хелперы
    // ------------------------------------------------------------------

    private fun columnType(table: String, column: String): String? =
        jdbc.queryForObject(
            """
            SELECT format_type(atttypid, atttypmod)
            FROM pg_attribute
            WHERE attrelid = ?::regclass AND attname = ?
            """.trimIndent(),
            String::class.java,
            table,
            column
        )

    private fun assertNotNullColumns(table: String, vararg columns: String) {
        val placeholders = columns.joinToString(", ") { "?" }
        val present = jdbc.queryForList(
            """
            SELECT attname
            FROM pg_attribute
            WHERE attrelid = ?::regclass
              AND attname IN ($placeholders)
              AND attnotnull
            """.trimIndent(),
            String::class.java,
            table,
            *columns
        )
        assertThat(present).containsExactlyInAnyOrder(*columns)
    }

    private fun count(sql: String, vararg args: Any): Int =
        jdbc.queryForObject(sql, Int::class.java, *args) ?: 0

    companion object {

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:17-alpine")
    }
}