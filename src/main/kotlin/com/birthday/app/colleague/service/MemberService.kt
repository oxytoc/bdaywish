package com.birthday.app.colleague.service

import com.birthday.app.colleague.config.MemberProperties
import com.birthday.app.colleague.dto.CsvImportResult
import com.birthday.app.colleague.dto.MemberCreateForm
import com.birthday.app.colleague.dto.MemberEditForm
import com.birthday.app.colleague.dto.MemberRow
import com.birthday.app.colleague.dto.TeamInviteRow
import com.birthday.app.common.EmailNormalizer
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.service.EmailSender
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Base64

/**
 * CRUD коллег в команде (PLAN.md §5 M2, §6 сценарий 1, §13.1 — claim-flow + 152-ФЗ).
 *
 * Мультитенантность и изоляция (правило 1 AGENTS.md, RLS НЕ используем): все операции идут
 * через проверку членства/роли текущего пользователя в [WorkspaceService]; чужой workspace →
 * [AccessDeniedException] → 403 (паттерн [WorkspaceService]). Управление (создание/правка/
 * удаление/resend/import) — только **ADMIN**; список — всем членам workspace.
 *
 * При создании member'а генерится одноразовый [WorkspaceMember.inviteToken] (SecureRandom
 * ≥128 бит, retry-паттерн как invite_code) и отправляется инвайт-письмо со ссылкой
 * `/invite/{token}` ([EmailSender]). Claim-flow (активация по токену) — в
 * [MemberClaimService]; здесь только админские операции.
 *
 * Email нормализуется (trim + lowercase, [EmailNormalizer]) — иначе `Colleague@X.com` и
 * `colleague@x.com` дали бы двух member'ов с одним адресом. Дубль email в пределах workspace
 * отклоняется ([MemberEmailDuplicateException]).
 */
