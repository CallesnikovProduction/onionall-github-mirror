// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;
import crawlercommons.urlfrontier.Urlfrontier.*;
import io.grpc.stub.StreamObserver;
import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
/** Checks transport callbacks independently of storage errors and locks.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ServerDeliveryConformance {
    static final RuntimeException TRANSPORT = new IllegalStateException("transport");
    static void check(boolean ok,String message) { if(!ok)throw new AssertionError(message); }
    static <T> void delivery(RocksDBService s,Consumer<StreamObserver<T>> call,boolean complete) {
        AtomicInteger errors=new AtomicInteger(),done=new AtomicInteger();
        try {
            call.accept(new StreamObserver<T>() {
                public void onNext(T value) {
                    check(!Thread.holdsLock(s.admissionLock)&&!Thread.holdsLock(s.getQueues()),"callback under storage lock");
                    if(!complete)throw TRANSPORT;
                }
                public void onError(Throwable error) { errors.incrementAndGet(); }
                public void onCompleted() { done.incrementAndGet();throw TRANSPORT; }
            });
            throw new AssertionError("transport failure swallowed");
        } catch(RuntimeException expected) {check(expected==TRANSPORT,"transport failure reclassified");}
        check(errors.get()==0&&done.get()==(complete?1:0),"duplicate terminal event");
    }
    static java.util.List<String> page(RocksDBService s,int start,int size) {
        java.util.List<String> urls=new java.util.ArrayList<>();
        s.listURLs(ListUrlParams.newBuilder().setCrawlID("pages").setStart(start).setSize(size).build(),new StreamObserver<URLItem>() {
            public void onNext(URLItem item) { urls.add(item.getKnown().getInfo().getUrl()); }
            public void onError(Throwable error) { throw new AssertionError(error); }
            public void onCompleted() {}
        });
        return urls;
    }
    static void pagination(Path root)throws Exception {
        try(RocksDBService s=new RocksDBService(Map.of("rocksdb.path",Files.createTempDirectory(root,"rpc-pages-").toString()),"localhost",7071)) {
            for(int q=0;q<2;q++) for(int i=0;i<55;i++) {
                URLInfo info=URLInfo.newBuilder().setCrawlID("pages").setKey("q"+q)
                        .setUrl(String.format(java.util.Locale.ROOT,"http://q%d/%03d",q,i)).build();
                check(s.putURLItem(URLItem.newBuilder().setDiscovered(DiscoveredURLItem.newBuilder().setInfo(info)).build())==AckMessage.Status.OK,"pagination fixture");
            }
            check(page(s,0,0).size()==100,"default page size");
            check(page(s,54,3).equals(java.util.List.of("http://q0/054","http://q1/000","http://q1/001")),"cross-queue pagination");
            check(page(s,110,3).isEmpty(),"exhausted page");
            for(ListUrlParams request:java.util.List.of(ListUrlParams.newBuilder().setSize(-1).build(),ListUrlParams.newBuilder().setStart(-1).build())) {
                AtomicInteger errors=new AtomicInteger();
                s.listURLs(request,new StreamObserver<URLItem>() {
                    public void onNext(URLItem item) { throw new AssertionError("negative page data"); }
                    public void onCompleted() { throw new AssertionError("negative page success"); }
                    public void onError(Throwable error) {check(io.grpc.Status.fromThrowable(error).getCode()==io.grpc.Status.Code.INVALID_ARGUMENT,"negative page status");errors.incrementAndGet();}
                });
                check(errors.get()==1,"negative page terminal count");
            }
        }
    }
    public static void main(String[] args)throws Exception {
        try(RocksDBService s=new RocksDBService(Map.of("rocksdb.path",Files.createTempDirectory(Path.of(args[0]),"rpc-delivery-").toString()),"localhost",7071)) {
            URLInfo info=URLInfo.newBuilder().setCrawlID("legacy").setKey("example.org").setUrl("http://example.org/a").build();
            check(s.putURLItem(URLItem.newBuilder().setDiscovered(DiscoveredURLItem.newBuilder().setInfo(info)).build())==AckMessage.Status.OK,"fixture");
            for(boolean complete:new boolean[]{false,true}) {
                ServerDeliveryConformance.<URLItem>delivery(s,o->s.getURLStatus(URLStatusRequest.newBuilder().setCrawlID("legacy").setKey("example.org").setUrl(info.getUrl()).build(),o),complete);
                ServerDeliveryConformance.<Stats>delivery(s,o->s.getStats(QueueWithinCrawlParams.newBuilder().setCrawlID("legacy").build(),o),complete);
                ServerDeliveryConformance.<URLItem>delivery(s,o->s.listURLs(ListUrlParams.newBuilder().setCrawlID("legacy").build(),o),complete);
                ServerDeliveryConformance.<crawlercommons.urlfrontier.Urlfrontier.Long>delivery(s,o->s.deleteQueue(QueueWithinCrawlParams.newBuilder().setCrawlID("empty").setKey("none").build(),o),complete);
                ServerDeliveryConformance.<crawlercommons.urlfrontier.Urlfrontier.Long>delivery(s,o->s.deleteCrawl(DeleteCrawlMessage.newBuilder().setValue("empty").build(),o),complete);
            }
        }
        pagination(Path.of(args[0]));
        System.out.println("SERVER_DELIVERY_PASS unlocked status stats list deletion transport-terminal-boundary");
    }
}
