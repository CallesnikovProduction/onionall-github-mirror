package dev.onionall.brawler.research;

import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tools.OnionSmoke;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** <b>Проверяет свежесть публикации derived evidence под revision CAS на локальном H2.</b> */
public class ResearchEvidencePublicationTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String URL = "http://" + OnionSmoke.HOST + "/topic/42";

    private static final class Backend implements ResearchWorkflow.Backend {
        final Path root;
        final AtomicReference<Thread> delayed = new AtomicReference<>();
        final CountDownLatch snapshotRead = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Backend(Path root) { this.root = root; }

        @Override public Path archiveRoot() { return root; }
        @Override public Map<String, Object> create(Map<String, ? extends Object> doc) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.createResearchSession(doc); }
        }
        @Override public Map<String, Object> load(String id) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.researchSession(id); }
        }
        @Override public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> doc)
                throws Exception {
            try (var store = new ArchiveStore(root)) { return store.updateResearchSession(id, revision, doc); }
        }
        @Override public boolean exists(String id) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.researchSessionExists(id); }
        }
        @Override public Map<String, Object> plan(String url, int depth, int pages, String provider) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.createPlan(List.of(url), depth, pages, provider); }
        }
        @Override public Map<String, Object> approve(String job) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.approvePlan(job); }
        }
        @Override public Map<String, Object> start(String job, Path runtime, Path token) {
            throw new AssertionError("No crawl execution");
        }
        @Override public Map<String, Object> status(String job, Path runtime, Path token) {
            return Map.of("authoritative_readback_current", false, "job_state", "UNKNOWN");
        }
        @Override public Map<String, Object> pages(String id) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.pages(id, 100); }
        }
        @Override public Map<String, Object> page(String id) throws Exception {
            try (var store = new ArchiveStore(root)) { return store.page(id); }
        }
        @Override public Map<String, Object> errors(String id) throws Exception {
            if (delayed.compareAndSet(Thread.currentThread(), null)) {
                // results() verifies page details before querying error history.
                snapshotRead.countDown();
                assertTrue("Timed out waiting to resume older read", release.await(20, TimeUnit.SECONDS));
            }
            return Map.of("rows", List.of());
        }
        @Override public Map<String, Object> links(String id) { throw new AssertionError("Links come from page details"); }
        @Override public void print(Map<String, ? extends Object> value) { throw new AssertionError("No CLI in this fixture"); }
    }

    private record Fixture(Backend backend, ResearchWorkflow workflow, String session, String job) { }

    private Fixture fixture() throws Exception {
        var backend = new Backend(temporary.newFolder().toPath().resolve("archive"));
        var workflow = new ResearchWorkflow(backend, (runtime, query, limit) -> {
            throw new AssertionError("No discovery");
        });
        var plan = workflow.threadPlan(URL, 3);
        String id = (String) plan.get("session_id");
        workflow.approve(id);
        return new Fixture(backend, workflow, id, (String) rows(plan.get("seeds")).getFirst().get("job_id"));
    }

    private Map<String, Object> snapshot(Fixture f, String body) throws IOException {
        String html = "<html><title>Controlled discussion</title><body>" +
            "<div class='post' id='p101'><div class='postbody'><p class='author'><a class='username'>Alice</a></p>" +
            "<div class='content'>" + body + " <a href='/manual.pdf'>Manual</a></div></div></div></body></html>";
        try (var store = new ArchiveStore(f.backend.root)) {
            return store.importHtml(f.job, URL, html.getBytes(StandardCharsets.UTF_8), List.of());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) { return (List<Map<String, Object>>) value; }

    private record Reader(Thread caller, FutureTask<Map<String, Object>> outcome) { }

    private Reader delayedRead(Fixture f) {
        var outcome = new FutureTask<>(() -> {
            f.backend.delayed.set(Thread.currentThread());
            return f.workflow.results(f.session, null, null);
        });
        var caller = new Thread(outcome, "old-research-evidence-read");
        caller.setDaemon(true);
        caller.start();
        return new Reader(caller, outcome);
    }

    @Test public void delayedReadCannotOverwriteNewerThreadsAndSameFileProvenance() throws Exception {
        var f = fixture();
        var earlier = snapshot(f, "Earlier text");
        Reader reader = delayedRead(f);
        try {
            assertTrue(f.backend.snapshotRead.await(20, TimeUnit.SECONDS));
            var latest = snapshot(f, "Later text");
            assertEquals(earlier.get("page_id"), latest.get("page_id"));
            assertNotEquals(earlier.get("snapshot_id"), latest.get("snapshot_id"));
            f.workflow.results(f.session, null, null);
            var published = f.backend.load(f.session);
            var post = rows(rows(published.get("threads")).getFirst().get("posts")).getFirst();
            var file = rows(published.get("file_candidates")).getFirst();
            assertEquals(latest.get("snapshot_id"), post.get("snapshot_id"));
            assertEquals(latest.get("snapshot_id"), rows(file.get("provenance")).getFirst().get("snapshot_id"));

            f.backend.release.countDown();
            var failed = assertThrows(ExecutionException.class, () -> reader.outcome.get(20, TimeUnit.SECONDS));
            assertTrue(failed.getCause() instanceof IOException);
            assertTrue(failed.getCause().getMessage().contains("Research evidence changed"));
            assertEquals(published, f.backend.load(f.session));
        } finally {
            f.backend.release.countDown();
            reader.caller.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test public void unrelatedSessionRevisionDoesNotBlockOrGetLostByEvidencePublication() throws Exception {
        var f = fixture();
        snapshot(f, "Current text");
        Reader reader = delayedRead(f);
        try {
            assertTrue(f.backend.snapshotRead.await(20, TimeUnit.SECONDS));
            var before = f.backend.load(f.session);
            var modified = new LinkedHashMap<>(before);
            modified.put("observer_note", "unrelated concurrent update");
            f.backend.save(f.session, ((Number) before.get("revision")).longValue(), modified);
            f.backend.release.countDown();
            assertEquals(1, rows(reader.outcome.get(20, TimeUnit.SECONDS).get("threads")).size());
            assertEquals("unrelated concurrent update", f.backend.load(f.session).get("observer_note"));
        } finally {
            f.backend.release.countDown();
            reader.caller.join(TimeUnit.SECONDS.toMillis(5));
        }
    }
}
