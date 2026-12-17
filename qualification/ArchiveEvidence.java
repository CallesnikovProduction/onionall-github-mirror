package qualification;

import dev.onionall.brawler.archive.ArchiveStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Closed H2+object fixture; no parser bolt, transport or network access. */
public final class ArchiveEvidence {
    private static final String URL = "http://nh3msilcsij3ba4lx5iajujjq2ubamxtxg2iv4wkz3nm6hvfx2iymfqd.onion/";
    private static final byte[] HTML = "<html><body>evidence-421</body></html>".getBytes(StandardCharsets.UTF_8);

    private static void require(boolean assertion, String problem) {
        if (!assertion) throw new AssertionError(problem);
    }

    private static String plan(ArchiveStore store, int cap) throws IOException {
        String id = (String) store.createPlan(List.of(URL), 1, cap, "offline-fixture").get("plan_id");
        store.approvePlan(id);
        return id;
    }

    private static long snapshots(ArchiveStore store, String id) throws IOException {
        return ((Number) store.job(id).get("snapshots")).longValue();
    }

    private static void twoOriginsOfEvidence() throws Exception {
        Path root = Files.createTempDirectory("qualification-snapshots-");
        String id;
        String first;
        try (var store = new ArchiveStore(root)) {
            id = plan(store, 2);
            var imported = store.importHtml(id, URL, HTML, List.of());
            first = (String) imported.get("page_id");
            require("MANUAL_IMPORT".equals(imported.get("source_kind")), "manual origin lost");
            require(imported.get("fetched_at") == null && Integer.valueOf(0).equals(imported.get("http_status")),
                    "manual import claims a network response");
            var other = store.importHtml(id, URL + "other", HTML, List.of());
            require(!first.equals(other.get("page_id")), "URL identities collapsed");
            require(imported.get("content_hash").equals(other.get("content_hash")), "inconsistent digest");
            require(snapshots(store, id) == 2, "logical observations merged");
        }
        try (var store = new ArchiveStore(root)) {
            require(first.equals(store.importHtml(id, URL, HTML, List.of()).get("page_id")), "replay changed identity");
            require(snapshots(store, id) == 2, "duplicate logical observation");
            var recorded = store.archive(id, URL, 0, URL, 200, "text/html", HTML, List.of());
            require("CRAWLER".equals(recorded.get("source_kind")), "recorded acquisition provenance lost");
            require(snapshots(store, id) == 3, "two evidence types collapsed");
        }
        try (var store = new ArchiveStore(root)) {
            var history = (List<?>) store.page(first).get("history");
            require(history.size() == 2 && snapshots(store, id) == 3, "history lost on reopen");
        }
    }

    private static void commitRace() throws Exception {
        Path root = Files.createTempDirectory("qualification-concurrent-");
        String id;
        try (var a = new ArchiveStore(root); var b = new ArchiveStore(root)) {
            id = plan(a, 1);
            CyclicBarrier start = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var left = pool.submit(() -> compete(start, a, id, "left"));
                var right = pool.submit(() -> compete(start, b, id, "right"));
                int winners = left.get(20,TimeUnit.SECONDS) + right.get(20,TimeUnit.SECONDS);
                require(winners == 1 && snapshots(b,id) == 1, "capacity arbitration failed");
            } finally {
                pool.shutdownNow();
                require(pool.awaitTermination(10, TimeUnit.SECONDS), "worker leak");
            }
        }
        try (var check = new ArchiveStore(root)) {
            require(snapshots(check,id) == 1, "capacity drift after reopen");
        }
    }

    private static int compete(CyclicBarrier start, ArchiveStore store, String id, String name) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            store.importHtml(id, URL + name, HTML, List.of());
            return 1;
        } catch (IOException denied) {
            String cause = String.valueOf(denied.getMessage()).toLowerCase(Locale.ROOT);
            if (!(cause.contains("limit") || cause.contains("capacity") || cause.contains("quota"))) {
                throw denied; // Network/SQL/ownership failure is not a successful boundary rejection.
            }
            return 0;
        }
    }

    private static void conflictingObject() throws Exception {
        Path root = Files.createTempDirectory("qualification-preserve-");
        String id;
        Path object;
        byte[] damaged = HTML.clone();
        damaged[10] ^= 1;
        try (var store = new ArchiveStore(root)) {
            id = plan(store,2);
            var saved = store.importHtml(id,URL,HTML,List.of());
            object = Path.of((String) saved.get("storage_location")).toRealPath();
            require(object.startsWith(root.toRealPath()) && Files.isRegularFile(object), "outside fixture");
        }
        Files.write(object,damaged);
        try (var store = new ArchiveStore(root)) {
            try {
                store.importHtml(id, URL + "other", HTML, List.of());
                throw new AssertionError("conflicting bytes silently accepted");
            } catch (IOException rejected) {
                require(snapshots(store,id) == 1, "uncommitted snapshot published");
                require(Arrays.equals(damaged, Files.readAllBytes(object)), "silent repair modified evidence");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        twoOriginsOfEvidence();
        System.out.println("PASS component ARC-DATA-001/002 ARC-STORE-002/004 subset");
        commitRace();
        System.out.println("PASS component ARC-STORE-005 concurrent cap subset");
        conflictingObject();
        System.out.println("PASS component ARC-STORE-003/006 conflicting-object subset");
    }
}