@Service
class MemberService(
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceService: WorkspaceService,
    private val emailSender: EmailSender,
    private val memberLinkBuilder: MemberLinkBuilder,
    private val memberProperties: MemberProperties,
) {

    /**
     * Список коллег workspace — доступен ЛЮБОМУ члену (чужой → 403).
     *
     * View-строки [MemberRow] (PLAN.md §5 M8.4, §7 «DTO вместо JPA-сущностей»): JPA-сущность
     * [WorkspaceMember] с inviteToken/inviteTokenExpiresAt/vkUserId в модели шаблонов НЕ
     * «свечается». Для предзаполнения формы правки (нужен notifyChannels) —
     * [findMemberForEdit]; изоляционные проверки (requireMemberInWorkspace и т.п.) остаются
     * на сущностях.
     */
    fun listMembers(workspaceId: Long, actorUserId: Long): List<MemberRow> {
        requireMember(workspaceId, actorUserId)
        return workspaceMemberRepository.findByWorkspaceId(workspaceId).map { it.toMemberRow() }
    }

    /**
     * Входящие приглашения в команды для дашборда (M10.4): строки workspace_members с email
     * пользователя, ещё не привязанные к аккаунту (user_id IS NULL) и с invite_token.
     * Email нормализуется (trim + lowercase, [EmailNormalizer]) — member'ы хранят
     * нормализованный email, сравнение в PostgreSQL регистрозависимо.
     *
     * Истечение по TTL (M6): `inviteTokenExpiresAt != null && expiresAt < now` → expired=true
     * (для таких строк ссылка `/invite/{token}` не рендерится); legacy-строки до V9 без expiry
     * (null) НЕ считаются истёкшими — та же семантика, что у гейта claim'а в
     * [MemberClaimService.requireActiveInvite] (backfill V9 выставляет expiry строкам с токеном).
     *
     * View-строки [TeamInviteRow]: JPA-сущность [WorkspaceMember] с inviteToken/email/vkUserId
     * в модель шаблонов не кладётся. Изоляция: выборка только по email самого пользователя —
     * чужие приглашения не попадают (email до claim — единственная связь member'а с учёткой).
     * Сортировка — по названию команды (детерминированный порядок блока).
     */
    @Transactional(readOnly = true)
    fun listPendingInvitesByEmail(rawEmail: String): List<TeamInviteRow> {
        val email = EmailNormalizer.normalize(rawEmail)
        val members = workspaceMemberRepository.findByEmailAndUserIdIsNullAndInviteTokenIsNotNull(email)
        if (members.isEmpty()) return emptyList()
        // Названия команд одним запросом (FK workspace_id NOT NULL + ON DELETE CASCADE —
        // сирот не бывает; mapNotNull — defensive на случай рассогласования).
        val workspaceNames = workspaceRepository
            .findAllById(members.mapNotNull { it.workspaceId })
            .associate { it.id to it.name }
        val now = Instant.now()
        return members.mapNotNull { member ->
            val workspaceName = workspaceNames[member.workspaceId] ?: return@mapNotNull null
            TeamInviteRow(
                workspaceName = workspaceName,
                token = member.inviteToken!!, // finder гарантирует invite_token IS NOT NULL
                expired = member.inviteTokenExpiresAt?.isBefore(now) == true,
            )
        }.sortedBy { it.workspaceName }
    }

    /**
     * Коллега для предзаполнения формы правки (только ADMIN): полная сущность, включая
     * `notifyChannels` — поле [com.birthday.app.colleague.dto.MemberEditForm], которого в
     * [MemberRow] нет. В модель шаблона НЕ попадает (PLAN.md §5 M8.4): контроллер строит из
     * неё form-DTO [MemberEditForm].
     */
    fun findMemberForEdit(workspaceId: Long, memberId: Long, actorUserId: Long): WorkspaceMember {
        requireAdmin(workspaceId, actorUserId)
        return requireMemberInWorkspace(workspaceId, memberId)
    }

    /**
     * Добавляет коллегу (только ADMIN): создаёт member с invite_token + invite_sent_at=now,
     * отправляет инвайт-письмо. Аттестация «коллега не против» (152-ФЗ) валидируется формой
     * ([MemberCreateForm.attested], @AssertTrue) — здесь она уже гарантирована.
     *
     * @throws MemberEmailDuplicateException если email уже занят в этой workspace (в т.ч. гонка
     *         двух админов — финальный guard partial unique-индекс V8, MINOR-4).
     */
    @Transactional
    fun createMember(workspaceId: Long, actorUserId: Long, form: MemberCreateForm): WorkspaceMember {
        requireAdmin(workspaceId, actorUserId)
        val email = EmailNormalizer.normalize(form.email)
        if (workspaceMemberRepository.existsByWorkspaceIdAndEmail(workspaceId, email)) {
            throw MemberEmailDuplicateException()
        }
        // TOCTOU (MINOR-4): между exists-проверкой и INSERT другой админ мог вставить тот же email —
        // partial unique-индекс (workspace_id, email) V8 отклоняет INSERT → friendly-ошибка.
        val member = try {
            workspaceMemberRepository.save(
                WorkspaceMember().apply {
                    this.workspaceId = workspaceId
                    displayName = form.displayName.trim()
                    birthDate = form.birthDate!!
                    this.email = email
                    role = WorkspaceMemberRole.MEMBER
                    notifyChannels = form.notifyChannels.filter { it in NOTIFY_CHANNELS }
                    inviteToken = generateUniqueInviteToken()
                    inviteSentAt = Instant.now()
                    // TTL инвайт-токена (M6, §13.13, V9): ~7 дней — истёкший claim отклоняется.
                    inviteTokenExpiresAt = newInviteTokenExpiry()
                }
            )
        } catch (e: DataIntegrityViolationException) {
            throw MemberEmailDuplicateException()
        }
        emailSender.sendMemberInvite(email, memberLinkBuilder.inviteLink(member.inviteToken!!))
        return member
    }

    /**
     * Правит коллегу (только ADMIN): display_name/birth_date/email/notify_channels.
     * invite_token НЕ меняет (перевыпуск — отдельное [resendInvite]).
     *
     * @throws MemberEmailDuplicateException если новый email занят ДРУГИМ member'ом workspace
     *         (в т.ч. гонка двух админов — partial unique-индекс V8, MINOR-4).
     */
    @Transactional
    fun updateMember(workspaceId: Long, memberId: Long, actorUserId: Long, form: MemberEditForm): WorkspaceMember {
        requireAdmin(workspaceId, actorUserId)
        val member = requireMemberInWorkspace(workspaceId, memberId)
        val newEmail = EmailNormalizer.normalize(form.email)
        // Дубль допустим, если email не изменился (member保留 свой); иначе — занят другим.
        if (member.email != newEmail &&
            workspaceMemberRepository.existsByWorkspaceIdAndEmail(workspaceId, newEmail)
        ) {
            throw MemberEmailDuplicateException()
        }
        member.displayName = form.displayName.trim()
        member.birthDate = form.birthDate!!
        member.email = newEmail
        member.notifyChannels = form.notifyChannels.filter { it in NOTIFY_CHANNELS }
        // Явный flush (MINOR-4): dirty checking персистит на коммите — вне метода не поймать
        // нарушение unique-индекса (workspace_id, email) V8 при гонке двух админов.
        return try {
            workspaceMemberRepository.flush()
            member
        } catch (e: DataIntegrityViolationException) {
            throw MemberEmailDuplicateException()
        }
    }

    /**
     * Удаляет коллегу (только ADMIN). Каскады по схеме БД (birthday_events/contributions/
     * notification_logs → workspace_members ON DELETE CASCADE; workspaces.default_treasurer_member_id
     * → SET NULL) обрабатывает PostgreSQL (§4, §4.7). В M2 событий/взносов ещё нет (M3/M5).
     *
     * Гард «последний ADMIN» (MINOR-8): admin не может удалить САМОГО себя, если он единственный
     * ADMIN workspace — иначе workspace необслуживаем (все requireAdmin → 403, назначить нового
     * админа некому). Самоудаление разрешено, если остаются другие ADMIN'ы; удаление ЧУЖОГО
     * ADMIN'а разрешено всегда.
     *
     * @throws LastAdminDeletionException единственному ADMIN'у при попытке удалить себя.
     */
    @Transactional
    fun deleteMember(workspaceId: Long, memberId: Long, actorUserId: Long) {
        requireAdmin(workspaceId, actorUserId)
        val member = requireMemberInWorkspace(workspaceId, memberId)
        val isSelfDeletion = member.userId == actorUserId
        if (isSelfDeletion && member.role == WorkspaceMemberRole.ADMIN &&
            workspaceMemberRepository.countByWorkspaceIdAndRole(workspaceId, WorkspaceMemberRole.ADMIN) == 1L
        ) {
            throw LastAdminDeletionException()
        }
        workspaceMemberRepository.delete(member)
    }

    /**
     * «Отправить инвайт заново» (только ADMIN): генерит НОВЫЙ invite_token (старый становится
     * недействительным, т.к. поиск идёт по текущему токену — [WorkspaceMemberRepository.findByInviteToken])
     * и отправляет письмо.
     */
    @Transactional
    fun resendInvite(workspaceId: Long, memberId: Long, actorUserId: Long): WorkspaceMember {
        requireAdmin(workspaceId, actorUserId)
        val member = requireMemberInWorkspace(workspaceId, memberId)
        val token = generateUniqueInviteToken()
        member.inviteToken = token
        member.inviteSentAt = Instant.now()
        // TTL обновляется вместе с токеном (M6, §13.13): у resend'нутого инвайта свежих 7 дней.
        member.inviteTokenExpiresAt = newInviteTokenExpiry()
        member.email?.let { emailSender.sendMemberInvite(it, memberLinkBuilder.inviteLink(token)) }
        return member
    }

    /**
     * Member пользователя в workspace (для профиля: предзаполнение VK-формы). null — не member.
     */
    fun findMember(workspaceId: Long, userId: Long): WorkspaceMember? =
        workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)

    /**
     * Подключает VK коллеге в его профиле (PLAN.md §5 M2, §8): обновляет vk_user_id +
     * vk_messages_allowed у member'а текущего пользователя в workspace. VK-стаб до M4
     * (реальный VK ID OAuth — M4). Проверяет, что пользователь — member workspace.
     */
    @Transactional
    fun connectVk(workspaceId: Long, userId: Long, vkUserId: Long?, vkMessagesAllowed: Boolean): WorkspaceMember {
        val member = workspaceMemberRepository.findByWorkspaceIdAndUserId(workspaceId, userId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        member.vkUserId = vkUserId
        member.vkMessagesAllowed = vkMessagesAllowed && vkUserId != null
        return member
    }

    /**
     * CSV-импорт коллег (только ADMIN; PLAN.md §5 M2). Формат: заголовок
     * `display_name,birth_date,email[,vk_user_id]`, UTF-8, дата ISO `yyyy-MM-dd`.
     *
     * Лимиты: файл ≤ [MemberProperties.csvMaxBytes] (проверяется в контроллере), строки данных
     * ≤ [MemberProperties.csvMaxRows] (превышение → отказ всего импорта).
     *
     * **Частичный импорт** (решение M2): валидные строки импортируются (member + invite_token +
     * письмо), невалидные — пропускаются с отчётом (номер строки + причина). Метод НЕ
     * @Transactional: каждая валидная строка коммитится независимо (repository.save), поэтому
     * ошибка одной строки не откатывает остальные. Дубль email внутри файла отсекается набором
     * [seenEmails] (в пределах одной транзакции-на-строку запрос к БД может не увидеть только что
     * сохранённое).
     */
    fun importCsv(workspaceId: Long, actorUserId: Long, content: String): CsvImportResult {
        requireAdmin(workspaceId, actorUserId)

        val text = if (content.startsWith(BOM)) content.removePrefix(BOM) else content
        // Номера строк — ОРИГИНАЛЬНЫЕ позиции в файле (1-based, MINOR-2): пустые строки
        // пропускаются, но НЕ сдвигают номера последующих строк (отчёт совпадает с редактором).
        val lines = text.split('\n').map { it.trimEnd('\r') }.withIndex()
            .filter { it.value.isNotBlank() }
        if (lines.isEmpty()) {
            return CsvImportResult(0, listOf(CsvImportResult.RowError(1, "Файл пуст (нет строк)")))
        }

        val header = parseCsvLine(lines.first().value).map { it.trim().lowercase() }
        if (header.size < 3 ||
            header[0] != "display_name" || header[1] != "birth_date" || header[2] != "email"
        ) {
            return CsvImportResult(
                0,
                listOf(CsvImportResult.RowError(1, "Неверный заголовок: ожидается display_name,birth_date,email[,vk_user_id]")),
            )
        }

        val dataRows = lines.drop(1)
        if (dataRows.size > memberProperties.csvMaxRows) {
            return CsvImportResult(
                0,
                listOf(CsvImportResult.RowError(1, "Слишком много строк: ${dataRows.size} > лимита ${memberProperties.csvMaxRows}")),
            )
        }

        var imported = 0
        val errors = mutableListOf<CsvImportResult.RowError>()
        val seenEmails = mutableSetOf<String>()
        dataRows.forEach { (originalIdx, line) ->
            // originalIdx — 0-based позиция строки в исходном файле (withIndex до фильтрации
            // пустых); заголовок — строка 1, первая строка данных — строка 2 → rowNum = idx + 1.
            val rowNum = originalIdx + 1
            val error = importRow(workspaceId, rowNum, parseCsvLine(line), seenEmails)
            if (error == null) imported++ else errors.add(error)
        }
        return CsvImportResult(imported, errors)
    }

    // ------------------------------------------------------------------
    // Внутреннее
    // ------------------------------------------------------------------

    /**
     * Валидирует одну строку CSV (правила как в форме добавления) и, если валидна, импортирует
     * member (invite_token + invite_sent_at + письмо). Возвращает [CsvImportResult.RowError]
     * с номером строки [rowNum] или null при успехе.
     *
     * Дубль email: (а) внутри файла — по набору [seenEmails]; (б) с существующими member'ами —
     * через [WorkspaceMemberRepository.existsByWorkspaceIdAndEmail].
     */
    private fun importRow(
        workspaceId: Long,
        rowNum: Int,
        fields: List<String>,
        seenEmails: MutableSet<String>,
    ): CsvImportResult.RowError? {
        fun err(message: String) = CsvImportResult.RowError(rowNum, message)

        if (fields.size < 3) {
            return err("Недостаточно колонок: ожидается display_name,birth_date,email[,vk_user_id]")
        }
        val displayName = fields[0].trim()
        val birthDateStr = fields[1].trim()
        val emailStr = fields[2].trim()
        val vkStr = if (fields.size >= 4) fields[3].trim() else ""

        if (displayName.isBlank()) return err("Пустое display_name")
        if (displayName.length > MAX_DISPLAY_NAME_LENGTH) return err("display_name длиннее $MAX_DISPLAY_NAME_LENGTH символов")

        val birthDate = try {
            LocalDate.parse(birthDateStr) // ISO yyyy-MM-dd
        } catch (e: Exception) {
            return err("Некорректная дата '$birthDateStr' (ожидается yyyy-MM-dd)")
        }
        val now = LocalDate.now()
        if (birthDate.isAfter(now)) return err("День рождения в будущем: $birthDateStr")
        if (birthDate.isBefore(now.minusYears(MAX_AGE_YEARS))) return err("Слишком старый день рождения (> $MAX_AGE_YEARS лет)")

        if (emailStr.isBlank()) return err("Пустой email")
        if (!EMAIL_REGEX.matches(emailStr)) return err("Некорректный email '$emailStr'")
        val email = EmailNormalizer.normalize(emailStr)

        var vkUserId: Long? = null
        if (vkStr.isNotEmpty()) {
            vkUserId = vkStr.toLongOrNull() ?: return err("Некорректный vk_user_id '$vkStr' (ожидается число)")
            if (vkUserId <= 0) return err("vk_user_id должен быть положительным числом")
        }

        if (seenEmails.contains(email)) return err("Дубль email в файле: $email")
        if (workspaceMemberRepository.existsByWorkspaceIdAndEmail(workspaceId, email)) {
            return err("Email $email уже в команде")
        }
        seenEmails.add(email)

        // TOCTOU (MINOR-4): между exists-проверкой и INSERT другой админ/импорт мог вставить
        // тот же email — partial unique-индекс (workspace_id, email) V8 отклоняет строку
        // (save при IDENTITY-генерации выполняет INSERT немедленно, в своей транзакции).
        val member = try {
            workspaceMemberRepository.save(
                WorkspaceMember().apply {
                    this.workspaceId = workspaceId
                    this.displayName = displayName
                    this.birthDate = birthDate
                    this.email = email
                    role = WorkspaceMemberRole.MEMBER
                    // vk_user_id из CSV сохраняем как контакт, но vk_messages_allowed НЕ ставим:
                    // разрешение на сообщения коллега даёт сам при claim/profile (152-ФЗ / §8).
                    if (vkUserId != null) this.vkUserId = vkUserId
                    inviteToken = generateUniqueInviteToken()
                    inviteSentAt = Instant.now()
                    inviteTokenExpiresAt = newInviteTokenExpiry() // TTL (M6, §13.13, V9)
                }
            )
        } catch (e: DataIntegrityViolationException) {
            return err("Email $email уже в команде")
        }
        emailSender.sendMemberInvite(email, memberLinkBuilder.inviteLink(member.inviteToken!!))
        return null
    }

    private fun requireMember(workspaceId: Long, actorUserId: Long): WorkspaceMemberRole {
        val role = workspaceService.roleInWorkspace(workspaceId, actorUserId)
            ?: throw AccessDeniedException("Нет доступа к workspace $workspaceId")
        return role
    }

    private fun requireAdmin(workspaceId: Long, actorUserId: Long) {
        val role = requireMember(workspaceId, actorUserId)
        if (role != WorkspaceMemberRole.ADMIN) {
            throw AccessDeniedException("Доступно только администратору команды")
        }
    }

    private fun requireMemberInWorkspace(workspaceId: Long, memberId: Long): WorkspaceMember =
        workspaceMemberRepository.findByWorkspaceIdAndId(workspaceId, memberId)
            ?: throw AccessDeniedException("Коллега не найден в этом workspace")

    /**
     * Маппинг сущности в view-строку [MemberRow] (PLAN.md §5 M8.4): токены
     * (`inviteToken`/`inviteTokenExpiresAt`) и сырой `vkUserId`/`userId` в модель не
     * попадают — только производные признаки ([MemberRow.claimed]/[MemberRow.vkConnected]).
     */
    private fun WorkspaceMember.toMemberRow(): MemberRow = MemberRow(
        id = id!!,
        displayName = displayName,
        birthDate = birthDate,
        email = email,
        role = role,
        inviteSentAt = inviteSentAt,
        claimed = userId != null,
        vkConnected = vkUserId != null,
    )

    /**
     * Разбор одной CSV-строки с поддержкой двойных кавычек (экранирование `""` → `"`).
     * Простое разделение по запятой не подошло бы для display_name с запятой/кавычкой.
     */
    private fun parseCsvLine(line: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' ->
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        current.append('"') // экранированная кавычка ""
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                c == ',' && !inQuotes -> {
                    result.add(current.toString())
                    current.setLength(0)
                }
                else -> current.append(c)
            }
            i++
        }
        result.add(current.toString())
        return result
    }

    /**
     * Уникальный invite_token: 16 криптостойких байт → Base64-url без padding (≥128 бит,
     * правило 4 AGENTS.md). Коллизию отсекаем prelim-проверкой [existsByInviteToken] с retry;
     * финальный guard — UNIQUE-констрейнт БД (§4.3). Паттерн как invite_code (WorkspaceService).
     */
    private fun generateUniqueInviteToken(): String {
        repeat(MAX_TOKEN_ATTEMPTS) {
            val bytes = ByteArray(INVITE_TOKEN_BYTES)
            secureRandom.nextBytes(bytes)
            val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (!workspaceMemberRepository.existsByInviteToken(token)) return token
        }
        throw IllegalStateException("Не удалось сгенерировать уникальный invite_token")
    }

    /**
     * Expiry нового инвайт-токена: now + [INVITE_TOKEN_TTL_DAYS] дней (M6, §13.13, V9).
     * Выставляется при каждой генерации токена (создание member'а, CSV-импорт, resend).
     */
    private fun newInviteTokenExpiry(): Instant =
        Instant.now().plus(INVITE_TOKEN_TTL_DAYS, ChronoUnit.DAYS)

    companion object {
        private const val INVITE_TOKEN_BYTES = 16 // 128 бит

        /** TTL инвайт-токена — 7 дней (PLAN.md §5 M6, §13.13: «~7 дней, resend обновляет»). */
        internal const val INVITE_TOKEN_TTL_DAYS = 7L

        private const val MAX_TOKEN_ATTEMPTS = 10
        private const val MAX_AGE_YEARS = 120L
        private const val MAX_DISPLAY_NAME_LENGTH = 100
        private const val BOM = "\uFEFF"
        private val NOTIFY_CHANNELS = setOf("EMAIL", "VK")
        private val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
        private val secureRandom = SecureRandom()
    }
}
