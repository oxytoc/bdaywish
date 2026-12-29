package com.birthday.app.tenant.service

import com.birthday.app.common.EmailNormalizer
import com.birthday.app.tenant.model.WorkspaceMember
import com.birthday.app.tenant.model.WorkspaceMemberRole
import com.birthday.app.tenant.repository.WorkspaceMemberRepository
import com.birthday.app.tenant.repository.WorkspaceRepository
import com.birthday.app.user.repository.UserRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * Присоединение к команде по invite-коду (`POST /join`).
 *
 * Пользователь аутентифицирован и сам вводит код команды, полученный от коллег, — учётная
 * запись уже создана и согласие на обработку ПДн дано при регистрации; на форме join
 * подтверждение согласие дублируется явным чекбоксом (валидируется контроллером).
 *
 * Создаётся запись `workspace_members` с ролью MEMBER, `user_id` текущего пользователя,
 * email из учётной записи (нормализованный) и днём рождения из формы. Invite-токен НЕ
 * генерируется: участник сразу заявлен (аккаунт есть), письмо-приглашение не нужно.
 *
 * Активный workspace НЕ переключается: команда добавляется к уже имеющимся, выбор активной —
 * переключателем в меню «Команды» (предсказуемое поведение для участников нескольких команд).
 *
 * **Защита от дублей email:** prelim-проверка [WorkspaceMemberRepository.existsByWorkspaceIdAndEmail]
 * (быстрый путь — [WorkspaceJoinResult.Status.EMAIL_TAKEN]); финальный guard — частичный
 * уникальный индекс `(workspace_id, email)`: гонка двух одновременных присоединений с одним
 * email отклоняется БД, а проигравший INSERT превращается в
 * [WorkspaceJoinEmailTakenException], которую ловит контроллер и рисует дружелюбной ошибкой
 * формы. Исключение бросается ИЗ-ПОД транзакции намеренно: глотать `DataIntegrityViolationException`
 * и возвращать результат нельзя — проигравший INSERT помечает общую транзакцию rollback-only,
 * и коммит внешнего интерцептора упал бы с `UnexpectedRollbackException` (500).
 */
@Service
class WorkspaceJoinService(
    private val workspaceRepository: WorkspaceRepository,
    private val workspaceMemberRepository: WorkspaceMemberRepository,
    private val userRepository: UserRepository,
    private val joinRateLimiter: JoinRateLimiter,
) {

    /**
     * Присоединяет пользователя [userId] к команде с кодом [rawCode].
     *
     * @param rawCode invite-код как введён (обрезается пробелы; пустой → код не найден);
     * @param birthDate день рождения участника (валидирован контроллером: не в будущем,
     *        не старше 120 лет);
     * @return [WorkspaceJoinResult] — успех с названием команды либо причина отказа.
     * @throws AccessDeniedException аутентифицированный пользователь не найден в БД.
     * @throws WorkspaceJoinEmailTakenException email уже занят в команде (гонка: prelim-проверка
     *         прошла, но уникальный индекс отклонил INSERT) — ловится контроллером.
     */
    @Transactional
    fun join(rawCode: String, userId: Long, birthDate: LocalDate): WorkspaceJoinResult {
        // Лимит попыток — первым: до обращений к БД (и при неверном коде, и при успехе).
        if (!joinRateLimiter.tryAcquire(userId)) {
            return WorkspaceJoinResult.rateLimited()
        }

        val user = userRepository.findById(userId)
            .orElseThrow { AccessDeniedException("Пользователь не найден: $userId") }

        val code = rawCode.trim()
        if (code.isEmpty()) {
            return WorkspaceJoinResult.codeNotFound()
        }
        val workspace = workspaceRepository.findByInviteCode(code)
            ?: return WorkspaceJoinResult.codeNotFound()
        val workspaceId = workspace.id!!

        if (workspaceMemberRepository.existsByWorkspaceIdAndUserId(workspaceId, userId)) {
            return WorkspaceJoinResult.alreadyMember()
        }

        val email = EmailNormalizer.normalize(user.email)
        if (workspaceMemberRepository.existsByWorkspaceIdAndEmail(workspaceId, email)) {
            return WorkspaceJoinResult.emailTaken()
        }

        // TOCTOU: между prelim-проверкой и INSERT другой запрос мог вставить тот же email —
        // частичный уникальный индекс (workspace_id, email) отклоняет INSERT. Исключение
        // уходит ИЗ-ПОД @Transactional (транзакция откатывается штатно), контроллер рисует
        // дружелюбную ошибку формы: глотать его здесь нельзя — проигравший INSERT помечает
        // общую транзакцию rollback-only, и коммит внешнего интерцептора упал бы с
        // UnexpectedRollbackException (500).
        try {
            workspaceMemberRepository.save(
                WorkspaceMember().apply {
                    this.workspaceId = workspaceId
                    this.userId = userId
                    displayName = resolveDisplayName(user.fullName)
                    role = WorkspaceMemberRole.MEMBER
                    this.birthDate = birthDate
                    this.email = email
                },
            )
        } catch (e: DataIntegrityViolationException) {
            throw WorkspaceJoinEmailTakenException()
        }
        return WorkspaceJoinResult.joined(workspace.name)
    }

    /**
     * Отображаемое имя участника: `full_name` учётной записи, если задан, иначе дефолт.
     * Отдельное поле имени на форме join НЕ запрашивается — минимум собираемых ПДн.
     */
    private fun resolveDisplayName(userFullName: String?): String =
        userFullName?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_DISPLAY_NAME

    companion object {
        /** Имя участника по умолчанию, когда в учётной записи нет `full_name`. */
        const val DEFAULT_DISPLAY_NAME = "Участник команды"
    }
}
