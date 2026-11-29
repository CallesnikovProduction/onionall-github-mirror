package dev.onionall.brawler.research

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import dev.onionall.brawler.tor.TorPolicy
import dev.onionall.brawler.tor.TorProtocol
import dev.onionall.brawler.tor.UriReferences
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import org.apache.storm.Config

/**
 * Explicitly approved inert file transfers. Candidates retain source snapshot evidence;
 * byte manifests use the existing ResearchCatalog CAS, never HTML snapshot records.
 * A generated .bin object is linked without replacement only after a durable PUBLISHING
 * intent. Recovery verifies that exact object's size/hash; it never adopts unknown files.
 * Trusted operator-owned parents are required, as for the existing archive.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
class ControlledFiles @JvmOverloads constructor(
    archive: Path, private val backend: ArchiveTaskOwner.Backend, private val transport: Transport? = null
) : Closeable {
    interface Transport : Closeable {
        fun fetch(url: String, consume: (Int, Map<String, List<String>>, InputStream) -> Unit)
    }
    companion object {
        /** Borrows the existing runtime owner's single archive connection. */
        @JvmStatic fun borrowing(archive: Path, backend: ArchiveTaskOwner.Backend): ControlledFiles =
            ControlledFiles(archive, object : ArchiveTaskOwner.Backend by backend { override fun close() {} })
        const val REGISTRY = "6a27b771-8b71-4f34-9149-a2d6fde1702d"
        const val MAX_BYTES = 1048576L
        const val DISK_LIMIT = 64L * 1024 * 1024
        private val formats = setOf("application/pdf", "text/plain", "text/markdown", "text/csv", "application/json")
        private val json = ObjectMapper()
    }
    private val root = archive.toAbsolutePath().normalize().resolve("file-objects")
    // One archive-wide permit bounds global, per-session and per-host file I/O.
    // It is not Frontier admission or another URL scheduler.
    private val transferPermit = java.util.concurrent.Semaphore(1, true)
    private val activeTransfers = java.util.concurrent.ConcurrentHashMap<String, Transport>()
    private val lockChannel: FileChannel
    private val executionLock: FileLock
    private var registry: Map<String, Any?>

    init {
        safe(root.parent)
        lockChannel = FileChannel.open(root.parent.resolve("controlled-files.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
        try {
            executionLock = lockChannel.tryLock() ?: throw IOException("File lifecycle already active")
        } catch (failure: Exception) {
            lockChannel.close(); backend.close(); throw failure
        }
        try {
            registry = if (backend.exists(REGISTRY)) backend.load(REGISTRY) else backend.create(
                mapOf("schema_version" to 1, "session_id" to REGISTRY, "kind" to "controlled-files-v1", "files" to emptyList<Any>()))
            require(registry["kind"] == "controlled-files-v1")
            recover()
        } catch (failure: Exception) {
            executionLock.close(); lockChannel.close(); backend.close(); throw failure
        }
    }

    private fun safe(path: Path) {
        var current: Path? = path
        while (current != null) {
            require(!Files.isSymbolicLink(current)) { "File storage symlink rejected" }
            current = current.parent
        }
    }
    @Suppress("UNCHECKED_CAST")
    private fun entries(): List<Map<String, Any?>> = registry["files"] as List<Map<String, Any?>>
    @Synchronized private fun refresh() { registry = backend.load(REGISTRY) }
    @Synchronized private fun replace(id: String, value: Map<String, Any?>): Map<String, Any?> {
        refresh()
        registry = backend.save(REGISTRY, (registry["revision"] as Number).toLong(), registry +
            ("files" to entries().map { if (it["file_id"] == id) value else it }))
        return value
    }
    private fun find(id: String): Map<String, Any?> {
        require(id.matches(Regex("[a-f0-9]{64}"))) { "Invalid file ID" }
        refresh()
        return entries().firstOrNull { it["file_id"] == id } ?: throw IOException("Unknown file candidate")
    }
    private fun canonical(url: String): String {
        require(url.length in 1..2048)
        val host = URI(url).host ?: throw IOException("Missing file host")
        return TorPolicy(mapOf("tor.mode" to "ONLY", "tor.socks.host" to "127.0.0.1", "tor.socks.port" to 9050,
            "tor.allowed.hosts" to listOf(host))).normalize(url)
    }
    @Synchronized private fun transition(id: String, allowed: Set<String>, changes: Map<String, Any?>): Map<String, Any?> {
        val current = find(id)
        check(current["state"] in allowed) { "FILE_CANCELLED" }
        return replace(id, current + changes)
    }
    private fun envelope(value: Map<String, Any?>): Map<String, Any?> = mapOf("schema_version" to 1, "file" to value)

    /** Inspect verified archived anchors; discovery never instantiates a transport. */
    @Synchronized fun discover(page: String): Map<String, Any?> {
        val source = backend.page(page)
        val found = ResearchFiles.extract(source["job_id"] as String, listOf(source), { backend.page(it) }, root.parent)
        refresh()
        val prior = entries().associateBy { it["file_id"] }
        val additions = found.filter { it["file_id"] !in prior }.map { it + mapOf("state" to "DISCOVERED", "policy" to "DISCOVER_ONLY", "requests" to 0) }
        require(entries().size + additions.size <= 200) { "File candidate capacity exhausted" }
        registry = backend.save(REGISTRY, (registry["revision"] as Number).toLong(), registry + ("files" to (entries() + additions)))
        return list()
    }
    @JvmOverloads @Synchronized fun list(cursor: Int = 0, limit: Int = 50): Map<String, Any?> {
        require(cursor >= 0 && limit in 1..50)
        refresh()
        val rows = entries().drop(cursor).take(limit)
        return mapOf("schema_version" to 1, "policy" to "DISCOVER_ONLY", "files" to rows,
            "total" to entries().size, "cursor" to cursor, "next_cursor" to (cursor + rows.size).takeIf { it < entries().size })
    }
    fun inspect(id: String): Map<String, Any?> = envelope(find(id))

    /** This method is called only by an explicit operator command, never from source content. */
    @Synchronized fun approve(id: String, mime: String, maximum: Long, diskBudget: Long, requests: Int): Map<String, Any?> {
        val entry = find(id)
        require(entry["state"] in setOf("DISCOVERED", "APPROVED")) { "Candidate is not approvable" }
        require(entry["status"] == "CANDIDATE") { "Candidate outside source origin" }
        require(mime in formats && maximum in 1..MAX_BYTES && diskBudget in maximum..DISK_LIMIT && requests in 1..4)
        val canonical = canonical(entry["target_url"] as String)
        val origin = URI(canonical).let { "${it.scheme}://${it.host}" }
        val approval = mapOf("url" to canonical, "origin" to origin, "mime" to mime,
            "max_bytes" to maximum, "disk_budget" to diskBudget, "request_budget" to requests)
        if (entry["state"] == "APPROVED") {
            val previous = entry["approval"] as Map<*, *>
            require(previous.keys == approval.keys && approval.all { (key, value) ->
                val old = previous[key]
                if (old is Number && value is Number) old.toLong() == value.toLong() else old == value
            }) { "Approval payload conflict" }
            return envelope(entry)
        }
        val reserved = entries().filter { it["file_id"] != id && it["approval"] is Map<*, *> }.sumOf {
            ((it["approval"] as Map<*, *>)["max_bytes"] as Number).toLong()
        }
        require(reserved + maximum <= diskBudget) { "Disk reservation budget exceeded" }
        return envelope(replace(id, entry + mapOf("state" to "APPROVED", "approval" to approval)))
    }

    fun cancel(id: String): Map<String, Any?> {
        val cancelled = synchronized(this) {
            val entry = find(id)
            require(entry["state"] !in setOf("COMPLETED", "PUBLISHING")) { "Publication already committed; file is immutable" }
            envelope(replace(id, entry + mapOf("state" to "CANCELLED", "reason" to "OPERATOR_CANCELLED")))
        }
        // Cancel native I/O outside the catalog/state monitor. Only this exact
        // transfer owns this transport; cancelling a queued file cannot close another.
        activeTransfers[id]?.close()
        return cancelled
    }

    /** Owner shutdown aborts owned calls without fabricating completed/cancelled journal states. */
    fun abortActive() { activeTransfers.values.forEach { it.close() } }

    /** Streams at most the approved size. Calls are serialized by the archive owner/catalog. */
    fun download(id: String, runtime: Path?): Map<String, Any?> {
        require(find(id)["state"] in setOf("APPROVED", "FAILED", "COMPLETED")) { "Separate file approval required or file transfer already active" }
        val acquired = try { transferPermit.tryAcquire(10, java.util.concurrent.TimeUnit.SECONDS) }
        catch (interrupted: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("FILE_CANCELLED", interrupted) }
        if (!acquired) throw IOException("File transfer permit deadline exceeded")
        try { return transfer(id, runtime) } finally { transferPermit.release() }
    }

    private fun transfer(id: String, runtime: Path?): Map<String, Any?> {
        var entry = find(id)
        if (entry["state"] == "COMPLETED") { verify(entry); return envelope(entry) }
        require(entry["state"] in setOf("APPROVED", "FAILED")) { "Separate file approval required" }
        val approval = entry["approval"] as Map<*, *>
        safe(root); Files.createDirectories(root); safe(root)
        require(usedBytes() + (approval["max_bytes"] as Number).toLong() <= (approval["disk_budget"] as Number).toLong()) { "Disk budget exceeded" }
        val temporary = root.resolve("partial-${UUID.randomUUID()}.part")
        val objectName = "${UUID.randomUUID()}.bin"
        entry = transition(id, setOf("APPROVED", "FAILED"), mapOf("state" to "DOWNLOADING", "partial" to temporary.fileName.toString(), "object" to objectName))
        var active: Transport? = null
        try {
            val sender = transport ?: TorFileTransport(requireNotNull(runtime) { "Runtime descriptor required" }, approval["origin"] as String)
            active = sender
            activeTransfers[id] = sender
            FileChannel.open(temporary, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { output ->
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                var target = approval["url"] as String
                var complete = false
                while (!complete) {
                    require(canonical(target) == target)
                    require(URI(target).let { "${it.scheme}://${it.host}" } == approval["origin"]) { "Redirect outside approved scope" }
                    entry = find(id)
                    check(entry["state"] == "DOWNLOADING" && !Thread.currentThread().isInterrupted) { "FILE_CANCELLED" }
                    val requests = (entry["requests"] as Number).toInt()
                    require(requests < (approval["request_budget"] as Number).toInt()) { "File request budget exhausted" }
                    entry = transition(id, setOf("DOWNLOADING"), mapOf("requests" to requests + 1))
                    sender.fetch(target) { status, headers, input ->
                        if (status in 300..399 && status != 304) {
                            val location = headers["location"]?.singleOrNull() ?: throw IOException("Invalid redirect")
                            target = canonical(UriReferences.resolve(target, location).toString())
                            require(URI(target).let { "${it.scheme}://${it.host}" } == approval["origin"]) { "Redirect outside approved scope" }
                        } else {
                            require(status == 200) { "File HTTP status rejected" }
                            val mime = headers["content-type"]?.singleOrNull()?.substringBefore(';')?.trim()?.lowercase()
                            require(mime == approval["mime"]) { "FILE_MIME_MISMATCH" }
                            require(headers["content-encoding"]?.let { it.size == 1 && it.single().equals("identity", true) } != false) { "Encoded file rejected" }
                            val declared = headers["content-length"]?.let { values ->
                                require(values.size == 1)
                                values.single().toLongOrNull()?.takeIf { it >= 0 } ?: throw IOException("Invalid content length")
                            }
                            val cap = (approval["max_bytes"] as Number).toLong()
                            require(declared == null || declared <= cap) { "FILE_SIZE_LIMIT" }
                            val prefix = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                check(!Thread.currentThread().isInterrupted && find(id)["state"] == "DOWNLOADING") { "FILE_CANCELLED" }
                                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), cap - size + 1).toInt())
                                if (count < 0) break
                                size += count
                                require(size <= cap) { "FILE_SIZE_LIMIT" }
                                if (prefix.size() < 512) prefix.write(buffer, 0, minOf(count, 512 - prefix.size()))
                                digest.update(buffer, 0, count)
                                val bytes = ByteBuffer.wrap(buffer, 0, count)
                                while (bytes.hasRemaining()) output.write(bytes)
                            }
                            require(declared == null || declared == size) { "File length mismatch" }
                            val sample = prefix.toByteArray()
                            if (mime == "application/pdf") require(sample.size >= 5 && sample.copyOfRange(0, 5).contentEquals("%PDF-".toByteArray())) { "FILE_SIGNATURE_MISMATCH" }
                            else require(sample.none { it == 0.toByte() } && !sample.toString(Charsets.UTF_8).trimStart().startsWith("<", true)) { "FILE_SIGNATURE_MISMATCH" }
                            complete = true
                        }
                    }
                }
                output.force(true)
                validateFormat(temporary, approval["mime"] as String)
                check(find(id)["state"] == "DOWNLOADING") { "FILE_CANCELLED" }
                val hash = HexFormat.of().formatHex(digest.digest())
                refresh()
                val previous = entries().firstOrNull { it["state"] == "COMPLETED" && it["sha256"] == hash && (it["size"] as Number).toLong() == size }
                val objectChoice = previous?.let { verify(it); it["object"] as String } ?: objectName
                entry = transition(id, setOf("DOWNLOADING"), mapOf("state" to "PUBLISHING", "sha256" to hash,
                    "size" to size, "object" to objectChoice, "content_type" to approval["mime"],
                    "content_length" to size, "content_metadata_verified" to true,
                    "file_source_kind" to "APPROVED_STREAM_DOWNLOAD"))
            }
            safe(root)
            // Only an already verified committed manifest may share its object.
            // A random colliding pathname is never adopted or overwritten.
            if (entry["object"] == objectName) Files.createLink(root.resolve(objectName), temporary)
            verify(entry)
            entry = transition(id, setOf("PUBLISHING"), mapOf("state" to "COMPLETED", "downloaded" to true))
            Files.delete(temporary) // Only our known exclusive temporary link, after durable completion.
            return envelope(entry)
        } catch (failure: Exception) {
            synchronized(this) {
                // Cancellation and failure publication share one state read/commit
                // boundary; a stale failed callback cannot resurrect a cancelled file.
                val current = find(id)
                if (current["state"] !in setOf("PUBLISHING", "COMPLETED", "CANCELLED")) {
                    replace(id, current + mapOf("state" to "FAILED", "reason" to when (failure.message) {
                        "FILE_CANCELLED", "FILE_MIME_MISMATCH", "FILE_SIGNATURE_MISMATCH", "FILE_SIZE_LIMIT" -> failure.message
                        else -> "FILE_TRANSFER_REJECTED"
                    }))
                }
            }
            throw failure
        } finally { if (active != null) activeTransfers.remove(id, active); if (transport == null) active?.close() }
    }
    private fun usedBytes(): Long {
        if (!Files.exists(root, NOFOLLOW_LINKS)) return 0
        safe(root)
        Files.newDirectoryStream(root).use { files ->
            var size = 0L; var count = 0
            for (file in files) {
                require(++count <= 1000 && Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Unrecognized file storage entry" }
                size = Math.addExact(size, Files.size(file))
            }
            return size
        }
    }
    private fun validateFormat(path: Path, mime: String) {
        if (mime == "application/pdf") return // Signature was checked without executing/parsing PDF objects.
        val bytes = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes((MAX_BYTES + 1).toInt()) }
        require(bytes.size <= MAX_BYTES) { "FILE_SIZE_LIMIT" }
        val text = try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: java.nio.charset.CharacterCodingException) { throw IOException("FILE_SIGNATURE_MISMATCH") }
        require(text.none { it.isISOControl() && it !in "\t\r\n" } &&
            !text.startsWith("MZ") && !text.startsWith("#!") && !text.startsWith("PK\u0003\u0004") &&
            !text.startsWith("\u007fELF") && !text.startsWith("%PDF-")) { "FILE_SIGNATURE_MISMATCH" }
        if (mime == "application/json") {
            val parser = ObjectMapper().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            require(runCatching { parser.readTree(text) }.getOrNull()?.let { it.isObject || it.isArray } == true) { "FILE_SIGNATURE_MISMATCH" }
        }
    }
    private fun objectPath(entry: Map<String, Any?>): Path {
        val name = entry["object"] as? String ?: throw IOException("Missing file object")
        require(name.matches(Regex("[a-f0-9-]{36}\\.bin")))
        safe(root)
        return root.resolve(name)
    }
    private fun verify(entry: Map<String, Any?>): ByteArray {
        val path = objectPath(entry)
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == (entry["size"] as Number).toLong()) { "File integrity mismatch" }
        val bytes = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes((MAX_BYTES + 1).toInt()) }
        require(bytes.size.toLong() == (entry["size"] as Number).toLong() && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) == entry["sha256"]) { "File integrity mismatch" }
        return bytes
    }
    /** Readback verifies bytes, never invokes a transport or opens/executes a document. */
    fun read(id: String): Map<String, Any?> {
        val entry = find(id)
        require(entry["state"] == "COMPLETED") { "File is incomplete" }
        val bytes = verify(entry)
        return envelope(entry) + mapOf("verified_bytes" to bytes.size, "offline_readback" to true)
    }
    private fun recover() {
        for (entry in entries().toList()) when (entry["state"]) {
            "DOWNLOADING" -> replace(entry["file_id"] as String, entry + mapOf("state" to "FAILED", "reason" to "INTERRUPTED_PARTIAL_RETAINED"))
            "PUBLISHING" -> {
                val valid = runCatching { verify(entry) }.isSuccess
                replace(entry["file_id"] as String, entry + mapOf("state" to if (valid) "COMPLETED" else "FAILED",
                    "downloaded" to valid, "reason" to if (valid) "RECOVERED_PUBLISHED_OBJECT" else "PUBLICATION_UNCONFIRMED"))
            }
        }
    }
    override fun close() { try { backend.close() } finally { executionLock.close(); lockChannel.close() } }

    private class TorFileTransport(runtime: Path, origin: String) : Transport {
        private val protocol = TorProtocol()
        init {
            require(Files.isRegularFile(runtime, NOFOLLOW_LINKS) && Files.size(runtime) <= 32768)
            val data = Files.newInputStream(runtime, READ, NOFOLLOW_LINKS).use { json.readValue(it, object : TypeReference<Map<String, Any?>>() {}) }
            val port = data["socks_port"] as Number
            require(port.toDouble() == port.toInt().toDouble() && port.toInt() in 1..65535)
            val config = Config()
            config.putAll(mapOf("tor.mode" to "ONLY", "tor.socks.host" to data["socks_host"], "tor.socks.port" to port.toInt(),
                "tor.allowed.hosts" to listOf(URI(origin).host), "protocol.md.prefix" to "protocol.", "http.agent.name" to "OnionallFiles",
                "http.timeout" to 10000, "http.content.limit" to MAX_BYTES.toInt(), "http.allow.redirects" to false, "http.trust.everything" to false))
            protocol.configure(config)
        }
        override fun fetch(url: String, consume: (Int, Map<String, List<String>>, InputStream) -> Unit) { protocol.stream(url, consume) }
        override fun close() { protocol.cleanup() }
    }
}
