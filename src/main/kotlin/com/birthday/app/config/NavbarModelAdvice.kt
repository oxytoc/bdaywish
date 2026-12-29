package com.birthday.app.config

import com.birthday.app.tenant.dto.NavbarWorkspaceRow
import com.birthday.app.tenant.service.WorkspaceService
import com.birthday.app.user.repository.UserRepository
import jakarta.servlet.http.HttpSession
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ModelAttribute

/**
 * Централизованная navbar-модель для всех страниц: атрибуты `isAuthenticated`,
 * `workspaces` (список [NavbarWorkspaceRow] — id и имя, без JPA-сущностей) и
 * `activeWorkspace` ([NavbarWorkspaceRow] или null) ставятся один раз на весь MVC,
 * раньше — каждый контроллер дублировал это вручную (риск пропуска на новых страницах).
 *
 * Анонимным запросам атрибуты НЕ ставятся: блоки navbar в layouts/base.html скрыты
 * двойным th:if (`isAuthenticated`), публичные страницы (login/register/forgot/reset/
 * verify/invite/wish/pay/privacy/terms) рендерятся как раньше. Контроллеры, которым
 * нужны полные данные (дашборд: inviteCode/реквизиты/TZ), кладут их собственными
 * атрибутами — navbar их не использует.
 *
 * Если аутентифицированного пользователя нет в БД (данные удалены в обход UI), атрибуты
 * пропускаются — navbar скроется; изоляцию по-прежнему проверяют сервисы контроллеров.
 */
@ControllerAdvice
class NavbarModelAdvice(
    private val workspaceService: WorkspaceService,
    private val userRepository: UserRepository,
) {

    @ModelAttribute
    fun addNavbarAttributes(authentication: Authentication?, session: HttpSession, model: Model) {
        if (authentication == null || !authentication.isAuthenticated ||
            authentication is AnonymousAuthenticationToken
        ) {
            return
        }
        val userId = userRepository.findByEmail(authentication.name)?.id ?: return
        model.addAttribute("isAuthenticated", true)
        model.addAttribute(
            "workspaces",
            workspaceService.listWorkspacesForUser(userId).map { NavbarWorkspaceRow(it.id!!, it.name) },
        )
        model.addAttribute(
            "activeWorkspace",
            workspaceService.getActiveWorkspace(userId, session)?.let { NavbarWorkspaceRow(it.id!!, it.name) },
        )
    }
}
