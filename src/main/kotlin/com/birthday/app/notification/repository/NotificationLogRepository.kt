package com.birthday.app.notification.repository

import com.birthday.app.notification.model.NotificationLog
import com.birthday.app.notification.model.NotificationType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Репозиторий outbox'а уведомлений (PLAN.md §4.6, §5 M4).
 *
 * Записи привязаны к `(event_id, member_id, type, remind_no)` — unique-ключ идемпотентности V7.
 * Sender — системный актор (без пользовательского контекста), поэтому легальны «глобальные»
 * выборки по `status`/`next_retry_at` (паттерн публичного поиска по magicToken в
 * [com.birthday.app.birthday.repository.BirthdayEventRepository]).
 *
 * **Native-queries для статусных выборок/мутаций:** `channel`/`status` — нативные PG enum'ы
 * (`notification_channel`/`notification_status`, V7). JPQL enum-литералы с NAMED_ENUM генерируют
 * некорректный каст (`::NotificationStatus` вместо `::notification_status`), поэтому статусные
 * условия заданы явным SQL со строковыми литералами — PostgreSQL сам приводит `'PENDING'`/`'SENT'`/…
 * к типу колонки при сравнении/присваивании. Derived-методы (existsBy/findBy) используют параметр-
 * биндинг (не литерал) и корректны как есть.
 *
 * Все мутации статуса — **условные UPDATE** с `WHERE` по `status`/`next_retry_at`: защита от
 * двойной отправки при гонке poll'ов (single-instance assumption; M6: ShedLock — см. KDoc
 * [com.birthday.app.notification.NotificationSender]).
 */
interface NotificationLogRepository : JpaRepository<NotificationLog, Long> {

    /** Prelim-проверка ключа идемпотентности перед INSERT (финальный guard — UNIQUE в БД, V7). */
    fun existsByEventIdAndMemberIdAndTypeAndRemindNo(
        eventId: Long,
        memberId: Long,
        type: NotificationType,
        remindNo: Int,
    ): Boolean

    /** Запись по ключу идемпотентности `(event_id, member_id, type, remind_no)` (для тестов/аудита). */
    fun findByEventIdAndMemberIdAndTypeAndRemindNo(
        eventId: Long,
        memberId: Long,
        type: NotificationType,
        remindNo: Int,
    ): NotificationLog?

    /**
     * Количество записей данного типа для пары `(event, member)` — счётчик напоминаний M5:
     * `remind_no = 1 + count(PAYMENT_REMINDER)` (§5 M5). Derived-метод — параметр-биндинг
     * enum'а корректен (примечание M4: некорректны лишь JPQL-ЛИТЕРАЛЫ с NAMED_ENUM).
     */
    fun countByEventIdAndMemberIdAndType(
        eventId: Long,
        memberId: Long,
        type: NotificationType,
    ): Long

    /**
     * Записи, готовые к отправке: любой PENDING (первичная, `next_retry_at` null) ИЛИ ERROR с
     * `next_retry_at <= now` (retry по backoff). Терминальный ERROR (`next_retry_at = null`) НЕ
     * попадает (`next_retry_at is not null` его отсеивает). Сортировка FIFO по `created_at, id`.
     */
    @Query(
        value = "select * from notification_logs " +
            "where status = 'PENDING' " +
            "or (status = 'ERROR' and next_retry_at is not null and next_retry_at <= :now) " +
            "order by created_at asc, id asc",
        nativeQuery = true,
    )
    fun findDue(@Param("now") now: Instant): List<NotificationLog>

    /**
     * Условный «claim» записи перед отправкой (защита от двойной отправки). Атомарно инкрементирует
     * `attempts` и ставит lock-окно `next_retry_at = lockUntil` (future), но ТОЛЬКО если запись ещё
     * в отправляемом состоянии (`status IN (PENDING, ERROR)` и `next_retry_at IS NULL OR <= now`).
     * Возвращает 1 — этот poller получил запись; 0 — уже захвачена другим poll'ом (пропускаем).
     */
    @Modifying
    @Transactional
    @Query(
        value = "update notification_logs " +
            "set attempts = attempts + 1, next_retry_at = :lockUntil " +
            "where id = :id and status in ('PENDING', 'ERROR') " +
            "and (next_retry_at is null or next_retry_at <= :now)",
        nativeQuery = true,
    )
    fun claimForProcessing(
        @Param("id") id: Long,
        @Param("now") now: Instant,
        @Param("lockUntil") lockUntil: Instant,
    ): Int

    /** Успешная доставка: status→SENT, `sent_at`=now, сброс lock-окна (`next_retry_at`=null). */
    @Modifying
    @Transactional
    @Query(
        value = "update notification_logs " +
            "set status = 'SENT', sent_at = :now, next_retry_at = null, error_message = null " +
            "where id = :id and status <> 'SENT'",
        nativeQuery = true,
    )
    fun markSent(@Param("id") id: Long, @Param("now") now: Instant): Int

