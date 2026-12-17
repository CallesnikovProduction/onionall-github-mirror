package qualification;

import com.google.gson.JsonArray;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import io.grpc.stub.StreamObserver;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.google.gson.JsonObject;
import crawlercommons.urlfrontier.service.rocksdb.RocksDBService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** In-process v1 component contract. Never starts a server or performs acquisition. */
public final class AdmissionBounds {
    // SHA-256 of a fixture label, encoded with the v3 checksum; no private key or live target.
    private static final String ORIGIN = "http://nh3msilcsij3ba4lx5iajujjq2ubamxtxg2iv4wkz3nm6hvfx2iymfqd.onion";
    private static final String SEED = ORIGIN + "/seed";

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static JsonObject command(String action) {
        JsonObject value = new JsonObject();
        value.addProperty("action", action);
        value.addProperty("session_id", "bounded-admission");
        return value;
    }

    private static JsonObject open(int limit) {
        JsonObject value = command("open");
        value.addProperty("origin", ORIGIN);
        value.addProperty("max_depth", 1);
        value.addProperty("max_pages", limit);
        value.addProperty("approved", true);
        JsonArray seeds = new JsonArray();
        seeds.add(SEED);
        value.add("seeds", seeds);
        return value;
    }

    private static JsonObject reserve(String url) {
        JsonObject value = command("reserve");
        value.addProperty("url", url);
        value.addProperty("depth", url.equals(SEED) ? 0 : 1);
        value.addProperty("source_url", url.equals(SEED) ? "" : SEED);
        return value;
    }

    private static int count(RocksDBService db) {
        return db.admissionCommand(command("session")).get("reserved_count").getAsInt();
    }

    private static String outcome(JsonObject reply) {
        return reply.get("outcome").getAsString();
    }

    private static RocksDBService openStore(Path root) {
        return new RocksDBService(Map.of("rocksdb.path", root.toString()), "localhost", 0);
    }

    private static void invalidRequests(RocksDBService db, int cap) {
        JsonObject unapproved = open(cap);
        unapproved.addProperty("approved", false);
        require(outcome(db.admissionCommand(unapproved)).equals("APPROVAL_REQUIRED"), "approval bypass");
        require(outcome(db.admissionCommand(command("session"))).equals("SESSION_NOT_FOUND"), "created session");
        require(outcome(db.admissionCommand(open(cap))).equals("SESSION_OPEN"), "valid scope refused");
        require(outcome(db.admissionCommand(open(cap + 1))).equals("SESSION_CONFLICT"), "quota changed");
        for (String url : List.of(ORIGIN + "/a#fragment", ORIGIN + ":999/a", "file:///fixture")) {
            try {
                JsonObject reply = db.admissionCommand(reserve(url));
                throw new AssertionError("expected v1 malformed-URL refusal, got " + outcome(reply));
            } catch (IllegalArgumentException refused) {
                require(count(db) == 0, "rejected mutation consumed quota");
            }
        }
        require(outcome(db.admissionCommand(reserve(ORIGIN + "/child"))).equals("SOURCE_REJECTED"),
                "unreserved parent authorized descendant");
        require(count(db) == 0, "out-of-order mutation");
    }

