// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import com.google.gson.JsonObject;
import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import crawlercommons.urlfrontier.URLFrontierGrpc;
import io.grpc.*;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.MetadataUtils;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Exercises descriptor-complete capability policy and bounded command failure semantics over real RPC.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class AdmissionRpcBoundaryConformance {
    private static final String TOKEN = "boundary-test-capability-000000000000000";
    private static final Set<String> READS = Set.of("GetURLStatus", "ListURLs", "CountURLs", "ListCrawls",
            "ListQueues", "GetStats", "GetActive", "ListNodes");
    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }

    private static final class Call extends ServerCall<Object, Object> {
        private final MethodDescriptor<Object, Object> descriptor;
        Status rejection;
        @SuppressWarnings("unchecked")
        Call(MethodDescriptor<?, ?> descriptor) { this.descriptor = (MethodDescriptor<Object, Object>) descriptor; }
        public void request(int n) {}
        public void sendHeaders(Metadata headers) {}
        public void sendMessage(Object message) {}
        public void close(Status status, Metadata trailers) { rejection = status; }
        public boolean isCancelled() { return false; }
        public MethodDescriptor<Object, Object> getMethodDescriptor() { return descriptor; }
    }

    private static void policy(MethodDescriptor<?, ?> method, String token, boolean allowed) {
        Metadata headers = new Metadata();
        if (token != null) headers.put(Metadata.Key.of("x-onionall-admission-token", Metadata.ASCII_STRING_MARSHALLER), token);
        Call call = new Call(method);
        boolean[] dispatched = {false};
        AdmissionRpc.guard(TOKEN).interceptCall(call, headers, (c, h) -> {
            dispatched[0] = true;
            return new ServerCall.Listener<Object>() {};
        });
        check(dispatched[0] == allowed, "Incorrect dispatch policy: " + method.getFullMethodName());
        check(allowed ? call.rejection == null : call.rejection.getCode() == Status.Code.PERMISSION_DENIED,
                "Incorrect rejection policy: " + method.getFullMethodName());
    }

    private static void policies() {
        for (MethodDescriptor<?, ?> method : URLFrontierGrpc.getServiceDescriptor().getMethods()) {
            String name = method.getBareMethodName();
            boolean read = READS.contains(name);
            boolean protectedOperation = name.equals("PutURLs") || name.equals("GetURLs");
            policy(method, null, read);
            policy(method, "incorrect-boundary-capability-00000000", read);
            policy(method, TOKEN, read || protectedOperation);
        }
        policy(AdmissionRpc.COMMAND, null, false);
        policy(AdmissionRpc.COMMAND, TOKEN, true);
        policy(AdmissionRpc.COMMAND.toBuilder().setFullMethodName("unknown.Service/GetStats").build(), TOKEN, false);
        policy(AdmissionRpc.COMMAND.toBuilder().setFullMethodName(URLFrontierGrpc.SERVICE_NAME + "/unknown/GetStats").build(), TOKEN, false);
        for (String invalid : Arrays.asList(null, "short", "x".repeat(257), "x".repeat(31) + "\n", "x".repeat(31) + "é")) {
            try { AdmissionRpc.guard(invalid); throw new AssertionError("Accepted invalid capability"); }
            catch (IllegalArgumentException expected) {}
        }
        AdmissionRpc.guard("x".repeat(32));
        AdmissionRpc.guard("x".repeat(256));
    }

    private static final class Probe extends RocksDBService {
        Probe(Path path) { super(Map.of("rocksdb.path", path.toString()), "localhost", 0); }
        @Override public JsonObject admissionCommand(JsonObject command) {
            String action = command.has("action") ? command.get("action").getAsString() : "";
            if (action.equals("explode")) throw new UnsupportedOperationException("private diagnostic sentinel");
            if (action.equals("null-result")) return null;
            if (action.equals("large")) {
                JsonObject result = new JsonObject(); result.addProperty("value", "x".repeat(65536)); return result;
            }
            return super.admissionCommand(command);
        }
    }

    private static void expect(Channel channel, ByteString input, Status.Code expected) {
        try {
            ClientCalls.blockingUnaryCall(channel, AdmissionRpc.COMMAND, CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS),
                    BytesValue.of(input));
            throw new AssertionError("Accepted invalid command");
        } catch (StatusRuntimeException rejected) {
            check(rejected.getStatus().getCode() == expected, "Expected " + expected + " but got " + rejected.getStatus());
            check(!String.valueOf(rejected.getStatus().getDescription()).contains("sentinel"), "Leaked internal diagnostic");
        }
    }

    public static void main(String[] args) throws Exception {
        policies();
        try (Probe service = new Probe(Path.of(args[0]))) {
            Server server = io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forAddress(new java.net.InetSocketAddress("127.0.0.1", 0))
                    .addService(ServerInterceptors.intercept(AdmissionRpc.bind(service), AdmissionRpc.guard(TOKEN)))
                    .maxInboundMessageSize(131072).build().start();
            ManagedChannel raw = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
            Metadata headers = new Metadata(); headers.put(Metadata.Key.of("x-onionall-admission-token", Metadata.ASCII_STRING_MARSHALLER), TOKEN);
            Channel authorized = ClientInterceptors.intercept(raw, MetadataUtils.newAttachHeadersInterceptor(headers));
            try {
                for (String value : List.of("null", "[]", "1", "true", "\"text\"", "{"))
                    expect(authorized, ByteString.copyFromUtf8(value), Status.Code.INVALID_ARGUMENT);
                expect(authorized, ByteString.copyFrom(new byte[]{(byte) 0xff}), Status.Code.INVALID_ARGUMENT);
                expect(authorized, ByteString.copyFromUtf8("x".repeat(32769)), Status.Code.INVALID_ARGUMENT);
                expect(authorized, ByteString.copyFromUtf8("{\"action\":\"explode\"}"), Status.Code.INTERNAL);
                expect(authorized, ByteString.copyFromUtf8("{\"action\":\"null-result\"}"), Status.Code.INTERNAL);
                expect(authorized, ByteString.copyFromUtf8("{\"action\":\"large\"}"), Status.Code.RESOURCE_EXHAUSTED);
            } finally {
                raw.shutdownNow(); server.shutdownNow();
                check(raw.awaitTermination(5, TimeUnit.SECONDS), "Client did not terminate");
                check(server.awaitTermination(5, TimeUnit.SECONDS), "Server did not terminate");
            }
        }
        System.out.println("ADMISSION_RPC_BOUNDARY_PASS descriptor-policy token-format JSON-shape error-mapping response-bound");
    }
}
