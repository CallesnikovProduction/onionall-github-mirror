package dev.onionall.brawler.cli

import dev.onionall.brawler.research.ResearchExporter
import dev.onionall.brawler.research.ResearchWorkflow
import java.nio.file.Path
import java.util.concurrent.Callable
import picocli.CommandLine.*

/**
 * **Объединить команды M6 с явным выбором и одобрением источников.**
 *
 * Основные обязанности:
 * - Сохранять явные selection и approval.
 * - Разделять результаты discovery, crawl и export.
 * Связывает ввод с операциями над сессией; не изменяет её без соответствующей команды.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
object SessionCommands {

    /**
     * **Предоставить вложенным командам доступ к research workflow и выводу результата.**
     *
     * Связывает ввод с операциями над сессией; не изменяет её без соответствующей команды.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    abstract class Base : Callable<Int> {

        /**
         * **Получить родительскую команду, назначенную Picocli.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        lateinit var parent: ResearchCommands

        /**
         * **Получить research workflow из родительской команды.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        fun workflow() = parent.sessions()

        /**
         * **Вывести структурированный результат и вернуть код успешного завершения.**
         *
         * @param value передаваемое значение
         * @return сохранённое представление сессии
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        fun show(value: Map<String, Any?>): Int {
            workflow().print(value);
            return 0
        }
    }

    /**
     * **Выполнить разрешённый поиск Ahmia через Tor без загрузки найденных целей.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "discover",
        mixinStandardHelpOptions = true,
        description = ["Execute authorized Ahmia form search through Tor; no candidate targets are fetched."]
    )
    class Discover : Base() {

        /**
         * **Выбрать поддерживаемый источник поиска.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--provider"], defaultValue = "ahmia")
        lateinit var provider: String

        /**
         * **Задать поисковый запрос для выбранного источника поиска.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--query"], required = true)
        lateinit var query: String

        /**
         * **Ограничить число возвращаемых результатов поиска.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--limit"], defaultValue = "20")
        var limit = 20

        /**
         * **Указать путь к существующему runtime descriptor.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--runtime"], required = true)
        lateinit var runtime: Path

        /**
         * **Проверить provider, выполнить discovery и вернуть код по его результату.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require(provider == "ahmia") { "Only the verified Ahmia adapter is available" }
            val result = workflow().discover(query, limit, runtime)
            show(result)
            return if (result["discovery_state"] in setOf("FAILED", "CANCELLED")) 6 else 0
        }
    }

    /**
     * **Сохранить явно переданные seed-кандидаты без сетевого поиска.**
     *
     * Связывает ввод с операциями над сессией; не изменяет её без соответствующей команды.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "import",
        mixinStandardHelpOptions = true,
        description = ["Persist explicitly supplied candidate seeds; no provider/network claim."]
    )
    class Import : Base() {

        /**
         * **Передать список seed URL для локального импорта кандидатов.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--seed"], required = true)
        lateinit var seeds: List<String>

        /**
         * **Задать подпись для импортируемых seed-кандидатов.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--label"], defaultValue = "User supplied seeds")
        lateinit var label: String

        /**
         * **Импортировать переданные seed-кандидаты и вывести результат.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call() = show(workflow().importSeeds(seeds, label))
    }

    /**
     * **Показать сохранённые свидетельства обнаружения и текущий выбор кандидатов.**
     *
     * Связывает ввод с операциями над сессией; не изменяет её без соответствующей команды.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "candidates",
        mixinStandardHelpOptions = true,
        description = ["Read original discovery evidence and selection without crawling."]
    )
    class Candidates : Base() {

        /**
         * **Указать идентификатор research-сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Прочитать и вывести сохранённую сессию с кандидатами.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call() = show(workflow().session(id))
    }

    /**
     * **Изменить выбор seed-кандидатов без запуска crawl.**
     *
     * Связывает ввод с операциями над сессией; не изменяет её без соответствующей команды.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "select",
        mixinStandardHelpOptions = true
    )
    class Select : Base() {

        /**
         * **Указать идентификатор research-сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Перечислить идентификаторы выбираемых кандидатов через запятую.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--ids"], split = ",")
        var ids: List<String> = emptyList()

        /**
         * **Запросить выбор всех допустимых кандидатов.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--all-valid"])
        var all = false

        /**
         * **Перечислить идентификаторы исключаемых кандидатов через запятую.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--exclude"], split = ",")
        var exclude: List<String> = emptyList()

        /**
         * **Проверить наличие критериев выбора и сохранить обновлённую selection.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require(all || ids.isNotEmpty() || exclude.isNotEmpty()) { "Choose --all-valid, --ids or --exclude" }
            return show(workflow().select(id, ids, all, exclude))
        }
    }

    /**
     * **Одобрить точную сохранённую область batch-планов сессии.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "approve",
        mixinStandardHelpOptions = true,
        description = ["Approve the exact stored immutable batch scope."]
    )
    class Approve : Base() {

        /**
         * **Указать идентификатор research-сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Одобрить сохранённую сессию и вывести результат.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call() = show(workflow().approve(id))
    }

    /**
     * **Показать результаты сессии, разделяя acquisition, исполнение и наблюдения Frontier.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "status",
        mixinStandardHelpOptions = true,
        description = ["Separate acquisition, child execution and unknown Frontier terminal provenance."]
    )
    class Status : Base() {

        /**
         * **Указать идентификатор research-сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Указать путь к существующему runtime descriptor.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--runtime"])
        var runtime: Path? = null

        /**
         * **Указать путь к файлу capability для обращения к Admission/Frontier.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--admission-token-file"])
        var token: Path? = null

        /**
         * **Прочитать и вывести результаты сессии с доступными runtime-наблюдениями.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call() = show(workflow().results(id, runtime, token))
    }

    /**
     * **Показать захваченные страницы research-сессии.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "pages",
        mixinStandardHelpOptions = true
    )
    class Pages : Base() {

        /**
         * **Указать идентификатор research-сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Вывести страницы из сохранённых результатов сессии.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            val result = workflow().results(id, null, null)
            return show(mapOf("session_id" to id, "pages" to result["pages"]))
        }
    }

    /**
     * **Выполнить ограниченный локальный экспорт текста и свидетельств источников.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "export",
        mixinStandardHelpOptions = true,
        description = ["Bounded local export of untrusted captured text and source evidence; no AI upload."]
    )
    class Export : Base() {

        /**
         * **Указать идентификатор research-сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Выбрать формат локального экспорта результатов.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--format"], defaultValue = "markdown")
        lateinit var format: String

        /**
         * **Указать целевой путь для локального экспорта.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--output"], required = true)
        lateinit var output: Path

        /**
         * **Собрать результаты и подробности страниц для локального экспорта.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            val (result, details) = workflow().exportResults(id)
            return show(ResearchExporter.export(result, details, format, output))
        }
    }
}
