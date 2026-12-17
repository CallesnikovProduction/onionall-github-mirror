package dev.onionall.brawler.archive

import dev.onionall.brawler.research.content.ContentCodec
import dev.onionall.brawler.research.content.ContentProjectionFailure
import java.io.IOException
import org.jsoup.nodes.Element

/**
 * **Сохраняет типы результата и ошибок существующего архивного API.**
 *
 * Вся работа с native binding и проверкой кадров принадлежит общему
 * [ContentCodec]. Адаптер не загружает вторую библиотеку и не меняет лимиты.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
internal object NativeContent {
    /**
     * **Проекция текста с признаком усечения.**
     *
     * Сохраняет архивные типы результата и ошибок; не создаёт второй native binding.
     *
     * @property markdown текст в формате Markdown
     * @property truncated признак усечения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    data class Rendered(
        /**
         * **Текст в формате Markdown.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val markdown: String,
        /**
         * **Признак усечения.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val truncated: Boolean)

    /**
     * **Преобразует каждую проекцию с её собственным признаком усечения.**
     *
     * @param roots корневые элементы
     * @param sourceUrl адрес источника
     * @param limit предельное количество элементов
     * @return проекции в исходном порядке с признаками усечения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    fun renderAll(roots: List<Element>, sourceUrl: String, limit: Int = ContentCodec.MAX_OUTPUT): List<Rendered> =
        archiveProjection {
            ContentCodec.renderAll(roots, sourceUrl, limit).map { Rendered(it.markdown, it.truncated) }
        }

    /**
     * **Совместимый вызов для архивных клиентов без дублирования протокола.**
     *
     * @param values набор значений
     * @return нормализованные строки в исходном порядке
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    fun normalizeText(values: List<String>): List<String> =
        archiveProjection { ContentCodec.normalizeText(values) }
}

/**
 * **При переходе в архив сохраняет старый тип исключения и исходную причину сбоя FFM.**
 *
 * @param operation операция над данными
 * @return результат исходной операции в случае успеха
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
internal inline fun <T> archiveProjection(operation: () -> T): T = try {
    operation()
} catch (failure: ContentProjectionFailure) {
    throw NativeContentException(failure.message ?: "Content projection failed", failure.cause)
}

/**
 * **Ошибка архивной проекции.**
 *
 * Сохраняет исходную причину; не означает, что запись откатилась.
 *
 * @param message диагностическое сообщение
 * @param cause причина сбоя
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
internal class NativeContentException(message: String, cause: Throwable? = null) : IOException(message, cause)
