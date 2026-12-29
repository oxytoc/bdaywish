package com.birthday.app.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.PropertySource
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.bind.annotation.ModelAttribute
import java.time.Year

/**
 * Модельные атрибуты нижнего футера (shared/footer.html, M10.6) для ВСЕХ страниц:
 * версия сборки, текущий год и контакты разработчика. [ControllerAdvice] — чтобы не
 * дублировать атрибуты в каждом контроллере: футер рендерится на всех страницах
 * (подключается перед скриптами layouts/base).
 *
 * Версия — из build-info: `build.gradle.kts` → `springBoot { buildInfo() }`; задача
 * bootBuildInfo пишет META-INF/build-info.properties в ресурсы main source set (и
 * привязана к classes — файл доступен и в тестах). [PropertySource] кладёт его ключи
 * в Environment; `ignoreResourceNotFound` + дефолт `0.0.0` — defensive-ветка, если
 * сборка прошла без build-info (футер не падает, показывает sentinel-версию).
 *
 * Контакты разработчика — [DeveloperProperties] (`app.developer.*`, env-override);
 * пустые значения шаблон скрывает (строка «Разработчик» не рендерится).
 */
@ControllerAdvice
@PropertySource(value = ["classpath:META-INF/build-info.properties"], ignoreResourceNotFound = true)
class FooterModelAdvice(
    private val developerProperties: DeveloperProperties,
    @Value("\${build.version:0.0.0}") private val buildVersion: String,
) {

    @ModelAttribute("footerVersion")
    fun footerVersion(): String = buildVersion

    @ModelAttribute("footerYear")
    fun footerYear(): Int = Year.now().value

    @ModelAttribute("developerName")
    fun developerName(): String = developerProperties.name.trim()

    @ModelAttribute("developerEmail")
    fun developerEmail(): String = developerProperties.email.trim()
}
