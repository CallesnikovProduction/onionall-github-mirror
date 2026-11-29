package dev.onionall.brawler.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.*;

/** Export cancellation and historical batch records on disposable output directories.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ResearchEvidenceBundleTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final ObjectMapper json = new ObjectMapper();
    private final String batchId = UUID.randomUUID().toString();

    private Map<String,Object> batch() {
        return Map.of("batch_id", batchId, "state", "CANCELLED", "manifest_id", "local-research");
    }

    private Map<String,Object> row(String id, String state) {
        return Map.of("id", id, "state", state, "job_id", UUID.randomUUID().toString(),
                "page_id", UUID.randomUUID().toString(), "snapshot_id", UUID.randomUUID().toString(),
                "content_hash", "b".repeat(64), "source_kind", "MANUAL_IMPORT", "canonical_url", "http://example.invalid/doc");
    }

    @Test public void cancelledObjectivesAndLegacyEvidenceHaveNoInventedQuotationOrLocator() throws Exception {
        var legacy = new LinkedHashMap<>(row("old", "COMPLETED"));
        legacy.put("evidence", Map.of("excerpt", "Legacy result without a documented locator"));
        Path output = temporary.getRoot().toPath().resolve("report");
        ResearchEvidenceBundle.INSTANCE.batch(batch(), List.of(row("cancelled", "CANCELLED"), legacy), output);
        List<String> rows = Files.readAllLines(output.resolve("sessions").resolve(batchId).resolve("evidence.jsonl"));
        assertEquals(2, rows.size());
        for (String line : rows) {
            JsonNode result = json.readTree(line);
            assertEquals("PARTIAL", result.required("kind").asText());
            assertTrue(result.required("text").isNull());
            assertTrue(result.required("locator").isNull());
        }
        assertEquals("CANCELLED", json.readTree(rows.get(0)).required("objective_state").asText());
        assertTrue(json.readTree(rows.get(1)).required("limitations").toString().contains("LEGACY_LOCATOR_UNAVAILABLE"));
        byte[] manifest = Files.readAllBytes(output.resolve("batch-manifest.json"));
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> ResearchEvidenceBundle.INSTANCE.batch(batch(), List.of(), output));
        assertArrayEquals(manifest, Files.readAllBytes(output.resolve("batch-manifest.json")));
    }

    @Test(timeout = 10000) public void interruptAfterFirstObjectiveDoesNotPublishAReport() throws Exception {
        CountDownLatch enumerating = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var data = new AbstractList<Map<String,Object>>() {
            @Override public int size() { return 2; }
            @Override public Map<String,Object> get(int index) {
                if (index == 1) {
                    enumerating.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
                        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
                    }
                }
                return row("objective-" + index, "CANCELLED");
            }
        };
        Path output = temporary.getRoot().toPath().resolve("cancelled");
        Thread worker = Thread.ofPlatform().start(() -> {
            try {
                ResearchEvidenceBundle.INSTANCE.batch(batch(), data, output);
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        try {
            assertTrue(enumerating.await(3, TimeUnit.SECONDS));
        } finally {
            worker.interrupt();
            worker.join(4000);
        }
        assertFalse(worker.isAlive());
        assertTrue(String.valueOf(failure.get()), failure.get() instanceof InterruptedIOException);
        assertFalse(Files.exists(output));
    }
}
