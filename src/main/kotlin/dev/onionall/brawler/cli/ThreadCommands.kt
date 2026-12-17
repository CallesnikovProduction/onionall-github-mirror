package dev.onionall.brawler.cli

import java.nio.file.Path
import java.util.concurrent.Callable
import picocli.CommandLine.*

/**
 * **Предоставить thread workflow поверх существующих approval, Admission/Frontier и Storm worker.**
 *
 * Формирует запрос к сохранённым материалам; не загружает новые страницы.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
@Command(
    name = "thread",
    mixinStandardHelpOptions = true,
    subcommands = [
        ThreadCommands.Plan::class,
        ThreadCommands.Crawl::class,
        ThreadCommands.Show::class
    ]
)
class ThreadCommands : Callable<Int> {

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
     * **Вывести доступные подкоманды и признак обязательного одобрения.**
     *
     * @return код завершения команды
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    override fun call(): Int {
        parent.sessions().print(mapOf("commands" to listOf("plan", "crawl", "show"), "approval_required" to true))
        return 0
    }

    /**
     * **Создать thread-only immutable scope для последующего одобрения и crawl.**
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
        description = ["Create a thread-only immutable scope; inspect and research approve before crawl."]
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
        lateinit var parent: ThreadCommands

        /**
         * **Задать исходный URL для создания плана.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Parameters(index = "0")
        lateinit var url: String

        /**
         * **Ограничить число страниц создаваемого плана.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--max-pages"], defaultValue = "5")
        var pages = 5

        /**
         * **Создать thread-план и вывести его scope.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            parent.parent.sessions().print(parent.parent.sessions().threadPlan(url, pages));
            return 0
        }
    }

    /**
     * **Запустить уже одобренную thread-сессию через существующий Frontier/Storm workflow.**
     *
     * Связывает параметры Picocli с обработчиком; не обращается напрямую к JDBC или RocksDB.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "crawl",
        mixinStandardHelpOptions = true,
        description = ["Run an already approved thread session through Frontier/Storm."]
    )
    class Crawl : Callable<Int> {

        /**
         * **Получить родительскую команду, назначенную Picocli.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        lateinit var parent: ThreadCommands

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
         * **Ограничить общее время исполнения thread-сессии в секундах.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--total-seconds"], defaultValue = "600")
        var total = 600

        /**
         * **Задать продолжительность одного интервала исполнения thread-сессии в секундах.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--slice-seconds"], defaultValue = "90")
        var slice = 90

        /**
         * **Задать timeout сетевого запроса thread-сессии в миллисекундах.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Option(names = ["--request-timeout-ms"], defaultValue = "30000")
        var timeout = 30000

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
         * **Проверить режим THREAD, запустить workflow и вывести результат.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            val workflow = parent.parent.sessions()
            require(workflow.session(id)["mode"] == "THREAD") { "Require thread session" }
            val result = workflow.run(id, runtime, token, total, slice, timeout, resume)
            workflow.print(result)
            return if ((result["metrics"] as Map<*, *>)["seeds_execution_failed"] == 0) 0 else 6
        }
    }

    /**
     * **Показать захваченные thread-страницы, сообщения, пагинацию и ограничения.**
     *
     * Формирует запрос к сохранённым материалам; не загружает новые страницы.
     *
     * @author GPT-6.1 Sol
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Command(
        name = "show",
        mixinStandardHelpOptions = true,
        description = ["Read captured thread pages, posts, pagination and limitations."]
    )
    class Show : Callable<Int> {

        /**
         * **Получить родительскую команду, назначенную Picocli.**
         *
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @ParentCommand
        lateinit var parent: ThreadCommands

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
         * **Вывести захваченные результаты thread-сессии.**
         *
         * @return код завершения команды
         * @author GPT-6.1 Sol
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        override fun call(): Int {
            parent.parent.sessions().print(parent.parent.sessions().results(id, null, null));
            return 0
        }
    }
}
