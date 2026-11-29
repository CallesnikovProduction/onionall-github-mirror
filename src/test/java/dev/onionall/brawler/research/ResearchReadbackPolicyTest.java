package dev.onionall.brawler.research;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Independent graph-policy controls over verified disposable HTML/H2 snapshots.
 *
 * <p>Only detached observation maps are tampered with; durable graph/source bytes
 * remain unchanged. Rejected or historical route evidence must not authorize an
 * additional document projection. No external network or crawl is involved.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ResearchReadbackPolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ORIGIN = "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion";
    private static final String THREAD = ORIGIN + "/forum/thread?id=42&page=1";
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static byte[] html(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static JsonNode tree(Object value) { return JSON.valueToTree(value); }

    @Test(timeout = 20_000)
    public void rejectedAndHistoricalEdgesCannotAuthorizeAnyRouteDocumentRead() throws Exception {
        Path root = temporary.newFolder().toPath();
        try (var store = new ArchiveStore(root)) {
            String job = (String) store.createPlan(List.of(ORIGIN + "/forum/start"), 2, 3, "policy-fixture").get("plan_id");
            store.approvePlan(job);
            var start = store.importHtml(job, ORIGIN + "/forum/start", html("<html><title>Forum index</title><a href='"
                + THREAD + "'>Digest verification discussion</a></html>"),
                List.of(Map.of("target_url", THREAD, "disposition", "MANUAL_UNSCHEDULED")));
            store.importHtml(job, THREAD, html("<html><title>Digest verification</title><div class='post' id='p1'>"
                + "<div class='postbody'><div class='content'>Digest verification succeeds.</div></div></div></html>"), List.of());
            Map<String, Object> pages = store.pages(job, 20);
            Map<String, Object> original = store.links(job, 100);
            for (String attack : List.of("rejected", "historical", "unobserved-query-alias")) {
                Map<String, Object> changed = JSON.convertValue(original, new TypeReference<Map<String, Object>>() {});
                @SuppressWarnings("unchecked")
                var edges = (List<Map<String, Object>>) changed.get("links");
                assertEquals(1, edges.size());
                if (attack.equals("rejected")) edges.get(0).put("disposition", "SCOPE_REJECTED");
                else if (attack.equals("historical")) edges.get(0).put("snapshot_id", UUID.randomUUID().toString());
                else edges.get(0).put("target_url", ORIGIN + "/forum/thread?page=1&id=42");
                AtomicInteger reads = new AtomicInteger();
                JsonNode denied = tree(ResearchReadback.forum(job, (String) start.get("page_id"), THREAD, 10, "digest",
                    pages, changed, id -> {
                        reads.incrementAndGet();
                        try { return store.researchDocument(id); }
                        catch (java.io.IOException failure) { throw new UncheckedIOException(failure); }
                    }));
                assertEquals(attack, "PARTIAL", denied.required("status").asText());
                assertEquals(attack + " route unexpectedly read a document", 0, reads.get());
                assertEquals(0, denied.required("threads").size());
                assertEquals(0, denied.required("opinions").size());
                assertEquals(0, denied.required("conflicts").size());
            }
            assertEquals("Detached negative controls altered durable graph", tree(original), tree(store.links(job, 100)));
        }
    }

    @Test(timeout = 20_000)
    public void sameTextAnonymousPostsRetainDistinctObservationIdentityWithoutInventedReply() throws Exception {
        Path root = temporary.newFolder().toPath();
        try (var store = new ArchiveStore(root)) {
            String job = (String) store.createPlan(List.of(THREAD), 0, 1, "anonymous-post-fixture").get("plan_id");
            store.approvePlan(job);
            String anonymous = "<article itemscope itemtype='https://schema.org/DiscussionForumPosting'>"
                + "<div itemprop='text'>Digest verification observed.</div></article>";
            var source = store.importHtml(job, THREAD, html("<html><title>Digest verification discussion</title>"
                + anonymous + anonymous + "</html>"), List.of());
            AtomicInteger reads = new AtomicInteger();
            JsonNode result = tree(ResearchReadback.forum(job, (String) source.get("page_id"), THREAD, 2, "digest",
                store.pages(job, 20), store.links(job, 100), id -> {
                    reads.incrementAndGet();
                    try { return store.researchDocument(id); }
                    catch (java.io.IOException failure) { throw new UncheckedIOException(failure); }
                }));
            assertEquals(result.toString(), "LOCAL_READBACK", result.required("status").asText());
            assertEquals(1, reads.get());
            assertEquals(2, result.required("threads").get(0).required("posts").size());
            assertEquals("Same text is not an observed source post ID", 2, result.required("opinions").size());
            for (JsonNode opinion : result.required("opinions")) {
                assertTrue(opinion.required("source_post_id").isNull());
                assertTrue(opinion.required("reply_to_source_post_id").isNull());
            }
            assertEquals(0, result.required("conflicts").size());
        }
    }

    @Test(timeout = 20_000)
    public void offTopicPostRetainsOnlyOrderedIdentityAndProvenanceWithoutLeakingItsContent() throws Exception {
        Path root = temporary.newFolder().toPath();
        try (var store = new ArchiveStore(root)) {
            String job = (String) store.createPlan(List.of(THREAD), 0, 1, "minimal-excerpt-fixture").get("plan_id");
            store.approvePlan(job);
            String body = """
                <!doctype html><html><head><title>Digest verification discussion</title></head><body>
                <div class="post" id="p1"><div class="postbody"><p class="author"><a class="username">Relevant fixture author</a></p>
                <div class="content"><p>Digest verification preserves evidence.</p></div></div></div>
                <div class="post" id="p2" data-reply-to="p1"><div class="postbody">
                <p class="author"><a class="username">OFF_TOPIC_AUTHOR_MARKER</a><time datetime="2026-11-22T12:30:00Z">Observed</time></p>
                <div class="content"><p>OFF_TOPIC_BODY_MARKER garden seedlings.</p>
                <blockquote><p>OFF_TOPIC_QUOTE_MARKER watering.</p></blockquote>
                <pre><code>OFF_TOPIC_CODE_MARKER()</code></pre>
                <a href="/garden/OFF_TOPIC_LINK_MARKER">OFF_TOPIC_LINK_TEXT_MARKER</a>
                </div></div></div></body></html>
                """;
            var source = store.importHtml(job, THREAD, html(body), List.of());
            AtomicInteger reads = new AtomicInteger();
            JsonNode result = tree(ResearchReadback.forum(job, (String) source.get("page_id"), THREAD, 2, "digest",
                store.pages(job, 20), store.links(job, 100), id -> {
                    reads.incrementAndGet();
                    try { return store.researchDocument(id); }
                    catch (java.io.IOException failure) { throw new UncheckedIOException(failure); }
                }));
            assertEquals(1, reads.get());
            assertFalse("Unrelated body/author/quote/code/link leaked through another output field: " + result,
                result.toString().contains("OFF_TOPIC_"));
            JsonNode posts = result.required("threads").get(0).required("posts");
            assertEquals(2, posts.size());
            assertEquals("p1", posts.get(0).required("source_post_id").asText());
            assertEquals("p2", posts.get(1).required("source_post_id").asText());
            JsonNode omitted = posts.get(1);
            assertFalse(omitted.required("excerpt_included").asBoolean(true));
            assertEquals("OUTSIDE_LITERAL_QUERY_MATCH", omitted.required("omission_reason").asText());
            assertEquals("p1", omitted.required("reply_to_source_post_id").asText());
            assertEquals("2026-11-22T12:30:00Z", omitted.required("posted_at").asText());
            JsonNode provenance = omitted.required("provenance").get(0);
            assertEquals(source.get("page_id"), provenance.required("source_page_id").asText());
            assertEquals(source.get("snapshot_id"), provenance.required("snapshot_id").asText());
            assertEquals("MANUAL_IMPORT", provenance.required("source_kind").asText());
            assertEquals(1, result.required("opinions").size());
            assertEquals("p1", result.required("opinions").get(0).required("source_post_id").asText());
            assertEquals(0, result.required("conflicts").size());
            // Redaction changes the projection only; the immutable original remains available as raw archive evidence.
            assertTrue(new String(java.nio.file.Files.readAllBytes(Path.of((String) source.get("storage_location"))),
                StandardCharsets.UTF_8).contains("OFF_TOPIC_BODY_MARKER"));
        }
    }
}
