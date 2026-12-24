package com.birthday.app.colleague.service

import org.springframework.stereotype.Component
import org.springframework.web.servlet.support.ServletUriComponentsBuilder

/**
 * Сборка ссылок-инвайтов для писем (PLAN.md §5 M2, §9).
 *
 * Ссылка строится из ТЕКУЩЕГО запроса ([ServletUriComponentsBuilder.fromCurrentContextPath]) —
 * паттерн [com.birthday.app.user.service.AuthLinkBuilder]: сервисы вызываются из контроллеров
 * в контексте запроса. За Caddy с `forward-headers-strategy: native` запрос несёт внешнюю
 * схему/хост (X-Forwarded-*), поэтому ссылка `/invite/{token}` получается внешней без
 * отдельного свойства app.base-url.
 */
@Component
class MemberLinkBuilder {

    /** Ссылка активации коллеги: `{base}/invite/{token}`. */
    fun inviteLink(rawToken: String): String =
        ServletUriComponentsBuilder.fromCurrentContextPath()
            .path("/invite/")
            .path(rawToken)
            .toUriString()
}