    private static Map<String,String> simultaneousClaims(RocksDBService db, int cap) throws Exception {
        Map<String,String> ids = new HashMap<>();
        JsonObject seed = db.admissionCommand(reserve(SEED));
        require(outcome(seed).equals("RESERVED"), "seed denied");
        ids.put(SEED, seed.get("reservation_id").getAsString());
        int workers = 16;
        CyclicBarrier gate = new CyclicBarrier(workers);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<JsonObject>> replies = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                String url = ORIGIN + "/child-" + i % 8;
                replies.add(pool.submit(() -> {
                    gate.await(10, TimeUnit.SECONDS);
                    return db.admissionCommand(reserve(url));
                }));
            }
            Set<Integer> ordinals = new HashSet<>();
            int replayed = 0;
            int denied = 0;
            for (int i = 0; i < replies.size(); i++) {
                JsonObject reply = replies.get(i).get(15, TimeUnit.SECONDS);
                String result = outcome(reply);
                if (result.equals("LIMIT_REJECTED")) { denied++; continue; }
                String url = ORIGIN + "/child-" + i % 8;
                require(url.equals(reply.get("url").getAsString()), "wrong result binding");
                String id = reply.get("reservation_id").getAsString();
                String prior = ids.putIfAbsent(url, id);
                require(prior == null || prior.equals(id), "duplicate reservation identity");
                if (result.equals("ALREADY_RESERVED")) replayed++;
                else {
                    require(result.equals("RESERVED"), "unexpected outcome " + result);
                    int ordinal = reply.get("ordinal").getAsInt();
                    require(ordinal >= 2 && ordinal <= cap && ordinals.add(ordinal), "duplicate ordinal");
                }
            }
            require(denied == workers - 2 * (cap - 1), "unexpected quota denials");
            require(replayed == cap - 1 && ids.size() == cap, "logical duplicates or lost claims");
            require(new HashSet<>(ids.values()).size() == cap, "reservation IDs not unique");
            require(count(db) == cap && ordinals.size() == cap - 1, "reservation count drift");
            return ids;
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10, TimeUnit.SECONDS), "executor did not drain");
        }
    }

    private static void grantBeforeDelivery() throws Exception {
        try (RocksDBService db = openStore(Files.createTempDirectory("qualification-grant-"))) {
            require(outcome(db.admissionCommand(open(1))).equals("SESSION_OPEN"), "launch denied");
            require(outcome(db.admissionCommand(reserve(SEED))).equals("RESERVED"), "reserve denied");
            var seen = new AtomicInteger(-1);
            var delivered = new AtomicInteger();
            var terminal = new AtomicInteger();
            var error = new AtomicReference<Throwable>();
            var completion = new CountDownLatch(1);
            var request = GetParams.newBuilder().setCrawlID("bounded-admission")
                    .setMaxQueues(1).setMaxUrlsPerQueue(1).setDelayRequestable(120).build();
            db.getURLs(request, new StreamObserver<URLInfo>() {
                @Override public void onNext(URLInfo info) {
                    delivered.incrementAndGet();
                    try {
                        require(SEED.equals(info.getUrl()), "unrelated item delivered");
                        require(terminal.get() == 0, "item after terminal event");
                        // The observer is an application code boundary. Read its own work, never mutate it.
                        seen.set(db.admissionCommand(command("counts"))
                                .getAsJsonObject("counts").get("held").getAsInt());
                    } catch (Throwable failure) {
                        error.compareAndSet(null, failure);
                    }
                }
                @Override public void onError(Throwable failure) {
                    error.compareAndSet(null, failure);
                    terminal.incrementAndGet();
                    completion.countDown();
                }
                @Override public void onCompleted() {
                    terminal.incrementAndGet();
                    completion.countDown();
                }
            });
            require(completion.await(12, TimeUnit.SECONDS), "missing terminal event");
            if (error.get() != null) throw new AssertionError("delivery error", error.get());
            require(terminal.get() == 1 && delivered.get() == 1, "delivery count");
            int after = db.admissionCommand(command("counts")).getAsJsonObject("counts").get("held").getAsInt();
            require(seen.get() == 1 && after == 1,
                    "FRT-DEL-003 / FRT-LEASE-002 / FRT-DEL-001: held at delivery=" + seen.get() + ", after=" + after);
            System.out.println("PASS component observer sees grant at delivery");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("delivery")) {
            grantBeforeDelivery();
            return;
        }
        require(args.length == 0, "expected no arguments or delivery");
        for (int cap : new int[] {1, 2, 5, 9}) {
            Path dbRoot = Files.createTempDirectory("qualification-claim-");
            Map<String,String> ids;
            try (RocksDBService db = openStore(dbRoot)) {
                invalidRequests(db, cap);
                ids = simultaneousClaims(db, cap);
                db.admissionCommand(command("seal"));
            }
            for (int reopen = 0; reopen < 2; reopen++) {
                try (RocksDBService db = openStore(dbRoot)) {
                    require(count(db) == cap, "count lost after reopen");
                    for (var item : ids.entrySet()) {
                        JsonObject reply = db.admissionCommand(reserve(item.getKey()));
                        require(outcome(reply).equals("ALREADY_RESERVED"), "replay not idempotent");
                        require(item.getValue().equals(reply.get("reservation_id").getAsString()), "ID drift");
                    }
                    require(outcome(db.admissionCommand(reserve(ORIGIN + "/new"))).equals("SESSION_SEALED"),
                            "sealed run admits work");
                    require(count(db) == cap, "sealed replay consumed quota");
                }
            }
            System.out.println("PASS component FRT-AC-001/002/003/006 subset cap=" + cap);
        }
    }
}
