package dev.onionall.brawler.cli

import dev.onionall.brawler.research.R200CampaignPreparation
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.Callable
import picocli.CommandLine.*

/** Offline thematic campaign proposal. Source approval and execution are separate operations.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
@Command(name = "campaign", mixinStandardHelpOptions = true, subcommands = [CampaignCommands.Prepare::class])
class CampaignCommands : Callable<Int> {
    @ParentCommand lateinit var parent: ResearchCommands
    override fun call() = 2

    @Command(name = "prepare", mixinStandardHelpOptions = true,
        description = ["Dry-run the original 20×10 thematic CSV; never starts research or grants source approval."])
    class Prepare : Callable<Int> {
        @ParentCommand lateinit var campaign: CampaignCommands
        @Parameters(index = "0") lateinit var csv: Path
        @Option(names = ["--campaign-id"], required = true) lateinit var id: String
        override fun call(): Int {
            require(Files.isRegularFile(csv, NOFOLLOW_LINKS)) { "Require a regular local CSV" }
            val bytes = Files.newInputStream(csv, NOFOLLOW_LINKS).use { it.readNBytes(R200CampaignPreparation.MAX_CSV_BYTES + 1) }
            val result = R200CampaignPreparation.prepare(bytes, id)
            campaign.parent.localBackend().print(result)
            return 0 // Schema preparation succeeded; PARTIAL semantic mapping remains explicit data.
        }
    }
}
