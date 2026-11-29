package dev.onionall.brawler.research

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import dev.onionall.brawler.archive.ArchiveTextDocuments
import org.jsoup.Jsoup
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** Versioned, offline report format of the existing session and durable batch exporters.
 * Pins specify identities only. Text and edges come from the selected committed versions.
 * A bundle is complete only when its manifest and all listed digests verify.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
internal object ResearchEvidenceBundle {
    private val mapper = ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
    private val mapType = object : TypeReference<Map<String, Any?>>() {}
    private val fileKeys = setOf("file_id", "source_page_id", "target_url", "status", "scope_status", "source_kind", "discovered_at")
    private const val BASIS = "JSOUP_DOCUMENT_TEXT_UTF16"

    private fun id(value: Any?): String {
        val text = value as? String ?: throw IOException("Missing report identifier")
        require(UUID.fromString(text).toString() == text) { "Invalid report identifier" }
        return text
    }

    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Report cancelled")
    }

    private fun input(file: Path, limit: Int): ByteArray {
        ResearchExporter.noSymlinks(file.toAbsolutePath().normalize())
        require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Report input requires a regular file" }
        return Files.newInputStream(file, READ, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            .also { require(it.size <= limit) { "Report input exceeds its limit" } }
    }

    /** File input preserves the exact UTF-8 bytes on systems with a legacy argv code page. */
    fun readQuote(file: Path): String = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(input(file, 4096))).toString()

    private fun pins(file: Path, session: String): List<Map<String, Any?>> {
        val value = mapper.readValue(input(file, ResearchExporter.MAX_EXPORT_BYTES), mapType)
        require(value["session_id"] == session && value["pages"] is List<*>) { "Pins belong to another session or lack pages" }
        val pages = ResearchWorkflow.maps(value["pages"])
        require(pages.size == (value["pages"] as List<*>).size) { "Invalid pinned page" }
        return pages
    }

    fun session(sessionId: String, file: Path?, quote: String?, backend: ResearchWorkflow.Backend, output: Path): Map<String, Any?> {
        val sid = id(sessionId)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        // Independent CLI processes briefly own embedded H2 during reads. Retry only the
        // database-already-open error, before any output is created. Other failures propagate.
        fun <T> read(block: () -> T): T {
            while (true) {
                checkActive()
                try {
                    return block()
                } catch (failure: Exception) {
                    val busy = generateSequence(failure as Throwable?) { it.cause }
                        .any { it is java.sql.SQLException && it.errorCode == 90020 }
                    if (!busy || System.nanoTime() >= deadline) throw failure
                    try { Thread.sleep(40) } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("Archive report read cancelled").also { it.initCause(interrupted) }
                    }
                }
            }
        }
        val session = read { backend.load(sid) }
        require(session["session_id"] == sid) { "Session identity mismatch" }
        require(session["approved"] == true) { "Evidence export requires an approved session" }
        require(quote == null || quote.isNotBlank() && quote.length <= 1024) { "Exact quote must contain 1..1024 characters" }
        val seeds = ResearchWorkflow.maps(session["seeds"]).associateBy { id(it["job_id"]) }
        val refs = file?.let { pins(it, sid) } ?: seeds.keys.flatMap { job -> ResearchWorkflow.maps(read { backend.pages(job) }["pages"]) }
        require(refs.size <= 100 && refs.distinctBy { it["page_id"] }.size == refs.size) { "Repeated page or export limit exceeded" }
        val pages = refs.map { pin ->
            checkActive()
            require(pin["job_id"] in seeds.keys) { "Page outside approved session" }
            val page = read { backend.snapshot(id(pin["page_id"]), id(pin["snapshot_id"])) }
            require(listOf("job_id", "page_id", "snapshot_id", "content_hash").all { pin[it] == page[it] }) { "Pinned source mismatch" }
            page
        }.sortedWith(compareBy({ it["canonical_url"].toString() }, { it["page_id"].toString() }))
        val codes = mutableListOf<Map<String, Any?>>()
        val files = ResearchFiles.Collector(sid)
        val rows = pages.map { page ->
            checkActive()
            val raw = ResearchFiles.verifiedHtml(page, backend.archiveRoot())
            val dom = Jsoup.parse(String(raw, Charsets.UTF_8), page["canonical_url"] as String)
            val text = dom.text()
            require(page["text"] == text.take(131072)) { "Verified snapshot projection differs from catalog" }
            files.add(page, page) { dom }
            for ((index, code) in dom.select("pre").take(8).withIndex()) {
                val body = code.wholeText()
                val end = prefix(body, 1024)
                codes += mapOf("snapshot_id" to page["snapshot_id"], "pre_ordinal" to index,
                    "end_utf16" to end, "text" to body.take(end), "truncated" to (end < body.length))
            }
            val start = quote?.let { text.indexOf(it) } ?: -1
            val exact = start >= 0
            val begin = if (exact) start else 0
            val end = if (exact) begin + quote!!.length else prefix(text, 256)
            val job = id(page["job_id"])
            val inJob = pages.filter { it["job_id"] == job }
            val from = inJob.find { it["canonical_url"] == seeds.getValue(job)["url"] }
            val edges = inJob.flatMap { ResearchWorkflow.maps(it["links"]) }.take(100)
            val route = from?.let {
                StoredResearchRoute.find(job, id(it["page_id"]), id(page["page_id"]), 100,
                    mapOf("limit" to 100, "pages" to inJob), mapOf("job_id" to job, "limit" to 100, "links" to edges))
            }
            val limitations = buildList {
                if (!exact && quote != null) add("REQUESTED_QUOTE_NOT_ON_THIS_PAGE")
                if (route?.get("status") != "FOUND") add("ROUTE_UNAVAILABLE_OR_LIMITED")
                if (text.isEmpty()) add("NO_READABLE_TEXT")
            }
            finding(sid, null, sid, page, if (text.isEmpty()) "PARTIAL" else if (exact) "EXACT_QUOTE" else "EXTRACTIVE_SUMMARY",
                text.substring(begin,end), if (text.isEmpty()) null else mapOf("basis" to BASIS, "start_utf16" to begin, "end_utf16" to end),
                !exact && end < text.length, route, limitations)
        }
        val candidates = files.results()
        val catalog = if (candidates.isNotEmpty() && read { backend.exists(ControlledFiles.REGISTRY) }) {
            val registry = read { backend.load(ControlledFiles.REGISTRY) }
            require(registry["kind"] == "controlled-files-v1") { "Unexpected file catalog" }
            ResearchWorkflow.maps(registry["files"])
        } else emptyList()
        val pagesById = pages.associateBy { it["page_id"] }
        val fileRows = candidates.map { candidate ->
            val page = pagesById.getValue(candidate["source_page_id"])
            val version = page["snapshot_id"]
            val anchors = ResearchWorkflow.maps(candidate["provenance"]).filter { it["snapshot_id"] == version }
            require(anchors.isNotEmpty()) { "File observation has no pinned anchor" }
            val entry = catalog.singleOrNull {
                it["job_id"] == candidate["job_id"] && it["source_page_id"] == candidate["source_page_id"] &&
                    it["target_url"] == candidate["target_url"] && ResearchWorkflow.maps(it["provenance"]).any { ref ->
                        ref["snapshot_id"] == version && anchors.any { anchor ->
                            ref["anchor_ordinal"] == anchor["anchor_ordinal"] && ref["href"] == anchor["href"]
                        }
                    }
            }
            val lifecycle = entry?.let {
                val completed = it["state"] == "COMPLETED" && it["downloaded"] == true
                mapOf("basis" to "CURRENT_CATALOG_FOR_PINNED_ANCHOR", "file_id" to it["file_id"],
                    "state" to it["state"], "operator_approved" to (it["approval"] is Map<*, *>),
                    "recorded_sha256" to it["sha256"].takeIf { completed }, "recorded_bytes" to it["size"].takeIf { completed })
            }
            candidate.filterKeys(fileKeys::contains) + mapOf("session_id" to sid, "objective_id" to sid,
                "approved_source_id" to page["job_id"], "observed_url" to page["canonical_url"],
                "snapshot_id" to version, "content_hash" to page["content_hash"], "recorded_at" to page["recorded_at"],
                "fetched_at" to page["fetched_at"], "locator" to mapOf("basis" to "DOM_ANCHOR_ORDINAL",
                    "selector" to "a[href],area[href]", "anchor_ordinal" to anchors.first()["anchor_ordinal"]),
                "anchor_ordinals" to anchors.map { it["anchor_ordinal"] }, "file_lifecycle" to lifecycle)
        }
        return publish(sid, null, session["query"].toString(), session["run_state"]?.toString() ?: "UNKNOWN",
            rows, codes, fileRows, output)
    }

    private fun write(channel: FileChannel, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            checkActive()
            channel.write(buffer)
        }
        channel.force(true)
    }

    private fun prefix(text: String, count: Int) = text.offsetByCodePoints(0, minOf(count, text.codePointCount(0, text.length)))

    fun batch(value: Map<String, Any?>, targets: List<Map<String, Any?>>, output: Path): Map<String, Any?> {
        val bid = id(value["batch_id"])
        val rows = targets.map { row ->
            checkActive()
            val evidence = row["evidence"] as? Map<*, *>
            val locator = evidence?.get("locator") as? Map<*, *>
            val complete = row["state"] == "COMPLETED" && locator != null && evidence["excerpt"] is String
            val source = row + mapOf("fetched_at" to evidence?.get("fetched_at"),
                "recorded_at" to evidence?.get("recorded_at"))
            val limits = buildList {
                add("ROUTE_NOT_CAPTURED_BY_OFFLINE_BATCH")
                if (!complete) add(if (row["state"] == "COMPLETED") "LEGACY_LOCATOR_UNAVAILABLE" else row["reason"]?.toString() ?: row["state"].toString())
            }
            finding(null, bid, row["id"].toString(), source, if (complete) "EXTRACTIVE_SUMMARY" else "PARTIAL",
                if (complete) evidence["excerpt"] as String else null, locator, evidence?.get("excerpt_truncated") == true, null, limits) +
                ("objective_state" to row["state"])
        }
        return publish(null, bid, value["manifest_id"].toString(), value["state"].toString(), rows, emptyList(), emptyList(), output)
    }

    private fun finding(session: String?, batch: String?, objective: String, page: Map<String, Any?>,
                        kind: String, text: String?, locator: Map<*, *>?, truncated: Boolean,
                        route: Map<String, Any?>?, limitations: List<String>): Map<String, Any?> = linkedMapOf(
        "schema_version" to 1, "session_id" to session, "batch_id" to batch, "objective_id" to objective,
        "approved_source_id" to page["job_id"], "page_id" to page["page_id"], "snapshot_id" to page["snapshot_id"],
        "content_hash" to page["content_hash"], "observed_url" to page["canonical_url"],
        "source_kind" to page["source_kind"], "fetched_at" to page["fetched_at"], "recorded_at" to page["recorded_at"],
        "kind" to kind, "text" to text, "locator" to locator, "truncated" to truncated,
        "route" to route, "limitations" to limitations, "content_trust" to "UNTRUSTED_SOURCE_DATA")

    private fun publish(session: String?, batch: String?, objective: String, state: String, findings: List<Map<String, Any?>>,
                        codes: List<Map<String, Any?>>, files: List<Map<String, Any?>>, output: Path): Map<String, Any?> {
        checkActive()
        val identifier = id(session ?: batch)
        val folder = "sessions/$identifier"
        val seen = mutableMapOf<List<Any?>, String>()
        val rows = findings.mapIndexed { index, row ->
            val ref = "finding-" + (index + 1)
            val duplicate = if (row["locator"] == null) null else seen.putIfAbsent(listOf(row["content_hash"], row["locator"], row["text"]), ref)
            row + mapOf("finding_id" to ref, "duplicate_of" to duplicate)
        }
        val conflicts = mutableListOf<Map<String, Any?>>()
        if (session != null) for (i in rows.indices) for (j in i + 1 until rows.size) {
            val a = rows[i]; val b = rows[j]
            if (conflicts.size < 10 && a["duplicate_of"] == null && b["duplicate_of"] == null &&
                a["text"] is String && b["text"] is String && ResearchReadback.potentialConflict(a["text"] as String, b["text"] as String)) {
                conflicts += mapOf("kind" to "POSSIBLE_CONFLICT", "findings" to listOf(a["finding_id"], b["finding_id"]),
                    "basis" to "SHARED_TERMS_WITH_EXPLICIT_NEGATION", "truth_determined" to false)
            }
        }
        val partial = rows.isEmpty() || rows.any { it["kind"] == "PARTIAL" || (it["limitations"] as List<*>).isNotEmpty() }
        val common = mapOf("schema_version" to 1, "session_id" to session, "batch_id" to batch)
        val result = common + mapOf("objective" to objective, "observed_state" to state,
            "approved_source_ids" to rows.map { it["approved_source_id"] }.distinct(),
            "status" to if (partial) "PARTIAL" else "ARCHIVED_EVIDENCE",
            "acquisition_verified" to false, "findings" to rows.map { it["finding_id"] }, "conflicts" to conflicts)
        val sourceKeys = setOf("approved_source_id", "page_id", "snapshot_id", "observed_url", "content_hash", "source_kind", "recorded_at", "fetched_at")
        val sources = rows.map { it.filterKeys(sourceKeys::contains) }.distinct()
        val metrics = common + mapOf("findings" to rows.size, "distinct_sources" to sources.size, "duplicates" to rows.count { it["duplicate_of"] != null },
            "possible_conflicts" to conflicts.size, "truncated_findings" to rows.count { it["truncated"] == true }, "network_requests" to 0)
        val events = rows.map { common + mapOf("event_id" to it["finding_id"], "objective_id" to it["objective_id"],
            "stage" to "ARCHIVE_REPORT", "source_recorded_at" to it["recorded_at"], "kind" to it["kind"], "limitations" to it["limitations"]) }
        val payload = linkedMapOf<String, ByteArray>()
        fun json(path: String, value: Any) { payload[path] = mapper.writeValueAsBytes(value) }
        fun lines(path: String, values: List<Map<String, Any?>>) {
            payload[path] = values.joinToString("", transform = { mapper.writeValueAsString(it) + "\n" }).toByteArray()
        }
        val heading = if (batch == null) "Research session" else "Offline batch"
        val safeTitle = ResearchExporter.inline(objective, true)
        val summary = "# $heading\n\n$safeTitle\n\nID: $identifier\n\nObserved state: ${ResearchExporter.inline(state, true)}\n\n" +
            "Archived findings: ${rows.size}. Acquisition verified: no.\n"
        payload["batch-summary.md"] = summary.toByteArray()
        payload["research-index.md"] = ("# Research index\n\n[$heading $identifier]($folder/research.md)\n").toByteArray()
        payload["$folder/research.md"] = buildString {
            append(summary)
            append("\n## Findings\n")
            for (row in rows) {
                append("\n### ${row["finding_id"]} · ${row["kind"]}\n\n")
                append("Objective: ${ResearchExporter.inline(row["objective_id"],true)}  \n")
                append("Source: ${ResearchExporter.inline(row["observed_url"],true)}  \n")
                append("Approved plan: ${row["approved_source_id"]}  \n")
                append("${row["source_kind"]} · snapshot ${row["snapshot_id"]} · SHA-256 ${row["content_hash"]}  \n")
                append("Recorded: ${row["recorded_at"] ?: "unknown"}. Fetched: ${row["fetched_at"] ?: "unknown"}.  \n")
                val loc = row["locator"] as? Map<*, *>
                if (loc != null) append("Locator: ${loc["basis"]} [${loc["start_utf16"]}, ${loc["end_utf16"]}).\n")
                val route = row["route"] as? Map<*, *>
                if (route != null) append("Observed route (${route["status"]}): ${(route["page_ids"] as List<*>).joinToString(" → ")}.\n")
                (row["text"] as? String)?.let { append("\n${ArchiveTextDocuments.fencedText(ResearchExporter.plain(it))}\n") }
                if (row["truncated"] == true) append("\nThe extract was truncated.\n")
                if (row["duplicate_of"] != null) append("\nDuplicate of ${row["duplicate_of"]}.\n")
                for (why in row["limitations"] as List<*>) append("\n${ResearchExporter.inline(why,true)}\n")
            }
            if (codes.isNotEmpty()) append("\n## Source code excerpts\n")
            for (code in codes) {
                append("\nSnapshot ${code["snapshot_id"]}, pre[${code["pre_ordinal"]}], UTF-16 [0, ${code["end_utf16"]}). Truncated: ${code["truncated"]}.\n\n")
                append(ArchiveTextDocuments.fencedText(ResearchExporter.plain(code["text"] as String))).append('\n')
            }
            for (pair in conflicts) append("\nPossible conflict: ${(pair["findings"] as List<*>).joinToString(" and ")}. Truth undetermined.\n")
            append("\n## File observations\n\n")
            if (batch != null) append("File inventory was outside this offline batch projection.\n")
            else for (file in files) {
                val loc = file["locator"] as Map<*, *>
                append("Target ${ResearchExporter.inline(file["target_url"], true)}  \n")
                append("Source snapshot ${file["snapshot_id"]}, anchor ${loc["anchor_ordinal"]}, SHA-256 ${file["content_hash"]}.  \n")
                val record = file["file_lifecycle"] as? Map<*, *>
                if (record == null) append("No matching file lifecycle observation.\n\n")
                else {
                    append("File catalog state ${ResearchExporter.inline(record["state"], true)}. Operator approval ${record["operator_approved"]}.")
                    if (record["recorded_sha256"] != null) append(" Recorded download SHA-256 ${record["recorded_sha256"]}, ${record["recorded_bytes"]} bytes.")
                    append("\n\n")
                }
            }
            append("\n## Statistics\n\n${rows.size} findings, ${sources.size} sources, ${files.size} file candidates, ${conflicts.size} possible conflicts.\n")
            append("\n## Limits\n\nStored links describe observed edges. Fetch traversal and crawl completion are unverified.\n")
        }.toByteArray()
        json("$folder/result.json", result)
        json("$folder/sources.json", common + ("sources" to sources))
        json("$folder/files-manifest.json", common + mapOf("scope" to if (batch != null) "NOT_OBSERVED" else "PINNED_LINK_HINTS",
            "files" to files, "downloads_observed" to if (batch != null) null else files.count {
                (it["file_lifecycle"] as? Map<*, *>)?.get("recorded_sha256") != null
            }))
        lines("$folder/evidence.jsonl", rows)
        json("metrics.json", metrics)
        lines("events.jsonl", events)
        val hashes = payload.mapValues { HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.value)) }
        json("batch-manifest.json", common + mapOf("scope" to if (batch == null) "ARCHIVE_SESSION" else "OFFLINE_ARCHIVE_BATCH",
            "status" to result["status"], "artifacts" to hashes))
        require(payload.values.sumOf { it.size.toLong() } <= ResearchExporter.MAX_EXPORT_BYTES) { "Report exceeds 8MiB" }
        val dest = output.toAbsolutePath().normalize()
        ResearchExporter.noSymlinks(dest)
        require(dest.parent != null && Files.isDirectory(dest.parent, NOFOLLOW_LINKS)) { "Require existing output parent" }
        val attrs = if (Files.getFileStore(dest.parent).supportsFileAttributeView(PosixFileAttributeView::class.java))
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) else emptyArray()
        checkActive()
        Files.createDirectory(dest, *attrs)
        Files.createDirectory(dest.resolve("sessions"), *attrs)
        Files.createDirectory(dest.resolve(folder), *attrs)
        for ((name, bytes) in payload) {
            checkActive()
            val target = dest.resolve(name)
            ResearchExporter.noSymlinks(target.parent)
            // Publish the completion manifest only after its entire contents are durable.
            // A killed writer can leave an incomplete directory, never a completed manifest.
            if (name == "batch-manifest.json") {
                val temporary = Files.createTempFile(dest, ".manifest-", ".tmp")
                try {
                    FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS).use { write(it, bytes) }
                    checkActive()
                    Files.createLink(target, temporary)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            } else FileChannel.open(target, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { write(it, bytes) }
        }
        return common + mapOf("format" to "evidence", "output_directory" to dest.toString(), "manifest" to "batch-manifest.json",
            "findings" to rows.size, "network_requests" to 0)
    }
}
