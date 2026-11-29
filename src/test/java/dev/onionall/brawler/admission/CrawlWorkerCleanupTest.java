package dev.onionall.brawler.admission;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * Unit fault injection around a real directly owned JVM Process. The delegate
 * deterministically ignores destroy or hides start information; this does not
 * claim that Windows supports graceful POSIX signals or Linux zombie semantics.
 * Cleanup and exit collection use the real process returned by ProcessBuilder.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class CrawlWorkerCleanupTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    /** File readiness is the fixture event; no arbitrary sleep controls termination. */
    public static final class WaitingChild {
        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of(args[0]), "ready");
            new CountDownLatch(1).await();
        }
    }

    private static final class ControlledProcess extends Process {
        final Process actual;
        final boolean missingStart;
        final AtomicInteger graceful = new AtomicInteger();
        final AtomicInteger forced = new AtomicInteger();
        final AtomicInteger waits = new AtomicInteger();

        ControlledProcess(Process actual, boolean missingStart) {
            this.actual = actual;
            this.missingStart = missingStart;
        }
        @Override public OutputStream getOutputStream() { return actual.getOutputStream(); }
        @Override public InputStream getInputStream() { return actual.getInputStream(); }
        @Override public InputStream getErrorStream() { return actual.getErrorStream(); }
        @Override public int waitFor() throws InterruptedException { waits.incrementAndGet(); return actual.waitFor(); }
        @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            waits.incrementAndGet();
            return actual.waitFor(timeout, unit);
        }
        @Override public int exitValue() { return actual.exitValue(); }
        @Override public void destroy() { graceful.incrementAndGet(); /* Simulated ignored graceful signal. */ }
        @Override public Process destroyForcibly() { forced.incrementAndGet(); actual.destroyForcibly(); return this; }
        @Override public boolean isAlive() { return actual.isAlive(); }
        @Override public long pid() { return actual.pid(); }
        @Override public ProcessHandle toHandle() { return actual.toHandle(); }
        @Override public Stream<ProcessHandle> descendants() { return actual.descendants(); }
        @Override public ProcessHandle.Info info() {
            var original = actual.info();
            return new ProcessHandle.Info() {
                public Optional<String> command() { return original.command(); }
                public Optional<String> commandLine() { return original.commandLine(); }
                public Optional<String[]> arguments() { return original.arguments(); }
                public Optional<Instant> startInstant() { return missingStart ? Optional.empty() : original.startInstant(); }
                public Optional<Duration> totalCpuDuration() { return original.totalCpuDuration(); }
                public Optional<String> user() { return original.user(); }
            };
        }
    }

    private Process launch(Path root) throws Exception {
        Path ready = root.resolve("child-ready");
        Process child = new ProcessBuilder(CrawlWorkerTest.java(root, WaitingChild.class.getName(), ready.toString()))
            .redirectErrorStream(true).redirectOutput(root.resolve("child.log").toFile()).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        if (!Files.exists(ready)) {
            child.destroyForcibly();
            child.waitFor(5, TimeUnit.SECONDS);
            fail("Owned fixture failed to publish readiness: " + Files.readString(root.resolve("child.log")));
        }
        return child;
    }

    private Object owned(Process process, Path lock) throws Exception {
        var type = Class.forName(CrawlWorker.class.getName() + "$OwnedChild");
        var constructor = type.getDeclaredConstructor(Process.class, Path.class, Map.class);
        constructor.setAccessible(true);
        return constructor.newInstance(process, lock, WorkerOwnership.intent(lock, "LAUNCHING"));
    }

    private void finish(Object owner) throws Exception {
        var method = owner.getClass().getDeclaredMethod("finish");
        method.setAccessible(true);
        method.invoke(owner);
    }

    private void cleanupExactOwned(Process actual, Instant start) throws Exception {
        if (actual.isAlive()) {
            assertEquals("Do not signal a reused/foreign birth", start, actual.info().startInstant().orElseThrow());
            actual.destroyForcibly();
        }
        assertTrue("Direct parent must collect fixture exit", actual.waitFor(5, TimeUnit.SECONDS));
    }

    @Test(timeout = 25_000)
    public void ignoredGracefulSignalEscalatesThroughOwnedProcessAndCollectsExitBeforeStopped() throws Exception {
        Path root = temporary.newFolder().toPath(), lock = root.resolve("worker.lock");
        Process actual = launch(root);
        Instant start = actual.info().startInstant().orElseThrow();
        var controlled = new ControlledProcess(actual, false);
        try {
            Object owner = owned(controlled, lock);
            long before = System.nanoTime();
            finish(owner);
            assertTrue("Cleanup exceeded its declared bounded phases",
                System.nanoTime() - before < TimeUnit.SECONDS.toNanos(CrawlWorker.CLEANUP_BUDGET_SECONDS + 3));
            assertEquals(1, controlled.graceful.get());
            assertTrue(controlled.forced.get() >= 1);
            assertTrue("Owner must await forced child exit", controlled.waits.get() >= 2);
            assertFalse(actual.isAlive());
            var marker = WorkerOwnership.read(lock);
            assertEquals("STOPPED", marker.get("phase"));
            assertEquals(true, marker.get("cleanup_confirmed"));
            assertEquals(actual.exitValue(), ((Number) marker.get("exit_code")).intValue());
            CrawlWorker.requireAvailable(lock);
            int signals = controlled.graceful.get() + controlled.forced.get();
            finish(owner);
            assertEquals("Completed cleanup is idempotent", signals, controlled.graceful.get() + controlled.forced.get());
        } finally { cleanupExactOwned(actual, start); }
    }

    @Test(timeout = 25_000)
    public void missingStartInformationNeverAuthorizesSignalOrStoppedProof() throws Exception {
        Path root = temporary.newFolder().toPath(), lock = root.resolve("worker.lock");
        Process actual = launch(root);
        Instant start = actual.info().startInstant().orElseThrow();
        var controlled = new ControlledProcess(actual, true);
        try {
            finish(owned(controlled, lock));
            assertEquals(0, controlled.graceful.get());
            assertEquals(0, controlled.forced.get());
            assertTrue("Unverified owned child must remain alive until exact fixture cleanup", actual.isAlive());
            var marker = WorkerOwnership.read(lock);
            assertEquals("UNKNOWN", marker.get("phase"));
            assertEquals(false, marker.get("cleanup_confirmed"));
            assertFalse(marker.containsKey("exit_code"));
            assertThrows(java.io.IOException.class, () -> CrawlWorker.requireAvailable(lock));
        } finally { cleanupExactOwned(actual, start); }
    }
}
