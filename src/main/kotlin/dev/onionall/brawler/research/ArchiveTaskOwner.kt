package dev.onionall.brawler.research

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Один владелец bounded offline-задач над pinned архивными документами.
 * Acceptance и результат коммитятся существующим ResearchCatalog CAS. Это не URL scheduler:
 * crawl/admission и callbacks Storm сюда пока не подключены. Backend живёт до close owner.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
class ArchiveTaskOwner(private val backend: Backend) : Closeable {
    /** Java bridge заимствует один ArchiveStore; все durable mutations проходят его guard. */
    interface Backend : Closeable {
        @Throws(IOException::class)
        fun exists(id: String): Boolean
        @Throws(IOException::class)
        fun load(id: String): Map<String, Any?>
        @Throws(IOException::class)
        fun create(value: Map<String, Any?>): Map<String, Any?>
        @Throws(IOException::class)
        fun save(id: String, revision: Long, value: Map<String, Any?>): Map<String, Any?>
        @Throws(IOException::class)
        fun page(id: String): Map<String, Any?>
        @Throws(IOException::class)
        fun document(id: String): Map<String, Any?>
    }

    companion object {
        const val REGISTRY = "e9fd74f5-046b-4f81-80e0-e9f62c31ed46"
        private const val KIND = "archive-document-owner-v1"
        private val json = ObjectMapper()
        private val terminal = setOf("COMPLETED", "FAILED", "CANCELLED", "PAUSED")
    }

