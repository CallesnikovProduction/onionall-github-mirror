package dev.onionall.brawler.cli

import dev.onionall.brawler.research.ProviderCatalog
import dev.onionall.brawler.research.ProviderResponse
import dev.onionall.brawler.research.ProviderTransport
import dev.onionall.brawler.research.ResearchIntentPlan
import dev.onionall.brawler.research.ResearchReadback
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.Callable
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import picocli.CommandLine.ParentCommand

/** Offline provider preparation and verified archive research. No network transport is instantiated.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
object ResearchQueryCommands {
    @Command(name = "sources", mixinStandardHelpOptions = true)
    class Sources : Callable<Int> {
        @ParentCommand lateinit var parent: ResearchCommands
        override fun call(): Int {
            parent.localBackend().print(mapOf("sources" to ProviderCatalog.sources(), "network_requests" to 0,
                "maximum_fixture_request_budget" to 8, "discovered_links_require_separate_approval" to true))
            return 0
        }
    }

    @Command(name = "intent", mixinStandardHelpOptions = true)
    class Intent : Callable<Int> {
        @ParentCommand lateinit var parent: ResearchCommands
        @Option(names = ["--query"], required = true) lateinit var query: String
        @Option(names = ["--intent"]) var intent: ResearchIntentPlan.Intent? = null
        @Option(names = ["--pages"], defaultValue = "10") var pages = 10
        @Option(names = ["--depth"], defaultValue = "2") var depth = 2
        @Option(names = ["--requests"], defaultValue = "3") var requests = 3
        override fun call(): Int { parent.localBackend().print(ResearchIntentPlan.plan(query, intent, pages, depth, requests)); return 0 }
    }

    @Command(name = "prepare", mixinStandardHelpOptions = true,
        description = ["Parse operator-supplied provider response fixtures and persist unselected M6 candidates."])
    class Prepare : Callable<Int> {
        @ParentCommand lateinit var parent: ResearchCommands
        @Option(names = ["--query"], required = true) lateinit var query: String
        @Option(names = ["--source"], required = true, description = ["Repeat id=HTML (ahmia, torch, directory); offline only."])
        var source: List<String> = emptyList()
        @Option(names = ["--category"], defaultValue = "documentation") var categories: Set<String> = setOf("documentation")
        @Option(names = ["--intent"]) var intent: ResearchIntentPlan.Intent? = null
        @Option(names = ["--pages"], defaultValue = "10") var pages = 10
        @Option(names = ["--depth"], defaultValue = "2") var depth = 2
        @Option(names = ["--requests"], defaultValue = "3") var requests = 3
        @Option(names = ["--limit"], defaultValue = "20") var limit = 20
        @Option(names = ["--fixture-max-bytes"], defaultValue = "131072") var maxBytes = 131072
        @Option(names = ["--deadline-ms"], defaultValue = "30000") var deadline = 30000L
        @Option(names = ["--dry-run"]) var dryRun = false

        override fun call(): Int {
            var fixtureReads = 0
            val plan: Map<String, Any?>
            val files: Map<String, Path>
            val providers: List<ProviderCatalog.Source>
            try {
                plan = ResearchIntentPlan.plan(query, intent, pages, depth, requests)
                require(source.size in 1..3 && source.all { it.contains('=') })
                val pairs = source.map { it.substringBefore('=') to Path.of(it.substringAfter('=')) }
                require(pairs.map { it.first }.distinct().size == pairs.size)
                files = pairs.toMap()
                providers = pairs.map { (id, _) ->
                    val format = ProviderCatalog.Format.valueOf(id.uppercase())
                    ProviderCatalog.Source(id, format, "fixture://$id/response", true, categories)
                }
                require(limit in 1..20 && maxBytes in 1..131072 && deadline in 1..30000)
                ResearchIntentPlan.rank(query, emptyList(), limit)
            } catch (_: Exception) {
                parent.localBackend().print(mapOf("status" to "CONFIG_REJECTED", "fixture_reads" to 0, "network_requests" to 0))
                return 2
            }
            if (plan["clarification_required"] == true) {
                parent.localBackend().print(plan + mapOf("status" to "NEEDS_CLARIFICATION", "fixture_reads" to 0)); return 2
            }
            val transport = ProviderTransport { url ->
                fixtureReads++
                val file = files.getValue(java.net.URI(url).host)
                require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= maxBytes)
                val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(maxBytes + 1) }
                ProviderResponse(200, "text/html", bytes, url)
            }
            val batch = try {
                ProviderCatalog.discover(ProviderCatalog.Request(query, limit, requests, maxBytes, deadline, dryRun), providers, transport)
            } catch (_: IllegalArgumentException) {
                parent.localBackend().print(mapOf("status" to "CONFIG_REJECTED", "fixture_reads" to fixtureReads, "network_requests" to 0)); return 2
            }
            if (dryRun) parent.localBackend().print(batch.toMap() + mapOf("intent_plan" to plan, "status" to "DRY_RUN"))
            else {
                val ranked = ResearchIntentPlan.rank(query, batch.candidates, limit)
                parent.localBackend().print(parent.sessions().importProviderFixture(query, batch,
                    plan + ("candidate_ranking" to ranked)))
            }
            return 0
        }
    }

    @Command(name = "answer", mixinStandardHelpOptions = true,
        description = ["Rank and cite verified stored snapshots; does not acquire or imply CRAWLER provenance."])
    class Answer : Callable<Int> {
        @ParentCommand lateinit var parent: ResearchCommands
        @Option(names = ["--query"], required = true) lateinit var query: String
        @Option(names = ["--job"], required = true) lateinit var job: String
        @Option(names = ["--from"], required = true) lateinit var from: String
        @Option(names = ["--limit"], defaultValue = "3") var limit = 3
        @Option(names = ["--max-pages"], defaultValue = "20") var maxPages = 20
        @Option(names = ["--quote"]) var quote: String? = null
        override fun call(): Int {
            val backend = parent.localBackend()
            backend.print(ResearchReadback.answer(query, job, from, limit, maxPages, quote,
                backend.pages(job), backend.links(job), backend::document))
            return 0
        }
    }

    @Command(name = "forum-read", mixinStandardHelpOptions = true,
        description = ["Read an explicitly selected thread using stored graph and pagination evidence only."])
    class ForumRead : Callable<Int> {
        @ParentCommand lateinit var parent: ResearchCommands
        @Option(names = ["--query"], required = true) lateinit var query: String
        @Option(names = ["--job"], required = true) lateinit var job: String
        @Option(names = ["--from"], required = true) lateinit var from: String
        @Option(names = ["--thread"], required = true) lateinit var thread: String
        @Option(names = ["--max-pages"], defaultValue = "10") var maxPages = 10
        override fun call(): Int {
            val backend = parent.localBackend()
            backend.print(ResearchReadback.forum(job, from, thread, maxPages, query,
                backend.pages(job), backend.links(job), backend::document))
            return 0
        }
    }
}
