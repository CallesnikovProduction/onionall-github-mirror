package dev.onionall.brawler.admission;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * External-stop reproducer over a real wrapper and its direct child.
 *
 * <p>Readiness is an atomic worker event, not a fixed startup delay. The test
 * records pinned identities and retained cleanup evidence before fallback cleanup.
 * It observes JVM process termination on Windows; Linux zombie/PPID qualification
 * requires separate process-state inspection and is not implied by this fixture.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class WorkerLauncherLifecycleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test(timeout = 45_000)
    public void externalStopLetsActualOwnerReapChildAndPublishStopProof() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path lock = root.resolve("worker.lock");
        Path ready = root.resolve("ready.json");
        Path evidence = evidence("launcher-stop");
        Files.createDirectories(evidence);
        var events = new ArrayList<Map<String, Object>>();
        Map<String, Object> proof = new LinkedHashMap<>();
        proof.put("scenario", "B_EXTERNAL_LAUNCHER_STOP");
        proof.put("os", System.getProperty("os.name"));
        proof.put("jdk", System.getProperty("java.version"));
        proof.put("scope", WorkerObservation.scope());
        proof.put("linux_zombie_state_checked", false);
        proof.put("events", events);
        var command = CrawlWorkerTest.java(root, CrawlWorker.class.getName(), lock.toString(), ready.toString(), "30");
        command.addAll(CrawlWorkerTest.java(root, CrawlWorkerTest.Fixture.class.getName(), "30000"));
        Process wrapper = null;
        ProcessHandle child = null;
        Instant wrapperBirth = null;
        Instant childBirth = null;
        try (var watcher = root.getFileSystem().newWatchService()) {
            root.register(watcher, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
            wrapper = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(root.resolve("worker.log").toFile()).start();
            wrapperBirth = wrapper.info().startInstant().orElseThrow();
            events.add(event("WRAPPER_STARTED", wrapper.toHandle(), wrapperBirth, lock));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.isRegularFile(ready) && wrapper.isAlive() && System.nanoTime() < until) {
                long remaining = until - System.nanoTime();
                if (remaining <= 0) break;
                var key = watcher.poll(remaining, TimeUnit.NANOSECONDS);
                if (key != null) { key.pollEvents(); key.reset(); }
            }
            assertTrue("Wrapper did not publish its atomic readiness event", Files.isRegularFile(ready));
            var readiness = JSON.readTree(Files.readAllBytes(ready));
            assertEquals(wrapper.pid(), readiness.required("owner_pid").asLong());
            child = ProcessHandle.of(readiness.required("worker_pid").asLong()).orElseThrow();
            childBirth = child.info().startInstant().orElseThrow();
            assertEquals(childBirth.toString(), readiness.required("worker_start_instant").asText());
            assertEquals("The wrapper must be the OS parent of the pinned direct child", wrapper.pid(),
                child.parent().orElseThrow().pid());
            assertTrue(child.isAlive());
            events.add(event("CHILD_READY_BEFORE_STOP", child, childBirth, lock));
            write(evidence, proof);

            long stopStarted = System.nanoTime();
            WorkerLauncher.stop(wrapper, wrapperBirth);
            proof.put("stop_elapsed_millis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted));
            events.add(event("WRAPPER_AFTER_EXTERNAL_STOP", wrapper.toHandle(), wrapperBirth, lock));
            events.add(event("CHILD_AFTER_EXTERNAL_STOP", child, childBirth, lock));
            proof.put("wrapper_exit_collected", !wrapper.isAlive());
            if (!wrapper.isAlive()) proof.put("wrapper_exit_code", wrapper.exitValue());
            write(evidence, proof);

            assertFalse("External stop returned with the owned wrapper alive", wrapper.isAlive());
            assertEquals("Pinned direct child survived external stop", Boolean.FALSE,
                WorkerObservation.alive(child.pid(), childBirth.toString()));
            Map<String, Object> marker = WorkerOwnership.read(lock);
            assertEquals("Actual owner must finish cleanup before wrapper termination; evidence: " + evidence,
                "STOPPED", marker.get("phase"));
            assertEquals(Boolean.TRUE, marker.get("cleanup_confirmed"));
            assertTrue("Owner must collect a direct child exit status", marker.get("exit_code") instanceof Number);
            CrawlWorker.requireAvailable(lock);
            proof.put("acceptance", "PASS");
        } finally {
            // This diagnostic cleanup does not repair or replace the owner's retained marker.
            if (wrapper != null && wrapper.isAlive()) {
                assertEquals(wrapperBirth, wrapper.info().startInstant().orElseThrow());
                wrapper.destroyForcibly();
                assertTrue(wrapper.waitFor(5, TimeUnit.SECONDS));
            }
            if (child != null && child.isAlive()) {
                assertEquals("Never signal a changed/foreign identity", childBirth, child.info().startInstant().orElseThrow());
                child.destroyForcibly();
                child.onExit().get(5, TimeUnit.SECONDS);
            }
            if (wrapper != null) events.add(event("WRAPPER_AFTER_TEST_CLEANUP", wrapper.toHandle(), wrapperBirth, lock));
            if (child != null) events.add(event("CHILD_AFTER_TEST_CLEANUP", child, childBirth, lock));
            proof.putIfAbsent("acceptance", "FAIL_OR_INCOMPLETE_SEE_ASSERTION");
            write(evidence, proof);
            System.out.println("Worker launcher lifecycle evidence: " + evidence);
        }
    }

    @Test(timeout = 45_000)
    public void wrongOrMissingWrapperIdentityCannotWriteControlOrSignalLiveProcesses() throws Exception {
        Path root = temporary.newFolder().toPath();
        try (var run = launch(root, root.resolve("worker.lock"), CrawlWorkerTest.Fixture.class.getName(), "60000")) {
            var tracked = new TrackedProcess(run.wrapper);
            byte[] before = Files.readAllBytes(WorkerOwnership.marker(run.lock));
            WorkerLauncher.stop(tracked, null);
            WorkerLauncher.stop(tracked, Instant.EPOCH);
            assertEquals("Unverified identity touched the control channel", 0, tracked.controlAccesses.get());
            assertTrue(run.wrapper.isAlive());
            assertEquals(Boolean.TRUE, WorkerObservation.alive(run.child.pid(), run.childBirth.toString()));
            assertArrayEquals(before, Files.readAllBytes(WorkerOwnership.marker(run.lock)));
            Map<String, Object> proof = new LinkedHashMap<>();
            proof.put("scenario", "E_IDENTITY_DENIES_CONTROL_AND_SIGNALS");
            proof.put("events", List.of(event("AFTER_NULL_AND_WRONG_IDENTITY", run.wrapper.toHandle(), run.wrapperBirth, run.lock),
                event("CHILD_AFTER_NULL_AND_WRONG_IDENTITY", run.child, run.childBirth, run.lock)));
            proof.put("unverified_control_accesses", tracked.controlAccesses.get());
            WorkerLauncher.stop(tracked, run.wrapperBirth);
            assertTrue("Valid stop must use the owner's control channel", tracked.controlAccesses.get() > 0);
            assertStopped(run);
            proof.put("acceptance", "PASS");
            write(evidence("identity"), proof);
        }
    }

    @Test(timeout = 45_000)
    public void interruptedOuterStopFinishesOwnerCleanupAndRestoresInterruptFlag() throws Exception {
        Path root = temporary.newFolder().toPath();
        try (var run = launch(root, root.resolve("worker.lock"), CrawlWorkerTest.Fixture.class.getName(), "60000")) {
            var restored = new AtomicBoolean();
            var failure = new AtomicReference<Throwable>();
            Thread stopping = new Thread(() -> {
                Thread.currentThread().interrupt();
                try {
                    WorkerLauncher.stop(run.wrapper, run.wrapperBirth);
                    restored.set(Thread.currentThread().isInterrupted());
                } catch (Throwable error) { failure.set(error); }
            }, "owned-interrupted-launcher-stop-fixture");
            stopping.start();
            stopping.join(25_000);
            assertFalse("Interrupted outer stop exceeded the bounded cleanup window", stopping.isAlive());
            assertNull(failure.get());
            assertTrue("Interrupted caller lost its interrupt status", restored.get());
            assertStopped(run);
            write(evidence("interrupted-stop"), Map.of("scenario", "INTERRUPTED_OUTER_STOP", "interrupt_restored", restored.get(),
                "acceptance", "PASS", "events", List.of(event("WRAPPER_AFTER_INTERRUPTED_STOP", run.wrapper.toHandle(), run.wrapperBirth, run.lock),
                    event("CHILD_AFTER_INTERRUPTED_STOP", run.child, run.childBirth, run.lock))));
        }
    }

    /** Grandchild exits only after an explicit local event; its actual parent collects exit status. */
    public static final class EventGrandchild {
        public static void main(String[] args) throws Exception {
            Path ready = Path.of(args[0]), release = Path.of(args[1]);
            publish(ready, Map.of("pid", ProcessHandle.current().pid(), "parent_pid", ProcessHandle.current().parent().orElseThrow().pid()));
            awaitFile(release, 20);
        }
    }

    public static final class EventTreeParent {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]), ready = Path.of(args[1]), release = Path.of(args[2]), report = Path.of(args[3]);
            Process grandchild = new ProcessBuilder(CrawlWorkerTest.java(root, EventGrandchild.class.getName(), ready.toString(), release.toString()))
                .inheritIO().start();
            try {
                if (!grandchild.waitFor(25, TimeUnit.SECONDS)) throw new AssertionError("Grandchild did not consume release event");
                publish(report, Map.of("child_pid", grandchild.pid(), "exit_collected", true, "exit_code", grandchild.exitValue()));
                if (grandchild.exitValue() != 0) throw new AssertionError("Grandchild failed");
            } finally {
                if (grandchild.isAlive()) { grandchild.destroyForcibly(); grandchild.waitFor(5, TimeUnit.SECONDS); }
            }
        }
    }

    @Test(timeout = 45_000)
    public void normalEventControlledTreeCollectsBothExitStatusesAndAllowsNextExecution() throws Exception {
        Path root = temporary.newFolder().toPath(), lock = root.resolve("worker.lock");
        Path grandchildReady = root.resolve("grandchild-ready.json"), release = root.resolve("release-grandchild"), report = root.resolve("reaped.json");
        ProcessHandle grandchild = null;
        Instant grandchildBirth = null;
        try (var run = launch(root, lock, EventTreeParent.class.getName(), root.toString(), grandchildReady.toString(), release.toString(), report.toString())) {
            awaitFile(grandchildReady, 10);
            var ready = JSON.readTree(Files.readAllBytes(grandchildReady));
            grandchild = ProcessHandle.of(ready.required("pid").asLong()).orElseThrow();
            grandchildBirth = grandchild.info().startInstant().orElseThrow();
            assertEquals(run.child.pid(), grandchild.parent().orElseThrow().pid());
            var events = new ArrayList<Map<String, Object>>();
            events.add(event("GRANDCHILD_BEFORE_RELEASE", grandchild, grandchildBirth, lock));
            Files.writeString(release, "release", StandardCharsets.UTF_8);
            assertTrue("Normal wrapper did not exit", run.wrapper.waitFor(15, TimeUnit.SECONDS));
            assertEquals(0, run.wrapper.exitValue());
            assertStopped(run);
            var collected = JSON.readTree(Files.readAllBytes(report));
            assertTrue(collected.required("exit_collected").asBoolean());
            assertEquals(0, collected.required("exit_code").asInt());
            assertEquals(Boolean.FALSE, WorkerObservation.alive(grandchild.pid(), grandchildBirth.toString()));
            events.add(event("GRANDCHILD_AFTER_NORMAL_EXIT", grandchild, grandchildBirth, lock));
            assertEquals(0, ((Number) WorkerOwnership.read(lock).get("exit_code")).intValue());
            try (var next = launch(root, lock, CrawlWorkerTest.Fixture.class.getName(), "1000")) {
                assertTrue(next.wrapper.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, next.wrapper.exitValue());
                assertStopped(next);
            }
            write(evidence("normal-tree"), Map.of("scenario", "A_EVENT_CONTROLLED_NORMAL_TREE", "acceptance", "PASS",
                "direct_and_grandchild_exit_collected", true, "events", events));
        } finally {
            if (grandchild != null && grandchild.isAlive()) {
                assertEquals(grandchildBirth, grandchild.info().startInstant().orElseThrow());
                grandchild.destroyForcibly();
                grandchild.onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    public static final class StubbornLinuxChild {
        public static void main(String[] args) throws Exception {
            Path ready = Path.of(args[0]), hook = Path.of(args[1]);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try { publish(hook, Map.of("shutdown_hook_entered", true)); new CountDownLatch(1).await(); }
                catch (Exception error) { throw new IllegalStateException(error); }
            }));
            publish(ready, Map.of("child_ready", true));
            new CountDownLatch(1).await();
        }
    }

    @Test(timeout = 45_000)
    public void linuxStubbornShutdownHookRequiresOwnerForceEscalationAndReaping() throws Exception {
        if (!System.getProperty("os.name").startsWith("Linux")) {
            write(evidence("linux-force-not-run"), Map.of("scenario", "C_LINUX_STUBBORN_HOOK", "acceptance", "NOT_RUN",
                "reason", "Linux SIGTERM/shutdown-hook semantics cannot be qualified by Windows Process.destroy"));
        }
        Assume.assumeTrue("Requires Linux signal/shutdown-hook semantics", System.getProperty("os.name").startsWith("Linux"));
        Path root = temporary.newFolder().toPath(), childReady = root.resolve("stubborn-ready.json"), hook = root.resolve("hook-entered.json");
        try (var run = launch(root, root.resolve("worker.lock"), StubbornLinuxChild.class.getName(), childReady.toString(), hook.toString())) {
            awaitFile(childReady, 10);
            WorkerLauncher.stop(run.wrapper, run.wrapperBirth);
            assertTrue("Child never entered the graceful shutdown hook", Files.isRegularFile(hook));
            assertStopped(run);
            assertEquals("Linux direct child should be killed by owner escalation", 137,
                ((Number) WorkerOwnership.read(run.lock).get("exit_code")).intValue());
            write(evidence("linux-force"), Map.of("scenario", "C_LINUX_STUBBORN_HOOK", "acceptance", "PASS",
                "events", List.of(event("CHILD_AFTER_FORCED_OWNER_CLEANUP", run.child, run.childBirth, run.lock))));
        }
    }

    private static void publish(Path file, Map<String, Object> value) throws Exception {
        Path pending = Files.createTempFile(file.getParent(), ".event-", ".tmp");
        Files.write(pending, JSON.writeValueAsBytes(value));
        Files.move(pending, file, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private static void awaitFile(Path file, int seconds) throws Exception {
        try (var watcher = file.getFileSystem().newWatchService()) {
            file.getParent().register(watcher, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (!Files.isRegularFile(file)) {
                long remaining = until - System.nanoTime();
                if (remaining <= 0) throw new AssertionError("Missing fixture event " + file.getFileName());
                var key = watcher.poll(remaining, TimeUnit.NANOSECONDS);
                if (key != null) { key.pollEvents(); key.reset(); }
            }
        }
    }

    private final class FixtureRun implements AutoCloseable {
        final Process wrapper;
        final Instant wrapperBirth;
        final ProcessHandle child;
        final Instant childBirth;
        final Path lock;
        FixtureRun(Process wrapper, Path lock, Path ready) throws Exception {
            this.wrapper = wrapper; this.lock = lock;
            wrapperBirth = wrapper.info().startInstant().orElseThrow();
            awaitFile(ready, 10);
            var value = JSON.readTree(Files.readAllBytes(ready));
            assertEquals(wrapper.pid(), value.required("owner_pid").asLong());
            child = ProcessHandle.of(value.required("worker_pid").asLong()).orElseThrow();
            childBirth = child.info().startInstant().orElseThrow();
            assertEquals(wrapper.pid(), child.parent().orElseThrow().pid());
        }
        @Override public void close() throws Exception {
            if (wrapper.isAlive()) {
                assertEquals(wrapperBirth, wrapper.info().startInstant().orElseThrow());
                WorkerLauncher.stop(wrapper, wrapperBirth);
                if (wrapper.isAlive()) { wrapper.destroyForcibly(); wrapper.waitFor(5, TimeUnit.SECONDS); }
            }
            if (child.isAlive()) {
                assertEquals(childBirth, child.info().startInstant().orElseThrow());
                child.destroyForcibly(); child.onExit().get(5, TimeUnit.SECONDS);
            }
        }
    }

    private FixtureRun launch(Path root, Path lock, String main, String... args) throws Exception {
        Path ready = root.resolve("ready-" + UUID.randomUUID() + ".json");
        var command = CrawlWorkerTest.java(root, CrawlWorker.class.getName(), lock.toString(), ready.toString(), "60");
        command.addAll(CrawlWorkerTest.java(root, main, args));
        Process wrapper = new ProcessBuilder(command).redirectErrorStream(true)
            .redirectOutput(Files.createTempFile(root, "wrapper-", ".log").toFile()).start();
        try { return new FixtureRun(wrapper, lock, ready); }
        catch (Throwable failure) {
            if (wrapper.isAlive()) { wrapper.destroyForcibly(); wrapper.waitFor(5, TimeUnit.SECONDS); }
            throw failure;
        }
    }

    private void assertStopped(FixtureRun run) throws Exception {
        assertFalse(run.wrapper.isAlive());
        assertEquals(Boolean.FALSE, WorkerObservation.alive(run.child.pid(), run.childBirth.toString()));
        Map<String, Object> marker = WorkerOwnership.read(run.lock);
        assertEquals("STOPPED", marker.get("phase"));
        assertEquals(true, marker.get("cleanup_confirmed"));
        assertTrue(marker.get("exit_code") instanceof Number);
        CrawlWorker.requireAvailable(run.lock);
    }

    /** Delegates to a real process while detecting forbidden control-channel access. */
    private static final class TrackedProcess extends Process {
        final Process process;
        final AtomicInteger controlAccesses = new AtomicInteger();
        TrackedProcess(Process process) { this.process = process; }
        @Override public OutputStream getOutputStream() { controlAccesses.incrementAndGet(); return process.getOutputStream(); }
        @Override public InputStream getInputStream() { return process.getInputStream(); }
        @Override public InputStream getErrorStream() { return process.getErrorStream(); }
        @Override public int waitFor() throws InterruptedException { return process.waitFor(); }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException { return process.waitFor(timeout, unit); }
        @Override public int exitValue() { return process.exitValue(); }
        @Override public void destroy() { process.destroy(); }
        @Override public Process destroyForcibly() { process.destroyForcibly(); return this; }
        @Override public boolean isAlive() { return process.isAlive(); }
        @Override public long pid() { return process.pid(); }
        @Override public ProcessHandle toHandle() { return process.toHandle(); }
    }

    private Path evidence(String scenario) throws Exception {
        Path base = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        if (base.getFileName().toString().equals("crawler") && Files.isRegularFile(base.getParent().resolve("onionall"))) base = base.getParent();
        Path target = base.resolve(".runtime/evidence/worker-lifecycle/" + scenario + "-" + UUID.randomUUID());
        Files.createDirectories(target);
        return target;
    }

    /** Only non-secret marker fields; handoff tickets and arbitrary process command lines stay private. */
    private Map<String, Object> event(String name, ProcessHandle process, Instant birth, Path lock) throws Exception {
        var event = new LinkedHashMap<String, Object>();
        event.put("event", name);
        event.put("observed_at", Instant.now().toString());
        event.put("pid", process.pid());
        event.put("expected_start", birth == null ? null : birth.toString());
        event.put("observed_start", process.info().startInstant().map(Instant::toString).orElse(null));
        event.put("parent_pid", process.parent().map(ProcessHandle::pid).orElse(null));
        event.put("is_alive", process.isAlive());
        if (Files.isRegularFile(WorkerOwnership.marker(lock))) {
            Map<String, Object> marker = WorkerOwnership.read(lock);
            var safe = new LinkedHashMap<String, Object>();
            for (String field : List.of("phase", "cleanup_confirmed", "child_created", "child_pid", "child_start",
                    "identities_verified", "observed_descendant_count", "unidentified_descendant_count", "exit_code")) {
                if (marker.containsKey(field)) safe.put(field, marker.get(field));
            }
            event.put("marker", safe);
        }
        return event;
    }

    private void write(Path evidence, Map<String, Object> proof) throws Exception {
        Files.writeString(evidence.resolve("proof.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(proof) + "\n",
            StandardCharsets.UTF_8);
    }
}
