package dev.onionall.brawler.research

import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** Bounded explainable local planning/ranking, never admission or crawl-completion authority.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
object ResearchIntentPlan {
    enum class Intent { DOCUMENTATION, BOOK_PUBLICATION, CODE, PROJECT, FORUM_THREAD,
        PUBLIC_DISCUSSION, QUOTATION, FILE_DISCOVERY, COMPARATIVE, GENERAL }

    private val signals = mapOf(
        Intent.DOCUMENTATION to Regex("documentation|reference|docs|документац", RegexOption.IGNORE_CASE),
        Intent.BOOK_PUBLICATION to Regex("book|publication|isbn|книг", RegexOption.IGNORE_CASE),
        Intent.CODE to Regex("\\bcode\\b|snippet|код", RegexOption.IGNORE_CASE),
        Intent.PROJECT to Regex("project|repository|license|проект", RegexOption.IGNORE_CASE),
        Intent.FORUM_THREAD to Regex("forum|thread|форум|ветк", RegexOption.IGNORE_CASE),
        Intent.PUBLIC_DISCUSSION to Regex("discussion|opinions|обсужд|мнения", RegexOption.IGNORE_CASE),
        Intent.QUOTATION to Regex("quotation|quote|цитат", RegexOption.IGNORE_CASE),
        Intent.FILE_DISCOVERY to Regex("\\bfile\\b|download|файл", RegexOption.IGNORE_CASE),
        Intent.COMPARATIVE to Regex("compare|versus|сравн", RegexOption.IGNORE_CASE))
    private val word = Regex("[\\p{L}\\p{N}]+")
    private val version = Regex("(?:java(?:\\s+se)?|jdk|version|edition|версия|издание)\\s*([0-9]{1,3})(?![0-9])", RegexOption.IGNORE_CASE)
    private val pathVersion = Regex("/(?:java|javase|jdk|version|edition)/([0-9]{1,3})(?:/|$)", RegexOption.IGNORE_CASE)
    private val stop = setOf("documentation", "docs", "reference", "guide", "the", "a", "find", "show")

    @JvmStatic fun plan(query: String, requested: Intent?, pages: Int, depth: Int, requests: Int): Map<String, Any?> {
        require(query.isNotBlank() && query.length <= 256 && query.none { it.isISOControl() })
        require(pages in 1..20 && depth in 0..3 && requests in 1..8)
        val matched = signals.filterValues { it.containsMatchIn(query) }.keys
        val chosen = requested ?: matched.singleOrNull() ?: Intent.GENERAL
        return mapOf("schema_version" to 1, "query" to query, "intent" to chosen.name,
            "intent_basis" to if (requested != null) "OPERATOR_EXPLICIT" else if (matched.size == 1) "LEXICAL_SIGNAL" else "EXPLAINED_GENERAL_FALLBACK",
            "ambiguous_intents" to if (requested == null) matched.map { it.name }.sorted() else emptyList<String>(),
            "clarification_required" to (requested == null && matched.size > 1),
            "query_variants" to listOf(query), "budget" to mapOf("max_pages" to pages, "max_depth" to depth,
                "request_limit" to requests, "request_limit_scope" to "PROVIDER_RESPONSE_OPERATIONS",
                "document_bytes" to 131072, "deadline_ms" to 30000, "deadline_scope" to "PROVIDER_DISCOVERY",
                "max_total_seconds" to 900),
            "automatic_crawl_authorization" to false, "network_requests" to 0)
    }

    /** Atomic local projection budget. Frontier retains all URL reservations and quotas. */
    class ProjectionBudget(pages: Int) {
        private val remaining = AtomicInteger(pages.also { require(it in 1..100) })
        fun acquire(): Boolean {
            while (true) {
                val value = remaining.get()
                if (value <= 0) return false
                if (remaining.compareAndSet(value, value - 1)) return true
            }
        }
        fun remaining(): Int = remaining.get()
    }

    private fun tokens(value: String): Set<String> = word.findAll(value.lowercase(Locale.ROOT))
        .map { it.value }.filter { it !in stop }.toSet()

    /** Required version is identified only by title/path, not an incidental body mention. */
    @JvmStatic fun rank(query: String, documents: List<Map<String, Any?>>, k: Int): Map<String, Any?> {
        require(query.isNotBlank() && query.length <= 256 && k in 1..20 && documents.size <= 100)
        val requested = version.findAll(query).map { it.groupValues[1] }.toSet()
        require(requested.size <= 1) { "Conflicting requested versions require clarification" }
        val terms = tokens(query.replace(version, " "))
        require(terms.isNotEmpty()) { "Query needs topic terms" }
        val ranked = documents.mapNotNull { row ->
            val title = row["title"] as? String ?: ""
            val url = row["canonical_url"] as? String ?: return@mapNotNull null
            val titleTerms = tokens(title)
            val allTerms = titleTerms + tokens((row["snippet"] ?: row["text"] ?: "").toString())
            val versions = version.findAll(title).map { it.groupValues[1] }.toSet() +
                pathVersion.findAll(runCatching { java.net.URI(url).path }.getOrNull().orEmpty()).map { it.groupValues[1] }.toSet()
            if (requested.isNotEmpty() && (versions != requested || !titleTerms.containsAll(terms))) return@mapNotNull null
            if (!allTerms.containsAll(terms) || titleTerms.intersect(terms).size * 2 < terms.size) return@mapNotNull null
            val score = titleTerms.intersect(terms).size * 10 + if (titleTerms.containsAll(terms)) 20 else 0
            row + mapOf("score" to score, "score_explanation" to mapOf("title_terms" to terms.intersect(titleTerms).sorted(),
                "requested_version" to requested.singleOrNull(), "version_evidence" to versions.sorted(),
                "basis" to "LITERAL_TITLE_TOPIC_AND_VERSION"))
        }.sortedWith(compareByDescending<Map<String, Any?>> { (it["score"] as Number).toInt() }
            .thenBy { it["canonical_url"].toString() })
        return mapOf("query" to query, "status" to if (ranked.isEmpty()) "NO_RELEVANT_RESULT" else "RESULTS",
            "k" to k, "results" to ranked.take(k), "truncated" to (ranked.size > k), "network_requests" to 0,
            "ranking_basis" to "EXPLAINABLE_LEXICAL_BASELINE", "tie_break" to "CANONICAL_URL_ASCENDING")
    }
}
