package qualification;

import crawlercommons.urlfrontier.service.rocksdb.AdmissionRpc;
import crawlercommons.urlfrontier.service.rocksdb.RocksDBService;
import com.google.protobuf.BytesValue;
import com.google.gson.JsonParser;
import io.grpc.ForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.util.concurrent.atomic.AtomicBoolean;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Local, non-executing v1 compatibility peer. No URL issuance, no fetching. */
public final class ServerFixture {
    /** Suppress just the first new reservation response, after service commit. */
    private static ServerInterceptor loseReservationReply() {
        var once = new AtomicBoolean();
        return new ServerInterceptor() {
            @Override public <I,O> ServerCall.Listener<I> interceptCall(ServerCall<I,O> call, Metadata headers,
                                                                       ServerCallHandler<I,O> next) {
                var wrapper = new ForwardingServerCall.SimpleForwardingServerCall<I,O>(call) {
                    private boolean lost;
                    @Override public void sendMessage(O reply) {
                        BytesValue data = (BytesValue) reply;
                        String outcome = JsonParser.parseString(data.getValue().toStringUtf8())
                                .getAsJsonObject().get("outcome").getAsString();
                        if ("RESERVED".equals(outcome) && once.compareAndSet(false,true)) {
                            lost = true;
                            return;
                        }
                        super.sendMessage(reply);
                    }
                    @Override public void close(Status status, Metadata trailers) {
                        super.close(lost ? Status.UNAVAILABLE : status, trailers);
                    }
                };
                return next.startCall(wrapper, headers);
            }
        };
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("stdin only");
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String token = reader.readLine();
        Path directory = Path.of("disposable-ledger");
        try (var db = new RocksDBService(Map.of("rocksdb.path", directory.toAbsolutePath().toString()), "localhost", 0)) {
            Server server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                    .addService(ServerInterceptors.intercept(AdmissionRpc.bind(db), loseReservationReply(), AdmissionRpc.guard(token)))
                    .maxInboundMessageSize(131072).build().start();
            try {
                System.out.println("FIXTURE_PORT " + server.getPort());
                System.out.flush();
                String command = reader.readLine();
                if (!"finish".equals(command)) throw new IllegalStateException("fixture controller lost");
            } finally {
                if (!server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS))
                    throw new AssertionError("gRPC server did not terminate");
            }
        }
    }
}