    private val epoch = UUID.randomUUID().toString()
    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32))
    private var closed = false
    private var registry: Map<String, Any?>

    /** Batch projections borrow this same owner, backend and bounded executor; no crawler dispatch. */
    val batches: DurableResearchBatch by lazy { DurableResearchBatch(backend, executor) }

    init {
        registry = if (backend.exists(REGISTRY)) backend.load(REGISTRY) else backend.create(
            mapOf("schema_version" to 1, "session_id" to REGISTRY, "kind" to KIND, "tasks" to emptyList<Any>()))
        require(registry["kind"] == KIND) { "Owner registry identity mismatch" }
        val tasks = tasks().map { task ->
            if (task["state"] == "RUNNING") task + mapOf("state" to "PAUSED", "reason" to "OWNER_RESTART_UNKNOWN") else task
        }
        persist(registry + mapOf("epoch" to epoch, "tasks" to tasks))
        tasks.filter { it["state"] == "ACCEPTED" }.forEach { enqueue(it["task_id"] as String) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun tasks(): List<Map<String, Any?>> = registry["tasks"] as List<Map<String, Any?>>

    private fun persist(value: Map<String, Any?>) {
        check(!closed) { "Owner closed" }
        // A changed owner epoch/revision makes even a delayed local callback stale.
        val current = backend.load(REGISTRY)
        check(current["revision"] == registry["revision"]) { "Stale owner revision" }
        registry = backend.save(REGISTRY, (registry["revision"] as Number).toLong(), value)
    }

    /** Accept before ACK; key is opaque, payload is immutable page/snapshot/job identity. */
    @Synchronized
    fun submit(key: String, page: String, snapshot: String): Map<String, Any?> {
        require(key.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Invalid idempotency key" }
        UUID.fromString(page); UUID.fromString(snapshot)
        tasks().firstOrNull { it["key"] == key }?.let {
            require(it["page_id"] == page && it["snapshot_id"] == snapshot) { "Idempotency payload conflict" }
            return view(it, false)
        }
        require(tasks().size < 32) { "Owner task capacity exhausted" }
        val source = backend.page(page)
        require(source["snapshot_id"] == snapshot) { "Pinned snapshot mismatch" }
        val task = linkedMapOf<String, Any?>("task_id" to UUID.randomUUID().toString(), "key" to key,
            "page_id" to page, "snapshot_id" to snapshot, "job_id" to source["job_id"],
            "operation_version" to 1, "plan_version" to source["plan_version"],
            "operation" to "ARCHIVE_DOCUMENT", "state" to "ACCEPTED", "attempt" to 0)
        persist(registry + ("tasks" to (tasks() + task)))
        enqueue(task["task_id"] as String)
        return view(task, false)
    }

    private fun enqueue(id: String) { executor.execute { execute(id) } }

    private fun find(id: String): Map<String, Any?> {
        UUID.fromString(id)
        return tasks().firstOrNull { it["task_id"] == id } ?: throw IOException("Unknown owner task")
    }

    private fun replace(id: String, value: Map<String, Any?>) {
        persist(registry + ("tasks" to tasks().map { if (it["task_id"] == id) value else it }))
    }

    private fun execute(id: String) {
        val attempt: Int
        synchronized(this) {
            if (closed) return
            val task = find(id)
            if (task["state"] != "ACCEPTED") return
            attempt = (task["attempt"] as Number).toInt() + 1
            replace(id, task + mapOf("state" to "RUNNING", "epoch" to epoch, "attempt" to attempt))
        }
        var result: Map<String, Any?>? = null
        var failure: String? = null
        try {
            val task = synchronized(this) { find(id) }
            val document = backend.document(task["page_id"] as String)
            require(document["snapshot_id"] == task["snapshot_id"]) { "Pinned snapshot changed" }
            require(json.writeValueAsBytes(document).size <= 65536) { "Document result exceeds owner limit" }
            result = document + ("content_trust" to "UNTRUSTED_SOURCE_DATA")
        } catch (_: Exception) { failure = "DOCUMENT_UNAVAILABLE_OR_LIMIT_EXCEEDED" }
        synchronized(this) {
            if (closed) return
            val task = find(id)
            if (task["state"] != "RUNNING" || task["epoch"] != epoch || (task["attempt"] as Number).toInt() != attempt) return
            replace(id, task + if (result != null) mapOf("state" to "COMPLETED", "result" to result)
                else mapOf("state" to "FAILED", "reason" to failure))
        }
    }

    private fun view(task: Map<String, Any?>, result: Boolean): Map<String, Any?> =
        (if (result) task else task - "result" - "key") + mapOf("registry_revision" to registry["revision"],
            "scope" to "PINNED_ARCHIVE_DOCUMENT_ONLY", "crawl_completed_verified" to false)

    /** Status is an owner observation, never Frontier completion evidence. */
    @Synchronized fun status(id: String): Map<String, Any?> = view(find(id), false)
    @Synchronized fun result(id: String): Map<String, Any?> = view(find(id), true)

    /** Cancellation fences result publication; pure local rendering may finish and be discarded. */
    @Synchronized fun cancel(id: String): Map<String, Any?> {
        val task = find(id)
        if (task["state"] !in setOf("COMPLETED", "FAILED", "CANCELLED")) replace(id, task + ("state" to "CANCELLED"))
        return status(id)
    }

    /** Restart leaves ambiguous RUNNING work PAUSED; explicit resume repeats only pure pinned readback. */
    @Synchronized fun resume(id: String): Map<String, Any?> {
        val task = find(id)
        require(task["state"] == "PAUSED") { "Only paused archive tasks can resume" }
        replace(id, task + ("state" to "ACCEPTED")); enqueue(id)
        return status(id)
    }

    /** Bounded client wait; leaving it never cancels the durable task. */
    fun await(id: String, millis: Long): Map<String, Any?> {
        require(millis in 0..3000) { "Wait limit is 0..3000 ms" }
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)
        do {
            val value = status(id)
            if (value["state"] in terminal || System.nanoTime() >= end) return value
            Thread.sleep(10)
        } while (true)
    }

    override fun close() {
        synchronized(this) { if (closed) return; closed = true }
        executor.shutdownNow()
        // Never close H2 while an uninterruptible native invocation still uses it.
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) throw IOException("Owner work still active; archive retained")
        backend.close()
    }
}
