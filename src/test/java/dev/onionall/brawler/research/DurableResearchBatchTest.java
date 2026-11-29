package dev.onionall.brawler.research;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Independent durable-batch contracts with a strict detached in-memory CAS backend.
 *
 * <p>The frozen 200-entry corpus exercises existing manifest validation and pure
 * archived-document projections. Fake source metadata is not a persisted H2/blob,
 * CRAWLER, network, scheduler, process-restart or full research acceptance proof.
 * Manual executor/latch gates establish commit and cancellation boundaries without sleeps.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class DurableResearchBatchTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final String ORIGIN = "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion";

    private static JsonNode tree(Object value) { return JSON.valueToTree(value); }
    private static Map<String, Object> cloneMap(Map<String, ? extends Object> value) { return JSON.convertValue(value, MAP); }
    private static String uuid(String name) { return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString(); }
    private static byte[] frozen() throws Exception {
        try (var input = DurableResearchBatchTest.class.getResourceAsStream("/research/batch/offline-200.json")) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }
    private static byte[] manifest(int count) throws Exception {
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(frozen());
        var objectives = root.putArray("objectives");
        JsonNode original = JSON.readTree(frozen()).required("objectives");
        for (int i = 0; i < count; i++) objectives.add(original.get(i));
        return JSON.writeValueAsBytes(root);
    }
    private static List<Map<String, Object>> bindings(byte[] manifest, Backend backend) throws Exception {
        var result = new ArrayList<Map<String, Object>>();
        for (JsonNode objective : JSON.readTree(manifest).required("objectives")) {
            String id = objective.required("id").asText();
            var page = backend.addPage(id);
            result.add(Map.of("id", id, "page_id", page.get("page_id"), "snapshot_id", page.get("snapshot_id")));
        }
        return result;
    }

    private static final class ManualExecutor implements Executor {
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();
        @Override public synchronized void execute(Runnable task) { queue.add(task); }
        synchronized int size() { return queue.size(); }
        void runNext() {
            Runnable task;
            synchronized (this) { task = queue.remove(); }
            task.run();
        }
    }

    private static final class Backend implements ArchiveTaskOwner.Backend {
        final Map<String, Map<String, Object>> registry = new HashMap<>();
        final Map<String, Map<String, Object>> pages = new HashMap<>();
        final Map<String, AtomicInteger> reads = new HashMap<>();
        final Set<String> failures = new HashSet<>();
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger loads = new AtomicInteger();
        volatile boolean failWrites;
        volatile boolean failAfterDocument;
        volatile String blockPage;
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        boolean closed;
        Map<String, Object> addPage(String id) throws Exception {
            String page = uuid("page:" + id);
            if (pages.containsKey(page)) return pages.get(page);
            String text = ("Pinned Ω " + id + " evidence. ").repeat(30);
            var source = new LinkedHashMap<String, Object>();
            source.put("page_id", page); source.put("snapshot_id", uuid("snapshot:" + id));
            source.put("job_id", uuid("job:" + id)); source.put("canonical_url", ORIGIN + "/batch/" + id);
            source.put("content_hash", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))));
            source.put("source_kind", "MANUAL_IMPORT"); source.put("text", text);
            pages.put(page, source); reads.put(page, new AtomicInteger());
            return source;
        }
        @Override public synchronized boolean exists(String id) { return registry.containsKey(id); }
        @Override public synchronized Map<String, Object> load(String id) throws IOException {
            loads.incrementAndGet();
            if (!registry.containsKey(id)) throw new IOException("Unknown fixture registry");
            return cloneMap(registry.get(id));
        }
        @Override public synchronized Map<String, Object> create(Map<String, ? extends Object> value) throws IOException {
            String id = (String) value.get("session_id");
            if (registry.containsKey(id)) throw new IOException("Duplicate fixture registry");
            var stored = cloneMap(value); stored.put("revision", 0L); registry.put(id, stored); writes.incrementAndGet();
            return cloneMap(stored);
        }
        @Override public synchronized Map<String, Object> save(String id, long revision, Map<String, ? extends Object> value) throws IOException {
            if (failWrites) throw new IOException("PRIVATE_STORAGE_FAULT_DETAILS_MUST_NOT_ESCAPE");
            if (((Number) registry.get(id).get("revision")).longValue() != revision) throw new IOException("Stale fixture CAS");
            var stored = cloneMap(value); stored.put("revision", revision + 1); registry.put(id, stored); writes.incrementAndGet();
            return cloneMap(stored);
        }
        @Override public synchronized Map<String, Object> page(String id) throws IOException {
            if (!pages.containsKey(id)) throw new IOException("Unknown fixture page");
            return cloneMap(pages.get(id));
        }
        @Override public Map<String, Object> document(String id) throws IOException {
            var value = page(id);
            reads.get(id).incrementAndGet();
            if (id.equals(blockPage)) {
                entered.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Fixture gate timeout"); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
            }
            if (failures.contains(id)) throw new IOException("PRIVATE_RAW_FAILURE_MUST_NOT_ESCAPE");
            if (failAfterDocument) failWrites = true;
            return value;
        }
        @Override public void close() { closed = true; }
        int totalReads() { return reads.values().stream().mapToInt(AtomicInteger::get).sum(); }
    }

    @Test public void batchFindingIdentifiesTheObservedPageWhenDiscoveryHasAReferrer() throws Exception {
        Backend backend = new Backend();
        ManualExecutor executor = new ManualExecutor();
        byte[] manifest = manifest(1);
        var binding = bindings(manifest, backend);
        var page = backend.pages.get((String) binding.getFirst().get("page_id"));
        page.put("source_url", ORIGIN + "/discovered-here");
        page.put("document_format", "HTML");
        var service = new DurableResearchBatch(backend, executor);
        String batch = (String) service.submit("referrer", manifest, binding).get("batch_id");
        executor.runNext();
        JsonNode evidence = tree(service.result(batch, 0, 1)).required("objectives").get(0).required("evidence");
        assertEquals(page.get("canonical_url"), evidence.required("observed_url").asText());
    }

    @Test public void incrementalByteBoundMatchesFullJsonReferenceAndDetachesUnicodeRows() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = frozen(); var bindings = bindings(manifest, backend);
        var owner = new DurableResearchBatch(backend, executor);
        String id = (String) owner.submit("byte-reference", manifest, bindings).get("batch_id");
        executor.runNext();
        @SuppressWarnings("unchecked") var batch = (Map<String, Object>) ((List<?>) backend.load(DurableResearchBatch.REGISTRY).get("batches")).get(0);
        @SuppressWarnings("unchecked") var targets = (List<Map<String, Object>>) batch.get("objectives");
        for (int i = 0; i < targets.size(); i++) {
            @SuppressWarnings("unchecked") var evidence = (Map<String, Object>) targets.get(i).get("evidence");
            evidence.put("excerpt", ("ΩЖ😀\\\"\n\t<>&" + i).repeat(75 + i % 11));
        }
        var view = DurableResearchBatch.class.getDeclaredMethod("view", Map.class, int.class, int.class, boolean.class);
        view.setAccessible(true);
        for (boolean result : List.of(false, true)) for (int cursor : List.of(0, 17, 150, 199, 200)) for (int limit : List.of(1, 7, 50)) {
            @SuppressWarnings("unchecked") var actual = (Map<String, Object>) view.invoke(owner, batch, cursor, limit, result);
            var expected = new ArrayList<Map<String, Object>>();
            for (int index = cursor; index < Math.min(targets.size(), cursor + limit); index++) {
                var row = new LinkedHashMap<>(targets.get(index)); row.remove("epoch");
                if (!result) row.remove("evidence");
                expected.add(row);
                var reference = new LinkedHashMap<>(actual);
                reference.put("objectives", expected);
                reference.put("next_cursor", cursor + expected.size() < targets.size() ? cursor + expected.size() : null);
                // Deliberately retain the old full-envelope encoder as the independent oracle.
                if (JSON.writeValueAsBytes(reference).length > 65536) { expected.remove(expected.size() - 1); break; }
            }
            assertEquals(JSON.readTree(JSON.writeValueAsBytes(expected)), tree(actual.get("objectives")));
            assertEquals(cursor + expected.size() < 200 ? cursor + expected.size() : null, actual.get("next_cursor"));
            assertEquals(200, ((Number) ((Map<?, ?>) actual.get("counts")).get("COMPLETED")).intValue());
            assertTrue(JSON.writeValueAsBytes(actual).length <= 65536);
            if (result && !expected.isEmpty()) {
                @SuppressWarnings("unchecked") var detached = (Map<String, Object>) ((Map<?, ?>) ((List<?>) actual.get("objectives")).get(0)).get("evidence");
                detached.put("excerpt", "caller mutation");
                assertNotEquals("caller mutation", ((Map<?, ?>) targets.get(cursor).get("evidence")).get("excerpt"));
            }
        }
    }

    @Test(timeout = 30_000)
    public void frozen200AcceptsBeforeExecutionAndAllExactIdentitiesSurvivePagedReadbackAndReopen() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = frozen(); var bindings = bindings(manifest, backend);
        var owner = new DurableResearchBatch(backend, executor);
        JsonNode accepted = tree(owner.submit("frozen-key", manifest, bindings));
        String id = accepted.required("batch_id").asText();
        assertEquals("ACCEPTED", accepted.required("state").asText());
        assertEquals("OFFLINE_ARCHIVE_BATCH", accepted.required("operation").asText());
        assertEquals(200, accepted.required("objective_count").asInt());
        assertEquals(0, backend.totalReads()); assertEquals(1, executor.size());
        JsonNode persisted = tree(backend.load(DurableResearchBatch.REGISTRY)).required("batches").get(0);
        assertEquals(200, persisted.required("objectives").size());
        assertEquals("Accepted plan must preserve actual queries/requirements/budgets", JSON.readTree(manifest), persisted.required("manifest"));
        var reversed = new ArrayList<>(bindings); Collections.reverse(reversed);
        assertEquals(id, owner.submit("frozen-key", manifest, reversed).get("batch_id"));
        assertEquals(1, executor.size());
        executor.runNext();
        JsonNode done = tree(owner.await(id, 0));
        assertEquals("COMPLETED", done.required("state").asText());
        assertEquals(200, done.required("counts").required("COMPLETED").asInt());
        assertEquals("NOT_GRANTED", done.required("source_approval").asText());
        assertFalse(done.required("acquisition_verified").asBoolean(true));
        assertFalse(done.required("crawl_completed_verified").asBoolean(true));
        assertEquals(200, backend.totalReads());
        var found = new ArrayList<String>();
        int cursor = 0;
        do {
            JsonNode page = tree(owner.result(id, cursor, 50));
            assertTrue(JSON.writeValueAsBytes(page).length <= 65536);
            assertTrue(page.required("objectives").size() <= 50);
            for (JsonNode row : page.required("objectives")) {
                found.add(row.required("id").asText());
                JsonNode evidence = row.required("evidence");
                assertEquals("MANUAL_IMPORT", evidence.required("source_kind").asText());
                assertEquals(row.required("snapshot_id"), evidence.required("snapshot_id"));
                assertEquals(row.required("content_hash"), evidence.required("content_hash"));
                assertEquals(row.required("canonical_url"), evidence.required("canonical_url"));
                assertTrue(evidence.required("excerpt_truncated").asBoolean());
                String excerpt = evidence.required("excerpt").asText();
                assertTrue(excerpt.codePointCount(0, excerpt.length()) <= 256);
                assertFalse(tree(owner.status(id, cursor, 50)).required("objectives").get(0).has("evidence"));
            }
            if (page.required("next_cursor").isNull()) break;
            int next = page.required("next_cursor").asInt(); assertTrue(next > cursor); cursor = next;
        } while (true);
        assertEquals(bindings.stream().map(row -> (String) row.get("id")).toList(), found);
        assertEquals(200, new HashSet<>(found).size());
        var reopenedExecutor = new ManualExecutor();
        var reopened = new DurableResearchBatch(backend, reopenedExecutor);
        assertEquals(id, reopened.submit("frozen-key", manifest, bindings).get("batch_id"));
        assertEquals("COMPLETED", reopened.status(id, 0, 1).get("state"));
        assertEquals(0, reopenedExecutor.size()); assertEquals(200, backend.totalReads());
        assertThrows(IllegalStateException.class, () -> owner.status(id, 0, 1));
        assertFalse("Batch must not close the borrowed backend", backend.closed);
    }

    @Test public void strictManifestBindingBudgetsAndConflictsNeverPartiallyAccept() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = manifest(2); var bindings = bindings(manifest, backend);
        var owner = new DurableResearchBatch(backend, executor);
        int before = backend.writes.get();
        assertThrows(IllegalArgumentException.class, () -> owner.submit("bad-missing", manifest, List.of(bindings.get(0))));
        assertThrows(IllegalArgumentException.class, () -> owner.submit("bad-duplicate", manifest, List.of(bindings.get(0), bindings.get(0))));
        var extra = new LinkedHashMap<>(bindings.get(0)); extra.put("command", "must-not-execute");
        assertThrows(IllegalArgumentException.class, () -> owner.submit("bad-field", manifest, List.of(extra, bindings.get(1))));
        var mismatched = new LinkedHashMap<>(bindings.get(0)); mismatched.put("snapshot_id", UUID.randomUUID().toString());
        assertThrows(IllegalArgumentException.class, () -> owner.submit("bad-snapshot", manifest, List.of(mismatched, bindings.get(1))));
        var badBudget = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(manifest);
        badBudget.putObject("budget").put("globalPages", 1);
        assertThrows(IllegalArgumentException.class, () -> owner.submit("bad-budget", JSON.writeValueAsBytes(badBudget), bindings));
        var unknown = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(manifest); unknown.put("shell", "denied");
        assertThrows(IllegalArgumentException.class, () -> owner.submit("bad-manifest", JSON.writeValueAsBytes(unknown), bindings));
        assertEquals(before, backend.writes.get()); assertEquals(0, executor.size());
        String id = (String) owner.submit("immutable", manifest, bindings).get("batch_id");
        int committed = backend.writes.get();
        assertThrows(IllegalArgumentException.class, () -> owner.submit("immutable", manifest, List.of(mismatched, bindings.get(1))));
        assertEquals(committed, backend.writes.get());
        assertEquals(id, owner.submit("immutable", manifest, bindings).get("batch_id"));
        assertThrows(IllegalArgumentException.class, () -> owner.status(id, 0, 51));
        assertThrows(IllegalArgumentException.class, () -> owner.result(id, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> owner.await(id, 1001));
    }

    @Test public void oneFailureOrIndividualCancellationKeepsOtherObjectiveResults() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = manifest(3); var bindings = bindings(manifest, backend);
        backend.failures.add((String) bindings.get(1).get("page_id"));
        var owner = new DurableResearchBatch(backend, executor);
        String id = (String) owner.submit("partial", manifest, bindings).get("batch_id");
        executor.runNext();
        JsonNode result = tree(owner.result(id, 0, 50));
        assertEquals("FAILED", result.required("state").asText());
        assertEquals(2, result.required("counts").required("COMPLETED").asInt());
        assertEquals(1, result.required("counts").required("FAILED").asInt());
        assertFalse(result.toString().contains("PRIVATE_RAW_FAILURE"));
        assertTrue(result.required("objectives").get(0).has("evidence"));
        assertTrue(result.required("objectives").get(2).has("evidence"));
        String cancelled = (String) owner.submit("individual-cancel", manifest, bindings).get("batch_id");
        owner.cancel(cancelled, (String) bindings.get(1).get("id"));
        executor.runNext();
        JsonNode second = tree(owner.result(cancelled, 0, 50));
        assertEquals("COMPLETED", second.required("state").asText());
        assertEquals(2, second.required("counts").required("COMPLETED").asInt());
        assertEquals(1, second.required("counts").required("CANCELLED").asInt());
        assertFalse(second.required("objectives").get(1).has("evidence"));
    }

    @Test(timeout = 15_000)
    public void cancellationFencesBlockedLateCallbackWithoutStartingOtherObjectives() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = manifest(3); var bindings = bindings(manifest, backend);
        backend.blockPage = (String) bindings.get(0).get("page_id");
        var owner = new DurableResearchBatch(backend, executor);
        String id = (String) owner.submit("cancel-late", manifest, bindings).get("batch_id");
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> { try { executor.runNext(); } catch (Throwable failure) { error.set(failure); } });
        worker.start();
        try {
            assertTrue(backend.entered.await(5, TimeUnit.SECONDS));
            assertEquals("CANCELLED", owner.cancel(id, null).get("state"));
        } finally { backend.release.countDown(); worker.join(5000); }
        assertFalse(worker.isAlive()); assertNull(error.get());
        JsonNode result = tree(owner.result(id, 0, 50));
        assertEquals(3, result.required("counts").required("CANCELLED").asInt());
        for (JsonNode row : result.required("objectives")) assertFalse(row.has("evidence"));
        assertEquals(1, backend.totalReads());
    }

    @Test(timeout = 15_000)
    public void newEpochPausesRunningBatchAndResumeReadsOnlyIncompleteObjectives() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = manifest(12); var bindings = bindings(manifest, backend);
        // The first ten projections form one durable group. Block objective eleven
        // to distinguish committed evidence from the pure read currently in flight.
        backend.blockPage = (String) bindings.get(10).get("page_id");
        var first = new DurableResearchBatch(backend, executor);
        String id = (String) first.submit("restart", manifest, bindings).get("batch_id");
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread worker = new Thread(() -> { try { executor.runNext(); } catch (Throwable failure) { error.set(failure); } });
        worker.start();
        try {
            assertTrue(backend.entered.await(5, TimeUnit.SECONDS));
            JsonNode beforeTakeover = tree(first.result(id, 0, 50)).required("objectives");
            var committedBytes = new ArrayList<byte[]>();
            JsonNode durableBefore = tree(backend.load(DurableResearchBatch.REGISTRY)).required("batches").get(0).required("objectives");
            for (int i = 0; i < 10; i++) {
                JsonNode completed = beforeTakeover.get(i);
                assertEquals("COMPLETED", completed.required("state").asText());
                assertEquals(bindings.get(i).get("id"), completed.required("id").asText());
                assertEquals(bindings.get(i).get("snapshot_id"), completed.required("evidence").required("snapshot_id").asText());
                assertEquals("COMPLETED", durableBefore.get(i).required("state").asText());
                assertEquals(completed.required("evidence"), durableBefore.get(i).required("evidence"));
                committedBytes.add(JSON.writeValueAsBytes(completed));
            }
            var nextExecutor = new ManualExecutor(); var restarted = new DurableResearchBatch(backend, nextExecutor);
            assertEquals("PAUSED", restarted.status(id, 0, 50).get("state"));
            assertEquals(0, nextExecutor.size());
            backend.release.countDown(); worker.join(5000);
            assertFalse(worker.isAlive()); assertNull(error.get());
            JsonNode reopened = tree(restarted.result(id, 0, 50)).required("objectives");
            for (int i = 0; i < 10; i++) assertArrayEquals("Takeover changed committed objective " + i,
                committedBytes.get(i), JSON.writeValueAsBytes(reopened.get(i)));
            assertThrows(IllegalStateException.class, () -> first.cancel(id, null));
            backend.blockPage = null;
            restarted.resume(id); assertEquals(1, nextExecutor.size()); nextExecutor.runNext();
            assertEquals("COMPLETED", restarted.status(id, 0, 50).get("state"));
            JsonNode resumed = tree(restarted.result(id, 0, 50)).required("objectives");
            assertEquals(12, resumed.size());
            for (int i = 0; i < 10; i++) {
                assertArrayEquals("Resume changed committed objective " + i, committedBytes.get(i), JSON.writeValueAsBytes(resumed.get(i)));
                assertEquals("Committed objective was replayed", 1, backend.reads.get(bindings.get(i).get("page_id")).get());
            }
            for (int i = 0; i < 12; i++) {
                assertEquals(bindings.get(i).get("id"), resumed.get(i).required("id").asText());
                assertEquals(bindings.get(i).get("snapshot_id"), resumed.get(i).required("evidence").required("snapshot_id").asText());
            }
            assertEquals(2, backend.reads.get(bindings.get(10).get("page_id")).get());
            assertEquals(1, backend.reads.get(bindings.get(11).get("page_id")).get());
        } finally { backend.release.countDown(); worker.join(5000); }
    }

    @Test public void executorRejectionIsDurablyPausedAndBatchCountRemainsBounded() throws Exception {
        Backend backend = new Backend(); byte[] manifest = manifest(1); var bindings = bindings(manifest, backend);
        var rejected = new DurableResearchBatch(backend, task -> { throw new RejectedExecutionException("fixture"); });
        JsonNode paused = tree(rejected.submit("rejected", manifest, bindings));
        assertEquals("PAUSED", paused.required("state").asText());
        assertEquals("EXECUTOR_UNAVAILABLE", paused.required("reason").asText());
        ManualExecutor executor = new ManualExecutor(); var owner = new DurableResearchBatch(backend, executor);
        owner.resume(paused.required("batch_id").asText()); executor.runNext();
        assertEquals("COMPLETED", owner.status(paused.required("batch_id").asText(), 0, 1).get("state"));
        for (int i = 1; i < 8; i++) owner.submit("capacity-" + i, manifest, bindings);
        int writes = backend.writes.get();
        assertThrows(IllegalArgumentException.class, () -> owner.submit("ninth-batch", manifest, bindings));
        assertEquals(writes, backend.writes.get());
        assertEquals(8, tree(backend.load(DurableResearchBatch.REGISTRY)).required("batches").size());
    }

    @Test(timeout = 15_000)
    public void executorInterruptionPausesIncompleteWorkInsteadOfFailingAndContinuingAfterShutdown() throws Exception {
        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        byte[] manifest = manifest(3); var bindings = bindings(manifest, backend);
        backend.blockPage = (String) bindings.get(0).get("page_id");
        var owner = new DurableResearchBatch(backend, executor);
        String id = (String) owner.submit("interrupt", manifest, bindings).get("batch_id");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> { try { executor.runNext(); } catch (Throwable error) { failure.set(error); } });
        worker.start();
        try {
            assertTrue(backend.entered.await(5, TimeUnit.SECONDS));
            worker.interrupt(); worker.join(5000);
            assertFalse(worker.isAlive()); assertNull(failure.get());
            JsonNode paused = tree(owner.result(id, 0, 50));
            assertEquals("PAUSED", paused.required("state").asText());
            assertEquals("EXECUTOR_INTERRUPTED", paused.required("reason").asText());
            assertEquals("PAUSED", paused.required("objectives").get(0).required("state").asText());
            assertEquals(1, backend.totalReads());
            for (JsonNode row : paused.required("objectives")) assertFalse(row.has("evidence"));
            backend.blockPage = null; owner.resume(id); executor.runNext();
            assertEquals("COMPLETED", owner.status(id, 0, 50).get("state"));
            assertEquals(4, backend.totalReads());
        } finally { backend.release.countDown(); worker.join(5000); }
    }

    @Test public void realArchiveDocumentProjectionProducesPinnedExcerptWithoutOwningBackendLifetime() throws Exception {
        Path root = temporary.newFolder().toPath();
        try (var store = new ArchiveStore(root)) {
            String url = ORIGIN + "/real-batch-source";
            String job = (String) store.createPlan(List.of(url), 0, 1, "real-batch-projection-fixture").get("plan_id");
            store.approvePlan(job);
            Map<String, Object> page = store.importHtml(job, url,
                "<html><title>Real archive fixture</title><body>Actual archived body Ω.</body></html>".getBytes(StandardCharsets.UTF_8), List.of());
            var backend = new ArchiveTaskOwner.Backend() {
                @Override public boolean exists(String id) throws IOException { return store.researchSessionExists(id); }
                @Override public Map<String, Object> load(String id) throws IOException { return store.researchSession(id); }
                @Override public Map<String, Object> create(Map<String, ? extends Object> value) throws IOException { return store.createResearchSession(value); }
                @Override public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> value) throws IOException { return store.updateResearchSession(id, revision, value); }
                @Override public Map<String, Object> page(String id) throws IOException { return store.page(id); }
                @Override public Map<String, Object> document(String id) throws IOException { return store.researchDocument(id); }
                @Override public void close() { fail("Batch must not close the borrowed archive backend"); }
            };
            var executor = new ManualExecutor(); var owner = new DurableResearchBatch(backend, executor);
            String id = (String) owner.submit("real-projection", manifest(1), List.of(Map.of("id", "OFFLINE-001",
                "page_id", page.get("page_id"), "snapshot_id", page.get("snapshot_id")))).get("batch_id");
            executor.runNext();
            JsonNode result = tree(owner.result(id, 0, 1));
            assertEquals(result.toString(), "COMPLETED", result.required("state").asText());
            JsonNode evidence = result.required("objectives").get(0).required("evidence");
            assertEquals(page.get("snapshot_id"), evidence.required("snapshot_id").asText());
            assertEquals(page.get("content_hash"), evidence.required("content_hash").asText());
            assertEquals("MANUAL_IMPORT", evidence.required("source_kind").asText());
            assertTrue(evidence.required("excerpt").asText().contains("Actual archived body Ω."));
        }
    }

    @Test(timeout = 20_000)
    public void nearCapacityRegistryRejectsBeforeAckRatherThanAcceptingUnpublishableLifecycleTransitions() throws Exception {
        final int registryLimit = 4 * 1024 * 1024;
        final int remainingAfterAcceptance = 16;
        byte[] manifest = manifest(2);

        // Calibrate the exact immutable plan shape. Random UUIDs/epochs have fixed length;
        // a retained opaque root extension models durable data without raising the limit.
        Backend probeBackend = new Backend(); ManualExecutor probeExecutor = new ManualExecutor();
        var probeBindings = bindings(manifest, probeBackend);
        var probe = new DurableResearchBatch(probeBackend, probeExecutor);
        Map<String, Object> initial = probeBackend.load(DurableResearchBatch.REGISTRY);
        probe.submit("near-capacity", manifest, probeBindings);
        int acceptedBytes = JSON.writeValueAsBytes(probeBackend.load(DurableResearchBatch.REGISTRY)).length;
        var seed = cloneMap(initial);
        seed.put("retained_capacity_fixture", "");
        int extensionOverhead = JSON.writeValueAsBytes(seed).length - JSON.writeValueAsBytes(initial).length;
        int paddingBytes = registryLimit - remainingAfterAcceptance - acceptedBytes - extensionOverhead;
        assertTrue(paddingBytes > 0);
        seed.put("retained_capacity_fixture", "x".repeat(paddingBytes));

        Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
        var sourceBindings = bindings(manifest, backend);
        backend.registry.put(DurableResearchBatch.REGISTRY, seed);
        var owner = new DurableResearchBatch(backend, executor);
        int initialBytes = JSON.writeValueAsBytes(backend.load(DurableResearchBatch.REGISTRY)).length;
        assertTrue("Fixture registry must be valid before admission", initialBytes < registryLimit);
        int beforeWrites = backend.writes.get();
        Map<String, Object> before = backend.load(DurableResearchBatch.REGISTRY);

        assertThrows("Reserve must cover future RUNNING/epoch/attempt/error publication before acceptance ACK",
            IllegalArgumentException.class, () -> {
                owner.submit("near-capacity", manifest, sourceBindings);
                int observedBytes = JSON.writeValueAsBytes(backend.load(DurableResearchBatch.REGISTRY)).length;
                System.out.println("Near-capacity batch accepted: registryBytes=" + observedBytes
                    + ", freeBytes=" + (registryLimit - observedBytes) + ", queued=" + executor.size());
            });
        assertEquals("Rejected acceptance must not enqueue work", 0, executor.size());
        assertEquals("Rejected acceptance must not persist a plan", beforeWrites, backend.writes.get());
        assertEquals(before, backend.load(DurableResearchBatch.REGISTRY));
    }

    @Test(timeout = 90_000)
    public void realH2Frozen200BatchCompletesWithoutExhaustingExistingCatalogCapacity() throws Exception {
        final long catalogLimit = 128L * 1024 * 1024;
        Path root = temporary.newFolder().toPath();
        Path catalog = root.resolve("catalog.mv.db");
        Path evidenceRoot = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        if (evidenceRoot.getFileName().toString().equals("crawler")
                && java.nio.file.Files.isRegularFile(evidenceRoot.getParent().resolve("onionall"))) evidenceRoot = evidenceRoot.getParent();
        Path evidence = evidenceRoot.resolve(".runtime/evidence/files-batch-r100");
        java.nio.file.Files.createDirectories(evidence);
        var proof = new LinkedHashMap<String, Object>();
        proof.put("scenario", "REAL_H2_FROZEN_200_CATALOG_CAPACITY");
        proof.put("source_kind", "MANUAL_IMPORT");
        proof.put("operation", "OFFLINE_ARCHIVE_BATCH");
        proof.put("catalog_limit_bytes", catalogLimit);
        proof.put("expected_objectives", 200);
        proof.put("harness_passed", false);
        try (var store = new ArchiveStore(root)) {
            String url = ORIGIN + "/single-real-h2-batch-source";
            String job = (String) store.createPlan(List.of(url), 0, 1, "real-h2-200-capacity-fixture").get("plan_id");
            store.approvePlan(job);
            Map<String, Object> page = store.importHtml(job, url,
                "<html><title>Owned batch evidence</title><body>Single immutable local batch evidence Ω.</body></html>"
                    .getBytes(StandardCharsets.UTF_8), List.of());
            var backend = new ArchiveTaskOwner.Backend() {
                @Override public boolean exists(String id) throws IOException { return store.researchSessionExists(id); }
                @Override public Map<String, Object> load(String id) throws IOException { return store.researchSession(id); }
                @Override public Map<String, Object> create(Map<String, ? extends Object> value) throws IOException { return store.createResearchSession(value); }
                @Override public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> value) throws IOException { return store.updateResearchSession(id, revision, value); }
                @Override public Map<String, Object> page(String id) throws IOException { return store.page(id); }
                @Override public Map<String, Object> document(String id) throws IOException { return store.researchDocument(id); }
                @Override public void close() { fail("Batch must not close this borrowed fixture archive"); }
            };
            var executor = new ManualExecutor();
            var owner = new DurableResearchBatch(backend, executor);
            byte[] manifest = frozen();
            var bindings = new ArrayList<Map<String, Object>>();
            var expectedIds = new HashSet<String>();
            for (JsonNode objective : JSON.readTree(manifest).required("objectives")) {
                String objectiveId = objective.required("id").asText();
                assertTrue(expectedIds.add(objectiveId));
                bindings.add(Map.of("id", objectiveId, "page_id", page.get("page_id"), "snapshot_id", page.get("snapshot_id")));
            }
            String id = (String) owner.submit("real-h2-200-capacity", manifest, bindings).get("batch_id");
            proof.put("batch_id", id);
            proof.put("snapshot_id", page.get("snapshot_id"));
            proof.put("content_hash", page.get("content_hash"));
            proof.put("catalog_bytes_after_accept", java.nio.file.Files.size(catalog));
            Throwable executionFailure = null;
            try { executor.runNext(); }
            catch (Throwable failure) {
                executionFailure = failure;
                proof.put("execution_error_class", failure.getClass().getName());
                proof.put("execution_error_message", String.valueOf(failure.getMessage()));
            }
            long catalogBytes = java.nio.file.Files.size(catalog);
            proof.put("catalog_bytes_after_execute", catalogBytes);
            proof.put("catalog_within_original_limit", catalogBytes <= catalogLimit);
            JsonNode result = null;
            Throwable readbackFailure = null;
            try { result = tree(owner.status(id, 0, 50)); }
            catch (Throwable failure) {
                readbackFailure = failure;
                proof.put("readback_error_class", failure.getClass().getName());
                proof.put("readback_error_message", String.valueOf(failure.getMessage()));
            }
            if (result != null) {
                proof.put("observed_state", result.required("state").asText());
                proof.put("observed_counts", JSON.convertValue(result.required("counts"), MAP));
            } else {
                // Diagnostic SELECT only, after the owning API guard rejected readback. This
                // does not count as a successful public read or bypass that guard for execution.
                try (var db = java.sql.DriverManager.getConnection("jdbc:h2:file:" + root.resolve("catalog")
                        + ";AUTO_SERVER=FALSE;WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE", "sa", "");
                     var query = db.prepareStatement("SELECT document_json FROM research_sessions_v1 WHERE session_id=?")) {
                    query.setString(1, DurableResearchBatch.REGISTRY);
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        JsonNode persisted = JSON.readTree(rows.getString(1)).required("batches").get(0);
                        var counts = new LinkedHashMap<String, Integer>();
                        for (JsonNode target : persisted.required("objectives")) counts.merge(target.required("state").asText(), 1, Integer::sum);
                        proof.put("diagnostic_persisted_state", persisted.required("state").asText());
                        proof.put("diagnostic_persisted_counts", counts);
                        proof.put("diagnostic_method", "READ_ONLY_SQL_AFTER_GUARD_REJECTION_NOT_PUBLIC_ACCEPTANCE");
                    }
                }
            }
            // Persist the exact RED observation before the assertion and temporary archive cleanup.
            Path output = evidence.resolve("batch-real-h2-capacity.json");
            if (java.nio.file.Files.exists(output)) java.nio.file.Files.copy(output,
                evidence.resolve("batch-real-h2-capacity-previous-" + UUID.randomUUID() + ".json"));
            java.nio.file.Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(proof) + "\n", StandardCharsets.UTF_8);
            assertNull("Batch execution exceeded the real catalog guard: " + proof, executionFailure);
            assertNull("Public batch readback rejected the real catalog: " + proof, readbackFailure);
            assertTrue("Catalog exceeded its existing 128 MiB bound: " + catalogBytes, catalogBytes <= catalogLimit);
            assertNotNull(result);
            assertEquals(result.toString(), "COMPLETED", result.required("state").asText());
            assertEquals(200, result.required("counts").required("COMPLETED").asInt());
            var actualIds = new HashSet<String>();
            int cursor = 0;
            do {
                JsonNode results = tree(owner.result(id, cursor, 50));
                for (JsonNode target : results.required("objectives")) {
                    assertTrue(actualIds.add(target.required("id").asText()));
                    assertEquals("COMPLETED", target.required("state").asText());
                    assertEquals(page.get("snapshot_id"), target.required("evidence").required("snapshot_id").asText());
                    assertEquals(page.get("content_hash"), target.required("evidence").required("content_hash").asText());
                }
                if (results.required("next_cursor").isNull()) break;
                cursor = results.required("next_cursor").asInt();
            } while (true);
            assertEquals(expectedIds, actualIds);
            proof.put("harness_passed", true);
            proof.put("exact_objective_ids_verified", true);
        } finally {
            java.nio.file.Files.writeString(evidence.resolve("batch-real-h2-capacity.json"),
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(proof) + "\n", StandardCharsets.UTF_8);
            System.out.println("Real H2 batch capacity evidence: " + evidence.resolve("batch-real-h2-capacity.json"));
        }
    }

    @Test public void postAcceptanceStorageFaultIsUnknownObservationWithoutInventingDurableFailureOrEndlessRunning() throws Exception {
        for (String boundary : List.of("before-running", "result-commit")) {
            Backend backend = new Backend(); ManualExecutor executor = new ManualExecutor();
            byte[] manifest = manifest(1); var bindings = bindings(manifest, backend);
            var owner = new DurableResearchBatch(backend, executor);
            String id = (String) owner.submit("storage-fault-" + boundary, manifest, bindings).get("batch_id");
            String persistedState = boundary.equals("before-running") ? "ACCEPTED" : "RUNNING";
            backend.failWrites = boundary.equals("before-running");
            backend.failAfterDocument = boundary.equals("result-commit");
            // The executor must handle an actual post-ACK I/O failure, not leak it into
            // an abandoned Future while status continues pretending to make progress.
            executor.runNext();
            JsonNode status = tree(owner.status(id, 0, 50));
            assertEquals(boundary, "UNKNOWN", status.required("state").asText());
            assertEquals(persistedState, status.required("persisted_state").asText());
            assertEquals("BATCH_PERSISTENCE_UNAVAILABLE", status.required("reason").asText());
            assertFalse(status.toString().contains("PRIVATE_STORAGE_FAULT"));
            JsonNode stored = tree(backend.load(DurableResearchBatch.REGISTRY)).required("batches").get(0);
            assertEquals("I/O failure must not invent a durable FAILED/COMPLETED record", persistedState, stored.required("state").asText());
            assertFalse(stored.required("objectives").get(0).has("evidence"));
            JsonNode result = tree(owner.result(id, 0, 50));
            assertEquals("UNKNOWN", result.required("state").asText());
            assertFalse(result.required("objectives").get(0).has("evidence"));
            int beforeLoads = backend.loads.get();
            assertEquals("UNKNOWN", owner.await(id, 1000).get("state"));
            assertTrue("Bounded wait must stop immediately on unavailable persistence, not poll phantom progress",
                backend.loads.get() - beforeLoads <= 1);
        }
    }
}