    /**
     * Ошибка доставки (не терминальная): status→ERROR, `next_retry_at`=now+backoff, `error_message`.
     * `attempts` уже инкрементирован [claimForProcessing]. Условный `status <> 'SENT'` — защита от
     * перезаписи уже доставленной записи.
     */
    @Modifying
    @Transactional
    @Query(
        value = "update notification_logs " +
            "set status = 'ERROR', next_retry_at = :nextRetryAt, error_message = :errorMessage " +
            "where id = :id and status <> 'SENT'",
        nativeQuery = true,
    )
    fun markRetryableError(
        @Param("id") id: Long,
        @Param("nextRetryAt") nextRetryAt: Instant,
        @Param("errorMessage") errorMessage: String,
    ): Int

    /**
     * Терминальная ошибка (исчерпан max-attempts): status→ERROR, `next_retry_at`=null (запись больше
     * НЕ перечитывается sender'ом), `error_message`=причина.
     */
    @Modifying
    @Transactional
    @Query(
        value = "update notification_logs " +
            "set status = 'ERROR', next_retry_at = null, error_message = :errorMessage " +
            "where id = :id and status <> 'SENT'",
        nativeQuery = true,
    )
    fun markTerminalError(@Param("id") id: Long, @Param("errorMessage") errorMessage: String): Int

    /**
     * VK→Email fallback (§8): при исчерпании попыток VK-канал ПЕРЕЗАПИСЫВАЕТ ту же запись
     * (unique-ключ `(event_id, member_id, type, remind_no)` сохранён — это тот же row):
     * channel→EMAIL, status→PENDING, attempts→0, `next_retry_at`=null (сразу готова к отправке),
     * `error_message`=причина VK-неудачи (аудит). Возвращает 1 при успехе.
     *
     * **Атомарность (ревью M4, MINOR-1):** единственный условный UPDATE fallback'а — БЕЗ
     * предшествующего [markTerminalError]. Crash между двумя раздельными вызовами оставил бы
     * терминальный ERROR без fallback (нарушение §8); один conditional UPDATE либо переписывает
     * запись целиком, либо не меняет ничего. Условие `status <> 'SENT'` — защита от перезаписи
     * уже доставленной записи (те же гарантии, что у [markRetryableError]/[markTerminalError]).
     */
    @Modifying
    @Transactional
    @Query(
        value = "update notification_logs " +
            "set channel = 'EMAIL', status = 'PENDING', attempts = 0, next_retry_at = null, " +
            "error_message = :errorMessage " +
            "where id = :id and status <> 'SENT'",
        nativeQuery = true,
    )
    fun fallbackToEmail(@Param("id") id: Long, @Param("errorMessage") errorMessage: String): Int

    /**
     * Последние записи журнала для админ-страницы `/admin/notifications` с необязательными
     * фильтрами. Фильтры — строки (имена значений enum'ов); null — без фильтра. Нативные enum'ы
     * приводятся явным `cast` в SQL (JPQL-литералы/параметры с NAMED_ENUM-колонками генерируют
     * некорректный каст — см. примечание в шапке файла; строковый параметр + cast безопасен).
     * Сортировка — свежие сверху, с лимитом (журнал — диагностическая страница, не архив).
     */
    @Query(
        value = "select * from notification_logs " +
            "where (:status is null or status = cast(:status as notification_status)) " +
            "and (:channel is null or channel = cast(:channel as notification_channel)) " +
            "and (:type is null or type = :type) " +
            "order by created_at desc, id desc " +
            "limit :limit",
        nativeQuery = true,
    )
    fun findRecent(
        @Param("status") status: String?,
        @Param("channel") channel: String?,
        @Param("type") type: String?,
        @Param("limit") limit: Int,
    ): List<NotificationLog>

    /**
     * Ручная переотправка ERROR-записи (админ-журнал, «Повторить»): status→PENDING,
     * `next_retry_at`=now — sender подхватит запись на ближайшем poll'е. **Меняются ТОЛЬКО эти
     * два поля**: `attempts`/`error_message`/`sent_at` не трогаются — история доставки сохраняется
     * для аудита (следующая попытка доставки перезапишет `error_message`, успех очистит его —
     * [markSent]). `attempts` НЕ сбрасывается: после исчерпания авто-ретраев ручная переотправка
     * даёт ещё одну попытку доставки, и при повторном сбое запись возвращается в ERROR (с новой
     * причиной) — бесконечного цикла авто-ретраев не возникает.
     * Условие `status = 'ERROR'`: PENDING/SENT-записи не перезаписываются (возврат 0 — «Повторить»
     * осмыслен только для ERROR).
     */
    @Modifying
    @Transactional
    @Query(
        value = "update notification_logs " +
            "set status = 'PENDING', next_retry_at = :now " +
            "where id = :id and status = 'ERROR'",
        nativeQuery = true,
    )
    fun manualRetry(@Param("id") id: Long, @Param("now") now: Instant): Int
}
