package com.birthday.app.tenant.controller

import com.birthday.app.tenant.dto.WorkspaceCreateForm
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpSession
import jakarta.validation.Valid
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.Authentication
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.validation.BindingResult
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import java.time.LocalDate

/**
 * Экраны создания и переключения команды (PLAN.md §5 M1.3, §6 сценарий 1).
 *
 * Изоляция (правило 1 AGENTS.md): POST `/workspaces/{id}/activate` проверяет членство
 * в [WorkspaceService.activateWorkspace] — чужой workspace → [AccessDeniedException] → 403
 * (ExceptionHandlerExceptionResolver/ExceptionTranslationFilter Spring Security отдаёт 403;
 * решение: 403, а не редирект — попытка доступа к чужим данным должна быть видима
 * в логах/метриках как ошибка, а не «тихий» редирект).
 *
 * Все POST-формы закрыты CSRF (SecurityConfig); переключение в navbar — обычная
 * форма th:action со скрытым `_csrf` (правило 3 AGENTS.md).
 */
@Controller
@RequestMapping("/workspaces")
class WorkspaceController(
    private val workspaceService: WorkspaceService,
    private val userRepository: UserRepository,
) {

    @GetMapping("/new")
    fun createPage(authentication: Authentication, session: HttpSession, model: Model): String {
        addNavbarModel(authentication, session, model)
        if (!model.containsAttribute("form")) {
            model.addAttribute("form", WorkspaceCreateForm())
        }
        return "user/workspaces/new"
    }

    @PostMapping("/new")
    fun create(
        @ModelAttribute("form") @Valid form: WorkspaceCreateForm,
        binding: BindingResult,
        authentication: Authentication,
        session: HttpSession,
        model: Model,
    ): String {
        addNavbarModel(authentication, session, model)
        rejectTooOldBirthDate(binding, form.birthDate)
        if (binding.hasErrors()) {
            return "user/workspaces/new"
        }
        workspaceService.createWorkspace(
            name = form.name,
            creatorUserId = currentUserId(authentication),
            creatorBirthDate = form.birthDate!!,
            creatorDisplayName = null, // displayName берётся из fullName пользователя в сервисе
            session = session,
        )
        return "redirect:/dashboard"
    }

    /** Переключение активного workspace (navbar-dropdown; решение §13.6). */
    @PostMapping("/{id}/activate")
    fun activate(@PathVariable id: Long, authentication: Authentication, session: HttpSession): String {
        workspaceService.activateWorkspace(id, currentUserId(authentication), session)
        return "redirect:/dashboard"
    }

    /**
     * Удаление команды (M6, PLAN.md §5 M6/§13.12): только ADMIN (role-gating в
     * [WorkspaceService.deleteWorkspace] — MEMBER/не-member → 403); каскад всех данных
     * команды — на уровне БД. Кнопка на дашборде (dashboard.html) с JS-подтверждением.
     * После удаления дашборд покажет fallback (следующая команда или CTA создания).
     */
    @PostMapping("/{id}/delete")
    fun delete(@PathVariable id: Long, authentication: Authentication): String {
        workspaceService.deleteWorkspace(id, currentUserId(authentication))
        return "redirect:/dashboard"
    }

    /**
     * Возрастная граница ДР создателя (~120 лет): ДР раньше, чем today − 120 лет, — ошибка.
     * Стандартной jakarta-валидации на «не старше N лет» нет, поэтому вручную.
     */
    private fun rejectTooOldBirthDate(binding: BindingResult, birthDate: LocalDate?) {
        if (birthDate != null && birthDate.isBefore(LocalDate.now().minusYears(MAX_AGE_YEARS))) {
            binding.rejectValue(
                "birthDate",
                "birthDate.tooOld",
                "Слишком старый день рождения: не более $MAX_AGE_YEARS лет",
            )
        }
    }

    /** Атрибуты navbar (список команд + активный) — как в DashboardController. */
    private fun addNavbarModel(authentication: Authentication, session: HttpSession, model: Model) {
        val userId = currentUserId(authentication)
        model.addAttribute("isAuthenticated", true)
        model.addAttribute("workspaces", workspaceService.listWorkspacesForUser(userId))
        model.addAttribute("activeWorkspace", workspaceService.getActiveWorkspace(userId, session))
    }

    private fun currentUserId(authentication: Authentication): Long =
        userRepository.findByEmail(authentication.name)?.id
            ?: throw AccessDeniedException("Пользователь не найден: ${authentication.name}")

    companion object {
        /** Верхняя возрастная граница ДР создателя команды (реалистичный максимум). */
        const val MAX_AGE_YEARS = 120L
    }
}
