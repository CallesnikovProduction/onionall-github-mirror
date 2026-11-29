package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.research.ForumPagination;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Public CLI integration over independent provider/forum resources and disposable H2.
 *
 * <p>Every page is imported honestly through archive import and remains MANUAL_IMPORT.
 * Offline projections, observed routes and provider candidates never establish
 * CRAWLER acquisition or a live source grant. The injected transport must remain idle.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ResearchQueryCommandsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RESOURCES = "/research/provider-planning/";
    private static final String ORIGIN = "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion";
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private final AtomicInteger transportCalls = new AtomicInteger();
    private record Reply(int exit, JsonNode json) {}

    private Reply run(Path archive, String... command) throws Exception {
        var arguments = new ArrayList<>(List.of("--json", "--archive-dir", archive.toString()));
        arguments.addAll(List.of(command));
        var output = new StringWriter();
        var errors = new StringWriter();
        int exit = Onionall.execute(arguments.toArray(String[]::new), new PrintWriter(output, true),
            new PrintWriter(errors, true), false, Map.of("NO_COLOR", "1"), (configuration, url) -> {
                transportCalls.incrementAndGet();
                throw new AssertionError("Stored research commands must not fetch " + url);
            });
        assertEquals("Unexpected stderr", "", errors.toString());
        JsonNode json = JSON.readTree(output.toString());
        assertNotNull(json);
        return new Reply(exit, json);
    }

    private JsonNode ok(Path archive, String... command) throws Exception {
        Reply reply = run(archive, command);
        assertEquals(reply.json.toString(), 0, reply.exit);
        return reply.json;
    }

    private byte[] resource(String name) throws Exception {
        try (var input = getClass().getResourceAsStream(RESOURCES + name)) {
            assertNotNull(name, input);
            return input.readAllBytes();
        }
    }

    private Path fixture(Path work, String name) throws Exception { return Files.write(work.resolve(name), resource(name)); }

    private String approvedPlan(Path archive, String seed, int pages) throws Exception {
        String id = ok(archive, "crawl", "plan", "--seed", seed, "--depth", "3", "--max-pages", Integer.toString(pages))
            .required("plan_id").asText();
        ok(archive, "crawl", "approve", id);
        return id;
    }

    private JsonNode imported(Path archive, String job, String url, Path file) throws Exception {
        JsonNode saved = ok(archive, "archive", "import", file.toString(), "--plan", job, "--url", url);
        assertEquals("MANUAL_IMPORT", saved.required("source_kind").asText());
        assertEquals(0, saved.required("network_requests").asInt());
        assertFalse(saved.required("transport_verified").asBoolean(true));
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))),
            saved.required("content_hash").asText());
        return saved;
    }

    @Test(timeout = 30_000)
    public void preparePersistsUnselectedProviderEvidenceAndHonorsSeparateApprovalAndFrozenParentBudget() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        JsonNode sourceList = ok(archive, "research", "sources");
        assertEquals(3, sourceList.required("sources").size());
        for (JsonNode source : sourceList.required("sources")) assertFalse(source.required("live_enabled").asBoolean(true));
        JsonNode intent = ok(archive, "research", "intent", "--query", "forum code project");
        assertEquals("GENERAL", intent.required("intent").asText());
        assertTrue(intent.required("clarification_required").asBoolean());
        var prepare = new ArrayList<>(List.of("research", "prepare", "--query", "Java 26 structured concurrency reference",
            "--intent", "DOCUMENTATION", "--pages", "10", "--depth", "2", "--requests", "3"));
        for (String id : List.of("ahmia", "torch", "directory")) {
            prepare.add("--source");
            prepare.add(id + "=" + fixture(work, "provider-" + id + ".html"));
        }
        var dryArguments = new ArrayList<>(prepare);
        dryArguments.add("--dry-run");
        JsonNode dry = ok(archive, dryArguments.toArray(String[]::new));
        assertEquals("DRY_RUN", dry.required("status").asText());
        assertEquals(0, dry.required("fixture_reads").asInt());
        assertFalse("Dry preparation created an archive", Files.exists(archive));
        JsonNode session = ok(archive, prepare.toArray(String[]::new));
        String id = session.required("session_id").asText();
        assertEquals("OFFLINE_FIXTURE", session.required("discovery_state").asText());
        assertEquals(4, session.required("candidates").size());
        assertEquals(3, session.required("fixture_reads").asInt());
        assertFalse(session.required("approved").asBoolean(true));
        assertFalse(session.required("planned").asBoolean(true));
        for (JsonNode candidate : session.required("candidates")) {
            assertFalse(candidate.required("selected").asBoolean(true));
            assertTrue(candidate.required("provenance").size() > 0);
        }
        JsonNode reopened = ok(archive, "research", "candidates", id);
        assertEquals(session.required("candidates"), reopened.required("candidates"));
        assertEquals(session.required("intent_plan"), reopened.required("intent_plan"));
        ok(archive, "research", "select", id, "--all-valid");
        assertNotEquals(0, run(archive, "research", "plan", "--session", id, "--depth", "2",
            "--pages-per-seed", "3", "--global-pages", "12").exit);
        assertNotEquals(0, run(archive, "research", "plan", "--session", id, "--depth", "3",
            "--pages-per-seed", "2", "--global-pages", "8").exit);
        assertFalse(ok(archive, "research", "candidates", id).required("planned").asBoolean(true));
        JsonNode planned = ok(archive, "research", "plan", "--session", id, "--depth", "2",
            "--pages-per-seed", "2", "--global-pages", "8");
        assertEquals(4, planned.required("seeds").size());
        assertFalse(planned.required("approved").asBoolean(true));
        for (JsonNode seed : planned.required("seeds")) assertFalse(ok(archive, "crawl", "show",
            seed.required("job_id").asText()).required("approved").asBoolean(true));
        JsonNode approved = ok(archive, "research", "approve", id);
        assertTrue(approved.required("approved").asBoolean());
        for (JsonNode seed : approved.required("seeds")) assertTrue(ok(archive, "crawl", "show",
            seed.required("job_id").asText()).required("approved").asBoolean());
        assertEquals(900, approved.required("intent_plan").required("budget").required("max_total_seconds").asInt());
        Reply excessiveRun = run(archive, "research", "run", "--session", id, "--total-seconds", "901",
            "--slice-seconds", "45", "--runtime", work.resolve("deliberately-missing-runtime.json").toString(),
            "--admission-token-file", work.resolve("deliberately-missing-token").toString());
        assertNotEquals(0, excessiveRun.exit);
        assertTrue("Parent cap must reject before attempting runtime configuration: " + excessiveRun.json,
            excessiveRun.json.toString().contains("Run exceeds immutable parent total time budget"));
        assertEquals("Rejected run mutated the approved session", approved, ok(archive, "research", "candidates", id));
        assertFalse(Files.exists(archive.resolve("research-runs")));
        assertFalse(Files.exists(archive.resolve("execution")));
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 30_000)
    public void answerCitesExactStoredQuoteWithHashVerifiedTwoPageRouteAndNoAnswerIsExplicit() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        String job = approvedPlan(archive, ORIGIN + "/", 3);
        String target = ORIGIN + "/docs/java/26/structured-concurrency";
        Path index = Files.writeString(work.resolve("index.html"), "<html><title>Research index</title><body><a href='"
            + target + "'>Observed documentation</a></body></html>", StandardCharsets.UTF_8);
        JsonNode home = imported(archive, job, ORIGIN + "/index", index);
        JsonNode document = imported(archive, job, target, fixture(work, "rank-release26.html"));
        String quote = "Use the documented task scope API.";
        JsonNode answer = ok(archive, "research", "answer", "--query", "Java 26 structured concurrency reference",
            "--job", job, "--from", home.required("page_id").asText(), "--quote", quote, "--limit", "1");
        assertEquals("RESULTS", answer.required("status").asText());
        assertEquals(1, answer.required("results").size());
        JsonNode hit = answer.required("results").get(0);
        assertEquals("EXACT_QUOTE", hit.required("evidence").required("kind").asText());
        assertEquals(quote, hit.required("evidence").required("text").asText());
        assertEquals(document.required("content_hash"), hit.required("source").required("content_hash"));
        assertEquals(document.required("snapshot_id"), hit.required("source").required("snapshot_id"));
        assertEquals("MANUAL_IMPORT", hit.required("source").required("source_kind").asText());
        assertRoute(hit.required("route"), List.of(home, document));
        assertFalse(answer.required("acquisition_verified").asBoolean(true));
        assertEquals(0, answer.required("network_requests").asInt());
        JsonNode absent = ok(archive, "research", "answer", "--query", "Mercury 19 sealed actuator torque specification",
            "--job", job, "--from", home.required("page_id").asText(), "--limit", "1");
        assertEquals("NO_RELEVANT_RESULT", absent.required("status").asText());
        assertEquals(0, absent.required("results").size());
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 30_000)
    public void forumReadUsesObservedRouteDeduplicatesPinnedPostAndKeepsRepliesConflictsAndMissingPageExplicit() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        String job = approvedPlan(archive, ORIGIN + "/forum/", 10);
        JsonNode home = imported(archive, job, ORIGIN + "/forum/", fixture(work, "forum-home.html"));
        JsonNode listing = imported(archive, job, ORIGIN + "/forum/category/storage", fixture(work, "forum-listing.html"));
        String thread = ORIGIN + "/forum/thread?id=42&page=1";
        JsonNode first = imported(archive, job, thread, fixture(work, "forum-traditional-1.html"));
        String observedNext = assertStoredPaginationPath(archive, job, first.required("page_id").asText(),
            ORIGIN + "/forum/thread?id=42&page=2");
        JsonNode second = imported(archive, job, observedNext, fixture(work, "forum-traditional-2.html"));
        assertEquals("Archived URL must be the actual observed request target", observedNext, second.required("canonical_url").asText());
        String from = home.required("page_id").asText();
        JsonNode read = ok(archive, "research", "forum-read", "--query", "digest", "--job", job,
            "--from", from, "--thread", thread, "--max-pages", "10");
        assertEquals("PARTIAL", read.required("status").asText());
        assertTrue(read.required("partial_reasons").toString(), contains(read.required("partial_reasons"), "PAGE_NOT_ARCHIVED"));
        assertEquals(1, read.required("threads").size());
        JsonNode posts = read.required("threads").get(0).required("posts");
        assertEquals(5, posts.size());
        Map<String, JsonNode> byId = new HashMap<>();
        for (JsonNode post : posts) assertNull("Duplicate source post ID", byId.put(post.required("source_post_id").asText(), post));
        assertEquals("p100", byId.get("p101").required("reply_to_source_post_id").asText());
        assertTrue(byId.get("p102").required("reply_to_source_post_id").isNull());
        assertTrue(byId.get("p104").required("author").isNull());
        assertTrue(byId.get("p104").required("posted_at").isNull());
        assertRoute(read.required("route"), List.of(home, listing, first, second));
        boolean observedConflict = false;
        for (JsonNode conflict : read.required("conflicts")) {
            assertEquals("INFERENCE", conflict.required("kind").asText());
            assertFalse(conflict.required("truth_determined").asBoolean(true));
            var postIds = new ArrayList<String>();
            for (JsonNode evidence : conflict.required("evidence")) {
                postIds.add(evidence.required("source_post_id").asText());
                assertEquals("MANUAL_IMPORT", evidence.required("source").required("source_kind").asText());
                assertTrue(evidence.required("source").required("content_hash").asText().matches("[a-f0-9]{64}"));
            }
            if (postIds.contains("p101") && postIds.contains("p103")) observedConflict = true;
        }
        assertTrue("Attributed contradictory fixture statements were not kept as separate conflict evidence", observedConflict);
        JsonNode unrelated = ok(archive, "research", "forum-read", "--query", "Mercury sealed actuator torque",
            "--job", job, "--from", from, "--thread", thread, "--max-pages", "10");
        assertEquals(0, unrelated.required("threads").size());
        assertEquals(0, unrelated.required("opinions").size());
        assertEquals(0, unrelated.required("conflicts").size());
        JsonNode limited = ok(archive, "research", "forum-read", "--query", "digest", "--job", job,
            "--from", from, "--thread", thread, "--max-pages", "3");
        assertEquals("PARTIAL", limited.required("status").asText());
        assertTrue(contains(limited.required("partial_reasons"), "PROJECTION_PAGE_BUDGET_EXHAUSTED"));
        assertTrue(limited.required("projection_pages_read").asInt() <= 3);
        imported(archive, job, ORIGIN + "/members/messages", fixture(work, "forum-private.html"));
        JsonNode denied = ok(archive, "research", "forum-read", "--query", "digest", "--job", job,
            "--from", from, "--thread", ORIGIN + "/members/messages", "--max-pages", "10");
        assertTrue(contains(denied.required("partial_reasons"), "ACCESS_RESTRICTED"));
        assertEquals(0, denied.required("threads").size());
        assertEquals(0, denied.required("opinions").size());
        assertFalse(denied.toString().contains("PRIVATE_TRAP_MUST_NOT_EXPORT"));
        assertFalse(read.required("acquisition_verified").asBoolean(true));
        assertFalse(read.required("traversal_verified").asBoolean(true));
        assertEquals(0, read.required("network_requests").asInt());
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 30_000)
    public void explicitCycleVariantAndUnavailableSnapshotRemainPartialWithoutInventedPosts() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        String job = approvedPlan(archive, ORIGIN + "/forum/", 10);
        JsonNode home = imported(archive, job, ORIGIN + "/forum/", fixture(work, "forum-home.html"));
        imported(archive, job, ORIGIN + "/forum/category/storage", fixture(work, "forum-listing.html"));
        String thread = ORIGIN + "/forum/thread?id=42&page=1";
        JsonNode first = imported(archive, job, thread, fixture(work, "forum-traditional-1.html"));
        String observedNext = assertStoredPaginationPath(archive, job, first.required("page_id").asText(),
            ORIGIN + "/forum/thread?id=42&page=2");
        String original = new String(resource("forum-traditional-2.html"), StandardCharsets.UTF_8);
        String unavailableAnchor = "<a href=\"?id=42&amp;page=3\">Unavailable next</a>";
        assertTrue("Explicit variant must actually remove the unavailable next-page control", original.contains(unavailableAnchor));
        Path variant = Files.writeString(work.resolve("cycle-only-page-2.html"), original.replace(unavailableAnchor, ""), StandardCharsets.UTF_8);
        JsonNode second = imported(archive, job, observedNext, variant);
        assertEquals(observedNext, second.required("canonical_url").asText());
        JsonNode cycle = ok(archive, "research", "forum-read", "--query", "digest", "--job", job,
            "--from", home.required("page_id").asText(), "--thread", thread, "--max-pages", "10");
        assertEquals("PARTIAL", cycle.required("status").asText());
        assertTrue(contains(cycle.required("partial_reasons"), "PAGINATION_CYCLE"));
        assertEquals(5, cycle.required("threads").get(0).required("posts").size());

        // Corrupt only this disposable immutable object: readback must stop at the verified first page.
        Path blob = Path.of(second.required("storage_location").asText());
        Files.writeString(blob, "CORRUPT_SNAPSHOT_MUST_NOT_BECOME_A_POST", StandardCharsets.UTF_8);
        JsonNode unavailable = ok(archive, "research", "forum-read", "--query", "digest", "--job", job,
            "--from", home.required("page_id").asText(), "--thread", thread, "--max-pages", "10");
        assertEquals("PARTIAL", unavailable.required("status").asText());
        assertTrue(contains(unavailable.required("partial_reasons"), "SNAPSHOT_UNAVAILABLE_OR_CHANGED"));
        assertEquals(2, unavailable.required("threads").get(0).required("posts").size());
        assertFalse(unavailable.toString().contains("CORRUPT_SNAPSHOT_MUST_NOT_BECOME_A_POST"));
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 30_000)
    public void secondForumLayoutWorksWhileDynamicAndUnknownLayoutsStayExplicitlyUnsupported() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        String semanticUrl = "http://aqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcf7dyd.onion/discussion/7/page/1";
        String job = approvedPlan(archive, semanticUrl, 1);
        JsonNode page = imported(archive, job, semanticUrl, fixture(work, "forum-semantic.html"));
        JsonNode semantic = ok(archive, "research", "forum-read", "--query", "evidence", "--job", job,
            "--from", page.required("page_id").asText(), "--thread", semanticUrl);
        JsonNode posts = semantic.required("threads").get(0).required("posts");
        assertEquals(2, posts.size());
        assertEquals("comment-201", posts.get(1).required("reply_to_source_post_id").asText());
        for (String variant : List.of("dynamic", "unknown")) {
            String url = ORIGIN + "/forum/thread?id=" + (variant.equals("dynamic") ? "44" : "45") + "&page=1";
            String otherJob = approvedPlan(archive, url, 1);
            Path file = variant.equals("dynamic") ? fixture(work, "forum-js-only.html")
                : Files.writeString(work.resolve("unknown.html"), "<html><title>Unknown layout</title><main>Plain page text.</main></html>");
            JsonNode otherPage = imported(archive, otherJob, url, file);
            JsonNode unsupported = ok(archive, "research", "forum-read", "--query", "evidence", "--job", otherJob,
                "--from", otherPage.required("page_id").asText(), "--thread", url);
            assertEquals("PARTIAL", unsupported.required("status").asText());
            assertTrue(contains(unsupported.required("partial_reasons"), variant.equals("dynamic")
                ? "UNSUPPORTED_DYNAMIC_CONTENT" : "UNSUPPORTED_LAYOUT"));
            assertEquals(0, unsupported.required("opinions").size());
            assertFalse(unsupported.toString().contains("DYNAMIC_TRAP"));
        }
        assertEquals(0, transportCalls.get());
    }

    @Test(timeout = 30_000)
    public void literalBookCodeAndProjectMetadataRemainAttributedManualEvidenceWithoutDownloads() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        String bookUrl = ORIGIN + "/books/snapshot-handbook";
        String bookJob = approvedPlan(archive, bookUrl, 1);
        Path bookFile = Files.writeString(work.resolve("book.html"), """
            <!doctype html><html><head><title>Snapshot verification handbook</title>
            <meta name="citation_author" content="Synthetic Author Ω">
            <meta name="citation_isbn" content="978-0-00-000000-2"></head><body>
            <h1>Snapshot verification handbook</h1><span itemprop="bookEdition">Second fixture edition</span>
            <p>Preserve the source snapshot before making a claim.</p></body></html>
            """, StandardCharsets.UTF_8);
        JsonNode book = imported(archive, bookJob, bookUrl, bookFile);
        JsonNode bookAnswer = ok(archive, "research", "answer", "--query", "Snapshot verification handbook", "--job", bookJob,
            "--from", book.required("page_id").asText(), "--limit", "1");
        assertEquals(bookAnswer.toString(), 1, bookAnswer.required("results").size());
        JsonNode bookHit = bookAnswer.required("results").get(0);
        JsonNode bookMetadata = bookHit.required("extraction");
        assertEquals(1, bookMetadata.required("declared_authors").size());
        assertEquals("Synthetic Author Ω", bookMetadata.required("declared_authors").get(0).asText());
        assertEquals("Second fixture edition", bookMetadata.required("declared_edition").asText());
        assertEquals(1, bookMetadata.required("declared_isbn").size());
        assertEquals("978-0-00-000000-2", bookMetadata.required("declared_isbn").get(0).asText());
        assertEquals("LITERAL_DECLARATIONS_OR_ABSENT", bookMetadata.required("metadata_basis").asText());
        assertRoute(bookHit.required("route"), List.of(book));

        String codeUrl = ORIGIN + "/code/unicode-checksum";
        String codeJob = approvedPlan(archive, codeUrl, 1);
        String literalCode = "val note = \"Ω <script>literal</script>\";\nprintln(note)\n";
        String escapedCode = literalCode.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        Path codeFile = Files.writeString(work.resolve("code.html"), "<html><head><title>Unicode checksum code sample</title></head>"
            + "<body><h1>Unicode checksum code sample</h1><pre><code>" + escapedCode + "</code></pre>"
            + "<script>ACTIVE_CODE_PAGE_SCRIPT_MUST_NOT_BECOME_EVIDENCE()</script></body></html>", StandardCharsets.UTF_8);
        JsonNode code = imported(archive, codeJob, codeUrl, codeFile);
        JsonNode codeAnswer = ok(archive, "research", "answer", "--query", "Unicode checksum code sample", "--job", codeJob,
            "--from", code.required("page_id").asText(), "--limit", "1");
        assertEquals(codeAnswer.toString(), 1, codeAnswer.required("results").size());
        JsonNode codeHit = codeAnswer.required("results").get(0);
        JsonNode codeMetadata = codeHit.required("extraction");
        assertEquals(1, codeMetadata.required("code_blocks").size());
        assertEquals(literalCode, codeMetadata.required("code_blocks").get(0).asText());
        assertEquals(0, codeMetadata.required("declared_authors").size());
        assertTrue(codeMetadata.required("declared_edition").isNull());
        assertEquals(0, codeMetadata.required("declared_isbn").size());
        assertFalse(codeAnswer.toString().contains("ACTIVE_CODE_PAGE_SCRIPT_MUST_NOT_BECOME_EVIDENCE"));
        assertRoute(codeHit.required("route"), List.of(code));

        String projectUrl = ORIGIN + "/projects/archive-evidence";
        String projectJob = approvedPlan(archive, projectUrl, 1);
        String externalLicense = "https://licenses.example.invalid/fixture-license.txt";
        String localLicense = ORIGIN + "/licenses/fixture-license.txt";
        Path projectFile = Files.writeString(work.resolve("project.html"), """
            <html><head><title>Archive evidence project license</title></head><body>
            <h1>Archive evidence project license</h1><p>License links are observations only.</p>
            <a rel="license" href="https://licenses.example.invalid/fixture-license.txt">External declared license</a>
            <a rel="license" href="/licenses/fixture-license.txt">Relative declared license</a>
            <a rel="license" href="javascript:unsafeLicense()">Unsafe script</a>
            <a rel="license" href="file:///private/license.txt">Unsafe file</a>
            <a rel="license" href="https://user:password@licenses.example.invalid/private">Unsafe userinfo</a>
            </body></html>
            """, StandardCharsets.UTF_8);
        JsonNode project = imported(archive, projectJob, projectUrl, projectFile);
        JsonNode projectAnswer = ok(archive, "research", "answer", "--query", "Archive evidence project license", "--job", projectJob,
            "--from", project.required("page_id").asText(), "--limit", "1");
        assertEquals(projectAnswer.toString(), 1, projectAnswer.required("results").size());
        JsonNode projectHit = projectAnswer.required("results").get(0);
        JsonNode licenses = projectHit.required("extraction").required("license_links");
        assertEquals(2, licenses.size());
        var licenseUrls = new java.util.HashSet<String>();
        for (JsonNode license : licenses) {
            licenseUrls.add(license.required("url").asText());
            assertFalse(license.required("downloaded").asBoolean(true));
            assertFalse(license.required("verified").asBoolean(true));
        }
        assertEquals(java.util.Set.of(externalLicense, localLicense), licenseUrls);
        assertRoute(projectHit.required("route"), List.of(project));
        for (JsonNode answer : List.of(bookAnswer, codeAnswer, projectAnswer)) {
            assertEquals("RESULTS", answer.required("status").asText());
            assertEquals("MANUAL_IMPORT", answer.required("results").get(0).required("source").required("source_kind").asText());
            assertFalse(answer.required("acquisition_verified").asBoolean(true));
            assertEquals(0, answer.required("network_requests").asInt());
        }
        assertEquals(0, transportCalls.get());
    }

    private static boolean contains(JsonNode array, String text) {
        for (JsonNode value : array) if (text.equals(value.asText())) return true;
        return false;
    }

    private String assertStoredPaginationPath(Path archive, String job, String sourcePageId, String expectedUrl) throws Exception {
        String found = null;
        for (JsonNode edge : ok(archive, "research", "links", job).required("links")) {
            if (!sourcePageId.equals(edge.required("source_page_id").asText())) continue;
            String target = edge.required("target_url").asText();
            if (!target.isBlank() && ForumPagination.canonical(target).equals(expectedUrl)) {
                assertEquals("/forum/thread", java.net.URI.create(target).getPath());
                found = target;
            }
        }
        assertNotNull("Query-only next-page link lost its /forum/thread source path", found);
        return found;
    }

    private void assertRoute(JsonNode route, List<JsonNode> pages) {
        assertEquals("FOUND", route.required("status").asText());
        assertEquals("MANUAL_IMPORT", route.required("provenance").asText());
        assertEquals(pages.size(), route.required("page_ids").size());
        assertEquals(pages.size() - 1, route.required("path").size());
        for (int i = 0; i < pages.size(); i++) {
            JsonNode expected = pages.get(i);
            assertEquals(expected.required("page_id"), route.required("page_ids").get(i));
            JsonNode evidence = route.required("page_evidence").get(i);
            assertEquals(expected.required("content_hash"), evidence.required("content_hash"));
            assertEquals(expected.required("snapshot_id"), evidence.required("snapshot_id"));
            assertEquals("MANUAL_IMPORT", evidence.required("source_kind").asText());
        }
    }
}
