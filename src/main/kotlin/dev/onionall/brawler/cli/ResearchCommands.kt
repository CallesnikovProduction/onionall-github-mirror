package dev.onionall.brawler.cli

import java.nio.file.Files as NioFiles
import java.nio.file.LinkOption
import java.nio.file.Path
import dev.onionall.brawler.research.LocalResearchSearch
import dev.onionall.brawler.research.ResearchBatchValidation
import dev.onionall.brawler.research.ResearchWorkflow
import dev.onionall.brawler.research.StoredResearchRoute
import java.util.concurrent.Callable
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand

/**
 * **Единый exit code для запуска Research и Thread.**
 *
 * Не приравнивает паузу в пределах бюджета к ошибке или отмене.
 *
 * @param result наблюдаемый результат координатора.
 * @return 6 при отмене или сбое исполнения, иначе 0.
 * @author Stephan Kolesnikov
 */
internal fun researchRunExitCode(result: Map<String, Any?>): Int {
    val failures = ((result["metrics"] as? Map<*, *>)?.get("seeds_execution_failed") as? Number)?.toInt() ?: 0
    return if (result["session_status"] == "CANCELLED" || failures > 0) 6 else 0
}

/**
 * **Объединить ограниченные research-команды над существующими планами и Frontier.**
 *
 * Основные обязанности:
 * - Связать legacy research ID с plan ID, а M6 session — с отдельными immutable child plans.
 * - Получать существующие Java-сервисы через [Backend]: Kotlin компилируется первым.
 * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
 *
 * @property backend Адаптер существующих сервисов и вывода CLI.
 * @property workflow Необязательный workflow research-сессий.
 * @author GPT-6 Astra
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
@Command(
    name = "research",
    mixinStandardHelpOptions = true,
    description = ["Plan, explicitly approve/run and inspect bounded research."],
    subcommands = [
        ResearchCommands.Plan::class,
        ResearchCommands.Run::class,
        ResearchCommands.Results::class,
        ResearchCommands.Links::class,
        ResearchCommands.Files::class,
        ResearchCommands.Search::class,
        ResearchCommands.Document::class,
        ResearchCommands.Route::class,
        ResearchCommands.Batch::class,
        SessionCommands.Discover::class,
        SessionCommands.Import::class,
        SessionCommands.Candidates::class,
        SessionCommands.Select::class,
        SessionCommands.Approve::class,
        SessionCommands.Status::class,
        SessionCommands.Pages::class,
        SessionCommands.Export::class,
        ThreadCommands::class
    ]
)
class ResearchCommands @JvmOverloads constructor(
    /**
     * **Реализация прикладных операций.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val backend: Backend,
    /**
     * **Процесс обработки сессии.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val workflow: ResearchWorkflow? = null
) : Callable<Int> {

    /**
     * **Вернуть подключённый research workflow или отклонить вызов при его отсутствии.**
     *
     * @return интерфейс управления сессиями
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    fun sessions(): ResearchWorkflow = requireNotNull(workflow) { "Research session backend unavailable" }

    /**
     * **Определить, существует ли идентификатор в подключённом workflow сессий.**
     *
     * @param id идентификатор
     * @return результат проверки «определить, существует ли идентификатор в подключённом workflow сессий»
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private fun isSession(id: String): Boolean = workflow?.exists(id) == true

    /**
     * **Изолировать Kotlin CLI от Java-сервисов через узкую границу компиляции.**
     *
     * Реализация делегирует вызовы существующим Java services.
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    interface Backend {

        /**
         * **Создать и сохранить план для URL с переданными ограничениями глубины и страниц.**
         *
         * @param url адрес записи
         * @param depth глубина относительно источника
         * @param pages предел числа страниц
         * @return подготовленные параметры плана
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun plan(url: String, depth: Int, pages: Int): Map<String, Any?>

        /**
         * **Прочитать существующий план по его идентификатору.**
         *
         * @param id идентификатор
         * @return ранее созданный план
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun existing(id: String): Map<String, Any?>

        /**
         * **Одобрить сохранённый план по его идентификатору.**
         *
         * @param id идентификатор
         * @return сведения об утверждённом плане
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun approve(id: String): Map<String, Any?>

        /**
         * **Запустить план через существующие сервисы с runtime descriptor и capability-файлом.**
         *
         * @param id идентификатор
         * @param runtime описание среды запуска
         * @param token файл полномочий
         * @return сведения о результате запуска
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun start(id: String, runtime: Path, token: Path): Map<String, Any?>

        /**
         * **Получить состояние плана с доступными runtime-наблюдениями; сервис может сохранять reconciliation.**
         *
         * @param id идентификатор
         * @param runtime описание среды запуска
         * @param token файл полномочий
         * @return статус задания и доступные наблюдения
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun status(id: String, runtime: Path?, token: Path?): Map<String, Any?>

        /**
         * **Получить архивные страницы указанного плана.**
         *
         * @param id идентификатор
         * @return ограниченная выборка страниц
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun pages(id: String): Map<String, Any?>

        /**
         * **Получить наблюдавшиеся ссылки указанного плана.**
         *
         * @param id идентификатор
         * @return известные связи между записями
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun links(id: String): Map<String, Any?>

        /**
         * **Найти архивные страницы по запросу с необязательными фильтрами job и host.**
         *
         * @param query поисковый запрос
         * @param id идентификатор
         * @param host имя узла
         * @param limit предельное количество элементов
         * @return результаты поиска по заданным условиям
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun search(query: String, id: String?, host: String?, limit: Int): Map<String, Any?>

        /**
         * **Finds the latest verified archive projection by its stored page ID.**
         *
         * @param pageId идентификатор страницы или документа
         * @return данные документа для выбранного снимка
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun document(pageId: String): Map<String, Any?>

        /**
         * **Передать структурированный результат подключённому механизму вывода CLI.**
         *
         * @param value передаваемое значение
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(Exception::class)
        fun print(value: Map<String, Any?>)
    }

    /**
     * **Вывести доступные подкоманды и признак обязательного одобрения.**
     *
     * @return код завершения команды
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    override fun call(): Int {
        backend.print(
            mapOf(
                "commands" to
                    listOf(
                        "discover",
                        "import",
                        "candidates",
                        "select",
                        "plan",
                        "approve",
                        "run",
                        "status",
                        "pages",
                        "results",
                        "links",
                        "files",
                        "search",
                        "document",
                        "route",
                        "batch",
                        "export",
                        "thread"),
                "approval_required" to true,
                "scheduling_owner" to "URLFrontier"))
        return 0
    }

    /**
     * **Создать ограниченный план для одного URL или выбранных источников сессии без запуска crawl.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "plan",
        mixinStandardHelpOptions = true,
        description = ["Validate one onion URL and persist its scope; no network or approval."]
    )
    class Plan : Callable<Int> {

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
         * **Задать исходный URL для создания плана.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--url"])
        var url: String? = null

        /**
         * **Выбрать сессию вместо отдельного URL или legacy-плана.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--session"])
        var session: String? = null

        /**
         * **Ограничить число страниц в каждом дочернем плане сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--pages-per-seed"], defaultValue = "5")
        var perSeed = 5

        /**
         * **Задать общий бюджет страниц для планирования сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--global-pages"], defaultValue = "100")
        var globalPages = 100

        /**
         * **Задать глубину создаваемого плана в пределах выбранного workflow.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--depth"], defaultValue = "2")
        var depth = 2

        /**
         * **Ограничить число страниц создаваемого плана.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--max-pages"], defaultValue = "20")
        var pages = 20

        /**
         * **Проверить выбор URL или сессии, сохранить план и вывести результат.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require((url == null) != (session == null)) { "Choose --url or --session" }
            if (session != null) {
                parent.backend.print(parent.sessions().plan(session!!, depth, perSeed, globalPages))
                return 0
            }
            require(depth in 0..2 && pages in 1..20) { "Research requires depth 0..2 and max-pages 1..20" }
            val plan = parent.backend.plan(url!!, depth, pages)
            parent.backend.print(
                plan +
                    mapOf(
                        "research_id" to plan["plan_id"],
                        "next" to "Inspect scope, then research run --plan ${plan["plan_id"]} --approve",
                        "network_requests" to 0))
            return 0
        }
    }

    /**
     * **Запустить план или сессию через существующий workflow с проверкой явного одобрения.**
     *
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "run",
        mixinStandardHelpOptions = true,
        description = ["Run an approved plan through existing Admission/Storm; --approve grants explicit approval."]
    )
    class Run : Callable<Int> {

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
         * **Указать идентификатор legacy-плана для запуска.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--plan"])
        var id: String? = null

        /**
         * **Выбрать сессию вместо отдельного URL или legacy-плана.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--session"])
        var session: String? = null

        /**
         * **Ограничить общее время исполнения сессии в секундах.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--total-seconds"], defaultValue = "600")
        var totalSeconds = 600

        /**
         * **Задать продолжительность одного интервала исполнения сессии в секундах.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--slice-seconds"], defaultValue = "45")
        var sliceSeconds = 45

        /**
         * **Задать timeout сетевого запроса сессии в миллисекундах.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--request-timeout-ms"], defaultValue = "30000")
        var requestTimeout = 30000

        /**
         * **Запросить продолжение исполнения существующей сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--resume"])
        var resume = false

        /**
         * **Разрешить явное одобрение сохранённого scope перед запуском.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--approve"])
        var approve = false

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
         * **Указать путь к файлу capability для обращения к Admission/Frontier.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--admission-token-file"], required = true)
        lateinit var token: Path

        /**
         * **Проверить scope и одобрение, запустить исполнение и вывести результат.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require((id == null) != (session == null)) { "Choose --plan or --session" }
            if (session != null) {
                val workflow = parent.sessions()
                if (approve) workflow.approve(session!!)
                val result = workflow.run(session!!, runtime, token, totalSeconds, sliceSeconds, requestTimeout, resume)
                parent.backend.print(result)
                return researchRunExitCode(result)
            }
            val backend = parent.backend
            val actualId = id!!
            val plan = backend.existing(actualId)
            // Не расширяем уже сохранённый scope и не пересоздаём план при resume.
            require((plan["depth"] as Number).toInt() in 0..2 && (plan["max_pages"] as Number).toInt() in 1..20) {
                "Plan exceeds research bounds"
            }

            require(plan["approved"] == true || approve) { "Explicit approval required; inspect the stored plan first" }
            if (plan["approved"] != true) backend.approve(actualId)
            val execution = backend.start(actualId, runtime, token)
            backend.print(
                execution +
                    mapOf(
                        "research_id" to id,
                        "next" to "research results $id",
                        "completion_basis" to "USE_AUTHORITATIVE_STATUS"))
            return if (execution["passed"] == true) 0 else 6
        }
    }

    /**
     * **Показать состояние, архивные страницы, ссылки и ограниченные метрики исследования.**
     *
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "results",
        mixinStandardHelpOptions = true,
        description = ["Read actual scheduler observations, archived pages and bounded graph metrics."]
    )
    class Results : Callable<Int> {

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
         * **Указать идентификатор research-плана или сессии.**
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
         * **Собрать и вывести результаты сессии либо наблюдения и метрики legacy-плана.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            if (parent.isSession(id)) {
                val result = parent.sessions().results(id, runtime, token)
                parent.backend.print(result)
                return 0
            }
            val b = parent.backend
            val status = b.status(id, runtime, token)
            val pageWindow = b.pages(id)
            val linkWindow = b.links(id)
            val pages = rows(pageWindow, "pages")
            val links = rows(linkWindow, "links")
            val files = links.filter { it["disposition"] == "METADATA_ONLY" }
            val counts = status["counts"] as? Map<*, *>
            b.print(
                mapOf(
                    "research_id" to id,
                    "status" to status,
                    "pages" to pages,
                    "links" to links,
                    "file_candidates" to files,
                    "metrics" to
                        mapOf(
                            "archived_pages" to status["archived_pages"],
                            "listed_html_bytes" to pages.sumOf { (it["content_size"] as Number).toLong() },
                            "listed_links" to links.size,
                            "listed_file_candidates" to files.size,
                            "admitted_urls" to counts?.get("reserved"),
                            "pending_urls" to counts?.get("pending"),
                            "failure_observations" to status["failure_observation_count"],
                            "fetch_attempts" to null,
                            "retry_attempts" to null,
                            "fetch_duration_ms" to null),
                    "read_limit" to 100,
                    "pages_may_be_truncated" to mayBeTruncated(pageWindow, pages.size),
                    "links_may_be_truncated" to mayBeTruncated(linkWindow, links.size),
                    "binary_downloads" to 0))
            return if (runtime != null && status["authoritative_readback_current"] != true) 6 else 0
        }
    }

    /**
     * **Показать наблюдавшиеся ссылки и результаты admission.**
     *
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "links",
        mixinStandardHelpOptions = true,
        description = ["Read observed links and admission dispositions."]
    )
    class Links : Callable<Int> {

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
         * **Указать идентификатор research-плана или сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Вывести сохранённые ссылки с признаком возможного усечения.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            if (parent.isSession(id)) {
                val result = parent.sessions().results(id, null, null)
                parent.backend.print(
                    mapOf(
                        "session_id" to id,
                        "links" to result["links"],
                        "may_be_truncated" to result["links_may_be_truncated"]))
                return 0
            }
            val linkWindow = parent.backend.links(id)
            val links = rows(linkWindow, "links")
            parent.backend.print(
                mapOf("research_id" to id, "links" to links, "limit" to 100,
                    "may_be_truncated" to mayBeTruncated(linkWindow, links.size)))
            return 0
        }
    }

    /**
     * **Показать кандидаты файловых ссылок без скачивания бинарных данных.**
     *
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "files",
        mixinStandardHelpOptions = true,
        description = ["Read file-link candidates; never downloads binaries."]
    )
    class Files : Callable<Int> {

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
         * **Указать идентификатор research-плана или сессии.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var id: String

        /**
         * **Вывести метаданные файловых кандидатов без загрузки файлов.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            if (parent.isSession(id)) {
                val result = parent.sessions().results(id, null, null)
                parent.backend.print(
                    mapOf(
                        "session_id" to id,
                        "file_candidates" to result["file_candidates"],
                        "binary_downloads" to 0,
                        "downloads_implemented" to false))
                return 0
            }
            val linkWindow = parent.backend.links(id)
            val links = rows(linkWindow, "links")
            parent.backend.print(
                mapOf(
                    "research_id" to id,
                    "file_candidates" to links.filter { it["disposition"] == "METADATA_ONLY" },
                    "source_link_limit" to 100,
                    "may_be_truncated" to mayBeTruncated(linkWindow, links.size),
                    "binary_downloads" to 0))
            return 0
        }
    }

    /**
     * **Выполнить локальный поиск по URL, заголовку и тексту архивных страниц.**
     *
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "search",
        mixinStandardHelpOptions = true,
        description = ["Search locally archived URL/title/text; optional exact host and research job filters."]
    )
    class Search : Callable<Int> {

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
         * **Задать поисковый запрос для выбранного источника поиска.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--query"], required = true)
        lateinit var query: String

        /**
         * **Ограничить локальный поиск указанным crawl job.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--job"])
        var job: String? = null

        /**
         * **Ограничить локальный поиск точным host.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--host"])
        var host: String? = null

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
         * **Выбрать поддерживаемый источник поиска.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--provider"], defaultValue = "local")
        lateinit var provider: String

        /**
         * **Проверить локальный provider и вывести результаты архивного поиска.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require(provider == "local") {
                "Automated provider search is unavailable; use search-provider for manual discovery and crawl plan --import for selected seeds"
            }
            val result = LocalResearchSearch.search(query, limit) { text, bound ->
                parent.backend.search(text, job, host, bound)
            }
            parent.backend.print(result)
            return 0
        }
    }

    /**
     * **Reads the current verified document projection after a local search.**
     *
     * An expected snapshot prevents silently citing a newer archive revision.
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author Стефан Колесников
     * @author GPT-6.2 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "document",
        mixinStandardHelpOptions = true,
        description = ["Read a bounded document from a verified local archive snapshot."]
    )
    class Document : Callable<Int> {
        /**
         * **Родительская команда.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        lateinit var parent: ResearchCommands

        /**
         * **Идентификатор страницы или документа.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0", paramLabel = "PAGE")
        lateinit var pageId: String

        /**
         * **Идентификатор версии.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--snapshot"], description = ["Require this exact current snapshot ID."])
        var expectedSnapshot: String? = null

        /**
         * **Предел длины текста.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--max-chars"], defaultValue = "16000", description = ["Limit Markdown to 1..65536 Unicode code points."])
        var maxChars: Int = 16000

        /**
         * **Выполнение выбранной команды CLI.**
         *
         * @return код завершения команды
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require(maxChars in 1..65_536) { "Document character limit must be between 1 and 65536" }
            val document = parent.backend.document(pageId)
            require(expectedSnapshot == null || expectedSnapshot == document["snapshot_id"]) {
                "Document snapshot changed; repeat the local search"
            }
            val body = document["body_markdown"] as? String
            val bounded = body?.let { text ->
                text.substring(0, text.offsetByCodePoints(0, minOf(maxChars, text.codePointCount(0, text.length))))
            }
            val fields = setOf(
                "schema_version", "page_id", "document_id", "job_id", "snapshot_id", "canonical_url",
                "content_hash", "source_kind", "source_url", "fetched_at", "recorded_at", "title",
                "document_format", "extraction_status", "limitations", "content_trust"
            )
            parent.backend.print(document.filterKeys { it in fields } + mapOf(
                "body_markdown" to bounded,
                "body_truncated" to (body != bounded),
                "network_requests" to 0
            ))
            return 0
        }
    }

    /**
     * **Finds a bounded evidence path through one stored archive graph.**
     *
     * This read never starts traversal, admission or a worker.
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author Стефан Колесников
     * @author GPT-6.2 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "route",
        mixinStandardHelpOptions = true,
        description = ["Find a route between two pages in one stored research graph."]
    )
    class Route : Callable<Int> {
        /**
         * **Родительская команда.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        lateinit var parent: ResearchCommands

        /**
         * **Задание.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--job"], required = true)
        lateinit var job: String

        /**
         * **Исходная точка.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--from"], required = true)
        lateinit var from: String

        /**
         * **Конечная точка.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--to"], required = true)
        lateinit var to: String

        /**
         * **Предел переходов.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--max-hops"], defaultValue = "4")
        var maxHops: Int = 4

        /**
         * **Выполнение выбранной команды CLI.**
         *
         * @return код завершения команды
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            require(maxHops in 0..100) { "Route hop limit must be between 0 and 100" }
            val backend = parent.backend
            backend.print(StoredResearchRoute.find(job, from, to, maxHops, backend.pages(job), backend.links(job)))
            return 0
        }
    }

    /**
     * **Validates local batch intents without submitting research or authorizing sources.**
     *
     * Передаёт параметры в прикладной процесс; не утверждает цели автоматически.
     *
     * @author Стефан Колесников
     * @author GPT-6.2 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "batch",
        mixinStandardHelpOptions = true,
        description = ["Validate bounded research objectives from a local JSON file."],
        subcommands = [Batch.Validate::class]
    )
    class Batch : Callable<Int> {
        /**
         * **Родительская команда.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        lateinit var parent: ResearchCommands

        /**
         * **Выполнение выбранной команды CLI.**
         *
         * @return код завершения команды
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            parent.backend.print(mapOf("commands" to listOf("validate")))
            return 0
        }

        /**
         * **Команда проверки пакета.**
         *
         * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Command(name = "validate", mixinStandardHelpOptions = true)
        class Validate : Callable<Int> {
            /**
             * **Пакет входных данных.**
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            @ParentCommand
            lateinit var batch: Batch

            /**
             * **Путь к данным.**
             *
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            @Parameters(index = "0", paramLabel = "MANIFEST")
            lateinit var path: Path

            /**
             * **Выполнение выбранной команды CLI.**
             *
             * @return код завершения команды
             * @author Stephan Kolesnikov
             * @author GPT-6.3 Astra
             */
            override fun call(): Int {
                require(NioFiles.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    "Batch manifest must be a regular local file"
                }
                val result = NioFiles.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use {
                    ResearchBatchValidation.validate(it)
                }
                batch.parent.backend.print(result)
                return if (result["valid"] == true) 0 else 2
            }
        }
    }

    /**
     * **Сгруппировать общие служебные механизмы команд.**
     *
     * Объединяет объявления на уровне типа ResearchCommands; данные отдельных экземпляров здесь не создаются.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    companion object {

        /**
         * **Сохраняет признак усечения от архива вместо проверки размера массива.**
         *
         * Без метаданных старого адаптера сохраняет консервативную оценку.
         * Не заявляет полноту сайта или отдельной выборки по отфильтрованным ссылкам.
         *
         * @param window исходный ответ локального архива
         * @param rowCount число строк до фильтрации
         * @return могут ли отсутствовать строки исходной выборки
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        private fun mayBeTruncated(window: Map<String, Any?>, rowCount: Int): Boolean =
            window["truncated"] as? Boolean ?: (rowCount == 100)

        /**
         * **Прочитать список строк из поля документа с ожидаемой структурой.**
         *
         * @param document версия документа
         * @param key ключ записи
         * @return строки ограниченной выборки
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Suppress("UNCHECKED_CAST")
        private fun rows(document: Map<String, Any?>, key: String): List<Map<String, Any?>> =
            document[key] as List<Map<String, Any?>>
    }
}
