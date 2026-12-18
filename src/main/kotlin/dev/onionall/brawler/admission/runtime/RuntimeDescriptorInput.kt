package dev.onionall.brawler.admission.runtime

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/**
 * **Читает один локальный runtime descriptor для команд и исполнителя.**
 *
 * Проверяет форму JSON и размер фактически прочитанных данных. Не назначает
 * полномочия, не интерпретирует значения параметров и не подключается к сети.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
object RuntimeDescriptorInput {
    /**
     * **Граница размера дескриптора в байтах.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private const val MAX_BYTES = 32 * 1024

    /**
     * **Десериализатор единственного JSON-объекта без повторяющихся ключей.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val reader = ObjectMapper(JsonFactory.builder()
        .disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build())
        .readerFor(object : TypeReference<LinkedHashMap<String, Any?>>() {})
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    /**
     * **Возвращает независимую карту из обычного файла размером до 32 КиБ.**
     *
     * Сохраняет неизвестные поля для команд, которые редактируют только свою
     * часть настроек. Ошибка разбора не включает исходный текст.
     *
     * @param file дескриптор оператора
     * @return проверенная карта настроек и дополнительных полей
     * @throws IOException если файл недоступен, слишком велик или неоднозначен
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @JvmStatic
    @Throws(IOException::class)
    fun read(file: Path): MutableMap<String, Any?> {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            throw IOException("Require regular runtime descriptor; start runtime first")
        }
        val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        if (bytes.size > MAX_BYTES) {
            throw IOException("Runtime descriptor exceeds 32 KiB")
        }
        val data = try {
            reader.readValue<LinkedHashMap<String, Any?>>(bytes)
        } catch (_: IOException) {
            throw IOException("Invalid runtime descriptor JSON")
        }
        return data ?: throw IOException("Invalid runtime descriptor JSON")
    }
}
