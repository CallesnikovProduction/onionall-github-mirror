package dev.onionall.brawler.research

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import org.jsoup.Jsoup

/**
 * Explicit offline provider contracts. Production M6 Ahmia remains unchanged; these parsers
 * qualify only invented fixture formats, never live Torch/directory addresses or grants.
 * Transport is injected, parsing is inert, persistence belongs to ResearchWorkflow.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
object ProviderCatalog {
    enum class Format { AHMIA, TORCH, DIRECTORY }
    data class Source(val id: String, val format: Format, val endpoint: String,
        val approved: Boolean, val categories: Set<String>)
    data class Request(val query: String, val limit: Int, val requests: Int,
        val maxBytes: Int, val deadlineMs: Long, val dryRun: Boolean)
    data class Response(val candidates: List<Map<String, Any?>>, val outcomes: List<Map<String, Any?>>,
        val fixtureReads: Int, val truncated: Boolean) {
        fun toMap(): Map<String, Any?> = mapOf("candidates" to candidates, "sources" to outcomes,
            "fixture_reads" to fixtureReads, "network_requests" to 0, "truncated" to truncated,
            "authorization_basis" to "OPERATOR_SUPPLIED_OFFLINE_FIXTURES",
            "automatic_crawl_authorization" to false, "qualification" to "OFFLINE_FIXTURE_ONLY")
    }

    @JvmStatic fun sources(): List<Map<String, Any?>> = Format.entries.map {
        mapOf("provider_id" to it.name.lowercase(), "fixture_parser_available" to true,
            "live_enabled" to false, "disabled_reason" to if (it == Format.AHMIA)
                "USE_EXISTING_EXPLICIT_M6_AHMIA_GRANT" else "NO_VERIFIED_ENDPOINT_OR_SOURCE_GRANT")
    }

    /** Validate the complete request before the first injected transport operation. */
    @JvmStatic fun discover(request: Request, sources: List<Source>, transport: ProviderTransport): Response {
        require(request.query.isNotBlank() && request.query.length <= 256 && request.query.none { it.isISOControl() })
        require(request.limit in 1..20 && request.requests in 1..8 && request.maxBytes in 1..131072 && request.deadlineMs in 1..30000)
        require(sources.size in 1..8 && sources.map { it.id }.distinct().size == sources.size)
        sources.forEach {
            require(it.id.matches(Regex("[a-z][a-z0-9_-]{0,31}")) && it.approved) { "Provider configuration not approved" }
            require(it.endpoint.length <= 2048 && URI(it.endpoint).scheme == "fixture") { "Only offline fixture endpoints accepted" }
            require(it.format != Format.DIRECTORY || (it.categories.isNotEmpty() && it.categories.all { c ->
                c.matches(Regex("[a-z-]{1,40}")) && c !in setOf("private", "messages", "credentials", "off-topic") }))
        }
        if (request.dryRun) return Response(emptyList(), sources.map { mapOf("provider_id" to it.id,
            "status" to "DRY_RUN", "endpoint" to it.endpoint, "request_budget" to request.requests) }, 0, false)
        val deadline = System.nanoTime() + request.deadlineMs * 1_000_000
        val merged = linkedMapOf<String, Map<String, Any?>>()
        val outcomes = mutableListOf<Map<String, Any?>>()
        var reads = 0
        sources.forEach { source ->
            if (reads >= request.requests || System.nanoTime() >= deadline) {
                outcomes += mapOf("provider_id" to source.id, "status" to "BUDGET_EXHAUSTED")
            } else {
                reads++
                val parsed = try {
                    val response = transport.get(source.endpoint)
                    require(System.nanoTime() < deadline) { "Deadline exceeded" }
                    parse(source, response, request.maxBytes)
                } catch (_: Exception) { mapOf("status" to "UNAVAILABLE", "candidates" to emptyList<Any>()) }
                outcomes += (parsed - "candidates") + ("provider_id" to source.id)
                ResearchWorkflow.maps(parsed["candidates"]).forEach { candidate ->
                    val url = candidate["canonical_url"] as String
                    val previous = merged[url]
                    merged[url] = if (previous == null) candidate else previous +
                        ("provenance" to (ResearchWorkflow.maps(previous["provenance"]) + ResearchWorkflow.maps(candidate["provenance"])))
                }
            }
        }
        return Response(merged.values.take(request.limit), outcomes, reads,
            merged.size > request.limit || outcomes.any { it["status"] == "BUDGET_EXHAUSTED" ||
                it["containers_truncated"] == true || it["links_truncated"] == true })
    }

    /** Static format parser; returned URLs are observations and remain unselected. */
    @JvmStatic fun parse(source: Source, response: ProviderResponse, maxBytes: Int): Map<String, Any?> {
        if (response.status != 200) return mapOf("status" to "UNAVAILABLE", "http_status" to response.status, "candidates" to emptyList<Any>())
        if (response.responseUrl != source.endpoint || response.body.size !in 1..maxBytes ||
            response.contentType?.substringBefore(';')?.trim()?.lowercase() != "text/html")
            return mapOf("status" to "RESPONSE_REJECTED", "candidates" to emptyList<Any>())
        val doc = Jsoup.parse(java.io.ByteArrayInputStream(response.body), null, source.endpoint)
        doc.select("base,script,style,iframe").remove()
        if (doc.select("input[type=password],form[action*=login],[data-access=private]").isNotEmpty())
            return mapOf("status" to "ACCESS_RESTRICTED", "candidates" to emptyList<Any>())
        val hash = MessageDigest.getInstance("SHA-256").digest(response.body).joinToString("") { "%02x".format(it) }
        val containers = when (source.format) {
            Format.AHMIA -> doc.select("li.result")
            Format.TORCH -> doc.select("table.results tr.result,div.result")
            Format.DIRECTORY -> doc.select("section[data-category]").filter { it.attr("data-category") in source.categories }
        }
        val candidates = linkedMapOf<String, Map<String, Any?>>()
        var rejected = 0
        var duplicates = 0
        var linksTruncated = false
        containers.take(100).forEach { container ->
            val anchors = if (source.format == Format.DIRECTORY) container.select("a[href]") else
                container.select(if (source.format == Format.AHMIA) "h4 a[href]" else "td.title a[href],h3 a[href],a.result-link[href]")
            if (anchors.size > 100) linksTruncated = true
            anchors.take(100).forEach { anchor ->
                val raw = anchor.attr("href")
                val target = runCatching {
                    require(raw.length <= 2048)
                    val wrapped = if (source.format == Format.AHMIA) URI(raw).rawQuery?.split('&')
                        ?.firstOrNull { it.startsWith("redirect_url=") }?.substringAfter('=')?.let { URLDecoder.decode(it, UTF_8) } else null
                    ResearchWorkflow.canonical(wrapped ?: raw)
                }.getOrNull()
                if (target == null) rejected++ else {
                    val provenance = mapOf("provider_id" to source.id, "format" to source.format.name,
                        "response_url" to source.endpoint, "response_sha256" to hash, "original_result_url" to raw,
                        "source_type" to "OFFLINE_FIXTURE", "discovered_at" to Instant.now().toString())
                    val previous = candidates[target]
                    if (previous != null) {
                        duplicates++
                        candidates[target] = previous + ("provenance" to (ResearchWorkflow.maps(previous["provenance"]) + provenance))
                    } else candidates[target] = mapOf("candidate_id" to UUID.nameUUIDFromBytes(target.toByteArray(UTF_8)).toString(),
                        "canonical_url" to target, "original_result_url" to raw, "host" to URI(target).host,
                        "title" to anchor.text().take(512), "snippet" to container.select("p,td.snippet").text().take(1024),
                        "provider" to "fixture:${source.id}", "validation_status" to "VALID", "selected" to false,
                        "duplicate_group" to target, "discovered_at" to Instant.now().toString(), "provenance" to listOf(provenance))
                }
            }
        }
        return mapOf("status" to if (candidates.isNotEmpty()) "RESULTS" else if (containers.isEmpty()) "EMPTY" else "NO_VALID_CANDIDATES",
            "candidates" to candidates.values.toList(), "duplicate_count" to duplicates,
            "invalid_count" to rejected, "response_sha256" to hash, "containers_truncated" to (containers.size > 100),
            "links_truncated" to linksTruncated)
    }
}
