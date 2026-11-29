package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Independent F07/J07 component trajectories through the actual CLI and temporary archive.
 *
 * <p>All snapshots are MANUAL_IMPORT. Provider preparation, approval and readback
 * are exercised, but no Frontier/worker acquisition is simulated or claimed.
 * Passing this class leaves the corresponding complete R100 gates PARTIAL.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class R100CompletionContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = "/research/r100/independent/";
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final AtomicInteger transportCalls = new AtomicInteger();
    private record Reply(int code, JsonNode json) {}

    private byte[] resource(String name) throws Exception {
        try (var input = getClass().getResourceAsStream(ROOT + name)) {
            assertNotNull(name, input);
            return input.readAllBytes();
        }
    }

    private JsonNode manifest() throws Exception { return JSON.readTree(resource("manifest.json")); }

    private Reply run(Path archive, String... command) throws Exception {
        var args = new ArrayList<>(List.of("--json", "--archive-dir", archive.toString()));
        args.addAll(List.of(command));
        var output = new StringWriter();
        var errors = new StringWriter();
        int code = Onionall.execute(args.toArray(String[]::new), new PrintWriter(output, true), new PrintWriter(errors, true),
            false, Map.of("NO_COLOR", "1"), (configuration, url) -> {
                transportCalls.incrementAndGet();
                throw new AssertionError("Manual R100 component trajectory must not fetch");
            });
        assertEquals("", errors.toString());
        return new Reply(code, JSON.readTree(output.toString()));
    }

    private JsonNode ok(Path archive, String... command) throws Exception {
        Reply result = run(archive, command);
        assertEquals(result.json.toString(), 0, result.code);
        return result.json;
    }

    private JsonNode imported(Path work, Path archive, String job, JsonNode document) throws Exception {
        byte[] bytes = resource(document.required("file").asText());
        Path input = Files.write(work.resolve(document.required("file").asText()), bytes);
        JsonNode saved = ok(archive, "archive", "import", input.toString(), "--plan", job, "--url", document.required("url").asText());
        assertEquals("MANUAL_IMPORT", saved.required("source_kind").asText());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), saved.required("content_hash").asText());
        assertEquals(0, saved.required("network_requests").asInt());
        return saved;
    }

    @Test(timeout = 30_000)
    public void f07IndependentEditVariantsSurviveCliReopenWithoutInventedHistory() throws Exception {
        int variants = 0;
        for (JsonNode variant : manifest().required("f07")) {
            Path work = temporary.newFolder().toPath(), archive = work.resolve("archive");
            String url = variant.required("url").asText();
            JsonNode plan = ok(archive, "research", "thread", "plan", url, "--max-pages", "1");
            String session = plan.required("session_id").asText();
            String job = plan.required("seeds").get(0).required("job_id").asText();
            ok(archive, "research", "approve", session);
            JsonNode saved = imported(work, archive, job, variant);
            JsonNode result = ok(archive, "research", "thread", "show", session);
            JsonNode posts = result.required("threads").get(0).required("posts");
            JsonNode expected = variant.required("expected_posts");
            assertEquals(expected.size(), posts.size());
            var actualIds = new ArrayList<String>();
            var expectedIds = new ArrayList<String>();
            var observationIds = new HashSet<String>();
            for (int i = 0; i < expected.size(); i++) {
                JsonNode wanted = expected.get(i), actual = posts.get(i);
                actualIds.add(actual.required("source_post_id").asText());
                expectedIds.add(wanted.required("source_post_id").asText());
                assertTrue(observationIds.add(actual.required("post_id").asText()));
                assertEquals(wanted.required("posted_at"), actual.required("posted_at"));
                assertEquals(wanted.required("modified_at"), actual.required("modified_at"));
                assertEquals(wanted.required("modified_at_basis"), actual.required("evidence").required("modified_at_basis"));
                assertFalse(actual.has("edit_history"));
                assertFalse(actual.has("prior_versions"));
                JsonNode evidence = actual.required("provenance").get(0);
                assertEquals(saved.required("snapshot_id"), evidence.required("snapshot_id"));
                assertEquals(saved.required("page_id"), evidence.required("source_page_id"));
                assertEquals("MANUAL_IMPORT", evidence.required("source_kind").asText());
            }
            assertEquals(expectedIds, actualIds);
            JsonNode page = ok(archive, "page", "show", saved.required("page_id").asText());
            assertEquals(1, page.required("history").size());
            assertEquals(saved.required("content_hash"), page.required("content_hash"));
            assertEquals(saved.required("snapshot_id"), page.required("snapshot_id"));
            assertEquals(result.required("threads"), ok(archive, "research", "thread", "show", session).required("threads"));
            variants++;
        }
        assertEquals(2, variants);
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 20_000)
    public void f07TraditionalExplicitEditedTimeRetainsModifiedAtInCurrentSnapshot() throws Exception {
        Path work = temporary.newFolder().toPath(), archive = work.resolve("archive");
        String url = "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/forum/thread?id=42&page=2";
        JsonNode plan = ok(archive, "research", "thread", "plan", url, "--max-pages", "1");
        String session = plan.required("session_id").asText(), job = plan.required("seeds").get(0).required("job_id").asText();
        ok(archive, "research", "approve", session);
        byte[] bytes;
        try (var input = getClass().getResourceAsStream("/research/provider-planning/forum-traditional-2.html")) {
            assertNotNull(input);
            bytes = input.readAllBytes();
        }
        Path input = Files.write(work.resolve("traditional-existing-fixture.html"), bytes);
        JsonNode saved = ok(archive, "archive", "import", input.toString(), "--plan", job, "--url", url);
        assertEquals("MANUAL_IMPORT", saved.required("source_kind").asText());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), saved.required("content_hash").asText());
        JsonNode result = ok(archive, "research", "thread", "show", session);
        JsonNode posts = result.required("threads").get(0).required("posts");
        var actualIds = new ArrayList<String>();
        JsonNode edited = null;
        for (JsonNode post : posts) {
            actualIds.add(post.required("source_post_id").asText());
            if (post.required("source_post_id").asText().equals("p103")) edited = post;
        }
        assertEquals(List.of("p100", "p102", "p103", "p104"), actualIds);
        assertNotNull(edited);
        assertEquals("2026-11-20T10:20:00Z", edited.required("posted_at").asText());
        assertEquals("Explicit visible time.edited belongs to current source evidence", "2026-11-20T11:00:00Z",
            edited.required("modified_at").asText());
        assertEquals("RAW_TIME_DATETIME_ATTRIBUTE", edited.required("evidence").required("modified_at_basis").asText());
        assertEquals(saved.required("snapshot_id"), edited.required("provenance").get(0).required("snapshot_id"));
        assertEquals(result.required("threads"), ok(archive, "research", "thread", "show", session).required("threads"));
        assertEquals(1, ok(archive, "page", "show", saved.required("page_id").asText()).required("history").size());
        assertFalse(edited.has("edit_history"));
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 30_000)
    public void j07PreparedApprovedNonemptyManualCorpusReturnsNoEvidenceWithoutClaimingAcquisition() throws Exception {
        Path work = temporary.newFolder().toPath(), archive = work.resolve("archive");
        JsonNode expected = manifest().required("j07");
        String query = expected.required("query").asText();
        Path provider = Files.write(work.resolve("provider.html"), resource(expected.required("provider_file").asText()));
        JsonNode prepared = ok(archive, "research", "prepare", "--query", query, "--intent", "DOCUMENTATION",
            "--pages", "3", "--depth", "2", "--requests", "1", "--source", "ahmia=" + provider);
        String session = prepared.required("session_id").asText();
        assertFalse(prepared.required("approved").asBoolean(true));
        assertFalse(prepared.required("planned").asBoolean(true));
        Set<String> expectedUrls = new HashSet<>();
        for (JsonNode url : expected.required("expected_candidate_urls")) expectedUrls.add(url.asText());
        Set<String> actualUrls = new HashSet<>();
        for (JsonNode candidate : prepared.required("candidates")) {
            assertFalse(candidate.required("selected").asBoolean(true));
            actualUrls.add(candidate.required("canonical_url").asText());
        }
        assertEquals(expectedUrls, actualUrls);
        assertFalse(expectedUrls.isEmpty());
        assertEquals("NO_RELEVANT_RESULT", prepared.required("intent_plan").required("candidate_ranking").required("status").asText());
        ok(archive, "research", "select", session, "--all-valid");
        JsonNode plan = ok(archive, "research", "plan", "--session", session, "--depth", "2", "--pages-per-seed", "1", "--global-pages", "3");
        assertFalse(plan.required("approved").asBoolean(true));
        ok(archive, "research", "approve", session);
        Map<String, JsonNode> byUrl = new HashMap<>();
        for (JsonNode document : expected.required("documents")) byUrl.put(document.required("url").asText(), document);
        Set<String> capturedUrls = new HashSet<>(), snapshots = new HashSet<>();
        for (JsonNode seed : plan.required("seeds")) {
            String job = seed.required("job_id").asText(), url = seed.required("url").asText();
            JsonNode saved = imported(work, archive, job, byUrl.get(url));
            assertTrue(capturedUrls.add(saved.required("canonical_url").asText()));
            assertTrue(snapshots.add(saved.required("snapshot_id").asText()));
            JsonNode listed = ok(archive, "pages", "--job", job).required("pages");
            assertEquals(1, listed.size());
            assertEquals(saved.required("page_id"), listed.get(0).required("page_id"));
            assertEquals(saved.required("content_hash"), listed.get(0).required("content_hash"));
            assertEquals(saved.required("snapshot_id"), listed.get(0).required("snapshot_id"));
            JsonNode answer = ok(archive, "research", "answer", "--query", query, "--job", job,
                "--from", saved.required("page_id").asText(), "--limit", "3");
            assertEquals(expected.required("expected_answer_status").asText(), answer.required("status").asText());
            assertEquals(0, answer.required("results").size());
            assertEquals(0, answer.required("inferences").size());
            assertEquals(0, answer.required("network_requests").asInt());
            assertFalse(answer.required("acquisition_verified").asBoolean(true));
        }
        assertEquals(expectedUrls, capturedUrls);
        assertEquals(expectedUrls.size(), snapshots.size());
        assertEquals(0, transportCalls.get());
    }
}
