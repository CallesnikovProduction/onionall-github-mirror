// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import crawlercommons.urlfrontier.URLFrontierGrpc;
import crawlercommons.urlfrontier.Urlfrontier.*;
import io.grpc.*;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real loopback bidirectional streams exercise correlation, ACK drain and generation isolation.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ShardWriteConformance {
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    private static final class Peer extends URLFrontierGrpc.URLFrontierImplBase {
        final BlockingQueue<Connection> connections = new LinkedBlockingQueue<>();
        public StreamObserver<URLItem> putURLs(StreamObserver<AckMessage> output) {
            Connection connection = new Connection(output); connections.add(connection); return connection;
        }
    }
    private static final class Connection implements StreamObserver<URLItem> {
        final StreamObserver<AckMessage> output;
        final BlockingQueue<URLItem> requests = new LinkedBlockingQueue<>();
        Connection(StreamObserver<AckMessage> output) { this.output = output; }
        public void onNext(URLItem item) { requests.add(item); }
        public void onError(Throwable error) {}
        public void onCompleted() { output.onCompleted(); }
        URLItem take() throws Exception { URLItem value=requests.poll(3,TimeUnit.SECONDS);check(value!=null,"missing remote request");return value; }
        void ack(URLItem item) { output.onNext(AckMessage.newBuilder().setID(item.getID()).setStatus(AckMessage.Status.OK).build()); }
    }
    private static final class Response implements StreamObserver<AckMessage> {
        final List<String> ids = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicInteger terminals = new AtomicInteger();
        volatile Throwable error;
        public void onNext(AckMessage ack) { check(terminals.get()==0,"data after terminal"); ids.add(ack.getID()); }
        public void onError(Throwable error) { this.error=error;terminals.incrementAndGet();done.countDown(); }
        public void onCompleted() {terminals.incrementAndGet();done.countDown();}
        void await() throws Exception {check(done.await(3,TimeUnit.SECONDS),"missing terminal");check(terminals.get()==1,"duplicate terminal");}
    }
    private static URLItem item(String id) {
        return URLItem.newBuilder().setID(id).setDiscovered(DiscoveredURLItem.newBuilder()
            .setInfo(URLInfo.newBuilder().setUrl("http://example.org/a").setKey("q").setCrawlID("c"))).build();
    }
    @SuppressWarnings("unchecked")
    private static StreamObserver<AckMessage> generation(ShardWriteCoordinator coordinator) throws Exception {
        var field=ShardWriteCoordinator.class.getDeclaredField("shards");field.setAccessible(true);
        return (StreamObserver<AckMessage>)((Map<?,?>)field.get(coordinator)).values().iterator().next();
    }
    public static void main(String[] args) throws Exception {
        Peer peer = new Peer(); Server server=ServerBuilder.forPort(0).addService(peer).build().start();
        ManagedChannel channel=ManagedChannelBuilder.forAddress("localhost",server.getPort()).usePlaintext().build();
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try (ShardWriteCoordinator coordinator = new ShardWriteCoordinator(v -> new ShardWriteCoordinator.Route("peer",v),
                v -> AckMessage.Status.OK, target -> channel, executor, () -> 2000)) {
            Response one=new Response(),two=new Response();
            var a=coordinator.open(one);var b=coordinator.open(two);
            a.onNext(item("duplicate"));b.onNext(item("duplicate"));a.onNext(item(""));
            long start=System.nanoTime();a.onCompleted();b.onCompleted();
            check(System.nanoTime()-start<TimeUnit.MILLISECONDS.toNanos(100),"half-close blocked callback thread");
            Connection connection=peer.connections.poll(3,TimeUnit.SECONDS);check(connection!=null,"missing shard connection");
            URLItem first=connection.take(),second=connection.take(),third=connection.take();
            check(new HashSet<>(List.of(first.getID(),second.getID(),third.getID())).size()==3,"correlation IDs reused");
            check(!first.getID().equals("duplicate"),"client ID leaked into correlation namespace");
            connection.ack(second);connection.ack(first);connection.ack(first);connection.ack(third);
            one.await();two.await();check(one.ids.equals(List.of("duplicate","http://example.org/a"))&&two.ids.equals(List.of("duplicate")),"ACK owner or original ID lost");
            Response cancelled=new Response(),survivor=new Response();
            var c=coordinator.open(cancelled);var d=coordinator.open(survivor);
            c.onNext(item("same"));d.onNext(item("same"));c.onError(Status.CANCELLED.asRuntimeException());d.onCompleted();
            URLItem cancelledRequest=connection.take(),survivorRequest=connection.take();connection.ack(cancelledRequest);connection.ack(survivorRequest);
            cancelled.await();survivor.await();check(cancelled.ids.isEmpty()&&survivor.ids.equals(List.of("same")),"cancellation consumed another caller ACK");
            Response failed=new Response();var e=coordinator.open(failed);e.onNext(item("failed"));e.onCompleted();connection.take();
            StreamObserver<AckMessage> stale=generation(coordinator);
            var retire = stale.getClass().getDeclaredMethod("retireIfIdle", long.class); retire.setAccessible(true);
            retire.invoke(stale, java.lang.Long.MAX_VALUE);
            check(generation(coordinator) == stale && failed.terminals.get() == 0, "retired a shard with in-flight ACKs");
            connection.output.onError(Status.UNAVAILABLE.asRuntimeException());failed.await();check(failed.error!=null,"remote failure completed successfully");
            Response fresh=new Response();var f=coordinator.open(fresh);f.onNext(item("fresh"));f.onCompleted();
            Connection next=peer.connections.poll(3,TimeUnit.SECONDS);check(next!=null,"missing replacement generation");URLItem replacement=next.take();
            stale.onError(Status.UNAVAILABLE.asRuntimeException());stale.onNext(AckMessage.newBuilder().setID(replacement.getID()).setStatus(AckMessage.Status.FAIL).build());
            check(fresh.terminals.get()==0&&fresh.ids.isEmpty(),"stale callback touched replacement generation");next.ack(replacement);fresh.await();check(fresh.error==null,"fresh generation invalidated");
            StreamObserver<AckMessage> idle = generation(coordinator); retire.invoke(idle, java.lang.Long.MAX_VALUE);
            Response afterIdle = new Response();var g=coordinator.open(afterIdle);g.onNext(item("after-idle"));g.onCompleted();
            Connection renewed=peer.connections.poll(3,TimeUnit.SECONDS);check(renewed!=null,"idle stream did not retire");
            URLItem last=renewed.take();renewed.ack(last);afterIdle.await();
        } finally {
            executor.shutdownNow();channel.shutdownNow();server.shutdownNow();
            check(channel.awaitTermination(5,TimeUnit.SECONDS)&&server.awaitTermination(5,TimeUnit.SECONDS),"transport did not terminate");
        }
        try (ShardWriteCoordinator timeout = new ShardWriteCoordinator(v -> new ShardWriteCoordinator.Route(null,v),
                v -> AckMessage.Status.OK, target -> {throw new AssertionError();}, task -> {}, () -> 30)) {
            Response response=new Response();var input=timeout.open(response);input.onNext(item("timeout"));input.onCompleted();response.await();
            check(Status.fromThrowable(response.error).getCode()==Status.Code.DEADLINE_EXCEEDED,"lost ACK deadline");
        }
        System.out.println("SHARD_WRITE_PASS duplicate-and-empty-IDs reordered-ACK half-close cancellation remote-failure generation-isolation idle-retirement pending-drain deadline plain-observer");
    }
}
