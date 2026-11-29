package dev.onionall.brawler.research;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * Explicit same-page reply evidence for the two controlled forum contracts.
 * Fixtures are independent of extraction; quotes and missing/cross-page targets
 * must never manufacture a reply or chronology.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ForumReplyContractTest {
    private static final String URL = "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/thread/42";

    private Map<String, Object> fixture(String name) throws Exception {
        try (var input = getClass().getResourceAsStream("/research/provider-planning/" + name)) {
            assertNotNull(name, input);
            return ForumExtractor.extract(URL, input.readAllBytes());
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> posts(Map<String, Object> capture) {
        return (List<Map<String, Object>>) capture.get("posts");
    }

    private Map<String, Object> post(Map<String, Object> capture, String id) {
        return posts(capture).stream().filter(p -> id.equals(p.get("source_post_id"))).findFirst().orElseThrow();
    }

    private static String traditional(String id, String attribute, String text) {
        return "<div class='post' id='" + id + "' " + attribute + "><div class='postbody'><div class='content'>"
            + text + "</div></div></div>";
    }

    @Test public void traditionalAndSemanticFixturesExposeOnlyExplicitSamePageReply() throws Exception {
        var first = fixture("forum-traditional-1.html");
        assertEquals("p100", post(first, "p101").get("reply_to_source_post_id"));
        assertEquals("EXPLICIT_CONTAINER_DATA_REPLY_TO_SAME_PAGE", post(first, "p101").get("reply_basis"));
        assertNull(post(first, "p100").get("reply_to_source_post_id"));
        var semantic = fixture("forum-semantic.html");
        assertEquals("comment-201", post(semantic, "comment-202").get("reply_to_source_post_id"));
        assertEquals("EXPLICIT_CONTAINER_DATA_REPLY_TO_SAME_PAGE", post(semantic, "comment-202").get("reply_basis"));
    }

    @Test public void quoteAndCaptureOrderDoNotEstablishReply() throws Exception {
        var second = fixture("forum-traditional-2.html");
        var quoted = post(second, "p102");
        assertFalse(((List<?>) quoted.get("quotes")).isEmpty());
        for (var post : posts(second)) {
            assertNull(post.get("reply_to_source_post_id"));
            assertNull(post.get("reply_basis"));
        }
    }

    @Test public void malformedSelfMissingAndAmbiguousTargetsRemainNullWithLimitation() {
        for (String target : List.of("", "p101", "p999", "p100 p200", "#p100", "p100\n", "x".repeat(129))) {
            String html = traditional("p100", "", "target") + traditional("p101", "data-reply-to='" + target + "'", "reply");
            assertUnresolved(html, "p101");
        }
        assertUnresolved(traditional("p100", "", "target") + traditional("p100", "", "duplicate")
            + traditional("p101", "data-reply-to='p100'", "reply"), "p101");
        assertUnresolved(traditional("p100", "", "target") + "<span id='p100'>unrelated duplicate</span>"
            + traditional("p101", "data-reply-to='p100'", "reply"), "p101");
        assertUnresolved("<span id='p100'>not an extracted post</span>"
            + traditional("p101", "data-reply-to='p100'", "reply"), "p101");
        assertUnresolved(traditional("p100", "", "target") + traditional("p101", "data-reply-to='p100'", "reply")
            + traditional("p101", "", "duplicate source"), "p101");
    }

    private void assertUnresolved(String html, String id) {
        var capture = ForumExtractor.extract(URL, html.getBytes(StandardCharsets.UTF_8));
        var reply = post(capture, id);
        assertNull(reply.get("reply_to_source_post_id"));
        assertNull(reply.get("reply_basis"));
        assertTrue(capture.get("limitations").toString().contains("REPLY_TARGET_NOT_UNAMBIGUOUS_ON_CAPTURED_PAGE"));
    }
}
