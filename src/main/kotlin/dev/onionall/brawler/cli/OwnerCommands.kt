package dev.onionall.brawler.cli

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import dev.onionall.brawler.research.ArchiveTaskOwner
import dev.onionall.brawler.research.ControlledFiles
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.function.Consumer
import java.util.function.Supplier
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.ParentCommand
import picocli.CommandLine.ScopeType

/**
 * Authenticated loopback control of one offline archive owner. Length-prefixed JSON,
 * bounded frames/timeouts, no path/command/runtime fields from clients or sources.
 * Optional operator-scoped file transport serves only separately persisted approvals;
 * it borrows the same H2 owner and bounded executor. It grants no crawl admission.
 * Foreground serve is explicitly managed separately; clients never own its lifetime.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
@Command(name = "owner", mixinStandardHelpOptions = true,
    description = ["Single owner for bounded archive tasks and separately approved files; no crawler execution."],
    subcommands = [OwnerCommands.Serve::class, OwnerCommands.Submit::class, OwnerCommands.Status::class,
        OwnerCommands.Result::class, OwnerCommands.Cancel::class, OwnerCommands.Wait::class,
        OwnerCommands.Resume::class, OwnerCommands.Stop::class, OwnerCommands.FileSubmit::class, OwnerCommands.Metrics::class])
class OwnerCommands @JvmOverloads constructor(private val factory: Supplier<ArchiveTaskOwner.Backend>,
    private val output: Consumer<Map<String, Any?>>, private val fileFactory: java.util.function.Function<ArchiveTaskOwner.Backend, ControlledFiles>? = null) {
    @Option(names = ["--port"], required = true, scope = ScopeType.INHERIT) var port = 0
    @Option(names = ["--token-file"], required = true, scope = ScopeType.INHERIT) lateinit var tokenFile: Path

    companion object {
        // 256 KiB raw manifest in base64 plus <=200 pinned bindings. Old task APIs
        // retain their own field/length validation; this is a bounded framing limit.
        private const val REQUEST_LIMIT = 384 * 1024
        private const val RESPONSE_LIMIT = 131072
        private val json = ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        private val type = object : TypeReference<Map<String, Any?>>() {}

        private fun read(socket: Socket, limit: Int, millis: Long): Map<String, Any?> {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis)
            val input = socket.getInputStream()
            fun exact(size: Int): ByteArray {
                val bytes = ByteArray(size)
                var offset = 0
                while (offset < size) {
                    val remaining = deadline - System.nanoTime()
                    require(remaining > 0) { "Owner frame deadline exceeded" }
                    socket.soTimeout = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1).toInt()
                    val count = input.read(bytes, offset, size - offset)
                    require(count > 0) { "Incomplete owner frame" }
                    offset += count
                }
                return bytes
            }
            val size = ByteBuffer.wrap(exact(4)).int
            require(size in 1..limit) { "Invalid owner frame size" }
            return json.readValue(exact(size), type)
        }
        private fun write(output: DataOutputStream, value: Map<String, Any?>, limit: Int) {
            val bytes = json.writeValueAsBytes(value)
            require(bytes.size <= limit) { "Owner response limit exceeded" }
            output.writeInt(bytes.size); output.write(bytes); output.flush()
        }
    }

    private fun secret(): String {
        val path = tokenFile.toAbsolutePath().normalize()
        try {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 64..66)
            val posix = Files.getFileAttributeView(path, java.nio.file.attribute.PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
            if (posix != null) {
                require(posix.readAttributes().permissions().none { it.name.startsWith("GROUP_") || it.name.startsWith("OTHERS_") })
            }
            val token = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(67) }.toString(Charsets.US_ASCII).trim()
            require(token.matches(Regex("[a-f0-9]{64}")))
            return token
        } catch (_: Exception) { throw IllegalArgumentException("Owner capability unavailable") }
    }

    internal fun request(op: String, fields: Map<String, Any?> = emptyMap()): Int {
        require(port in 1..65535) { "Require owner port 1..65535" }
        val capability = secret()
        val reply = Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2000)
            socket.soTimeout = 5000
            write(DataOutputStream(socket.getOutputStream()), fields + mapOf("op" to op, "auth" to capability), REQUEST_LIMIT)
            read(socket, RESPONSE_LIMIT, 5000)
        }
        output.accept(reply)
        return if (reply["ok"] == true) 0 else 6
    }

    @Command(name = "serve", mixinStandardHelpOptions = true)
    class Serve : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        @Option(names = ["--lifetime-seconds"], defaultValue = "3600") var lifetime = 3600L
        @Option(names = ["--workers"], defaultValue = "2", description = ["Bounded archive executor threads, 1..4; not crawler processes."]) var workers = 2
        @Option(names = ["--file-runtime"], description = ["Operator-scoped SOCKS runtime for separately approved files."]) var fileRuntime: Path? = null

        override fun call(): Int {
            require(owner.port in 0..65535 && lifetime in 1..86400 && workers in 1..4) { "Invalid owner lifetime/port/workers" }
            val capability = owner.secret()
            ServerSocket().use { listener ->
                listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), owner.port), 16)
                listener.soTimeout = 250
                val backend = owner.factory.get()
                var files: ControlledFiles? = null
                val service = try {
                    if (fileRuntime != null) files = requireNotNull(owner.fileFactory) { "File backend unavailable" }.apply(backend)
                    ArchiveTaskOwner(backend, workers, files, fileRuntime)
                } catch (e: Exception) { files?.close(); backend.close(); throw e }
                service.use {
                    owner.output.accept(mapOf("owner_ready" to true, "port" to listener.localPort,
                        "scope" to if (files == null) "PINNED_ARCHIVE_DOCUMENT_ONLY" else "OFFLINE_ARCHIVE_AND_PREAPPROVED_FILES"))
                    val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(lifetime)
                    var stop = false
                    while (!stop && System.nanoTime() < until && !Thread.currentThread().isInterrupted) {
                        val socket = try { listener.accept() } catch (_: java.net.SocketTimeoutException) { continue }
                        socket.use {
                            it.soTimeout = 3000
                            try {
                                val request = read(it, REQUEST_LIMIT, 3000)
                                require(MessageDigest.isEqual(capability.toByteArray(), (request["auth"] as? String ?: "").toByteArray()))
                                val op = request["op"] as? String ?: error("Missing operation")
                                val fields = when (op) {
                                    "file_submit" -> setOf("key", "file_id")
                                    "metrics" -> emptySet()
                                    "batch_submit" -> setOf("key", "manifest", "bindings")
                                    "batch_status", "batch_result", "batch_export" -> setOf("batch_id", "cursor", "limit")
                                    "batch_cancel" -> setOf("batch_id", "objective_id")
                                    "batch_resume" -> setOf("batch_id")
                                    "batch_wait" -> setOf("batch_id", "millis")
                                    "submit" -> setOf("key", "page_id", "snapshot_id")
                                    "status", "result", "cancel", "resume" -> setOf("task_id")
                                    "wait" -> setOf("task_id", "millis")
                                    "stop" -> emptySet()
                                    else -> error("Unknown operation")
                                }
                                require(request.keys == fields + setOf("op", "auth"))
                                fun text(key: String) = request[key] as? String ?: error("Invalid value")
                                val result = when (op) {
                                    "file_submit" -> service.submitFile(text("key"), text("file_id"))
                                    "metrics" -> service.metrics()
                                    "batch_submit" -> {
                                        val manifest = java.util.Base64.getDecoder().decode(text("manifest"))
                                        require(manifest.size <= dev.onionall.brawler.research.ResearchBatchValidation.MAX_BYTES)
                                        val rows = request["bindings"] as? List<*> ?: error("Invalid bindings")
                                        require(rows.size in 1..200 && rows.all { it is Map<*, *> })
                                        @Suppress("UNCHECKED_CAST")
                                        service.batches.submit(text("key"), manifest, rows as List<Map<String, Any?>>)
                                    }
                                    "batch_status", "batch_result", "batch_export" -> {
                                        require(request["cursor"] is Int && request["limit"] is Int)
                                        if (op == "batch_status") service.batches.status(text("batch_id"), request["cursor"] as Int, request["limit"] as Int)
                                        else service.batches.result(text("batch_id"), request["cursor"] as Int, request["limit"] as Int)
                                    }
                                    "batch_cancel" -> {
                                        require(request["objective_id"] == null || request["objective_id"] is String)
                                        service.batches.cancel(text("batch_id"), request["objective_id"] as String?)
                                    }
                                    "batch_resume" -> service.batches.resume(text("batch_id"))
                                    "batch_wait" -> {
                                        require(request["millis"] is Int || request["millis"] is Long)
                                        service.batches.await(text("batch_id"), (request["millis"] as Number).toLong())
                                    }
                                    "submit" -> service.submit(text("key"), text("page_id"), text("snapshot_id"))
                                    "status" -> service.status(text("task_id"))
                                    "result" -> service.result(text("task_id"))
                                    "cancel" -> service.cancel(text("task_id"))
                                    "resume" -> service.resume(text("task_id"))
                                    "wait" -> {
                                        require(request["millis"] is Int || request["millis"] is Long)
                                        service.await(text("task_id"), (request["millis"] as Number).toLong())
                                    }
                                    else -> { stop = true; mapOf("stop_requested" to true) }
                                }
                                write(DataOutputStream(it.getOutputStream()), mapOf("ok" to true, "value" to result), RESPONSE_LIMIT)
                            } catch (_: Exception) {
                                // SQL errors, source text, capability and paths never enter control errors.
                                try { write(DataOutputStream(it.getOutputStream()), mapOf("ok" to false, "error" to "OWNER_REQUEST_REJECTED"), RESPONSE_LIMIT) }
                                catch (_: Exception) { /* Disconnected client does not revoke persisted acceptance. */ }
                            }
                        }
                    }
                }
            }
            return 0
        }
    }

    @Command(name = "submit", mixinStandardHelpOptions = true)
    class Submit : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        @Option(names = ["--key"], required = true) lateinit var key: String
        @Option(names = ["--page"], required = true) lateinit var page: String
        @Option(names = ["--snapshot"], required = true) lateinit var snapshot: String
        override fun call() = owner.request("submit", mapOf("key" to key, "page_id" to page, "snapshot_id" to snapshot))
    }
    @Command(name = "file-submit", mixinStandardHelpOptions = true)
    class FileSubmit : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        @Option(names = ["--key"], required = true) lateinit var key: String
        @Option(names = ["--file"], required = true) lateinit var file: String
        override fun call() = owner.request("file_submit", mapOf("key" to key, "file_id" to file))
    }
    @Command(name = "metrics", mixinStandardHelpOptions = true)
    class Metrics : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        override fun call() = owner.request("metrics")
    }
    /** Task controls cannot carry executable names, archive paths, epochs or arbitrary PIDs. */
    abstract class TaskControl(private val operation: String) : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        @Option(names = ["--task"], required = true) lateinit var task: String
        override fun call() = owner.request(operation, mapOf("task_id" to task))
    }
    @Command(name = "status", mixinStandardHelpOptions = true) class Status : TaskControl("status")
    @Command(name = "result", mixinStandardHelpOptions = true) class Result : TaskControl("result")
    @Command(name = "cancel", mixinStandardHelpOptions = true) class Cancel : TaskControl("cancel")
    @Command(name = "resume", mixinStandardHelpOptions = true) class Resume : TaskControl("resume")
    @Command(name = "wait", mixinStandardHelpOptions = true)
    class Wait : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        @Option(names = ["--task"], required = true) lateinit var task: String
        @Option(names = ["--millis"], defaultValue = "3000") var millis = 3000L
        override fun call() = owner.request("wait", mapOf("task_id" to task, "millis" to millis))
    }
    @Command(name = "stop", mixinStandardHelpOptions = true)
    class Stop : Callable<Int> {
        @ParentCommand lateinit var owner: OwnerCommands
        override fun call() = owner.request("stop")
    }
}
