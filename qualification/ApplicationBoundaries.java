package qualification;

import dev.onionall.brawler.admission.FrontierReadback;
import dev.onionall.brawler.admission.JobStatus;
import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tor.TorPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Public client-side API tests with no network calls or private application state. */
public final class ApplicationBoundaries {
    private static final String HOST = "nh3msilcsij3ba4lx5iajujjq2ubamxtxg2iv4wkz3nm6hvfx2iymfqd.onion";
    private static final String ORIGIN = "http://" + HOST;

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface Checked { void run() throws IOException; }

    private static void expectFailure(Checked body) {
        try {
            body.run();
            throw new AssertionError("required explicit refusal");
        } catch (IOException refused) {
            require(!String.valueOf(refused.getMessage()).contains("fixture-secret"), "input leaked into exception");
        }
    }

    private static void invalidSession() throws IOException {
        Map<String,Object> plan = Map.of("plan_id", "fixed-id", "depth", 1, "max_pages", 2,
                "origin", ORIGIN,"seeds", List.of(ORIGIN + "/"),"approved",true);
        Map<String,Object> expected = Map.of("session_id","fixed-id", "max_depth",1,
                "max_pages",2, "origin", ORIGIN, "seeds", List.of(ORIGIN + "/"),
                "approved", true, "policy_version",1);
        var actual = new HashMap<>(expected);
        var envelope = Map.<String,Object>of("spec",actual,"outcome","SESSION_OPEN",
                "sealed",false,"reserved_count",0);
        FrontierReadback.verifySession(envelope,plan);
        Map<String,Object> changes = Map.of("session_id","other", "max_depth",2,"max_pages",3,
                "origin","https://" + HOST, "seeds",List.of(ORIGIN + "/other"),
                "approved",false, "policy_version",2);
        for (var change : changes.entrySet()) {
            actual.put(change.getKey(),change.getValue());
            expectFailure(() -> FrontierReadback.verifySession(envelope,plan));
            actual.remove(change.getKey());
            expectFailure(() -> FrontierReadback.verifySession(envelope,plan));
            actual.put(change.getKey(),expected.get(change.getKey()));
        }
        FrontierReadback.verifySession(envelope,plan);
        System.out.println("PASS validation: 14 missing or conflicting v1 approval fields refused");
    }

    private static void unresolvedWork() {
        int cases=0;
        // Exhaust all non-negative compositions of up to 5 reservations over the 5 v1 states.
        for (int p=0;p<=5;p++) for (int h=0;h<=5-p;h++) for (int w=0;w<=5-p-h;w++)
            for (int u=0;u<=5-p-h-w;u++) for (int x=0;x<=5-p-h-w-u;x++) {
                int n = p+h+w+u+x;
                var state = new FrontierReadback.Counts("fixed-id",Instant.EPOCH,n,p,h,w,u,x,
                        null,null,null,null,p+h+w==0 ? null : Instant.EPOCH.plusSeconds(1));
                for (var worker : List.of(new JobStatus.Worker(false,0,"normal exit"),
                        new JobStatus.Worker(false,1,"failed exit"),new JobStatus.Worker(null,null,"unknown"),
                        new JobStatus.Worker(true,null,"alive"))) {
                    var result = JobStatus.assess(true,true,true,state,worker);
                    require(result.state()!=JobStatus.State.COMPLETE && result.completion()!=JobStatus.Completion.COMPLETE,
                            "scheduler-only evidence became success");
                    if (p+h+w>0) require(result.completion()==JobStatus.Completion.INCOMPLETE,
                            "outstanding work not identified");
                    cases++;
                }
            }
        var stopped = new JobStatus.Worker(false,0,"normal exit");
        var unavailable = JobStatus.assess(true,true,true,null,stopped);
        require(unavailable.completion()==JobStatus.Completion.UNKNOWN, "missing evidence became a fact");
        require(cases==1008,"fixture cardinality");
        System.out.println("PASS status: 1008 unresolved v1 combinations and one absent readback");
    }

