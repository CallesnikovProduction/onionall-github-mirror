// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.memory;

import crawlercommons.urlfrontier.Urlfrontier.*;
import crawlercommons.urlfrontier.service.*;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.*;

/** Exercises unordered heap traversal, atomic leasing and detached archive iteration.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class MemorySchedulingConformance {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static InternalURL item(String path, long due) {
        return InternalURL.from(URLItem.newBuilder().setKnown(KnownURLItem.newBuilder()
            .setInfo(URLInfo.newBuilder().setUrl("http://example.org/" + path).setKey("q").setCrawlID("c"))
            .setRefetchableFromDate(due)).build()).url;
    }
    private static final class Observer implements StreamObserver<URLInfo> {
        final List<String> urls = Collections.synchronizedList(new ArrayList<>());
        public void onNext(URLInfo info) { urls.add(info.getUrl()); }
        public void onError(Throwable error) { throw new AssertionError(error); }
        public void onCompleted() {}
    }
    private static final class Service extends MemoryFrontierService {
        Service() { super(Map.of("read.thread.num", "2", "write.thread.num", "2"), "localhost", 0); }
        void put(String path) { put(path, 1); }
        void put(String path, long due) {
            putURLItem(URLItem.newBuilder().setKnown(KnownURLItem.newBuilder()
                .setInfo(URLInfo.newBuilder().setUrl("http://example.org/" + path).setKey("q").setCrawlID("c"))
                .setRefetchableFromDate(due)).build());
        }
        int send(URLQueue q, Observer observer) {
            return sendURLsForQueue(q, QueueWithinCrawl.get("q", "c"), 20, 30, 10,
                (SynchronizedStreamObserver<URLInfo>) SynchronizedStreamObserver.wrapping(observer, -1));
        }
    }
    private static final class AtomicStatus implements StreamObserver<URLItem> {
        int count; boolean completed;
        public void onNext(URLItem value) { count++; }
        public void onError(Throwable error) { throw new AssertionError(error); }
        public void onCompleted() { completed = true; }
    }
    public static void main(String[] args) throws Exception {
        URLQueue q = new URLQueue(item("first", 0));
        q.add(item("future", 100)); q.add(item("last-due", 1));
        Observer observer = new Observer();
        try (Service service = new Service()) {
            check(service.send(q, observer) == 2, "unordered heap must not hide a due URL");
            check(q.getInProcess(10) == 2, "unheld heap entry must not hide later leases");
            check(service.send(q, new Observer()) == 0, "leased URLs must not be sent twice");
            var snapshot = service.urlIterator(new AbstractMap.SimpleEntry<>(QueueWithinCrawl.get("q", "c"), q), 1, 1);
            q.add(item("later-mutation", 2));
            check(snapshot.hasNext(), "pagination must find next snapshot entry");
            check(snapshot.next().getKnown().getInfo().getUrl().endsWith("/future") && !snapshot.hasNext(),
                "pagination must skip exactly one entry and honor its limit");
            try { snapshot.next(); throw new AssertionError("iterator accepted exhaustion"); }
            catch (NoSuchElementException expected) {}
            URLQueue concurrent = new URLQueue(item("one", 0));
            Observer first = new Observer(), second = new Observer();
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> a = workers.submit(() -> { start.await(); return service.send(concurrent, first); });
                Future<Integer> b = workers.submit(() -> { start.await(); return service.send(concurrent, second); });
                start.countDown();
                check(a.get(5, TimeUnit.SECONDS) + b.get(5, TimeUnit.SECONDS) == 1, "concurrent readers must atomically lease once");
            } finally { workers.shutdownNow(); }
            service.put("completed-first", 0);
            URLQueue initial = (URLQueue) service.getQueues().get(QueueWithinCrawl.get("q", "c"));
            check(initial.getCountCompleted() == 1 && initial.countActive() == 0,
                "initial terminal update must be completed, not immediately fetchable");
            service.put("stable");
            URLQueue stored = (URLQueue) service.getQueues().get(QueueWithinCrawl.get("q", "c"));
            ExecutorService writer = Executors.newSingleThreadExecutor();
            try {
                Future<?> writing = writer.submit(() -> { for (int i = 0; i < 500; i++) service.put("write-" + i); });
                for (int i = 0; i < 100; i++) {
                    var entries = service.urlIterator(new AbstractMap.SimpleEntry<>(QueueWithinCrawl.get("q", "c"), stored), 0, 1000);
                    while (entries.hasNext()) check(entries.next() != null, "concurrent iterator emitted null");
                    AtomicStatus status = new AtomicStatus();
                    service.getURLStatus(URLStatusRequest.newBuilder().setCrawlID("c").setKey("q")
                        .setUrl("http://example.org/stable").build(), status);
                    check(status.count == 1 && status.completed, "concurrent status lost stable URL");
                }
                writing.get(5, TimeUnit.SECONDS);
            } finally { writer.shutdownNow(); }
        }
        check(java.io.ObjectStreamClass.lookup(URLQueue.class).getSerialVersionUID() == 1787185139558575689L,
            "upstream queue serialization identity");
        System.out.println("MEMORY_SCHEDULING_PASS heap lease-count atomic-lease snapshot pagination");
    }
}
