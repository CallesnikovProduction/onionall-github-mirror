package dev.onionall.brawler.cli

import java.io.IOException
import java.util.concurrent.Callable
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.Parameters
import picocli.CommandLine.ParentCommand

/**
 * **Показать ограниченную порцию истории архивной страницы.**
 *
 * Разбирает аргументы и передаёт их владельцу архива. Не открывает JDBC,
 * не загружает тела версий и не фиксирует состояние между вызовами.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
@Command(
    name = "history",
    mixinStandardHelpOptions = true,
    description = ["List local revisions oldest first, with a cursor into the live archive."]
)
class ArchiveHistoryCommand : Callable<Int> {
    /**
     * **Адаптер вывода к существующему владельцу локального архива.**
     *
     * Не открывает сетевые или архивные ресурсы сам.
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    fun interface Backend {
        /**
         * **Вывести архивную порцию или передать ошибку стандартному CLI.**
         *
         * @param pageId идентификатор архивной страницы или текстового документа
         * @param after идентификатор предшествующей версии либо null
         * @param limit размер порции либо null для значения архива по умолчанию
         * @throws IOException при неверном запросе или отказе локального чтения
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        @Throws(IOException::class)
        fun printHistory(pageId: String, after: String?, limit: Int?)
    }

    /** Обработчик, внедряемый Picocli. */
    @ParentCommand
    private lateinit var backend: Backend

    /** Идентификатор архивной страницы или текстового документа. */
    @Parameters(index = "0", paramLabel = "PAGE_ID")
    private lateinit var pageId: String

    /** Возвращённый предыдущей порцией курсор той же страницы. */
    @Option(names = ["--after"], paramLabel = "SNAPSHOT_ID")
    private var after: String? = null

    /** Размер порции, проверяемый архивом. */
    @Option(names = ["--limit"], paramLabel = "N", description = ["Maximum revisions (1..100; default 100)."])
    private var limit: Int? = null

    /**
     * **Выполнить локальную выборку через обработчик группы.**
     *
     * @return 0 после успешного вывода
     * @throws IOException при неверном запросе или отказе локального чтения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    override fun call(): Int {
        backend.printHistory(pageId, after, limit)
        return 0
    }
}
