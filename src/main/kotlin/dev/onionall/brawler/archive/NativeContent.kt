package dev.onionall.brawler.archive

import dev.onionall.brawler.research.content.ContentCodec
import dev.onionall.brawler.research.content.ContentProjectionFailure
import java.io.IOException
import org.jsoup.nodes.Element

/**
 * <b>Сохраняет типы результата и ошибок существующего архивного API.</b>
 *
 * <p>Вся работа с native binding и проверкой кадров принадлежит общему
 * [ContentCodec]. Адаптер не загружает вторую библиотеку и не меняет лимиты.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
internal object NativeContent {
    data class Rendered(val markdown: String, val truncated: Boolean)

    /** Преобразует каждую проекцию с её собственным признаком усечения. */
    fun renderAll(roots: List<Element>, sourceUrl: String, limit: Int = ContentCodec.MAX_OUTPUT): List<Rendered> =
        archiveProjection {
            ContentCodec.renderAll(roots, sourceUrl, limit).map { Rendered(it.markdown, it.truncated) }
        }

    /** Совместимый вызов для архивных клиентов без дублирования протокола. */
    fun normalizeText(values: List<String>): List<String> =
        archiveProjection { ContentCodec.normalizeText(values) }
}

/** При переходе в архив сохраняет старый тип исключения и исходную причину сбоя FFM. */
internal inline fun <T> archiveProjection(operation: () -> T): T = try {
    operation()
} catch (failure: ContentProjectionFailure) {
    throw NativeContentException(failure.message ?: "Content projection failed", failure.cause)
}

internal class NativeContentException(message: String, cause: Throwable? = null) : IOException(message, cause)
