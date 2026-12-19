package dev.onionall.brawler.cli;

import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.research.ResearchWorkflow;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kotlinx.coroutines.TimeoutCancellationException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import picocli.CommandLine;
import static org.junit.Assert.*;

/** <b>Тестирует отмену запусков Research, Thread и discovery через CLI и временный H2.</b> */
public class ResearchCancellationCommandsTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String BASE =
        "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";

    private static final class Gate {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch exited = new CountDownLatch(1);
        private void await() throws InterruptedException {
            entered.countDown();
            try {
                assertTrue("Fixture was not released", release.await(20, TimeUnit.SECONDS));
            } finally {
                exited.countDown();
            }
        }
    }

    private static final class Backend implements ResearchWorkflow.Backend, ResearchCommands.Backend {
        private final Path root;
        private final Gate worker = new Gate();
        private final AtomicInteger starts = new AtomicInteger();
        private final AtomicInteger statusReads = new AtomicInteger();
        private final AtomicReference<Map<String, Object>> output = new AtomicReference<>();
        private boolean timeout;

        private Backend(Path root) { this.root = root; }
        @Override public Path archiveRoot() { return root; }
        @Override public Map<String, Object> create(Map<String, ? extends Object> doc) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.createResearchSession(doc); }
        }
        @Override public Map<String, Object> load(String id) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.researchSession(id); }
        }
        @Override public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> doc)
                throws Exception {
            try (var store = new ArchiveStore(root)) { return store.updateResearchSession(id, revision, doc); }
        }
        @Override public boolean exists(String id) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.researchSessionExists(id); }
        }
        @Override public Map<String, Object> plan(String url, int depth, int pages, String provider) {
            return Map.of("plan_id", UUID.randomUUID().toString());
        }
        @Override public Map<String, Object> approve(String job) { return Map.of(); }
        @Override public Map<String, Object> start(String job, Path runtime, Path token) throws Exception {
            int count = starts.incrementAndGet();
            if (timeout) throw new TimeoutCancellationException("local timeout classification fixture");
            if (count == 1) worker.await();
            return Map.of("passed", true, "worker_exit_code", 0);
        }
        @Override public Map<String, Object> status(String job, Path runtime, Path token) {
            statusReads.incrementAndGet();
            return Map.of("authoritative_readback_current", false, "job_state", "UNKNOWN");
        }
        @Override public Map<String, Object> pages(String id) { return Map.of("pages", List.of()); }
        @Override public Map<String, Object> errors(String id) { return Map.of("rows", List.of()); }
        @Override public Map<String, Object> page(String id) { throw new AssertionError("No archived page"); }
        @Override public Map<String, Object> links(String id) { throw new AssertionError("No archived links"); }
        @Override public Map<String, Object> plan(String url, int depth, int pages) {
            throw new AssertionError("Only session planning is expected");
        }
        @Override public Map<String, Object> existing(String id) { throw new AssertionError("No legacy plan lookup"); }
        @Override public Map<String, Object> search(String q, String id, String host, int limit) {
            throw new AssertionError("No archive search");
        }
        @Override public Map<String, Object> document(String id) { throw new AssertionError("No archive document"); }
        @Override public void print(Map<String, ? extends Object> value) {
            output.set(new LinkedHashMap<>(value));
        }
    }

    private record Outcome(int code, boolean interrupted, Map<String, Object> output) { }

    private Outcome interrupt(Backend backend, ResearchWorkflow workflow, Gate gate, String... args)
            throws Exception {
        var task = new FutureTask<>(() -> {
            int code = new CommandLine(new ResearchCommands(backend, workflow)).execute(args);
            return new Outcome(code, Thread.currentThread().isInterrupted(), backend.output.get());
        });
        var caller = new Thread(task, "research-cli-interrupt-fixture");
        caller.setDaemon(true);
        caller.start();
        try {
            assertTrue("Operation did not reach the blocking backend", gate.entered.await(20, TimeUnit.SECONDS));
            caller.interrupt();
            Outcome outcome = task.get(20, TimeUnit.SECONDS);
            assertTrue("Blocking operation did not exit", gate.exited.await(5, TimeUnit.SECONDS));
            assertEquals(6, outcome.code());
            assertTrue("Calling thread must still be interrupted", outcome.interrupted());
            assertNotNull(outcome.output());
            return outcome;
        } finally {
            gate.release.countDown();
            caller.interrupt();
            caller.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> seeds(Map<String, Object> session) {
        return (List<Map<String, Object>>) session.get("seeds");
    }
    private static List<String> seedStates(Map<String, Object> session) {
        return seeds(session).stream().map(seed -> (String) seed.get("execution_state")).toList();
    }

    private List<String> runArgs(Path directory, String id, boolean thread) throws Exception {
        Path runtime = Files.writeString(directory.resolve("runtime.json"), "{}");
        Path token = Files.writeString(directory.resolve("token"), "unused-local-fixture");
        var args = new ArrayList<>(thread ? List.of("thread", "crawl", id) : List.of("run", "--session", id));
        args.addAll(List.of("--runtime", runtime.toString(), "--admission-token-file", token.toString(),
            "--slice-seconds", "10", "--total-seconds", "600"));
        return args;
    }

    private void runInterrupted(boolean thread) throws Exception {
        Path directory = temporary.newFolder().toPath();
        Backend backend = new Backend(directory.resolve("archive"));
        ResearchWorkflow workflow = new ResearchWorkflow(backend, (runtime, query, limit) -> {
            throw new AssertionError("The runner must not call a discovery provider");
        });
        String id;
        if (thread) {
            id = (String) workflow.threadPlan(BASE + "thread/alpha", 3).get("session_id");
        } else {
            id = (String) workflow.importSeeds(List.of(BASE + "first", BASE + "second"), "local fixture")
                .get("session_id");
            workflow.select(id, List.of(), true, List.of());
            workflow.plan(id, 1, 2, 4);
        }
        workflow.approve(id);
        var result = interrupt(backend, workflow, backend.worker, runArgs(directory, id, thread).toArray(String[]::new));
        assertEquals(1, backend.starts.get());
        assertEquals(0, backend.statusReads.get());
        assertEquals("CANCELLED", result.output().get("session_status"));
        assertEquals(false, result.output().get("worker_cleanup_confirmed"));
        var session = backend.load(id);
        assertEquals(session, result.output().get("session"));
        assertEquals("CANCELLED", session.get("run_state"));
        assertEquals(thread ? List.of("CANCELLED") : List.of("CANCELLED", "PENDING"), seedStates(session));
    }

    @Test public void sessionRunInterruptPreservesSignalAndDoesNotLaunchNextSeed() throws Exception {
        runInterrupted(false);
    }
    @Test public void threadCrawlInterruptReturnsTheSameUnsuccessfulExitCode() throws Exception {
        runInterrupted(true);
    }
    @Test public void providerInterruptPersistsCancellationInsteadOfFailedDiscovery() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Backend backend = new Backend(directory.resolve("archive"));
        Gate provider = new Gate();
        ResearchWorkflow workflow = new ResearchWorkflow(backend, (runtime, query, limit) -> {
            provider.await();
            throw new AssertionError("Provider should have been interrupted");
        });
        Path runtime = Files.writeString(directory.resolve("runtime.json"), "{}");
        var result = interrupt(backend, workflow, provider,
            "discover", "--query", "local fixture", "--runtime", runtime.toString());
        assertEquals("CANCELLED", result.output().get("discovery_state"));
        assertEquals("CANCELLED", backend.load((String) result.output().get("session_id")).get("discovery_state"));
        assertEquals(0, backend.starts.get());
    }

    @Test public void sliceTimeoutRemainsBudgetPauseRatherThanCallerCancellation() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Backend backend = new Backend(directory.resolve("archive"));
        backend.timeout = true;
        ResearchWorkflow workflow = new ResearchWorkflow(backend, (runtime, query, limit) -> {
            throw new AssertionError("The runner must not call a discovery provider");
        });
        String id = (String) workflow.threadPlan(BASE + "thread/alpha", 3).get("session_id");
        workflow.approve(id);
        int code = new CommandLine(new ResearchCommands(backend, workflow)).execute(
            runArgs(directory, id, true).toArray(String[]::new));
        assertEquals(0, code);
        assertEquals(1, backend.starts.get());
        assertFalse(Thread.currentThread().isInterrupted());
        assertEquals("PAUSED", backend.output.get().get("session_status"));
        var session = backend.load(id);
        assertEquals("PAUSED_TIME_BUDGET", session.get("run_state"));
        assertEquals("EXECUTION_TIMEOUT", seeds(session).getFirst().get("error_category"));
    }
}
