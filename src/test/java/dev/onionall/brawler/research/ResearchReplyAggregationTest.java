package dev.onionall.brawler.research;

import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tools.OnionSmoke;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * Reply aggregation through verified disposable HTML snapshots. Explicit reply
 * targets are supplied by independent DOM fixtures, never injected into post maps.
 * These MANUAL_IMPORT captures do not establish crawler or live forum acceptance.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ResearchReplyAggregationTest {
    private static final String URL = "http://" + OnionSmoke.HOST + "/topic/42";
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static String post(String id, String target, String text) {
        return "<div class='post' id='" + id + "'" + (target == null ? "" : " data-reply-to='" + target + "'")
            + "><div class='postbody'><div class='content'>" + text + "</div></div></div>";
    }

    private static String page(String target) {
        return "<html><head><title>Controlled reply discussion</title></head><body>"
            + post("p100", null, "First observed target.") + post("p200", null, "Second observed target.")
            + post("p101", target, "The same repeated reply body.") + "</body></html>";
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private Map<String, Object> thread(String firstTarget, String secondTarget) throws Exception {
        var root = temporary.newFolder().toPath().resolve("archive");
        try (var archive = new ArchiveStore(root)) {
            String job = (String) archive.createPlan(List.of(URL), 1, 2, "reply-aggregation-fixture").get("plan_id");
            archive.approvePlan(job);
            List<Map<String, Object>> captures = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                var imported = archive.importHtml(job, URL + "?page=" + (index + 1),
                    page(index == 0 ? firstTarget : secondTarget).getBytes(StandardCharsets.UTF_8), List.of());
                assertEquals("MANUAL_IMPORT", imported.get("source_kind"));
                captures.add(archive.page((String) imported.get("page_id")));
            }
            var threads = ResearchThreads.INSTANCE.extract(Map.of("session_id", UUID.randomUUID().toString(),
                "mode", "THREAD", "thread_seed_url", URL), captures, root);
            assertEquals(1, threads.size());
            return threads.getFirst();
        }
    }

    @Test public void samePostAndBodyWithConflictingExplicitRepliesRemainSeparateObservations() throws Exception {
        var thread = thread("p100", "p200");
        var replies = rows(thread.get("posts")).stream().filter(post -> "p101".equals(post.get("source_post_id"))).toList();
        assertEquals(2, replies.size());
        assertEquals(replies.get(0).get("text"), replies.get(1).get("text"));
        assertEquals(Set.of("p100", "p200"), replies.stream().map(post -> post.get("reply_to_source_post_id")).collect(Collectors.toSet()));
        assertNotEquals(replies.get(0).get("post_id"), replies.get(1).get("post_id"));
        assertTrue(((List<?>) thread.get("conflicting_source_post_ids")).contains("p101"));
        assertEquals("PARTIAL", thread.get("extraction_status"));
        for (var reply : replies) {
            assertEquals("EXPLICIT_CONTAINER_DATA_REPLY_TO_SAME_PAGE", reply.get("reply_basis"));
            assertEquals(1, rows(reply.get("provenance")).size());
        }
    }

    @Test public void repeatedPinnedBodyWithSameExplicitReplyDeduplicatesAndRetainsBothSnapshots() throws Exception {
        var thread = thread("p100", "p100");
        var replies = rows(thread.get("posts")).stream().filter(post -> "p101".equals(post.get("source_post_id"))).toList();
        assertEquals(1, replies.size());
        var reply = replies.getFirst();
        assertEquals("p100", reply.get("reply_to_source_post_id"));
        assertEquals("EXPLICIT_CONTAINER_DATA_REPLY_TO_SAME_PAGE", reply.get("reply_basis"));
        var provenance = rows(reply.get("provenance"));
        assertEquals(2, provenance.size());
        assertEquals(2, provenance.stream().map(row -> row.get("source_page_id")).distinct().count());
        assertEquals(2, provenance.stream().map(row -> row.get("snapshot_id")).distinct().count());
        assertTrue(((List<?>) thread.get("conflicting_source_post_ids")).isEmpty());
    }
}
