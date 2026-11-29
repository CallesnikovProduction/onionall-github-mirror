package dev.onionall.brawler.research

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Один владелец bounded-задач над pinned архивными документами и отдельно
 * одобренными файлами. Файловый transport включается только настройкой оператора.
 * Acceptance и результат коммитятся существующим ResearchCatalog CAS. Это не URL scheduler:
 * crawl/admission и callbacks Storm сюда пока не подключены. Один executor имеет
 * 1..4 потока и очередь 32; отказ dispatch сохраняет PAUSED с принятым ID.
 * Backend живёт до завершения owned workers при close owner.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
class ArchiveTaskOwner @JvmOverloads constructor(private val backend: Backend,
    private val workerCount: Int = 2, private val files: ControlledFiles? = null,
    private val fileRuntime: java.nio.file.Path? = null) : Closeable {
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
    private val executor = run {
        require(workerCount in 1..4) { "Owner worker bound is 1..4" }
        ThreadPoolExecutor(workerCount, workerCount, 0, TimeUnit.SECONDS, ArrayBlockingQueue(32),
            Thread.ofPlatform().name("onionall-owner-worker-", 0L).factory())
    }
    private val enqueueTimes = mutableMapOf<String, Long>()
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
            "operation" to "ARCHIVE_DOCUMENT", "state" to "ACCEPTED", "attempt" to 0,
            "accepted_at" to java.time.Instant.now().toString())
        persist(registry + ("tasks" to (tasks() + task)))
        enqueue(task["task_id"] as String)
        return view(find(task["task_id"] as String), false)
    }

    @Synchronized private fun enqueue(id: String) {
        enqueueTimes[id] = System.nanoTime()
        try { executor.execute { execute(id) } }
        catch (_: java.util.concurrent.RejectedExecutionException) {
            enqueueTimes.remove(id)
            val task = find(id)
            if (task["state"] == "ACCEPTED") replace(id, task + mapOf("state" to "PAUSED", "reason" to "EXECUTOR_UNAVAILABLE"))
        }
    }

    /** Explicit file approval is immutable input, never inferred from task/source text. */
    @Synchronized fun submitFile(key: String, file: String): Map<String, Any?> {
        require(files != null && fileRuntime != null) { "Owner file runtime is not configured" }
        require(key.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        tasks().firstOrNull { it["key"] == key }?.let {
            require(it["operation"] == "APPROVED_FILE_DOWNLOAD" && it["file_id"] == file) { "Idempotency payload conflict" }
            return view(it, false)
        }
        require(tasks().size < 32) { "Owner task capacity exhausted" }
        val value = files.inspect(file)["file"] as Map<*, *>
        require(value["state"] in setOf("APPROVED", "FAILED", "COMPLETED") && value["approval"] is Map<*, *>) { "Explicit file approval required" }
        val task = mapOf("task_id" to UUID.randomUUID().toString(), "key" to key, "file_id" to file,
            "operation" to "APPROVED_FILE_DOWNLOAD", "operation_version" to 1, "state" to "ACCEPTED", "attempt" to 0,
            "accepted_at" to java.time.Instant.now().toString(), "approval_sha256" to approvalHash(value["approval"]))
        persist(registry + ("tasks" to tasks() + task))
        enqueue(task["task_id"] as String)
        return view(find(task["task_id"] as String), false)
    }

    private fun approvalHash(value: Any?): String = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(value)))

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
            if (task["state"] != "ACCEPTED") { enqueueTimes.remove(id); return }
            attempt = (task["attempt"] as Number).toInt() + 1
            replace(id, task + mapOf("state" to "RUNNING", "epoch" to epoch, "attempt" to attempt,
                "started_at" to java.time.Instant.now().toString(),
                "queue_wait_nanos" to enqueueTimes.remove(id)?.let { System.nanoTime() - it }))
        }
        var result: Map<String, Any?>? = null
        var failure: String? = null
        try {
            val task = synchronized(this) { find(id) }
            val document = if (task["operation"] == "APPROVED_FILE_DOWNLOAD") {
                val service = requireNotNull(files)
                require(approvalHash((service.inspect(task["file_id"] as String)["file"] as Map<*, *>)["approval"]) == task["approval_sha256"]) { "File approval changed" }
                service.download(task["file_id"] as String, fileRuntime)
            } else backend.document(task["page_id"] as String).also {
                require(it["snapshot_id"] == task["snapshot_id"]) { "Pinned snapshot changed" }
            }
            require(json.writeValueAsBytes(document).size <= 65536) { "Document result exceeds owner limit" }
            result = document + ("content_trust" to "UNTRUSTED_SOURCE_DATA")
        } catch (_: Exception) { failure = "DOCUMENT_UNAVAILABLE_OR_LIMIT_EXCEEDED" }
        synchronized(this) {
            if (closed) return
            val task = find(id)
            if (task["state"] != "RUNNING" || task["epoch"] != epoch || (task["attempt"] as Number).toInt() != attempt) return
            replace(id, task + (if (result != null) mapOf("state" to "COMPLETED", "result" to result)
                else mapOf("state" to "FAILED", "reason" to failure)) + ("finished_at" to java.time.Instant.now().toString()))
        }
    }

    private fun view(task: Map<String, Any?>, result: Boolean): Map<String, Any?> =
        (if (result) task else task - "result" - "key") + mapOf("registry_revision" to registry["revision"],
            "scope" to (if (task["operation"] == "APPROVED_FILE_DOWNLOAD") "EXPLICIT_PREAPPROVED_FILE_ONLY" else "PINNED_ARCHIVE_DOCUMENT_ONLY"), "crawl_completed_verified" to false)

    /** Status is an owner observation, never Frontier completion evidence. */
    @Synchronized fun status(id: String): Map<String, Any?> = view(find(id), false)
    @Synchronized fun result(id: String): Map<String, Any?> = view(find(id), true)

    /** Cancellation fences result publication; pure local rendering may finish and be discarded. */
    fun cancel(id: String): Map<String, Any?> {
        val task = synchronized(this) { find(id) }
        var fileCancelled = false
        if (task["state"] !in setOf("COMPLETED", "FAILED", "CANCELLED") && task["operation"] == "APPROVED_FILE_DOWNLOAD") {
            requireNotNull(files).cancel(task["file_id"] as String)
            fileCancelled = true
        }
        return synchronized(this) {
            val current = find(id)
            // Aborting I/O can wake a failed callback before this task commit.
            // A confirmed file cancellation wins that race; a published result never does.
            if (current["state"] != "COMPLETED" && (fileCancelled || current["state"] !in setOf("FAILED", "CANCELLED")))
                replace(id, current - "reason" - "result" + ("state" to "CANCELLED"))
            status(id)
        }
    }

    /** Runtime observations, not Frontier counters or proof of CPU-parallel H2 execution. */
    @Synchronized fun metrics(): Map<String, Any?> {
        val memory = java.lang.management.ManagementFactory.getMemoryMXBean().heapMemoryUsage
        val gc = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
        val os = java.lang.management.ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
        return mapOf("schema_version" to 1, "scope" to "OFFLINE_ARCHIVE_WITH_PREAPPROVED_FILES",
            "owner_pid" to ProcessHandle.current().pid(), "configured_workers" to workerCount,
            "executor_threads" to executor.poolSize, "active_workers" to executor.activeCount, "queued_work" to executor.queue.size,
            "task_counts" to tasks().groupingBy { it["state"].toString() }.eachCount(), "physical_crawler_workers" to 0,
            "heap_used_bytes" to memory.used, "heap_max_bytes" to memory.max, "cpu_nanos" to os?.processCpuTime,
            "gc_count" to gc.sumOf { it.collectionCount.coerceAtLeast(0) }, "gc_millis" to gc.sumOf { it.collectionTime.coerceAtLeast(0) },
            "live_threads" to java.lang.management.ManagementFactory.getThreadMXBean().threadCount)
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
        files?.abortActive()
        executor.shutdownNow()
        // Never close H2 while an uninterruptible native invocation still uses it.
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) throw IOException("Owner work still active; archive retained")
        files?.close()
        backend.close()
    }
}
