package dev.onionall.brawler.research;

import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tools.OnionSmoke;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * Independent C200 small-correctness controls: one real H2 owner, two distinct
 * approved snapshot jobs, and a verified-read barrier outside the JDBC monitor.
 * Executor rejection is injected into the actual owner queue; no alternative
 * executor, crawler, network or fabricated source evidence is supplied.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ArchiveOwnerConcurrencyTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private record Source(String page, String snapshot, String hash, String job) {}

    private static final class Backend implements ArchiveTaskOwner.Backend {
        final ArchiveStore store;
        final CountDownLatch slowEntered = new CountDownLatch(1), releaseSlow = new CountDownLatch(1);
        final CountDownLatch twoSlowEntered = new CountDownLatch(2);
        String blockedPage;
        String failedPage;
        Backend(Path root) throws IOException { store = new ArchiveStore(root); }
        public boolean exists(String id) throws IOException { return store.researchSessionExists(id); }
        public Map<String, Object> load(String id) throws IOException { return store.researchSession(id); }
        public Map<String, Object> create(Map<String, ? extends Object> value) throws IOException { return store.createResearchSession(value); }
        public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> value) throws IOException {
            return store.updateResearchSession(id, revision, value);
        }
        public Map<String, Object> page(String id) throws IOException { return store.page(id); }
        public Map<String, Object> document(String id) throws IOException {
            // The real hash-verified read has returned before the slow barrier.
            // Its JDBC monitor is released; this gate must not lock out another job.
            Map<String, Object> document = store.researchDocument(id);
            if (id.equals(failedPage)) throw new IOException("PRIVATE_SYNTHETIC_WORKER_FAILURE");
            if (id.equals(blockedPage)) {
                slowEntered.countDown();
                twoSlowEntered.countDown();
                try {
                    if (!releaseSlow.await(10, TimeUnit.SECONDS)) throw new IOException("Owned slow-read fixture deadline");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw new IOException("Owned slow-read interrupted", e);
                }
            }
            return document;
        }
        public void close() throws IOException { store.close(); }
    }

    private Source source(Backend backend, String suffix) throws Exception {
        String url = "http://" + OnionSmoke.HOST + "/c200/" + suffix;
        String job = (String) backend.store.createPlan(List.of(url), 0, 1, "owned-c200-manual-fixture").get("plan_id");
        backend.store.approvePlan(job);
        var saved = backend.store.importHtml(job, url, ("<html><title>Independent " + suffix +
            " evidence</title><body>C200_SOURCE_" + suffix + " only.</body></html>").getBytes(StandardCharsets.UTF_8), List.of());
        assertEquals("MANUAL_IMPORT", saved.get("source_kind"));
        var page = backend.store.page((String) saved.get("page_id"));
        return new Source((String) page.get("page_id"), (String) page.get("snapshot_id"), (String) page.get("content_hash"), job);
    }

    @SuppressWarnings("unchecked") private static Map<String, Object> result(ArchiveTaskOwner owner, String id) {
        return (Map<String, Object>) owner.result(id).get("result");
    }

    @Test(timeout = 20_000)
    public void independentFastSnapshotCompletesWhileVerifiedSlowReadRemainsBlocked() throws Exception {
        var backend = new Backend(temporary.newFolder().toPath().resolve("archive"));
        Source slow = source(backend, "slow"), fast = source(backend, "fast");
        assertNotEquals(slow.job, fast.job);
        backend.blockedPage = slow.page;
        try (var owner = new ArchiveTaskOwner(backend)) {
            try {
                String slowId = (String) owner.submit("independent-slow", slow.page, slow.snapshot).get("task_id");
                assertTrue(backend.slowEntered.await(5, TimeUnit.SECONDS));
                String fastId = (String) owner.submit("independent-fast", fast.page, fast.snapshot).get("task_id");
                assertEquals("Slow independent read must not block the second snapshot", "COMPLETED", owner.await(fastId, 3000).get("state"));
                assertEquals("RUNNING", owner.status(slowId).get("state"));
                assertEquals(fast.job, result(owner, fastId).get("job_id"));
                assertEquals(fast.snapshot, result(owner, fastId).get("snapshot_id"));
                assertEquals(fast.hash, result(owner, fastId).get("content_hash"));
                assertFalse(result(owner, fastId).toString().contains("C200_SOURCE_slow"));
                backend.releaseSlow.countDown();
                assertEquals("COMPLETED", owner.await(slowId, 3000).get("state"));
                assertEquals(slow.hash, result(owner, slowId).get("content_hash"));
            } finally { backend.releaseSlow.countDown(); }
        }
    }

    @Test(timeout = 20_000)
    public void executorRejectionReturnsDurablePausedIdentityAndExplicitNewOwnerResumeCompletes() throws Exception {
        Path archive = temporary.newFolder().toPath().resolve("archive");
        var backend = new Backend(archive);
        Source source = source(backend, "rejection");
        String acceptedId;
        try (var owner = new ArchiveTaskOwner(backend)) {
            var field = ArchiveTaskOwner.class.getDeclaredField("executor"); field.setAccessible(true);
            ((ThreadPoolExecutor) field.get(owner)).shutdown();
            Map<String, Object> accepted = owner.submit("rejected-executor-accepted-key", source.page, source.snapshot);
            acceptedId = (String) accepted.get("task_id");
            assertNotNull("Acceptance must retain a retryable identity", acceptedId);
            assertEquals("PAUSED", accepted.get("state"));
            assertEquals("EXECUTOR_UNAVAILABLE", accepted.get("reason"));
            assertEquals(acceptedId, owner.submit("rejected-executor-accepted-key", source.page, source.snapshot).get("task_id"));
            var durable = backend.load(ArchiveTaskOwner.REGISTRY);
            @SuppressWarnings("unchecked") var tasks = (List<Map<String, Object>>) durable.get("tasks");
            assertEquals(1, tasks.size()); assertEquals(acceptedId, tasks.getFirst().get("task_id"));
            assertEquals("PAUSED", tasks.getFirst().get("state"));
            assertFalse(tasks.getFirst().containsKey("result"));
        }
        try (var owner = new ArchiveTaskOwner(new Backend(archive))) {
            assertEquals("PAUSED", owner.status(acceptedId).get("state"));
            owner.resume(acceptedId);
            assertEquals("COMPLETED", owner.await(acceptedId, 3000).get("state"));
            assertEquals(source.hash, result(owner, acceptedId).get("content_hash"));
            assertEquals(source.snapshot, result(owner, acceptedId).get("snapshot_id"));
            assertEquals(source.job, result(owner, acceptedId).get("job_id"));
        }
    }

    @Test(timeout = 20_000)
    public void failedOfflineWorkerReleasesCapacityAndKeepsOtherPinnedResultsIndependent() throws Exception {
        var backend = new Backend(temporary.newFolder().toPath().resolve("archive"));
        Source broken = source(backend, "broken"), valid = source(backend, "valid");
        backend.failedPage = broken.page;
        try (var owner = new ArchiveTaskOwner(backend, 1)) {
            String failed = (String) owner.submit("broken-worker", broken.page, broken.snapshot).get("task_id");
            assertEquals("FAILED", owner.await(failed, 3000).get("state"));
            assertFalse(owner.result(failed).containsKey("result"));
            assertFalse(owner.result(failed).toString().contains("PRIVATE_SYNTHETIC"));
            String next = (String) owner.submit("next-worker", valid.page, valid.snapshot).get("task_id");
            assertEquals("COMPLETED", owner.await(next, 3000).get("state"));
            assertEquals(valid.hash, result(owner, next).get("content_hash"));
            assertEquals(valid.snapshot, result(owner, next).get("snapshot_id"));
            assertEquals("FAILED", owner.status(failed).get("state"));
        }
    }

    @Test(timeout = 30_000)
    public void mixedBatchAndTaskQueueSaturationRetainsEveryAcceptedIdentityForExplicitResume() throws Exception {
        var backend = new Backend(temporary.newFolder().toPath().resolve("archive"));
        Source slow = source(backend, "held"), fast = source(backend, "queued");
        backend.blockedPage = slow.page;
        try (var owner = new ArchiveTaskOwner(backend)) {
            var tasks = new java.util.ArrayList<String>();
            var paused = new java.util.ArrayList<String>();
            var batches = new java.util.ArrayList<String>();
            try {
                tasks.add((String) owner.submit("held-first", slow.page, slow.snapshot).get("task_id"));
                tasks.add((String) owner.submit("held-second", slow.page, slow.snapshot).get("task_id"));
                assertTrue("Both actual owner workers must reach the independent barrier", backend.twoSlowEntered.await(5, TimeUnit.SECONDS));
                byte[] manifest = ("{\"batchId\":\"C200_QUEUE\",\"executionProfile\":\"bounded-research\",\"objectives\":[" +
                    "{\"id\":\"QUEUED\",\"query\":\"local fixture\",\"intent\":\"DOCUMENTATION_RESEARCH\"," +
                    "\"requirements\":{\"sourceTypes\":[\"DOCUMENTATION\"],\"extract\":[\"TEXT\"]}," +
                    "\"sourcePolicy\":\"approved-sources\",\"downloadPolicy\":\"DISCOVER_ONLY\"}]}").getBytes(StandardCharsets.UTF_8);
                var batchOwner = owner.getBatches();
                for (int i = 0; i < 8; i++) {
                    var accepted = batchOwner.submit("batch-queue-" + i, manifest,
                        List.of(Map.of("id", "QUEUED", "page_id", fast.page, "snapshot_id", fast.snapshot)));
                    batches.add((String) accepted.get("batch_id"));
                }
                // Eight batch runnables and thirty task runnables cannot fit the
                // existing queue of 32. Rejected dispatch must retain PAUSED IDs.
                for (int i = 0; i < 30; i++) {
                    var accepted = owner.submit("task-queue-" + i, fast.page, fast.snapshot);
                    String id = (String) accepted.get("task_id");
                    tasks.add(id);
                    if ("PAUSED".equals(accepted.get("state"))) {
                        assertEquals("EXECUTOR_UNAVAILABLE", accepted.get("reason")); paused.add(id);
                    } else assertEquals("ACCEPTED", accepted.get("state"));
                }
                assertFalse("Mixed workload must actually hit dispatch saturation", paused.isEmpty());
                var field = ArchiveTaskOwner.class.getDeclaredField("executor"); field.setAccessible(true);
                assertEquals(32, ((ThreadPoolExecutor) field.get(owner)).getQueue().size());
                assertEquals(32, new java.util.HashSet<>(tasks).size());
                assertThrows(IllegalArgumentException.class, () -> owner.submit("beyond-record-cap", fast.page, fast.snapshot));
                backend.releaseSlow.countDown();
                for (String id : tasks) {
                    if (!paused.contains(id)) assertEquals("COMPLETED", owner.await(id, 3000).get("state"));
                }
                for (String id : batches) assertEquals("COMPLETED", batchOwner.await(id, 1000).get("state"));
                for (String id : paused) {
                    assertEquals("PAUSED", owner.status(id).get("state")); owner.resume(id);
                    assertEquals("COMPLETED", owner.await(id, 3000).get("state"));
                    assertEquals(fast.hash, result(owner, id).get("content_hash"));
                }
            } finally { backend.releaseSlow.countDown(); }
        }
    }
}
