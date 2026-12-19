package dev.onionall.brawler.content

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * **Ограниченный разбор локальных или полученных HTML-байтов.**
 *
 * Согласует декодирование HTML между потребителями, но не выполняет запросы,
 * проверку scope, admission, открытие файлов или изменение исходных байтов.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
object HtmlDecoding {
    /**
     * **Разбирает исходные байты, соблюдая приоритеты кодировки.**
     *
     * Jsoup отдаёт приоритет BOM, затем поддерживаемой HTTP-метке, документной
     * метке и UTF-8 по умолчанию. Некорректный или слишком длинный заголовок
     * не подменяет документную метку. Тип и допустимость ответа проверяет caller.
     *
     * @param html уже прочитанные байты
     * @param base URL для DOM, не адрес сетевого запроса
     * @param maxBytes byte limit текущей операции
     * @param contentType значение наблюдённого HTTP Content-Type или null
     * @return разобранный документ
     * @throws IOException если превышен byte limit или не удалось прочитать HTML
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @JvmStatic
    @Throws(IOException::class)
    fun parse(html: ByteArray, base: String, maxBytes: Int, contentType: String?): Document {
        if (html.size > maxBytes) throw IOException("HTML exceeds parsing byte limit")
        val media = contentType?.takeIf { it.length <= 4096 }?.trim()?.toMediaTypeOrNull()
        val charset = media?.takeIf { it.type == "text" && it.subtype == "html" }?.charset()?.name()
        return ByteArrayInputStream(html).use { Jsoup.parse(it, charset, base) }
    }
}
