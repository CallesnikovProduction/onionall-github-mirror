// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.Urlfrontier.*;
import crawlercommons.urlfrontier.service.*;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import org.rocksdb.*;

/** Actual native-store failure, deletion, cursor and reopen regressions; disposable directories only.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class StorageLifecycleConformance {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static RocksDBService open(Path p) { return new RocksDBService(Map.of("rocksdb.path",p.toString()), "localhost",7071); }
    static RocksDB db(RocksDBService s) throws Exception {
        Field f=RocksDBService.class.getDeclaredField("rocksDB");f.setAccessible(true);return (RocksDB)f.get(s);
    }
    static URLItem item(String crawl, String queue, String url, long due) {
        return URLItem.newBuilder().setKnown(KnownURLItem.newBuilder().setInfo(URLInfo.newBuilder()
                .setCrawlID(crawl).setKey(queue).setUrl(url)).setRefetchableFromDate(due)).build();
    }
    static void put(RocksDBService s,String crawl,String queue,String url,long due) {
        check(s.putURLItem(item(crawl,queue,url,due))==AckMessage.Status.OK,"write failed");
    }
    static final class Events<T> implements StreamObserver<T> {
        int next, complete, errors;
        public void onNext(T value) { check(errors+complete==0,"data after terminal");next++; }
        public void onError(Throwable failure) { check(errors+complete==0,"duplicate terminal");errors++; }
        public void onCompleted() { check(errors+complete==0,"completion after error");complete++; }
    }
    static ColumnFamilyHandle cf(RocksDBService s, String name) throws Exception {
        try {
            Field f=RocksDBService.class.getDeclaredField("storage");f.setAccessible(true);
            Object storage=f.get(s);Field h=storage.getClass().getDeclaredField(name);h.setAccessible(true);
            return (ColumnFamilyHandle)h.get(storage);
        } catch (NoSuchFieldException originalLayout) {
            Field f=RocksDBService.class.getDeclaredField("columnFamilyHandleList");f.setAccessible(true);
            return (ColumnFamilyHandle)((List<?>)f.get(s)).get(List.of("urls","scheduled","metadata","ledger").indexOf(name));
        }
    }
    static void partialInitialization(Path root) throws Exception {
        Path path=root.resolve("bad-schema");
        try(RocksDBService s=open(path)) { db(s).put(cf(s,"ledger"),AdmissionLedger.key("schema"),new byte[]{2}); }
        for(int i=0;i<2;i++) {
            try { open(path);throw new AssertionError("unsupported schema accepted"); }
            catch(IllegalStateException expected) { check(expected.getMessage().contains("schema"),"failed due to leaked lock instead of schema"); }
        }
        try(Options o=new Options()) {
            List<ColumnFamilyDescriptor> descriptors=new ArrayList<>();
            for(byte[] name:RocksDB.listColumnFamilies(o,path.toString())) descriptors.add(new ColumnFamilyDescriptor(name));
            List<ColumnFamilyHandle> handles=new ArrayList<>();
            try(DBOptions options=new DBOptions();RocksDB store=RocksDB.open(options,path.toString(),descriptors,handles)) {
                for(ColumnFamilyHandle h:handles) h.close();
            }
        }
    }
    static void corruptStatus(Path root) throws Exception {
        try(RocksDBService s=open(root.resolve("corrupt-status"))) {
            put(s,"c","q","http://example.org/x",10);
            byte[] key=db(s).get("c_q_http://example.org/x".getBytes(StandardCharsets.UTF_8));
            db(s).put(cf(s,"scheduled"),key,new byte[]{(byte)255});
            Events<URLItem> events=new Events<>();
            s.getURLStatus(URLStatusRequest.newBuilder().setCrawlID("c").setKey("q").setUrl("http://example.org/x").build(),events);
            check(events.errors==1 && events.next==0 && events.complete==0,"status continuation after corrupt protobuf");
        }
    }
    static void deletionAndCursors(Path root) throws Exception {
        Path path=root.resolve("deletion");
        try(RocksDBService s=open(path)) {
            put(s,"a","q_é","http://example.org/a_b",10);
            put(s,"z","last","http://example.org/last",9999999999L);
            put(s,"z","last","http://example.org/completed",0);
            QueueWithinCrawl q=QueueWithinCrawl.get("q_é","a");
            Iterator<URLItem> iterator=s.urlIterator(new AbstractMap.SimpleEntry<>(q,s.getQueues().get(q)),0,10);
            check(iterator.hasNext() && iterator.hasNext(),"cursor prefetch");
            check(iterator.next().getKnown().getInfo().getUrl().endsWith("a_b"),"underscore URL");
            check(!iterator.hasNext(),"cursor EOF");
            try { iterator.next();throw new AssertionError("next after EOF accepted"); }
            catch(NoSuchElementException expected) { }
            Iterator<URLItem> beyond=s.urlIterator(new AbstractMap.SimpleEntry<>(q,s.getQueues().get(q)),20,10);
            check(!beyond.hasNext(),"offset beyond EOF");
            s.beforeDeleteCommit=()->{throw new IllegalStateException("injected precommit deletion failure");};
            Events<crawlercommons.urlfrontier.Urlfrontier.Long> events=new Events<>();
            s.deleteQueue(QueueWithinCrawlParams.newBuilder().setCrawlID("z").setKey("last").build(),events);
            check(events.errors==1 && events.next==0 && events.complete==0,"failed deletion returned success");
            check(s.getQueues().get(QueueWithinCrawl.get("last","z")).countActive()==1,"failed delete changed metadata");
            s.beforeDeleteCommit=null;
            ExecutorService pool=Executors.newFixedThreadPool(2);
            try {
                Future<Integer> first=pool.submit(()->s.deleteLocalQueue(QueueWithinCrawl.get("last","z")));
                Future<Integer> second=pool.submit(()->s.deleteLocalQueue(QueueWithinCrawl.get("last","z")));
                check(first.get(5,TimeUnit.SECONDS)+second.get(5,TimeUnit.SECONDS)==2,"double-counted concurrent deletion");
            } finally { pool.shutdownNow(); }
            check(s.deleteLocalCrawl("a")==1,"crawl delete count");
        }
        try(RocksDBService s=open(path)) {
            check(s.getQueues().isEmpty(),"deletion left tail scheduling/metadata rows after reopen");
            for(String name:List.of("urls","scheduled","metadata"))
                try(RocksIterator it=db(s).newIterator(cf(s,name))) {it.seekToFirst();check(!it.isValid(),"nonempty CF after delete: "+name);}
        }
    }
    static void recoveryTail(Path root) throws Exception {
        try(RocksDBService s=open(root.resolve("recovery-tail"))) {
            byte[] key="c_q".getBytes(StandardCharsets.UTF_8);
            db(s).put(cf(s,"metadata"),key,java.nio.ByteBuffer.allocate(8).putInt(0).putInt(1).array());
            QueueRecovery recovery=new QueueRecovery(db(s),cf(s,"urls"),cf(s,"scheduled"),cf(s,"metadata"),new HashMap<>());
            recovery.recover();
            check(db(s).get(cf(s,"metadata"),key)==null,"last recovered counter row remains");
        }
    }
    static void abandonedCursor(Path root) throws Exception {
        Path p=root.resolve("cursor-close");RocksDBService s=open(p);
        put(s,"c","q","http://example.org/x",1);
        Iterator<URLItem> it=s.urlIterator(new AbstractMap.SimpleEntry<>(QueueWithinCrawl.get("q","c"),s.getQueues().values().iterator().next()),0,1);
        check(it.hasNext(),"prefetched cursor");
        for (Field field : it.getClass().getDeclaredFields()) {
            if (RocksIterator.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                check(!((RocksIterator)field.get(it)).isOwningHandle(), "abandoned Java cursor retains native iterator");
            }
        }
        s.close();s.close();
        try {it.next();throw new AssertionError("cursor touched closed native store");}catch(IllegalStateException expected){}
        try(RocksDBService reopened=open(p)){check(reopened.getQueues().size()==1,"reopen after abandoned cursor");}
    }
    static void physicalEOF(Path root) throws Exception {
        try(RocksDBService service = open(root.resolve("physical-eof"))) {
            put(service,"last","last","http://example.org/last",5);
            var q=QueueWithinCrawl.get("last","last");
            var cursor=service.urlIterator(new AbstractMap.SimpleEntry<>(q,service.getQueues().get(q)),0,5);
            check(cursor.hasNext(),"physical EOF setup");
            check(cursor.next()!=null && !cursor.hasNext(),"physical EOF exhausted");
        }
    }
    static void admittedDeletion(Path root) throws Exception {
        AdmissionConformance.base="http://"+AdmissionConformance.HOST;
        try(RocksDBService service=open(root.resolve("admitted-delete"))) {
            var malformed=AdmissionConformance.open("bad-seed",2,1);
            var seeds=new com.google.gson.JsonArray();seeds.add(new com.google.gson.JsonObject());
            malformed.add("seeds",seeds);
            try {service.admissionCommand(malformed);throw new AssertionError("non-string seed accepted");}
            catch(IllegalArgumentException expected) { }
            check(service.admissionCommand(AdmissionConformance.command("session","bad-seed"))
                    .get("outcome").getAsString().equals("SESSION_NOT_FOUND"),"invalid seed wrote session");
            service.admissionCommand(AdmissionConformance.open("protected",2,1));
            service.admissionCommand(AdmissionConformance.reserve("protected","/seed","",0));
            try { service.deleteLocalCrawl("protected");throw new AssertionError("admission deleted"); }
            catch(IllegalStateException expected) { }
            AdmissionConformance.noMutation(service,"protected",1);
        }
    }
    static void schedulingBoundaries(Path root) throws Exception {
        try(RocksDBService service = open(root.resolve("wide-dates"))) {
            put(service,"c","q","http://example.org/future",10000000000L);
            put(service,"c","q","http://example.org/due",1770000000L);
            var q = QueueWithinCrawl.get("q","c");
            Events<URLInfo> events = new Events<>();
            @SuppressWarnings("unchecked")
            var observer = (SynchronizedStreamObserver<URLInfo>) SynchronizedStreamObserver.wrapping(events,2);
            check(service.sendURLsForQueue(service.getQueues().get(q),q,2,20,1770000010L,observer)==1,
                    "future eleven-digit date hides due work");
            put(service,"c","q","http://example.org/due2",1770000001L);
            check(service.sendURLsForQueue(service.getQueues().get(q),q,1,20,1770000010L,observer)==0,
                    "existing lease does not count toward capacity");
            QueueMetadata metadata=(QueueMetadata)service.getQueues().get(q);
            metadata.setActiveCount(Integer.MAX_VALUE);
            try {put(service,"c","q","http://example.org/overflow",1);throw new AssertionError("overflow accepted");}
            catch(IllegalStateException expected) { }
            check(db(service).get("c_q_http://example.org/overflow".getBytes(StandardCharsets.UTF_8))==null,
                    "counter validation occurred after commit");
            metadata.setActiveCount(3);
        }
    }
    static void statisticsAfterClose(Path root) throws Exception {
        RocksDBService service = new RocksDBService(Map.of("rocksdb.path",root.resolve("statistics").toString(),
                "rocksdb.stats","true"),"localhost",7071);
        service.close();
        Events<Stats> events=new Events<>();
        service.getStats(QueueWithinCrawlParams.getDefaultInstance(),events);
        check(events.errors==1 && events.next==0 && events.complete==0,"closed statistics returned success");
    }
    static void staleQueueAndFormatting(Path root) throws Exception {
        try(RocksDBService first=open(root.resolve("format-one"));RocksDBService second=open(root.resolve("format-two"))) {
            put(first,"c","q","http://example.org/old",1);
            var q=QueueWithinCrawl.get("q","c");var old=first.getQueues().get(q);
            first.deleteLocalQueue(q);put(first,"c","q","http://example.org/new",1);
            @SuppressWarnings("unchecked")
            var observer=(SynchronizedStreamObserver<URLInfo>)SynchronizedStreamObserver.wrapping(new Events<URLInfo>(),2);
            check(first.sendURLsForQueue(old,q,2,20,100,observer)==0,"deleted queue object leased replacement rows");
            UrlIndex one=new UrlIndex(db(first),cf(first,"urls"),cf(first,"scheduled"),cf(first,"metadata"));
            UrlIndex two=new UrlIndex(db(second),cf(second,"urls"),cf(second,"scheduled"),cf(second,"metadata"));
            ExecutorService pool=Executors.newFixedThreadPool(6);
            try {
                List<Future<?>> tasks=new ArrayList<>();
                for(int thread=0;thread<6;thread++) { final int id=thread;
                    tasks.add(pool.submit(()->{for(int n=0;n<300;n++) {
                        long epoch=1770000000L+id*1000+n;
                        byte[] encoded=(id%2==0?one:two).schedulingKey(q,epoch,"http://example.org/x");
                        check(new String(encoded,StandardCharsets.UTF_8).equals("c_q_"+epoch+"_http://example.org/x"),"concurrent date formatter changed key bytes");
                        check(first.crawlExists("c"),"registry existence lost");
                    }}));
                }
                tasks.add(pool.submit(()->{for(int n=0;n<1800;n++) synchronized(first.getQueues()) {
                    var metadata=first.getQueues().remove(q);first.getQueues().put(q,metadata);
                }}));
                for(Future<?> task:tasks)task.get(15,TimeUnit.SECONDS);
            } finally {pool.shutdownNow();}
        }
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory(Path.of(args[0]),"storage-lifecycle-");
        if (args.length > 1) {
            switch(args[1]) {
                case "init": partialInitialization(root); break;
                case "status": corruptStatus(root); break;
                case "cursor": physicalEOF(root); break;
                case "abandoned": abandonedCursor(root); break;
                default: throw new IllegalArgumentException("Unknown scenario");
            }
        } else {
            partialInitialization(root);corruptStatus(root);deletionAndCursors(root);recoveryTail(root);abandonedCursor(root);physicalEOF(root);admittedDeletion(root);schedulingBoundaries(root);statisticsAfterClose(root);staleQueueAndFormatting(root);
        }
        System.out.println("STORAGE_LIFECYCLE_PASS " + (args.length > 1 ? args[1] : "all storage scenarios"));
    }
}
