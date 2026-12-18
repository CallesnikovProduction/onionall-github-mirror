package dev.onionall.brawler.research

import java.net.URI
import java.util.Locale

/**
 * **Ranks documents for a local query qualified by a JVM major release.**
 *
 * Text and URLs supply a bounded pool of candidates. A versioned result needs a
 * topic match in the title and consistent release evidence from the title or
 * a Java/JDK documentation path. An incidental mention in body text does not
 * identify the document's release. Evidence describes stored metadata.
 * Сопоставляет запрос с сохранёнными записями; не вызывает внешние источники.
 *
 * @author Стефан Колесников
 * @author GPT-6.2 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
internal object LocalResearchSearch {
    /**
     * **Предел числа кандидатов.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private const val MAX_CANDIDATES = 100
    /**
     * **Предел длины запроса.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private const val MAX_QUERY_CHARS = 256
    /**
     * **Шаблон версии.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val releasePattern = Regex(
        """(?<![\p{L}\p{N}])(?:java(?:\s+se)?|jdk)\s+([1-9][0-9]{0,2})(?![\p{L}\p{N}._])""",
        RegexOption.IGNORE_CASE
    )
    /**
     * **Компонент пути версии.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val releasePath = Regex(
        """/(?:(?:java|jdk)[-_]|(?:java|javase|jdk)/)([1-9][0-9]{0,2})(?=/|$)""",
        RegexOption.IGNORE_CASE
    )
    /**
     * **Конечный признак формата.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val trailingKind = Regex("""\s+(?:documentation|docs|guide|reference)$""", RegexOption.IGNORE_CASE)
    /**
     * **Отдельное слово.**
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private val word = Regex("""[\p{L}\p{N}]+""")

    /**
     * **Нормализованные параметры поиска.**
     *
     * Сопоставляет запрос с сохранёнными записями; не вызывает внешние источники.
     *
     * @property release обозначение версии
     * @property topic тема запроса
     * @property words слова запроса
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private data class Query(
        /**
         * **Обозначение версии.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val release: Int,
        /**
         * **Тема запроса.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val topic: String,
        /**
         * **Слова запроса.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val words: String)
    /**
     * **Сопоставление с найденной записью.**
     *
     * Сопоставляет запрос с сохранёнными записями; не вызывает внешние источники.
     *
     * @property row строка данных
     * @property versionEvidence свидетельство версии
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private data class Match(
        /**
         * **Строка данных.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val row: Map<String, Any?>,
        /**
         * **Свидетельство версии.**
         *
         * @author Stephan Kolesnikov
         * @author GPT-6.3 Astra
         */
        val versionEvidence: List<String>)

    /**
     * **Поиск соответствий заданным условиям.**
     *
     * Сохраняет неопределённость, если ограничение каталога может скрыть
     * подходящие записи. Достижение размера страницы само по себе не есть усечение.
     *
     * @param query поисковый запрос
     * @param limit предельное количество элементов
     * @param retrieve функция чтения
     * @return результаты поиска по заданным условиям
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    fun search(
        query: String,
        limit: Int,
        retrieve: (String, Int) -> Map<String, Any?>
    ): Map<String, Any?> {
        val request = releaseQuery(query)
        if (request == null) {
            val result = retrieve(query, limit)
            val mayBeTruncated = result["truncated"] as? Boolean ?: (rows(result).size == limit)
            return result + metadata(mayBeTruncated)
        }

        require(limit in 1..MAX_CANDIDATES) { "Search limit must be between 1 and 100" }
        val result = retrieve(request.topic, MAX_CANDIDATES)
        val candidates = rows(result)
        val matches = candidates.mapNotNull { match(it, request) }
            .sortedByDescending { "title" in it.versionEvidence }

        val ranked = matches.take(limit).map { match ->
            match.row + ("match" to mapOf(
                "jvm_release" to request.release,
                "version_evidence" to match.versionEvidence,
                "topic_evidence" to "title"
            ))
        }
        val candidateMayBeTruncated = result["truncated"] as? Boolean ?: (candidates.size == MAX_CANDIDATES)
        val knownOmissions = matches.size > limit
        return result + metadata(candidateMayBeTruncated || knownOmissions) + mapOf(
            "query" to query,
            "limit" to limit,
            "results" to ranked,
            "search_mode" to "jvm-release",
            "candidate_limit" to MAX_CANDIDATES,
            "examined_candidates" to candidates.size,
            "candidate_may_be_truncated" to candidateMayBeTruncated,
            // A missing part of the input may or may not contain qualified rows.
            "truncated" to when {
                knownOmissions -> true
                candidateMayBeTruncated -> null
                else -> false
            }
        )
    }

    /**
     * **Разбор запроса о версии.**
     *
     * @param value передаваемое значение
     * @return разобранный запрос о версии либо null
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private fun releaseQuery(value: String): Query? {
        if (value.length > MAX_QUERY_CHARS) return null
        val query = value.trim()
        val releases = releasePattern.findAll(query).take(2).toList()
        if (releases.size != 1 || releases.first().range.first != 0) return null
        val marker = releases.first()
        val remainder = query.substring(marker.range.last + 1)
        if (remainder.firstOrNull()?.isWhitespace() != true) return null
        val topic = remainder.trim().replace(trailingKind, "")
        val words = normalizedWords(topic)
        if (words.isBlank()) return null
        return Query(marker.groupValues[1].toInt(), topic, words)
    }

    /**
     * **Проверка соответствия поисковому условию.**
     *
     * @param row строка данных
     * @param request входящий запрос
     * @return сведения о совпадении
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private fun match(row: Map<String, Any?>, request: Query): Match? {
        val title = row["title"] as? String ?: return null
        if (!(" " + normalizedWords(title) + " ").contains(" " + request.words + " ")) return null
        val fromTitle = releases(title, releasePattern)
        val path = (row["canonical_url"] as? String)?.let {
            runCatching { URI.create(it).rawPath }.getOrNull()
        }.orEmpty()
        val fromPath = releases(path, releasePath)
        if ((fromTitle + fromPath) != setOf(request.release)) return null
        return Match(row, buildList {
            if (fromTitle.isNotEmpty()) add("title")
            if (fromPath.isNotEmpty()) add("url_path")
        })
    }

    /**
     * **Сведения о версиях из локальных данных.**
     *
     * @param value передаваемое значение
     * @param pattern шаблон сопоставления
     * @return наблюдаемые обозначения версий
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private fun releases(value: String, pattern: Regex): Set<Int> =
        pattern.findAll(value).map { it.groupValues[1].toInt() }.toSet()

    /**
     * **Нормализация слов для сопоставления.**
     *
     * @param value передаваемое значение
     * @return нормализованные слова текста
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private fun normalizedWords(value: String): String =
        word.findAll(value).joinToString(" ") { it.value.lowercase(Locale.ROOT) }

    /**
     * **Извлечение полей для сопоставления.**
     *
     * @param truncated признак усечения
     * @return доступные метаданные записи
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private fun metadata(truncated: Boolean): Map<String, Any> = mapOf(
        "network_requests" to 0,
        "search_fields" to listOf("url", "title", "text"),
        "may_be_truncated" to truncated
    )

    /**
     * **Выборка сохранённых строк.**
     *
     * @param result результат операции
     * @return строки ограниченной выборки
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    @Suppress("UNCHECKED_CAST")
    private fun rows(result: Map<String, Any?>): List<Map<String, Any?>> =
        result.getValue("results") as List<Map<String, Any?>>
}
