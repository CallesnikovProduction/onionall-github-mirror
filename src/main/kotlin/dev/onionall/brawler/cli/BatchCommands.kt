package dev.onionall.brawler.cli

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import dev.onionall.brawler.research.ArchiveTaskOwner
import dev.onionall.brawler.research.ResearchBatchValidation
import dev.onionall.brawler.research.ResearchExporter
import dev.onionall.brawler.research.ResearchWorkflow
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.Base64
import java.util.concurrent.Callable
import java.util.function.Consumer
import java.util.function.Supplier
import picocli.CommandLine.*

/** Thin authenticated clients of the existing owner; no local database or crawler is opened.
 * The explicit bindings name already archived, approved snapshots. Submission grants no network access.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
object BatchCommands {
    private val json = ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    abstract class Control(private val operation: String) : Callable<Int> {
        @ParentCommand lateinit var parent: ResearchCommands.Batch
        @Option(names = ["--port"], required = true) var port = 0
        @Option(names = ["--token-file"], required = true) lateinit var token: Path
        protected abstract fun payload(): Map<String, Any?>
        protected open fun accept(value: Map<String, Any?>) { parent.parent.localBackend().print(value) }
        override fun call(): Int {
            val client = OwnerCommands(Supplier<ArchiveTaskOwner.Backend> { error("Client cannot open an archive") }, Consumer { accept(it) })
            client.port = port; client.tokenFile = token
            return client.request(operation, payload())
        }
    }
    private fun bytes(path: Path, limit: Int): ByteArray {
        require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Require regular input" }
        val value = Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
        require(value.size <= limit) { "Input exceeds bounded limit" }
        return value
    }
    @Command(name = "submit", mixinStandardHelpOptions = true,
        description = ["Persist an OFFLINE_ARCHIVE_BATCH through the existing owner; bindings grant no source approval."])
    class Submit : Control("batch_submit") {
        @Parameters(index = "0") lateinit var manifest: Path
        @Option(names = ["--bindings"], required = true) lateinit var bindings: Path
        @Option(names = ["--key"], required = true) lateinit var key: String
        override fun payload(): Map<String, Any?> {
            val source = bytes(manifest, ResearchBatchValidation.MAX_BYTES)
            require(ResearchBatchValidation.validate(source)["valid"] == true) { "Invalid batch manifest; run research batch validate" }
            val rows = json.readValue(bytes(bindings, 65536), object : TypeReference<List<Map<String, Any?>>>() {})
            require(rows.size in 1..200)
            return mapOf("key" to key, "manifest" to Base64.getEncoder().encodeToString(source), "bindings" to rows)
        }
    }
    abstract class PageControl(op: String) : Control(op) {
        @Option(names = ["--batch"], required = true) lateinit var id: String
        @Option(names = ["--cursor"], defaultValue = "0") var cursor = 0
        @Option(names = ["--limit"], defaultValue = "50") var limit = 50
        override fun payload(): Map<String, Any?> = mapOf("batch_id" to id, "cursor" to cursor, "limit" to limit)
    }
    @Command(name = "status", mixinStandardHelpOptions = true) class Status : PageControl("batch_status")
    @Command(name = "result", mixinStandardHelpOptions = true) class Result : PageControl("batch_result")
    @Command(name = "export", mixinStandardHelpOptions = true)
    class Export : PageControl("batch_export") {
        @Option(names = ["--output"], required = true) lateinit var path: Path
        @Option(names = ["--format"], defaultValue = "json") lateinit var format: String

        override fun call(): Int {
            if (format == "json") return super.call()
            require(format == "evidence" && cursor == 0 && limit in 1..50) { "Evidence reports start at cursor zero" }
            val rows = mutableListOf<Map<String, Any?>>()
            var first: Map<String, Any?>? = null
            var next = 0
            var reply: Map<String, Any?> = emptyMap()
            val client = OwnerCommands(Supplier<ArchiveTaskOwner.Backend> { error("Client cannot open an archive") }, Consumer { reply = it })
            client.port = port
            client.tokenFile = token
            do {
                val code = client.request("batch_export", mapOf("batch_id" to id, "cursor" to next, "limit" to limit))
                if (code != 0) {
                    parent.parent.localBackend().print(reply)
                    return code
                }
                @Suppress("UNCHECKED_CAST")
                val page = reply["value"] as Map<String, Any?>
                if (first == null) first = page
                require(page["batch_id"] == id && page["cursor"] == next &&
                    page["registry_revision"] == first["registry_revision"]) { "Batch changed during export; refresh and retry" }
                rows += ResearchWorkflow.maps(page["objectives"])
                val continuation = page["next_cursor"] ?: break
                require(continuation == rows.size && rows.size in (next + 1)..199) { "Invalid batch continuation" }
                next = rows.size
            } while (true)
            require(rows.size == first?.get("objective_count") && rows.distinctBy { it["id"] }.size == rows.size)
            val report = ResearchExporter.batchReport(requireNotNull(first), rows, path)
            parent.parent.localBackend().print(mapOf("ok" to true, "value" to report))
            return 0
        }

        override fun accept(value: Map<String, Any?>) {
            if (value["ok"] == true) {
                val output = path.toAbsolutePath().normalize()
                var parent: Path? = output.parent
                while (parent != null) { require(!Files.isSymbolicLink(parent)); parent = parent.parent }
                require(Files.isDirectory(output.parent, NOFOLLOW_LINKS))
                val temporary = Files.createTempFile(output.parent, ".batch-export-", ".tmp")
                try {
                    Files.newOutputStream(temporary, WRITE, NOFOLLOW_LINKS).use { it.write(json.writeValueAsBytes(value)) }
                    Files.createLink(output, temporary)
                } finally { Files.deleteIfExists(temporary) }
            }
            super.accept(value)
        }
    }
    @Command(name = "wait", mixinStandardHelpOptions = true)
    class Wait : Control("batch_wait") {
        @Option(names = ["--batch"], required = true) lateinit var id: String
        @Option(names = ["--millis"], defaultValue = "1000") var millis = 1000L
        override fun payload() = mapOf("batch_id" to id, "millis" to millis)
    }
    @Command(name = "cancel", mixinStandardHelpOptions = true)
    class Cancel : Control("batch_cancel") {
        @Option(names = ["--batch"], required = true) lateinit var id: String
        @Option(names = ["--objective"]) var objective: String? = null
        override fun payload() = mapOf("batch_id" to id, "objective_id" to objective)
    }
    @Command(name = "resume", mixinStandardHelpOptions = true)
    class Resume : Control("batch_resume") {
        @Option(names = ["--batch"], required = true) lateinit var id: String
        override fun payload() = mapOf("batch_id" to id)
    }
}
