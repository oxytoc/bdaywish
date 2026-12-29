package com.birthday.app.legal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Тест-страж покрытия нижнего футера (M10.6, MINOR-1 ревью): КАЖДАЯ контент-страница
 * (каталоги templates/user, templates/auth, templates/public, templates/admin) обязана
 * подключать site-wide футер `shared/footer :: footer` (th:replace/th:insert). Новая
 * страница без подключения — красная сборка (регрессия покрытия не сторожилась постранично).
 *
 * Исключения (сознательно не покрыты):
 * - каталог `public/error` — страницы ошибок рендерятся ErrorResponder'ом напрямую (вне
 *   модельной Binding контроллеров, атрибуты футера были бы null) и минималистичны
 *   by design (M10.1);
 * - каталоги `shared` и `layouts` — фрагменты/layout, а не страницы (футер сам — фрагмент).
 *
 * Тест читает файловую систему напрямую (без Spring-контекста и контейнеров): Gradle
 * ставит рабочий каталог тестов в корень проекта, шаблоны читаются из
 * src/main/resources/templates.
 */
class FooterCoverageTest {

    @Test
    fun `все контент-шаблоны подключают нижний футер shared-footer`() {
        val templatesDir = Paths.get("src/main/resources/templates")
        assertThat(templatesDir)
            .describedAs("каталог шаблонов не найден — проверь working dir тестов (ожидается корень проекта)")
            .exists()

        // Фактическая форма подключения в шаблонах: <th:block th:replace="~{shared/footer :: footer}">;
        // допуск — th:replace/th:insert, ~{} опционально (альтернативные формы Thymeleaf).
        val footerConnection = Regex("""th:(replace|insert)\s*=\s*"~?\{?shared/footer\s*::\s*footer\}?""")
        val errorDir = templatesDir.resolve("public").resolve("error")

        val scanned = mutableListOf<Path>()
        val missing = mutableListOf<String>()
        for (area in listOf("user", "auth", "public", "admin")) {
            val areaDir = templatesDir.resolve(area)
            if (!Files.isDirectory(areaDir)) continue
            Files.walk(areaDir)
                .filter { it.toString().endsWith(".html") }
                .filter { !it.startsWith(errorDir) }
                .toList()
                .forEach { path ->
                    scanned.add(path)
                    if (!footerConnection.containsMatchIn(Files.readString(path))) {
                        missing.add(templatesDir.relativize(path).toString())
                    }
                }
        }

        assertThat(scanned)
            .describedAs("не просканировано ни одного шаблона — каталоги user/auth/public/admin не найдены")
            .isNotEmpty()
        assertThat(missing)
            .describedAs(
                "шаблоны без подключения нижнего футера — добавь " +
                    "<th:block th:replace=\"~{shared/footer :: footer}\"></th:block> перед layouts/base :: scripts",
            )
            .isEmpty()
    }
}
