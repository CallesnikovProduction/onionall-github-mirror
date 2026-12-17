package qualification;

import dev.onionall.brawler.admission.AdmissionClient;
import dev.onionall.brawler.admission.FrontierReadback;
import io.grpc.Status;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Public client against a real loopback server. This never requests scheduling or execution. */
public final class ClientFixture {
    private static final String ORIGIN = "http://nh3msilcsij3ba4lx5iajujjq2ubamxtxg2iv4wkz3nm6hvfx2iymfqd.onion";
    private static final String SESSION = "fixture-a";
    private static final String SEED = ORIGIN + "/seed";
    private static final Path PROOF = Path.of("proof-id");
    private static final Map<String,Object> RESERVE = Map.of("action","reserve","session_id",SESSION,
            "url", SEED, "source_url", "", "depth", 0);

    private static void check(boolean condition, String failure) {
        if (!condition) throw new AssertionError(failure);
    }

    private static void denied(int port, String token) throws Exception {
        try (var other = new AdmissionClient("127.0.0.1",port,token)) {
            try {
                other.command(RESERVE);
                throw new AssertionError("unauthorized reservation or replay");
            } catch (AdmissionClient.RpcFailure error) {
                check(Set.of(Status.Code.UNAUTHENTICATED,Status.Code.PERMISSION_DENIED).contains(error.statusCode()),
                        "authorization rejection obscured");
                check(!error.toString().contains(token), "credential disclosure");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var reader = new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        String token = reader.readLine();
        String other = reader.readLine();
        int port = Integer.parseInt(args[0]);
        boolean first = args[1].equals("first");
        denied(port,other);
        try (var client = new AdmissionClient("127.0.0.1",port,token)) {
            var open = Map.<String,Object>of("action","open","session_id",SESSION,"origin",ORIGIN,
                    "max_depth",1,"max_pages",2,"seeds",List.of(SEED),"approved",true);
            if (first) check("SESSION_OPEN".equals(client.command(open).get("outcome")),"open denied");
            var session = client.command(Map.of("action","session","session_id",SESSION));
            FrontierReadback.verifySession(session, Map.of("plan_id",SESSION,"origin",ORIGIN,"depth",1,
                    "max_pages",2,"seeds",List.of(SEED),"approved",true));
            check(client.counts(SESSION).reserved()==(first ? 0 : 1), "lost commit, unauthorized write or duplicate");
            String id;
            if (first) {
                try {
                    client.command(RESERVE);
                    throw new AssertionError("lost response became a definitive result");
                } catch (AdmissionClient.RpcFailure failure) {
                    check(failure.mutationOutcomeUnknown() && failure.statusCode()==Status.Code.UNAVAILABLE,
                            "lost reply not classified as uncertain");
                }
                id = client.list(SESSION,null,1).rows().getFirst().reservationId();
                check(id != null && !id.isBlank(),"committed reservation not readable");
                Files.writeString(PROOF,id);
            } else {
                var result=client.command(RESERVE);
                check("ALREADY_RESERVED".equals(result.get("outcome")), "replay allocated again");
                id = (String) result.get("reservation_id");
                check(Files.readString(PROOF).equals(id), "identity drift after restart");
            }
            denied(port,other);
            try {
                client.command(Map.of("action","reserve","session_id",SESSION,"url","a".repeat(32769)));
                throw new AssertionError("oversized mutation accepted");
            } catch (IOException expected) {
                check(!expected.toString().contains(token),"oversize response leaked capability");
            }
            var page = client.list(SESSION,null,1);
            var row = page.rows().getFirst();
            check(page.rows().size()==1 && page.nextCursor()==null && row.reservationId().equals(id)
                    && row.url().equals(SEED) && row.ordinal()==1,"readback identity or cardinality");
            var counts=client.counts(SESSION);
            check(counts.reserved()==1 && counts.pending()==1 && counts.held()==0 &&
                    counts.done()==null && counts.success()==null, "read-only observation allocated work or invented success");
            System.out.println("PASS v1 cross-module reservation " + args[1]);
        }
    }
}
