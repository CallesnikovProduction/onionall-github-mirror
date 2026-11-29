package dev.onionall.brawler.research

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Durable bounded projection batches on the existing archive owner's backend and executor.
 * This object owns neither resource and adds no network, scheduler, source approval or crawler.
 * Acceptance freezes objective/source identities before enqueue; CAS and the owner epoch fence
 * late callbacks. Restart pauses uncertain RUNNING work, while explicit resume retains terminal
 * evidence and repeats only incomplete pure archived-document reads. COMPLETED describes these
 * offline projections, never Frontier or research acquisition completion.
 * Results become COMPLETED only when a bounded group of at most ten projections
 * is committed. An interrupted uncommitted group remains incomplete and may be
 * explicitly replayed; previously committed groups retain their evidence.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
class DurableResearchBatch(private val backend: ArchiveTaskOwner.Backend, private val executor: Executor) {
    companion object {
        const val REGISTRY = "4bbbd59e-28e2-48fc-9b7b-e440f74adf6b"
        private const val KIND = "pinned-archive-batches-v1"
        private const val MAX_REGISTRY_BYTES = 4 * 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 65536
        private const val COMMIT_GROUP_SIZE = 10
        private val json = ObjectMapper()
        private val mapType = object : TypeReference<Map<String, Any?>>() {}
        private val terminal = setOf("COMPLETED", "FAILED", "CANCELLED")
        private val sourceFields = setOf("page_id", "snapshot_id", "job_id", "canonical_url", "content_hash", "source_kind")
    }

    private val epoch = UUID.randomUUID().toString()
    private var registry: Map<String, Any?>
    private val executionFaults = mutableMapOf<String, String>()

