package dev.onionall.brawler.research;

import dev.onionall.brawler.archive.ArchiveStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Independent owner contracts backed by one real disposable ArchiveStore.
 *
 * <p>Latches control document completion without timing sleeps. Acceptance,
 * cancellation and stale publication are inspected directly in the existing H2
 * research registry. Restart means a newly opened store/owner, not power loss,
 * a second PID namespace or a generated crawler lifecycle qualification.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ArchiveTaskOwnerTest {
    private static final String URL =
        "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";

    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private record Source(Path archive, String job, String page, String snapshot) {}

    private Source source() throws Exception {
        Path archive = temporary.newFolder().toPath();
        try (var store = new ArchiveStore(archive)) {
            String job = (String) store.createPlan(List.of(URL), 0, 1, "owner-contract-fixture").get("plan_id");
            store.approvePlan(job);
            var page = store.importHtml(job, URL,
                "<html><title>Owner fixture</title><body>Pinned local evidence</body></html>"
                    .getBytes(StandardCharsets.UTF_8), List.of());
            return new Source(archive, job, (String) page.get("page_id"), (String) page.get("snapshot_id"));
        }
    }

    @FunctionalInterface private interface IoCall<T> { T get() throws IOException; }
    private static <T> T io(IoCall<T> call) {
        try { return call.get(); } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    /** Owns exactly one store; owner.close is responsible for closing it. */
    private static final class Backend implements ArchiveTaskOwner.Backend {
        final ArchiveStore store;
        final boolean block;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch returned = new CountDownLatch(1);
        final CountDownLatch callbackRead = new CountDownLatch(1);
        final AtomicBoolean documentReturned = new AtomicBoolean();
        final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
        final List<String> committedStates = java.util.Collections.synchronizedList(new ArrayList<>());
        volatile Thread worker;
        volatile boolean closed;

        Backend(Path archive, boolean block) throws IOException {
            this.store = new ArchiveStore(archive);
            this.block = block;
        }

        @Override public boolean exists(String id) { return io(() -> store.researchSessionExists(id)); }
        @Override public Map<String, Object> load(String id) {
            Map<String, Object> value = io(() -> store.researchSession(id));
            if (documentReturned.get() && Thread.currentThread() == worker) callbackRead.countDown();
            return value;
        }
        @Override public Map<String, Object> create(Map<String, ? extends Object> value) {
            return io(() -> store.createResearchSession(value));
        }
        @Override public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> value) {
            var saved = io(() -> store.updateResearchSession(id, revision, value));
            for (var task : tasks(saved)) committedStates.add((String) task.get("state"));
            return saved;
        }
        @Override public Map<String, Object> page(String id) { return io(() -> store.page(id)); }
        @Override public Map<String, Object> document(String id) {
            Map<String, Object> result = io(() -> store.researchDocument(id));
            worker = Thread.currentThread();
            // Restrict observation to this owned worker; never replace the JVM-wide handler.
            worker.setUncaughtExceptionHandler((thread, failure) -> workerFailure.set(failure));
            entered.countDown();
            try {
                if (block && !release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Document gate timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Document fixture interrupted", interrupted);
            } finally {
                documentReturned.set(true);
                returned.countDown();
            }
            return result;
        }
        @Override public void close() throws IOException { closed = true; store.close(); }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tasks(Map<String, ? extends Object> registry) {
        return (List<Map<String, Object>>) registry.get("tasks");
    }

    private static Map<String, Object> durable(Backend backend, String id) {
        return tasks(backend.load(ArchiveTaskOwner.REGISTRY)).stream()
            .filter(task -> id.equals(task.get("task_id"))).findFirst().orElseThrow();
    }

    @Test(timeout = 20_000)
    public void acceptanceCommitsBeforeDocumentAndIdempotencyCannotChangePinnedPayload() throws Exception {
        Source source = source();
        Backend backend = new Backend(source.archive, true);
        try (var owner = new ArchiveTaskOwner(backend)) {
            var accepted = owner.submit("accept-key", source.page, source.snapshot);
            String id = (String) accepted.get("task_id");
            assertEquals("ACCEPTED", accepted.get("state"));
            assertTrue(backend.entered.await(5, TimeUnit.SECONDS));
            assertTrue(backend.committedStates.contains("ACCEPTED"));
            assertEquals("RUNNING", durable(backend, id).get("state"));
            assertEquals(source.job, durable(backend, id).get("job_id"));
            assertFalse(durable(backend, id).containsKey("result"));
            assertEquals(id, owner.submit("accept-key", source.page, source.snapshot).get("task_id"));
            assertThrows(IllegalArgumentException.class,
                () -> owner.submit("accept-key", source.page, UUID.randomUUID().toString()));
            assertEquals(1, tasks(backend.load(ArchiveTaskOwner.REGISTRY)).size());
            backend.release.countDown();
            assertEquals("COMPLETED", owner.await(id, 3000).get("state"));
            assertEquals(source.snapshot, ((Map<?, ?>) owner.result(id).get("result")).get("snapshot_id"));
            assertEquals(false, owner.status(id).get("crawl_completed_verified"));
        } finally { backend.release.countDown(); }
        assertTrue(backend.closed);
    }

    @Test(timeout = 20_000)
    public void cancellationWhileDocumentIsBlockedDiscardsLateResultAndKeepsSource() throws Exception {
        Source source = source();
        Backend backend = new Backend(source.archive, true);
        try (var owner = new ArchiveTaskOwner(backend)) {
            String id = (String) owner.submit("cancel-key", source.page, source.snapshot).get("task_id");
            assertTrue(backend.entered.await(5, TimeUnit.SECONDS));
            assertEquals("CANCELLED", owner.cancel(id).get("state"));
            backend.release.countDown();
            assertTrue(backend.returned.await(5, TimeUnit.SECONDS));
            // The next task executes on the same single worker only after the late callback settles.
            String next = (String) owner.submit("after-cancel", source.page, source.snapshot).get("task_id");
            assertEquals("COMPLETED", owner.await(next, 3000).get("state"));
            assertEquals("CANCELLED", durable(backend, id).get("state"));
            assertFalse(durable(backend, id).containsKey("result"));
            assertFalse(owner.result(id).containsKey("result"));
            assertEquals(source.snapshot, backend.page(source.page).get("snapshot_id"));
        } finally { backend.release.countDown(); }
    }

    @Test(timeout = 20_000)
    public void newOwnerReopensSameIdsAndCompletedResultsWithoutReexecutingDocument() throws Exception {
        Source source = source();
        String id;
        Map<?, ?> result;
        Backend first = new Backend(source.archive, false);
        try (var owner = new ArchiveTaskOwner(first)) {
            id = (String) owner.submit("restart-key", source.page, source.snapshot).get("task_id");
            assertEquals("COMPLETED", owner.await(id, 3000).get("state"));
            result = (Map<?, ?>) owner.result(id).get("result");
        }
        assertTrue(first.closed);
        Backend second = new Backend(source.archive, false);
        try (var owner = new ArchiveTaskOwner(second)) {
            assertEquals("COMPLETED", owner.status(id).get("state"));
            assertEquals(result, owner.result(id).get("result"));
            assertEquals(id, owner.submit("restart-key", source.page, source.snapshot).get("task_id"));
            assertEquals(1L, second.entered.getCount());
        }
        assertTrue(second.closed);
    }

    @Test(timeout = 20_000)
    public void externallyAdvancedRegistryFencesDelayedWorkerPublication() throws Exception {
        Source source = source();
        Backend backend = new Backend(source.archive, true);
        try (var owner = new ArchiveTaskOwner(backend)) {
            String id = (String) owner.submit("stale-key", source.page, source.snapshot).get("task_id");
            assertTrue(backend.entered.await(5, TimeUnit.SECONDS));
            var current = backend.load(ArchiveTaskOwner.REGISTRY);
            var changed = new LinkedHashMap<>(current);
            changed.put("epoch", "new-authoritative-owner-fixture");
            changed.put("external_marker", "must-survive-old-callback");
            Map<String, Object> authoritative = backend.store.updateResearchSession(ArchiveTaskOwner.REGISTRY,
                ((Number) current.get("revision")).longValue(), changed);
            backend.release.countDown();
            assertTrue(backend.callbackRead.await(5, TimeUnit.SECONDS));
            // status takes the same monitor as publication, so callback has left its critical section.
            owner.status(id);
            assertEquals(authoritative, backend.load(ArchiveTaskOwner.REGISTRY));
            assertEquals("RUNNING", durable(backend, id).get("state"));
            assertFalse(durable(backend, id).containsKey("result"));
        } finally { backend.release.countDown(); }
    }

    @Test(timeout = 20_000)
    public void persistedRunningTaskReopensPausedUntilExplicitPureReadbackResume() throws Exception {
        Source source = source();
        String id = UUID.randomUUID().toString();
        try (var store = new ArchiveStore(source.archive)) {
            store.createResearchSession(Map.of("schema_version", 1, "session_id", ArchiveTaskOwner.REGISTRY,
                "kind", "archive-document-owner-v1", "epoch", "prior-owner", "tasks", List.of(Map.of(
                    "task_id", id, "key", "prior-running", "page_id", source.page, "snapshot_id", source.snapshot,
                    "job_id", source.job, "operation", "ARCHIVE_DOCUMENT", "state", "RUNNING", "attempt", 1,
                    "epoch", "prior-owner", "plan_version", 1))));
        }
        Backend backend = new Backend(source.archive, false);
        try (var owner = new ArchiveTaskOwner(backend)) {
            assertEquals("PAUSED", owner.status(id).get("state"));
            assertEquals("OWNER_RESTART_UNKNOWN", owner.status(id).get("reason"));
            assertEquals(1L, backend.entered.getCount());
            owner.resume(id);
            assertEquals("COMPLETED", owner.await(id, 3000).get("state"));
            assertEquals(2, ((Number) durable(backend, id).get("attempt")).intValue());
            assertEquals(source.snapshot, ((Map<?, ?>) owner.result(id).get("result")).get("snapshot_id"));
        }
    }
}
