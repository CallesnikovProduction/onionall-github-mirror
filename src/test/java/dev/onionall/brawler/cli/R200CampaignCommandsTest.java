package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * CLI preparation must work without opening an archive, runtime or transport.
 * Existing R200 input bytes are observed and preserved, never rewritten. The
 * injected transport spy covers that CLI boundary, not all host network traffic.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class R200CampaignCommandsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private byte[] inventedCsv() {
        var csv = new StringBuilder("objective_id,theme,query,intent,expected_evidence,source_policy,download_policy\r\n");
        for (int n = 1; n <= 200; n++) {
            String intent = n <= 64 ? "DOCUMENTATION" : n <= 148 ? "PUBLIC_DISCUSSION" : n <= 180 ? "COMPARATIVE"
                : n <= 190 ? "PROJECT" : "BOOK_PUBLICATION";
            csv.append(String.format(java.util.Locale.ROOT, "TR200-%03d", n)).append(",Theme ").append((n - 1) / 10)
                .append(",Independent fixture goal ").append(n).append(",").append(intent)
                .append(",Literal evidence Ω,EXPLICIT_APPROVED_PUBLIC_READ_ONLY,DISCOVER_ONLY\r\n");
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Path repository() {
        Path root = Path.of(System.getProperty("basedir", ".")).toAbsolutePath().normalize();
        if (root.getFileName().toString().equals("crawler") && Files.isRegularFile(root.getParent().resolve("onionall"))) root = root.getParent();
        return root;
    }

    @Test public void dryRunDoesNotOpenEvenAnInvalidArchiveOrRuntimeAndPreservesOriginalR200Inputs() throws Exception {
        Path work = temporary.newFolder().toPath(), source = Files.write(work.resolve("topics.csv"), inventedCsv());
        Path archive = Files.writeString(work.resolve("archive-is-an-operator-file"), "ARCHIVE_MUST_NOT_BE_OPENED");
        Path runtime = Files.writeString(work.resolve("runtime.json"), "RUNTIME_MUST_NOT_BE_READ_AS_CONFIG");
        Path oldManifest = repository().resolve("docs/research/r200/objectives.json");
        Path oldRubric = repository().resolve("docs/research/r200/rubric.json");
        byte[] originalManifest = Files.readAllBytes(oldManifest), originalRubric = Files.readAllBytes(oldRubric);
        byte[] originalCsv = Files.readAllBytes(source);
        var calls = new AtomicInteger();
        for (Path archiveChoice : List.of(archive, work.resolve("absent-archive"))) {
            var output = new StringWriter(); var errors = new StringWriter();
            int code = Onionall.execute(new String[] {"--json", "--archive-dir", archiveChoice.toString(), "research", "campaign",
                "prepare", source.toString(), "--campaign-id", "independent-cli-tr200"},
                new PrintWriter(output, true), new PrintWriter(errors, true), false,
                Map.of("NO_COLOR", "1", "XDG_DATA_HOME", work.resolve("xdg-data").toString(),
                    "XDG_STATE_HOME", work.resolve("xdg-state").toString()), (config, url) -> {
                        calls.incrementAndGet(); throw new AssertionError("Campaign preparation reached transport");
                    });
            assertEquals(output + errors.toString(), 0, code);
            assertEquals("", errors.toString());
            JsonNode result = JSON.readTree(output.toString());
            assertEquals("PARTIAL", result.required("stage_a_status").asText());
            assertEquals(148, result.required("native_intake_objectives").asInt());
            assertEquals(52, result.required("narrowed_objectives").asInt());
            assertEquals("NOT_GRANTED", result.required("source_approval").asText());
            assertEquals("NOT_STARTED", result.required("execution").asText());
            for (String counter : List.of("network_requests", "crawl_starts", "download_requests", "persistent_writes"))
                assertEquals(counter, 0, result.required(counter).asInt());
        }
        assertEquals(0, calls.get());
        assertEquals("ARCHIVE_MUST_NOT_BE_OPENED", Files.readString(archive));
        assertEquals("RUNTIME_MUST_NOT_BE_READ_AS_CONFIG", Files.readString(runtime));
        assertFalse(Files.exists(work.resolve("absent-archive")));
        assertFalse(Files.exists(work.resolve("xdg-data"))); assertFalse(Files.exists(work.resolve("xdg-state")));
        try (var files = Files.list(work)) {
            assertEquals(java.util.Set.of(source, archive, runtime), files.collect(java.util.stream.Collectors.toSet()));
        }
        assertArrayEquals(originalCsv, Files.readAllBytes(source));
        assertArrayEquals(originalManifest, Files.readAllBytes(oldManifest));
        assertArrayEquals(originalRubric, Files.readAllBytes(oldRubric));
    }

    @Test public void malformedInputFailsBeforeCreatingAnyArchiveOrCallingTransport() throws Exception {
        Path work = temporary.newFolder().toPath(), source = Files.writeString(work.resolve("bad.csv"), "PRIVATE_MALFORMED_CSV_VALUE");
        Path archive = work.resolve("archive");
        var output = new StringWriter(); var errors = new StringWriter(); var calls = new AtomicInteger();
        int code = Onionall.execute(new String[] {"--json", "--archive-dir", archive.toString(), "research", "campaign", "prepare",
            source.toString(), "--campaign-id", "independent-cli-tr200"}, new PrintWriter(output, true), new PrintWriter(errors, true),
            false, Map.of("NO_COLOR", "1"), (config, url) -> { calls.incrementAndGet(); throw new AssertionError("Must remain offline"); });
        assertNotEquals(0, code);
        assertNotNull(JSON.readTree(output.toString()));
        assertFalse(output.toString().contains("PRIVATE_MALFORMED_CSV_VALUE"));
        assertFalse(Files.exists(archive)); assertEquals(0, calls.get());
    }
}
