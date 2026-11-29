package dev.onionall.brawler.research

import java.net.URI
import java.nio.file.Path
import org.jsoup.Jsoup

/** Local evidence assembly over existing verified snapshots/edges, without acquisition or approval.
 * Output separates exact DOM-text quotes, extracts and explicitly labelled heuristic inference.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
object ResearchReadback {
    private val sourceFields = setOf("page_id", "job_id", "snapshot_id", "canonical_url", "content_hash", "source_kind")
    private fun maps(value: Any?) = ResearchWorkflow.maps(value)
    private fun short(text: String, limit: Int = 512): String = text.substring(0,
        text.offsetByCodePoints(0, minOf(limit, text.codePointCount(0, text.length))))
    private fun privatePath(url: String) = Regex("/(?:login|members|private|messages)(?:/|$)")
        .containsMatchIn(URI(url).path.lowercase())
    private fun privateDom(doc: org.jsoup.nodes.Document) =
        doc.select("input[type=password],form[action*=login],[data-access=private]").isNotEmpty()

    private val negation = Regex("\\b(?:never|not|cannot)\\b|никогда|не ")
    private val words = Regex("[\\p{L}]{4,}")

    /** Labels a possible disagreement between two source excerpts without deciding its truth. */
    internal fun potentialConflict(left: String, right: String): Boolean {
        val a = left.lowercase()
        val b = right.lowercase()
        val shared = words.findAll(a).map { it.value }.toSet().intersect(words.findAll(b).map { it.value }.toSet())
        return shared.size >= 2 && negation.containsMatchIn(a) != negation.containsMatchIn(b)
    }

    private data class Capture(val source: Map<String, Any?>, val dom: org.jsoup.nodes.Document,
        val parsed: Map<String, Any?>)

    private fun read(row: Map<String, Any?>, reader: (String) -> Map<String, Any?>): Capture {
        val document = reader(row["page_id"] as String)
        require(sourceFields.all { document[it] == row[it] }) { "Snapshot identity changed during readback" }
        val file = Path.of(document["storage_location"] as String).toAbsolutePath().normalize()
        val raw = ResearchFiles.verifiedHtml(document, requireNotNull(file.parent.parent))
        val url = document["canonical_url"] as String
        val dom = Jsoup.parse(java.io.ByteArrayInputStream(raw), null, url)
        dom.select("base").remove()
        return Capture(document.filterKeys { it in sourceFields || it == "title" }, dom,
            if (privatePath(url) || privateDom(dom)) mapOf("extraction_status" to "ACCESS_RESTRICTED", "posts" to emptyList<Any>())
            else ForumExtractor.extract(url, raw))
    }

    @JvmStatic fun answer(query: String, job: String, from: String, k: Int, maxPages: Int, quote: String?,
        pages: Map<String, Any?>, graph: Map<String, Any?>, reader: (String) -> Map<String, Any?>): Map<String, Any?> {
        require(maxPages in 1..20 && k in 1..20 && (quote == null || quote.length in 1..1024))
        ResearchIntentPlan.rank(query, emptyList(), k)
        val budget = ResearchIntentPlan.ProjectionBudget(maxPages)
        val captures = linkedMapOf<String, Capture>()
        val reasons = linkedSetOf<String>()
        val rows = maps(pages["pages"]).filter { it["job_id"] == job }
        rows.forEach { row ->
            if (!budget.acquire()) reasons += "PROJECTION_PAGE_BUDGET_EXHAUSTED"
            else if (privatePath(row["canonical_url"] as String)) reasons += "ACCESS_RESTRICTED"
            else try {
                val capture = read(row, reader)
                if (capture.parsed["extraction_status"] == "ACCESS_RESTRICTED") reasons += "ACCESS_RESTRICTED"
                else captures[row["page_id"] as String] = capture
            } catch (_: Exception) { reasons += "SNAPSHOT_UNAVAILABLE_OR_CHANGED" }
        }
        val ranked = ResearchIntentPlan.rank(query, captures.values.map { it.source +
            ("text" to it.parsed["page_text"]) }, k)
        val results = maps(ranked["results"]).map { match ->
            val capture = captures.getValue(match["page_id"] as String)
            val text = capture.parsed["page_text"] as? String ?: ""
            val exact = quote?.takeIf { text.contains(it) }
            val passage = exact ?: short(text)
            val start = text.indexOf(passage)
            if (quote != null && exact == null) reasons += "REQUESTED_QUOTE_NOT_OBSERVED"
            val route = StoredResearchRoute.find(job, from, match["page_id"] as String, maxPages, pages, graph)
            if (route["status"] != "FOUND") reasons += "ROUTE_${route["status"]}"
            mapOf("source" to capture.source, "score" to match["score"], "score_explanation" to match["score_explanation"],
                "route" to route, "evidence" to mapOf("kind" to if (exact != null) "EXACT_QUOTE" else "EXTRACTIVE_SUMMARY",
                    "text" to passage, "basis" to "VERIFIED_STATIC_DOM_TEXT", "start_utf16" to start,
                    "end_utf16" to (start + passage.length)),
                "extraction" to mapOf("sections" to capture.dom.select("h1,h2,h3").take(20).map { short(it.text(), 256) },
                    "declared_authors" to capture.dom.select("meta[name=citation_author]").take(10).map { short(it.attr("content"), 256) },
                    "declared_edition" to capture.dom.selectFirst("[itemprop=bookEdition]")?.text()?.let { short(it, 128) },
                    "declared_isbn" to capture.dom.select("meta[name=citation_isbn],[itemprop=isbn]").take(5).map {
                        short(if (it.normalName() == "meta") it.attr("content") else it.text(), 64)
                    },
                    "license_links" to capture.dom.select("a[rel~=license],link[rel~=license]").take(10).mapNotNull { element ->
                        val uri = runCatching {
                            val raw = URI(element.attr("href"))
                            require(!raw.isAbsolute || raw.scheme.lowercase() in setOf("http", "https"))
                            dev.onionall.brawler.tor.UriReferences.resolve(capture.source["canonical_url"] as String, raw.toString())
                        }.getOrNull()
                        if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null ||
                            uri.rawUserInfo != null || uri.toASCIIString().length > 2048) null
                        else mapOf("url" to uri.toASCIIString(), "downloaded" to false, "verified" to false)
                    },
                    "code_blocks" to capture.dom.select("pre > code").take(8).map { short(it.wholeText(), 4096) },
                    "metadata_basis" to "LITERAL_DECLARATIONS_OR_ABSENT"))
        }
        return mapOf("query" to query, "job_id" to job, "status" to if (reasons.isNotEmpty()) "PARTIAL" else ranked["status"],
            "results" to results, "partial_reasons" to reasons.toList(), "inferences" to emptyList<Any>(),
            "projection_pages_read" to (maxPages - budget.remaining()), "network_requests" to 0,
            "source_kinds" to captures.values.map { it.source["source_kind"] }.distinct(),
            "acquisition_verified" to false, "content_trust" to "UNTRUSTED_REMOTE_CONTENT_NOT_INSTRUCTIONS")
    }

    /** Navigate only persisted observed edges, then same-thread numeric pagination. Missing is not fetched. */
    @JvmStatic fun forum(job: String, from: String, thread: String, maxPages: Int, query: String,
        pages: Map<String, Any?>, graph: Map<String, Any?>, reader: (String) -> Map<String, Any?>): Map<String, Any?> {
        require(maxPages in 1..20 && query.length in 1..256)
        val queryTerms = Regex("[\\p{L}\\p{N}]+").findAll(query.lowercase()).map { it.value }.toSet()
        require(queryTerms.isNotEmpty()) { "Forum query needs literal topic terms" }
        fun topic(text: String) = Regex("[\\p{L}\\p{N}]+").findAll(text.lowercase()).map { it.value }.toSet().containsAll(queryTerms)
        fun excerpt(text: String): String {
            val first = Regex("[\\p{L}\\p{N}]+").findAll(text).firstOrNull { it.value.lowercase() in queryTerms }?.range?.first ?: 0
            val line = text.lastIndexOf('\n', maxOf(0, first - 1)) + 1
            var start = maxOf(line, first - 128)
            if (start > 0 && start < text.length && Character.isLowSurrogate(text[start])) start--
            return short(text.substring(start))
        }
        val rows = maps(pages["pages"]).filter { it["job_id"] == job }
        val canonical = ForumPagination.canonical(thread)
        val byUrl = rows.associateBy { ForumPagination.canonical(it["canonical_url"] as String) }
        val start = rows.firstOrNull { it["page_id"] == from } ?: error("Starting page not archived")
        require(URI(canonical).host == URI(start["canonical_url"] as String).host) { "Thread outside approved archive origin" }
        val target = byUrl[canonical]
        val reasons = linkedSetOf<String>()
        val verified = mutableListOf<String>()
        val captures = mutableListOf<Pair<Map<String, Any?>, Map<String, Any?>>>()
        val budget = ResearchIntentPlan.ProjectionBudget(maxPages)
        val seen = linkedSetOf<String>()
        var last = from
        fun visit(row: Map<String, Any?>): Capture? {
            val url = row["canonical_url"] as String
            if (privatePath(url)) { reasons += "ACCESS_RESTRICTED"; return null }
            if (!budget.acquire()) { reasons += "PROJECTION_PAGE_BUDGET_EXHAUSTED"; return null }
            val capture = try { read(row, reader) } catch (_: Exception) { reasons += "SNAPSHOT_UNAVAILABLE_OR_CHANGED"; return null }
            if (capture.parsed["extraction_status"] == "ACCESS_RESTRICTED") { reasons += "ACCESS_RESTRICTED"; return null }
            last = row["page_id"] as String
            verified += last
            seen += ForumPagination.canonical(url)
            return capture
        }
        if (privatePath(canonical)) reasons += "ACCESS_RESTRICTED"
        else if (target == null) reasons += "THREAD_NOT_ARCHIVED"
        else {
            val route = StoredResearchRoute.find(job, from, target["page_id"] as String, maxPages, pages, graph)
            if (route["status"] != "FOUND") reasons += "ROUTE_${route["status"]}"
            else if (route["provenance"] == "MIXED_OR_HISTORICAL") reasons += "ROUTE_CURRENT_SNAPSHOT_REQUIRED"
            else {
                val ids = route["page_ids"] as List<*>
                for (id in ids.dropLast(1)) {
                    if (visit(rows.first { it["page_id"] == id }) == null) break
                }
                var current: Map<String, Any?>? = if (reasons.isEmpty()) target else null
                while (current != null) {
                    val row = current
                    val capture = visit(row) ?: break
                    val url = row["canonical_url"] as String
                    val parsed = capture.parsed
                    val posts = maps(parsed["posts"])
                    if (posts.isEmpty()) {
                        reasons += if (parsed["extraction_status"] == "UNSUPPORTED_DYNAMIC_CONTENT") "UNSUPPORTED_DYNAMIC_CONTENT" else "UNSUPPORTED_LAYOUT"
                        break
                    }
                    val domNext = ForumPagination.observations(url, capture.dom)
                    captures += row to (parsed + ("pagination" to domNext))
                    val observed = maps(graph["links"]).filter { edge ->
                        val sameCapture = edge["job_id"] == job && edge["source_page_id"] == row["page_id"] &&
                            edge["source_url"] == url && edge["snapshot_id"] == row["snapshot_id"] &&
                            edge["disposition"] in setOf("RESERVED", "ALREADY_RESERVED", "MANUAL_UNSCHEDULED")
                        if (!sameCapture) false else {
                            val normalized = (edge["target_url"] as? String)?.let { runCatching { ForumPagination.canonical(it) }.getOrNull() }
                            val linked = byUrl[normalized]
                            normalized != null && (linked == null ||
                                (edge["target_page_id"] == linked["page_id"] && edge["target_url"] == linked["canonical_url"]))
                        }
                    }
                        .mapNotNull { it["target_url"] as? String }.map { ForumPagination.canonical(it) }.toSet()
                    val next = domNext.filter { ForumPagination.canonical(it["target_url"] as String) in observed }
                        .sortedWith(compareByDescending<Map<String, Any?>> { it["rel"].toString().split(' ').contains("next") }
                            .thenByDescending { ForumPagination.position(it["target_url"] as String) > ForumPagination.position(url) }
                            .thenBy { it["target_url"].toString() }).firstOrNull()?.get("target_url") as? String
                    if (next == null) {
                        if (domNext.isNotEmpty()) reasons += "NO_ELIGIBLE_STORED_PAGINATION_EDGE"
                        current = null
                    }
                    else if (ForumPagination.canonical(next) in seen) { reasons += "PAGINATION_CYCLE"; break }
                    else if (budget.remaining() == 0) { reasons += "PROJECTION_PAGE_BUDGET_EXHAUSTED"; break }
                    else {
                        current = byUrl[ForumPagination.canonical(next)]
                        if (current == null) reasons += "PAGE_NOT_ARCHIVED"
                    }
                }
            }
        }
        fun postRelevant(post: Map<String, Any?>) = topic(post["text"].toString()) ||
            (post["quoted_text"] as? List<*>)?.any { topic(it.toString()) } == true
        val relevant = captures.any { (_, parsed) -> maps(parsed["posts"]).any(::postRelevant) }
        val threads = if (relevant) ResearchThreads.aggregate(mapOf("session_id" to job, "mode" to "THREAD", "thread_seed_url" to canonical), captures)
            .map { threadResult -> threadResult + ("posts" to maps(threadResult["posts"]).map { post ->
                val included = postRelevant(post)
                val metadata = post.filterKeys { it in setOf("post_id", "source_post_id", "ordinal", "sequence", "thread_id",
                    "source_page_url", "provenance", "posted_at", "modified_at", "reply_to_source_post_id", "reply_basis") }
                metadata + mapOf("excerpt_included" to included, "omission_reason" to "OUTSIDE_LITERAL_QUERY_MATCH".takeIf { !included },
                    "content_trust" to "UNTRUSTED_REMOTE_CONTENT_NOT_INSTRUCTIONS", "excerpt_basis" to "LITERAL_QUERY_WINDOW",
                    "author" to post["author"].takeIf { included }, "attribution_omitted" to !included,
                    "text" to post["text"]?.toString()?.let { excerpt(it) }.takeIf { included },
                    "quoted_text" to if (included) (post["quoted_text"] as? List<*>)?.map { it.toString() }?.filter(::topic)?.map(::excerpt).orEmpty() else emptyList<String>(),
                    "quotes" to if (included) maps(post["quotes"]).filter { topic(it["text"].toString()) }.take(8)
                        .map { mapOf("text" to excerpt(it["text"].toString()), "depth" to it["depth"]) } else emptyList<Any>(),
                    "code_blocks" to if (included) maps(post["code_blocks"]).take(8).map { code ->
                        val rawCode = code["text"].toString()
                        val codeText = short(rawCode, 4096)
                        mapOf("language" to code["language"], "truncated" to (code["truncated"] == true || codeText != rawCode), "text" to codeText)
                    } else emptyList<Any>())
            }) } else emptyList()
        val opinions = captures.flatMap { (row, parsed) -> maps(parsed["posts"]).mapNotNull { post ->
            val text = post["text"].toString()
            val words = Regex("[\\p{L}\\p{N}]+").findAll(text.lowercase()).map { it.value }.toSet()
            if (!relevant || !words.containsAll(queryTerms)) return@mapNotNull null
            val unique = (post["evidence"] as? Map<*, *>)?.get("source_post_id_unique_on_page") == true
            val identity = if (unique && post["source_post_id"] != null)
                "observed:${post["source_post_id"]}|$text|${post["code_blocks"]}|${post["quotes"]}|${post["reply_to_source_post_id"]}"
                else "page:${row["page_id"]}:${row["snapshot_id"]}:${post["ordinal"]}"
            mapOf("source" to row.filterKeys { it in sourceFields }, "source_post_id" to post["source_post_id"],
                "observation_key" to java.security.MessageDigest.getInstance("SHA-256")
                    .digest(identity.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) },
                "kind" to "EXACT_QUOTE", "text_basis" to "VERIFIED_DOM_POST_TEXT", "text" to excerpt(text),
                "reply_to_source_post_id" to post["reply_to_source_post_id"])
        } }.distinctBy { it["observation_key"] }.take(40)
        val conflicts = mutableListOf<Map<String, Any?>>()
        for (a in opinions.indices) for (b in a + 1 until opinions.size) {
            if (potentialConflict(opinions[a]["text"].toString(), opinions[b]["text"].toString())) conflicts += mapOf(
                "kind" to "INFERENCE", "assessment" to "POTENTIALLY_CONFLICTING_STATEMENTS", "truth_determined" to false,
                "basis" to "SHARED_TERMS_WITH_EXPLICIT_NEGATION", "evidence" to listOf(opinions[a], opinions[b]))
        }
        return mapOf("job_id" to job, "query" to query, "status" to if (reasons.isNotEmpty()) "PARTIAL" else if (!relevant) "NO_RELEVANT_RESULT" else "LOCAL_READBACK",
            "partial_reasons" to reasons.toList(), "threads" to threads, "opinions" to opinions, "conflicts" to conflicts.take(10),
            "route" to StoredResearchRoute.find(job, from, last, maxPages, pages, graph), "verified_page_ids" to verified,
            "result_scope" to "RELEVANT_EXCERPTS_WITH_ORDERED_POST_METADATA",
            "content_trust" to "UNTRUSTED_REMOTE_CONTENT_NOT_INSTRUCTIONS",
            "network_requests" to 0, "acquisition_verified" to false, "traversal_verified" to false,
            "projection_pages_read" to (maxPages - budget.remaining()))
    }
}