    init {
        registry = if (backend.exists(REGISTRY)) backend.load(REGISTRY) else backend.create(
            mapOf("schema_version" to 1, "session_id" to REGISTRY, "kind" to KIND, "batches" to emptyList<Any>()))
        require(registry["kind"] == KIND) { "Batch registry identity mismatch" }
        require(batches().size <= 8 && batches().all { targets(it).size in 1..200 }) { "Batch registry bounds invalid" }
        val recovered = batches().map { batch ->
            if (batch["state"] == "RUNNING") batch + mapOf("state" to "PAUSED", "reason" to "OWNER_RESTART_UNKNOWN",
                "objectives" to targets(batch).map { if (it["state"] == "RUNNING") it + ("state" to "PAUSED") else it })
            else batch
        }
        persist(registry + mapOf("epoch" to epoch, "batches" to recovered))
        recovered.filter { it["state"] == "ACCEPTED" }.forEach { enqueue(it["batch_id"] as String) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun batches() = registry["batches"] as List<Map<String, Any?>>
    @Suppress("UNCHECKED_CAST")
    private fun targets(batch: Map<String, Any?>) = batch["objectives"] as List<Map<String, Any?>>
    private fun number(value: Any?) = (value as Number).toLong()
    private fun copy(value: Map<String, Any?>): Map<String, Any?> = json.readValue(json.writeValueAsBytes(value), mapType)
    private fun fresh() {
        val current = backend.load(REGISTRY)
        check(current["revision"] == registry["revision"] && current["epoch"] == registry["epoch"]) { "Stale batch owner" }
    }
    private fun persist(value: Map<String, Any?>) {
        require(json.writeValueAsBytes(value).size <= MAX_REGISTRY_BYTES) { "Batch registry capacity exhausted" }
        fresh()
        registry = backend.save(REGISTRY, number(registry["revision"]), value)
    }
    private fun find(id: String): Map<String, Any?> {
        UUID.fromString(id)
        return batches().firstOrNull { it["batch_id"] == id } ?: throw IllegalArgumentException("Unknown batch")
    }
    private fun replace(id: String, batch: Map<String, Any?>) {
        persist(registry + ("batches" to batches().map { if (it["batch_id"] == id) batch else it }))
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Strict existing manifest + exact binding set; no partial acceptance on an invalid source. */
    @Synchronized
    fun submit(key: String, manifest: ByteArray, bindings: List<Map<String, Any?>>): Map<String, Any?> {
        fresh()
        require(key.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Invalid batch idempotency key" }
        val validated = ResearchBatchValidation.validate(manifest)
        require(validated["valid"] == true) { "Invalid batch manifest" }
        val ids = validated["objective_ids"] as List<*>
        require(bindings.size == ids.size && bindings.size in 1..200 &&
            bindings.all { it.keys == setOf("id", "page_id", "snapshot_id") && it.values.all { value -> value is String } } &&
            bindings.map { it["id"] }.toSet() == ids.toSet() && bindings.map { it["id"] }.distinct().size == ids.size) { "Bindings must match exact objective identity set" }
        val ordered = ids.map { id -> bindings.first { it["id"] == id }.let {
            mapOf("id" to id, "page_id" to it["page_id"], "snapshot_id" to it["snapshot_id"])
        } }
        val payload = digest(manifest + json.writeValueAsBytes(ordered))
        batches().firstOrNull { it["key"] == key }?.let {
            require(it["payload_sha256"] == payload) { "Batch idempotency payload conflict" }
            return view(it, 0, 50, false)
        }
        require(batches().size < 8) { "Batch capacity exhausted" }
        val objectives = ordered.map { binding ->
            val page = binding["page_id"] as String
            val snapshot = binding["snapshot_id"] as String
            UUID.fromString(page); UUID.fromString(snapshot)
            val source = backend.page(page)
            require(source["page_id"] == page && source["snapshot_id"] == snapshot) { "Pinned batch source mismatch" }
            UUID.fromString(source["job_id"] as? String ?: error("Missing source job"))
            val url = source["canonical_url"] as? String ?: error("Missing source URL")
            val uri = URI(url)
            require(url.length <= 2048 && uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null)
            require((source["content_hash"] as? String)?.matches(Regex("[a-f0-9]{64}")) == true &&
                source["source_kind"] in setOf("MANUAL_IMPORT", "CRAWLER")) { "Invalid source evidence" }
            binding + source.filterKeys { it in sourceFields } + mapOf("state" to "ACCEPTED", "attempt" to 0)
        }
        val id = UUID.randomUUID().toString()
        val batch = mapOf("batch_id" to id, "manifest_id" to validated["batch_id"], "key" to key,
            "manifest_sha256" to digest(manifest), "payload_sha256" to payload, "state" to "ACCEPTED",
            "operation" to "OFFLINE_ARCHIVE_BATCH", "manifest" to json.readValue(manifest, mapType),
            "validation" to validated, "objectives" to objectives)
        replaceNew(batch)
        enqueue(id)
        return view(find(id), 0, 50, false)
    }

    private fun replaceNew(batch: Map<String, Any?>) {
        val all = batches() + batch
        val accepted = registry + ("batches" to all)
        // Acceptance must leave room for RUNNING/terminal metadata and each
        // bounded projection. Source fields are repeated in evidence; 4096 bytes
        // per incomplete target cover the escaped 256-code-point excerpt and
        // fixed lifecycle fields. The extra registry allowance covers batch states.
        val futureBytes = 4096L + all.flatMap { targets(it) }.filter { it["state"] !in terminal }.sumOf {
            json.writeValueAsBytes(it.filterKeys { key -> key in sourceFields }).size.toLong() + 4096L
        }
        require(json.writeValueAsBytes(accepted).size.toLong() + futureBytes <= MAX_REGISTRY_BYTES) {
            "Batch registry lacks lifecycle/result capacity"
        }
        persist(accepted)
    }

    private fun enqueue(id: String) {
        try { executor.execute { execute(id) } }
        catch (_: RuntimeException) {
            synchronized(this) {
                val batch = find(id)
                if (batch["state"] == "ACCEPTED") replace(id, batch + mapOf("state" to "PAUSED", "reason" to "EXECUTOR_UNAVAILABLE"))
            }
        }
    }

    /** One supplied-executor task walks one batch sequentially; it never creates an executor. */
    private fun execute(id: String) {
        try {
            synchronized(this) {
                fresh()
                val batch = find(id)
                if (batch["state"] != "ACCEPTED") return
                if (pauseInterrupted(id)) return
                replace(id, batch + mapOf("state" to "RUNNING", "epoch" to epoch))
            }
            while (true) {
                val group = synchronized(this) {
                    fresh()
                    val batch = find(id)
                    if (batch["state"] != "RUNNING" || batch["epoch"] != epoch) return
                    if (pauseInterrupted(id)) return
                    val next = targets(batch).filter { it["state"] == "ACCEPTED" }.take(COMMIT_GROUP_SIZE)
                    if (next.isEmpty()) { replace(id, batch + ("state" to settled(targets(batch)))); return }
                    val running = next.associate { target -> target["id"] to (target + mapOf("state" to "RUNNING",
                        "epoch" to epoch, "attempt" to (number(target["attempt"]) + 1))) }
                    // Rewriting a CLOB twice per objective exhausted the existing
                    // physical H2 cap before 200 results. Group only pure projections,
                    // without changing the catalog schema, cap or owner executor.
                    replace(id, batch + ("objectives" to targets(batch).map { running[it["id"]] ?: it }))
                    running.values.toList()
                }
                val completed = linkedMapOf<Any?, Map<String, Any?>>()
                for (target in group) {
                    val needed = synchronized(this) {
                        fresh()
                        val batch = find(id)
                        if (batch["state"] != "RUNNING" || batch["epoch"] != epoch || pauseInterrupted(id)) return
                        targets(batch).first { it["id"] == target["id"] }["state"] == "RUNNING"
                    }
                    if (!needed) continue
                    var evidence: Map<String, Any?>? = null
                    try {
                        val document = backend.document(target["page_id"] as String)
                        require(json.writeValueAsBytes(document).size <= 65536) { "Archived document projection exceeds owner limit" }
                        require(sourceFields.all { document[it] == target[it] }) { "Pinned evidence changed" }
                        val text = (document["text"] ?: document["body_text"] ?: document["source_text"] ?: document["body_markdown"]) as? String
                            ?: throw IllegalArgumentException("Missing readable source")
                        val end = text.offsetByCodePoints(0, minOf(256, text.codePointCount(0, text.length)))
                        val basis = when {
                            document["text"] !is String -> null
                            document["document_format"] in setOf("PLAIN_TEXT", "MARKDOWN") -> "SOURCE_TEXT_UTF16"
                            document["document_format"] == "HTML" -> "JSOUP_DOCUMENT_TEXT_UTF16"
                            else -> null
                        }
                        evidence = document.filterKeys { it in sourceFields } + mapOf("excerpt" to text.substring(0, end),
                            "excerpt_truncated" to (end < text.length), "content_trust" to "UNTRUSTED_SOURCE_DATA",
                            "observed_url" to document["canonical_url"],
                            "fetched_at" to document["fetched_at"], "recorded_at" to document["recorded_at"],
                            "locator" to basis?.let { mapOf("basis" to it, "start_utf16" to 0, "end_utf16" to end) })
                    } catch (failure: Exception) {
                        if (generateSequence(failure as Throwable?) { it.cause }.any { it is InterruptedException }) Thread.currentThread().interrupt()
                        // Other failures stay typed and sanitized; no source text/SQL/capability in control state.
                    }
                    completed[target["id"]] = if (evidence == null) target + mapOf("state" to "FAILED", "reason" to "DOCUMENT_UNAVAILABLE_OR_CHANGED")
                        else target + mapOf("state" to "COMPLETED", "evidence" to evidence)
                }
                synchronized(this) {
                    fresh()
                    val batch = find(id)
                    if (batch["state"] != "RUNNING" || batch["epoch"] != epoch) return
                    if (pauseInterrupted(id)) return
                    val updatedTargets = targets(batch).map { current ->
                        val result = completed[current["id"]]
                        if (result != null && current["state"] == "RUNNING" &&
                            number(current["attempt"]) == number(result["attempt"]) && current["epoch"] == epoch) result else current
                    }
                    val updated = batch + ("objectives" to updatedTargets)
                    if (json.writeValueAsBytes(registry + ("batches" to batches().map { if (it["batch_id"] == id) updated else it })).size > MAX_REGISTRY_BYTES) {
                        replace(id, batch + ("objectives" to targets(batch).map { current ->
                            if (current["id"] in completed && current["state"] == "RUNNING")
                                current + mapOf("state" to "FAILED", "reason" to "RESULT_CAPACITY_EXHAUSTED") else current }))
                    } else replace(id, updated)
                }
            }
        } catch (_: IOException) {
            // This is an observation, not a fabricated durable failure commit.
            // Retain the last journal and stop reporting phantom RUNNING progress.
            synchronized(this) { executionFaults[id] = "BATCH_PERSISTENCE_UNAVAILABLE" }
        } catch (_: IllegalStateException) { /* A different owner/revision won; never commit stale output. */ }
    }

    /** Executor shutdown is not a document failure; preserve incomplete work for explicit resume. */
    private fun pauseInterrupted(id: String): Boolean {
        if (!Thread.currentThread().isInterrupted) return false
        val batch = find(id)
        if (batch["state"] !in terminal) replace(id, batch + mapOf("state" to "PAUSED", "reason" to "EXECUTOR_INTERRUPTED",
            "objectives" to targets(batch).map { if (it["state"] == "RUNNING") it + ("state" to "PAUSED") else it }))
        return true
    }

    private fun settled(targets: List<Map<String, Any?>>): String = when {
        targets.any { it["state"] == "FAILED" } -> "FAILED"
        targets.all { it["state"] == "CANCELLED" } -> "CANCELLED"
        else -> "COMPLETED"
    }

    /** Pages are capped by both objective count and serialized bytes; key/full manifest never escape. */
    private fun view(batch: Map<String, Any?>, cursor: Int, limit: Int, result: Boolean): Map<String, Any?> {
        val targets = targets(batch)
        require(limit in 1..50 && cursor in 0..targets.size) { "Invalid batch page" }
        val rows = mutableListOf<Map<String, Any?>>()
        val fault = executionFaults[batch["batch_id"] as String]
        val counts = targets.groupingBy { it["state"].toString() }.eachCount()
        fun envelope(): Map<String, Any?> = mapOf("schema_version" to 1, "batch_id" to batch["batch_id"],
            "manifest_id" to batch["manifest_id"], "input_sha256" to batch["payload_sha256"],
            "state" to (if (fault != null) "UNKNOWN" else batch["state"]),
            "persisted_state" to batch["state"], "reason" to (fault ?: batch["reason"]),
            "operation" to "OFFLINE_ARCHIVE_BATCH", "objective_count" to targets.size,
            "counts" to counts, "cursor" to cursor,
            "next_cursor" to (cursor + rows.size).takeIf { it < targets.size }, "objectives" to rows,
            "registry_revision" to registry["revision"], "network_requests" to 0, "source_approval" to "NOT_GRANTED",
            "acquisition_verified" to false, "crawl_completed_verified" to false)
        var rowBytes = 0L
        for (target in targets.drop(cursor).take(limit)) {
            rows += if (result) target - "epoch" else target - "epoch" - "evidence"
            rowBytes += json.writeValueAsBytes(rows.last()).size
            // Exact UTF-8 JSON bound: the empty array's two brackets remain in the
            // envelope; row encodings and commas are additive. Re-encode only the
            // small envelope as next_cursor changes, not every preceding row again.
            val envelopeBytes = json.writeValueAsBytes(envelope() + ("objectives" to emptyList<Any>())).size
            if (envelopeBytes + rowBytes + rows.size - 1 > MAX_RESPONSE_BYTES) { rows.removeAt(rows.lastIndex); break }
        }
        check(rows.isNotEmpty() || cursor == targets.size) { "Batch objective exceeds response bound" }
        return copy(envelope())
    }

    @Synchronized fun status(batchId: String, cursor: Int, limit: Int): Map<String, Any?> {
        fresh(); return view(find(batchId), cursor, limit, false)
    }
    @Synchronized fun result(batchId: String, cursor: Int, limit: Int): Map<String, Any?> {
        fresh(); return view(find(batchId), cursor, limit, true)
    }

    /** Individual and whole-batch cancellation preserve committed evidence and fence late callbacks. */
    @Synchronized fun cancel(batchId: String, objectiveId: String?): Map<String, Any?> {
        fresh()
        val batch = find(batchId)
        require(objectiveId == null || targets(batch).any { it["id"] == objectiveId }) { "Unknown batch objective" }
        val updated = targets(batch).map {
            if ((objectiveId == null || it["id"] == objectiveId) && it["state"] !in terminal) it + ("state" to "CANCELLED") else it
        }
        if (updated != targets(batch)) replace(batchId, batch + mapOf("objectives" to updated,
            "state" to if (updated.all { it["state"] in terminal }) settled(updated) else batch["state"]))
        return view(find(batchId), 0, 50, false)
    }

    /** Only explicit resume of paused incomplete projections; terminal objectives are not replayed. */
    @Synchronized fun resume(batchId: String): Map<String, Any?> {
        fresh()
        val batch = find(batchId)
        require(batch["state"] == "PAUSED") { "Only paused batches can resume" }
        replace(batchId, batch + mapOf("state" to "ACCEPTED", "objectives" to targets(batch).map {
            if (it["state"] !in terminal) it + ("state" to "ACCEPTED") else it
        }))
        enqueue(batchId)
        return view(find(batchId), 0, 50, false)
    }

    /** A bounded client wait has no ownership or cancellation side effect. */
    fun await(batchId: String, millis: Long): Map<String, Any?> {
        require(millis in 0..1000) { "Batch wait limit is 0..1000 ms" }
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        do {
            val value = status(batchId, 0, 50)
            if (value["state"] in terminal || value["state"] in setOf("PAUSED", "UNKNOWN") || System.nanoTime() >= until) return value
            Thread.sleep(10)
        } while (true)
    }
}
