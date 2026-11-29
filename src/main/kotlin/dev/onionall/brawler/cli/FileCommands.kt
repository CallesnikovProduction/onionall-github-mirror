package dev.onionall.brawler.cli

import dev.onionall.brawler.research.ControlledFiles
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.function.Consumer
import java.util.function.Supplier
import picocli.CommandLine.*

/** Operator-only inert file lifecycle; source/agent output cannot call approval implicitly.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
@Command(name = "files", mixinStandardHelpOptions = true, subcommands = [FileCommands.Discover::class,
    FileCommands.ListFiles::class, FileCommands.Inspect::class, FileCommands.Approve::class,
    FileCommands.Download::class, FileCommands.Read::class, FileCommands.Cancel::class])
class FileCommands(private val factory: Supplier<ControlledFiles>, private val output: Consumer<Map<String, Any?>>) : Callable<Int> {
    override fun call() = 2
    private fun perform(action: (ControlledFiles) -> Map<String, Any?>): Int {
        factory.get().use { output.accept(action(it)) }; return 0
    }
    @Command(name = "discover", mixinStandardHelpOptions = true)
    class Discover : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Parameters(index = "0") lateinit var page: String
        override fun call() = parent.perform { it.discover(page) }
    }
    @Command(name = "list", mixinStandardHelpOptions = true)
    class ListFiles : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Option(names = ["--cursor"], defaultValue = "0") var cursor = 0
        @Option(names = ["--limit"], defaultValue = "50") var limit = 50
        override fun call() = parent.perform { it.list(cursor, limit) }
    }
    @Command(name = "inspect", aliases = ["status"], mixinStandardHelpOptions = true)
    class Inspect : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Parameters(index = "0") lateinit var id: String
        override fun call() = parent.perform { it.inspect(id) }
    }
    @Command(name = "approve", mixinStandardHelpOptions = true)
    class Approve : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Parameters(index = "0") lateinit var id: String
        @Option(names = ["--mime"], required = true) lateinit var mime: String
        @Option(names = ["--file-max-bytes"], required = true) var maximum: Long = 0
        @Option(names = ["--disk-budget"], required = true) var disk: Long = 0
        @Option(names = ["--request-budget"], defaultValue = "1") var requests: Int = 1
        override fun call() = parent.perform { it.approve(id, mime, maximum, disk, requests) }
    }
    @Command(name = "download", mixinStandardHelpOptions = true)
    class Download : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Parameters(index = "0") lateinit var id: String
        @Option(names = ["--runtime"], required = true) lateinit var runtime: Path
        @Spec lateinit var spec: picocli.CommandLine.Model.CommandSpec
        override fun call(): Int {
            spec.commandLine().err.println("File transfer requested; scope and budgets will be checked")
            return parent.perform { it.download(id, runtime) }
        }
    }
    @Command(name = "read", mixinStandardHelpOptions = true)
    class Read : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Parameters(index = "0") lateinit var id: String
        override fun call() = parent.perform { it.read(id) }
    }
    @Command(name = "cancel", mixinStandardHelpOptions = true)
    class Cancel : Callable<Int> {
        @ParentCommand lateinit var parent: FileCommands
        @Parameters(index = "0") lateinit var id: String
        override fun call() = parent.perform { it.cancel(id) }
    }
}
