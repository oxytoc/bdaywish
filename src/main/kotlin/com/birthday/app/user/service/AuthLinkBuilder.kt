package com.birthday.app.user.service

import org.springframework.stereotype.Component
import org.springframework.web.servlet.support.ServletUriComponentsBuilder

/**
 * Сборка ссылок из письма (верификация / сброс пароля).
 *
 * Ссылка строится из ТЕКУЩЕГО запроса ([ServletUriComponentsBuilder.fromCurrentContextPath]) —
 * сервисы вызываются из контроллеров в контексте запроса. За Caddy с
 * `forward-headers-strategy: native` запрос несёт внешнюю схему/хост (X-Forwarded-*),
 * поэтому ссылка получается внешней без отдельного свойства app.base-url.
 * Решение зафиксировано в отчёте M1.2.
 */
@Component
class AuthLinkBuilder {

    fun verificationLink(rawToken: String): String =
        ServletUriComponentsBuilder.fromCurrentContextPath()
            .path("/verify-email")
            .queryParam("token", rawToken)
            .toUriString()

    fun passwordResetLink(rawToken: String): String =
        ServletUriComponentsBuilder.fromCurrentContextPath()
            .path("/reset-password")
            .queryParam("token", rawToken)
            .toUriString()
}
