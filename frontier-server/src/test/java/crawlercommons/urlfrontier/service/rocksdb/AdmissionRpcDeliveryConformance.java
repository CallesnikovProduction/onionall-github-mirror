// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import com.google.gson.JsonObject;
import com.google.protobuf.*;
import io.grpc.*;
import io.grpc.stub.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Reproduces transport-callback failures separately from command failures and exact wire bounds.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class AdmissionRpcDeliveryConformance {
    static final String TOKEN="delivery-test-capability-00000000000000";
    static void check(boolean ok,String message) { if(!ok) throw new AssertionError(message); }
    static final class Probe extends RocksDBService {
        final AtomicInteger calls=new AtomicInteger();
        Probe(Path root) { super(Map.of("rocksdb.path",root.toString(),"read.thread.num","1","write.thread.num","1"),"localhost",0); }
        @Override public JsonObject admissionCommand(JsonObject command) {
            calls.incrementAndGet(); JsonObject result=new JsonObject();
            int bytes=command.has("bytes")?command.get("bytes").getAsInt():8;
            result.addProperty("v","x".repeat(bytes-8));return result;
        }
    }
    static final class Call extends ServerCall<BytesValue,BytesValue> {
        final boolean failSend;
        final List<Status.Code> terminal=new ArrayList<>();int sent;
        Call(boolean failSend) { this.failSend=failSend; }
        public MethodDescriptor<BytesValue,BytesValue> getMethodDescriptor() { return AdmissionRpc.COMMAND; }
        public void request(int n) {}
        public void sendHeaders(Metadata headers) {}
        public void sendMessage(BytesValue value) { sent++;if(failSend) throw new IllegalArgumentException("transport delivery failure"); }
        public boolean isCancelled() { return false; }
        public void close(Status status,Metadata trailers) {
            terminal.add(status.getCode());throw new IllegalStateException("transport terminal failure");
        }
    }
    @SuppressWarnings("unchecked")
    static void delivery(Probe service,boolean send) {
        ServerMethodDefinition<BytesValue,BytesValue> method=(ServerMethodDefinition<BytesValue,BytesValue>) AdmissionRpc.bind(service).getMethod(AdmissionRpc.METHOD);
        int before=service.calls.get();
        Call call=new Call(send);ServerCall.Listener<BytesValue> listener=method.getServerCallHandler().startCall(call,new Metadata());
        listener.onMessage(BytesValue.of(ByteString.copyFromUtf8("{}")));
        boolean escaped=false;
        try { listener.onHalfClose(); } catch(IllegalArgumentException|IllegalStateException expected) { escaped=true; }
        check(escaped,"Transport failure swallowed/reclassified as a command failure; terminals="+call.terminal);
        check(call.sent==1,"Reply was not attempted exactly once");
        check(service.calls.get()==before+1,"Delivery failure retried an already executed command");
        check(send?call.terminal.isEmpty():call.terminal.equals(List.of(Status.Code.OK)),"Second terminal/reclassified delivery: "+call.terminal);
    }
    @SuppressWarnings("unchecked")
    static void rejectedDelivery(Probe service) {
        ServerMethodDefinition<BytesValue,BytesValue> method=(ServerMethodDefinition<BytesValue,BytesValue>) AdmissionRpc.bind(service).getMethod(AdmissionRpc.METHOD);
        Call call=new Call(false);ServerCall.Listener<BytesValue> listener=method.getServerCallHandler().startCall(call,new Metadata());
        listener.onMessage(BytesValue.of(ByteString.copyFromUtf8("{\"bytes\":65537}")));
        boolean escaped=false;
        try { listener.onHalfClose(); } catch(IllegalStateException expected) { escaped=true; }
        check(escaped&&call.sent==0&&call.terminal.equals(List.of(Status.Code.RESOURCE_EXHAUSTED)),"Error delivery issued another terminal status: "+call.terminal);
    }
    static BytesValue invoke(Channel channel,BytesValue request) {
        return ClientCalls.blockingUnaryCall(channel,AdmissionRpc.COMMAND,CallOptions.DEFAULT.withDeadlineAfter(5,TimeUnit.SECONDS),request);
    }
    static void rejected(Channel channel,BytesValue request,Status.Code code) {
        try { invoke(channel,request);throw new AssertionError("Oversized wire content accepted"); }
        catch(StatusRuntimeException failed) { check(failed.getStatus().getCode()==code,"Wrong wire status: "+failed.getStatus()); }
    }
    static void bounds(Probe service) throws Exception {
        Server server=io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forAddress(new java.net.InetSocketAddress("127.0.0.1",0))
                .addService(ServerInterceptors.intercept(AdmissionRpc.bind(service),AdmissionRpc.guard(TOKEN)))
                .maxInboundMessageSize(131072).build().start();
        ManagedChannel raw=ManagedChannelBuilder.forAddress("127.0.0.1",server.getPort()).usePlaintext().maxInboundMessageSize(65536+16).build();
        Metadata headers=new Metadata();headers.put(Metadata.Key.of("x-onionall-admission-token",Metadata.ASCII_STRING_MARSHALLER),TOKEN);
        Channel client=ClientInterceptors.intercept(raw,MetadataUtils.newAttachHeadersInterceptor(headers));
        try {
            BytesValue exact=invoke(client,BytesValue.of(ByteString.copyFromUtf8("{\"bytes\":65536}")));
            check(exact.getValue().size()==65536&&exact.getSerializedSize()<=65536+16,"Valid 64KiB JSON no longer fits real client framing");
            rejected(client,BytesValue.of(ByteString.copyFromUtf8("{\"bytes\":65537}")),Status.Code.RESOURCE_EXHAUSTED);
            JsonObject request=new JsonObject();request.addProperty("pad","x".repeat(32768-10));
            check(request.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length==32768,"Bad request boundary fixture");
            invoke(client,BytesValue.of(ByteString.copyFromUtf8(request.toString())));
            request.addProperty("pad","x".repeat(32769-10));
            int before=service.calls.get();rejected(client,BytesValue.of(ByteString.copyFromUtf8(request.toString())),Status.Code.INVALID_ARGUMENT);
            check(service.calls.get()==before,"Oversized inner request reached service");
            UnknownFieldSet unknown=UnknownFieldSet.newBuilder().addField(2,UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFrom(new byte[131072])).build()).build();
            rejected(client,BytesValue.newBuilder().setValue(ByteString.copyFromUtf8("{}")).setUnknownFields(unknown).build(),Status.Code.RESOURCE_EXHAUSTED);
            check(service.calls.get()==before,"Oversized protobuf envelope reached service");
            rejected(raw,BytesValue.of(ByteString.copyFromUtf8("{}")),Status.Code.PERMISSION_DENIED);
            check(service.calls.get()==before,"Unauthenticated command reached service");
        } finally { raw.shutdownNow();server.shutdownNow();check(raw.awaitTermination(5,TimeUnit.SECONDS)&&server.awaitTermination(5,TimeUnit.SECONDS),"Transport cleanup failed"); }
    }
    public static void main(String[] args) throws Exception {
        String mode=args.length>1?args[1]:"all";
        try(Probe service=new Probe(Path.of(args[0]))) {
            if(mode.equals("all")||mode.equals("send")) delivery(service,true);
            if(mode.equals("all")||mode.equals("complete")) delivery(service,false);
            if(mode.equals("all")||mode.equals("error")) rejectedDelivery(service);
            if(mode.equals("all")||mode.equals("bounds")) bounds(service);
        }
        System.out.println("ADMISSION_RPC_DELIVERY_PASS mode="+mode+" operation-delivery-separation exact-JSON-bounds protobuf-envelope auth-no-dispatch");
    }
}