    private static void policyBoundary() throws IOException {
        Map<String,Object> settings = Map.of("tor.mode","ONLY","tor.allowed.hosts",List.of(HOST),
                "tor.socks.host","localhost","tor.socks.port",9050);
        for (String key:settings.keySet()) {
            var incomplete=new HashMap<>(settings); incomplete.remove(key);
            try {
                new TorPolicy(incomplete);
                throw new AssertionError("incomplete policy accepted: "+key);
            } catch (IllegalArgumentException | IllegalStateException denied) {
                require(denied.getMessage()!=null,"missing diagnostic");
            }
        }
        var policy=new TorPolicy(settings);
        for (String denied:List.of("http://example.invalid/","https://fixture-secret@" + HOST + "/",
                "file:///fixture", ORIGIN + ":8888/")) {
            expectFailure(() -> policy.normalize(denied));
        }
        var distinct=Set.of(policy.normalize(ORIGIN+"/A?x=1&x=2"),policy.normalize(ORIGIN+"/A?x=2&x=1"),
                policy.normalize(ORIGIN+"/a?x=1&x=2"),policy.normalize("https://"+HOST+"/A?x=1&x=2"));
        require(distinct.size()==4,"distinct resource keys were collapsed");
        System.out.println("PASS offline policy: required settings, denied resources, four distinct keys");
    }

    private static boolean write(ArchiveStore store, CyclicBarrier start,
                                 Map<String,Object> original, String marker) throws Exception {
        var candidate = new HashMap<>(original);
        candidate.put("query",marker);
        start.await(10,TimeUnit.SECONDS);
        try {
            store.updateResearchSession((String)original.get("session_id"),0,candidate);
            return true;
        } catch (IOException conflict) {
            // A loser must see a durable winner, not a partially written document.
            var committed=store.researchSession((String)original.get("session_id"));
            require(((Number)committed.get("revision")).longValue()==1,"unrelated failure without durable winner");
            require(!marker.equals(committed.get("query")),"ambiguous commit cannot be treated as a loser");
            return false;
        }
    }

    private static void researchRevision() throws Exception {
        var root=Files.createTempDirectory("qualification-research-");
        String id=UUID.nameUUIDFromBytes(new byte[]{1,2,3,4}).toString();
        String selected;
        try (var a=new ArchiveStore(root);var b=new ArchiveStore(root)) {
            var original=a.createResearchSession(Map.of("session_id",id,"schema_version",1,
                    "query","unmodified","side_field",List.of("retained")));
            var guard=new CyclicBarrier(2);
            var pool=Executors.newFixedThreadPool(2);
            try {
                var left=pool.submit(()->write(a,guard,original,"A"));
                var right=pool.submit(()->write(b,guard,original,"B"));
                boolean l=left.get(20,TimeUnit.SECONDS),r=right.get(20,TimeUnit.SECONDS);
                require(l!=r,"two stale writers succeeded or no revision was published");
                selected=l?"A":"B";
            } finally {
                pool.shutdownNow();
                require(pool.awaitTermination(10,TimeUnit.SECONDS),"research worker leak");
            }
            expectFailure(() -> a.updateResearchSession(id,0,original));
        }
        try (var store=new ArchiveStore(root)) {
            var current=store.researchSession(id);
            require(((Number)current.get("revision")).longValue()==1,"revision drift after restart");
            require(selected.equals(current.get("query")),"winner changed");
            require(List.of("retained").equals(current.get("side_field")),"unrelated fields lost");
            var future=new HashMap<>(current);
            future.put("schema_version",999);
            expectFailure(() -> store.updateResearchSession(id,1,future));
            require(current.equals(store.researchSession(id)),"future schema mutated state");
        }
        System.out.println("PASS H2 research: CAS, retained fields, reopen, future schema refusal");
    }

    public static void main(String[] args) throws Exception {
        invalidSession();
        unresolvedWork();
        policyBoundary();
        researchRevision();
    }
}
