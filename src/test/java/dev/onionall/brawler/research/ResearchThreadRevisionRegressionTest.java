package dev.onionall.brawler.research;

import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tools.OnionSmoke;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;

/** <b>Сохраняет конфликтующие наблюдения одного URL в разных архивных заданиях.</b> */
public class ResearchThreadRevisionRegressionTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String URL = "http://" + OnionSmoke.HOST + "/topic/42";

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @Test public void threeConflictingCapturesOfTheSamePageKeepEverySnapshot() throws Exception {
        var root = temporary.newFolder().toPath().resolve("archive");
        var captures = new ArrayList<Map<String, Object>>();
        try (var store = new ArchiveStore(root)) {
            for (String message : List.of("Initial observation", "Second observation", "Third observation")) {
                String job = (String) store.createPlan(List.of(URL), 1, 3, "manual-thread-test").get("plan_id");
                store.approvePlan(job);
                String html = "<html><title>Controlled discussion</title><body>" +
                    "<div class='post' id='p101'><div class='postbody'><p class='author'>" +
                    "<a class='username'>Alice</a></p><div class='content'>" + message +
                    "</div></div></div></body></html>";
                var imported = store.importHtml(job, URL, html.getBytes(StandardCharsets.UTF_8), List.of());
                captures.add(store.page((String) imported.get("page_id")));
            }
        }
        var repeated = new ArrayList<>(captures);
        repeated.add(captures.get(1));
        var session = Map.<String, Object>of("session_id", UUID.randomUUID().toString(),
            "mode", "THREAD", "thread_seed_url", URL);
        var thread = ResearchThreads.INSTANCE.extract(session, repeated, root).getFirst();
        var posts = rows(thread.get("posts"));
        assertEquals(3, posts.size());
        assertEquals(3, posts.stream().map(post -> post.get("post_id")).distinct().count());
        assertEquals(captures.stream().map(page -> page.get("snapshot_id")).toList(),
            posts.stream().map(post -> rows(post.get("provenance")).getFirst().get("snapshot_id")).toList());
        assertEquals(captures.stream().map(page -> page.get("job_id")).toList(),
            posts.stream().map(post -> rows(post.get("provenance")).getFirst().get("job_id")).toList());
        assertEquals(List.of("p101"), thread.get("conflicting_source_post_ids"));
    }
}
