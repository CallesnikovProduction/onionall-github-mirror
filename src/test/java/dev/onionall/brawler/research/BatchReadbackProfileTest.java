package dev.onionall.brawler.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tools.OnionSmoke;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import jdk.jfr.Recording;
import org.junit.Test;
import org.junit.Assume;
import static org.junit.Assert.*;

/**
 * Opt-in real-H2 readback profile: three trials after a separate warmup, frozen
 * 200-objective manifest, unchanged pinned Unicode source and exact ordered output.
 * This measures offline projection reads, never crawl or 200 concurrent sessions.
 * Run with -Donionall.profile.output=absolute-ignored-directory and a variant label.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class BatchReadbackProfileTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test(timeout = 180_000)
    public void threeComparableRealH2ReadbackTrials() throws Exception {
        String configured = System.getProperty("onionall.profile.output");
        Assume.assumeTrue("Opt-in performance experiment", configured != null);
        Path output = Path.of(configured).toAbsolutePath();
        Files.createDirectories(output);
        String variant = System.getProperty("onionall.profile.variant", "baseline");
        Path archive = output.resolve("archive-" + variant + "-" + UUID.randomUUID());
        var trials = new ArrayList<Map<String, Object>>();
        try (var store = new ArchiveStore(archive)) {
            String url = "http://" + OnionSmoke.HOST + "/profile-owned";
            String job = (String) store.createPlan(List.of(url), 0, 1, "owned-profile").get("plan_id");
            store.approvePlan(job);
            byte[] html = ("<html><title>Unicode Ω Ж 😀 equal scores</title><body>" +
                "Literal Ω Ж 😀 &amp; code &lt;x&gt; stable equal ranking. ".repeat(16) + "</body></html>")
                .getBytes(StandardCharsets.UTF_8);
            var page = store.importHtml(job, url, html, List.of());
            var backend = new ArchiveTaskOwner.Backend() {
                public boolean exists(String id) throws IOException { return store.researchSessionExists(id); }
                public Map<String, Object> load(String id) throws IOException { return store.researchSession(id); }
                public Map<String, Object> create(Map<String, ? extends Object> v) throws IOException { return store.createResearchSession(v); }
                public Map<String, Object> save(String id, long rev, Map<String, ? extends Object> v) throws IOException { return store.updateResearchSession(id, rev, v); }
                public Map<String, Object> page(String id) throws IOException { return store.page(id); }
                public Map<String, Object> document(String id) throws IOException { return store.researchDocument(id); }
                public void close() { throw new AssertionError("Borrowed backend"); }
            };
            byte[] manifest;
            try (var input = getClass().getResourceAsStream("/research/batch/offline-200.json")) { manifest = Objects.requireNonNull(input).readAllBytes(); }
            var bindings = new ArrayList<Map<String, Object>>();
            for (var objective : JSON.readTree(manifest).required("objectives"))
                bindings.add(Map.of("id", objective.required("id").asText(), "page_id", page.get("page_id"), "snapshot_id", page.get("snapshot_id")));
            var owner = new DurableResearchBatch(backend, Runnable::run);
            String id = (String) owner.submit("profile-owned", manifest, bindings).get("batch_id");
            assertEquals("COMPLETED", owner.status(id, 0, 1).get("state"));
            // Stable digest excludes newly generated identity/clock fields; retains all row order/text.
            var expected = new ArrayList<Object>();
            for (int cursor = 0; cursor < 200;) {
                var result = owner.result(id, cursor, 50);
                for (Object row : (List<?>) result.get("objectives")) {
                    Map<?, ?> target = (Map<?, ?>) row;
                    Map<?, ?> evidence = (Map<?, ?>) target.get("evidence");
                    expected.add(List.of(target.get("id"), evidence.get("excerpt"), evidence.get("content_hash"), evidence.get("source_kind")));
                }
                Object next = result.get("next_cursor");
                cursor = next == null ? 200 : ((Number) next).intValue();
            }
            assertEquals(200, expected.size());
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(expected)));
            var memory = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            memory.setThreadAllocatedMemoryEnabled(true);
            for (int i = 0; i < 100; i++) owner.result(id, (i % 4) * 50, 50);
            try (var recording = new Recording(jdk.jfr.Configuration.getConfiguration("profile"))) {
                recording.start();
                for (int trial = 0; trial < 3; trial++) {
                    long allocations = memory.getThreadAllocatedBytes(Thread.currentThread().threadId());
                    long start = System.nanoTime();
                    var latencies = new ArrayList<Long>();
                    for (int i = 0; i < 400; i++) {
                        long call = System.nanoTime();
                        Map<String, Object> result = owner.result(id, (i % 4) * 50, 50);
                        assertEquals("COMPLETED", result.get("state"));
                        assertTrue(JSON.writeValueAsBytes(result).length <= 65536);
                        latencies.add(System.nanoTime() - call);
                    }
                    long elapsed = System.nanoTime() - start;
                    long allocated = memory.getThreadAllocatedBytes(Thread.currentThread().threadId()) - allocations;
                    Collections.sort(latencies);
                    trials.add(Map.of("trial", trial, "calls", 400, "elapsed_nanos", elapsed,
                        "p50_nanos", latencies.get(199), "p95_nanos", latencies.get(379), "p99_nanos", latencies.get(395),
                        "allocated_bytes", allocated, "output_sha256", digest));
                }
                recording.stop(); recording.dump(output.resolve(variant + ".jfr"));
            }
            JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve(variant + ".json").toFile(), Map.of(
                "variant", variant, "scope", "OFFLINE_ARCHIVE_REAL_H2", "java", System.getProperty("java.version"),
                "warmup_calls", 100, "objective_count", 200, "source_kind", "MANUAL_IMPORT", "trials", trials));
        }
    }
}
