// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.DiscoveredURLItem;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.Pagination;
import crawlercommons.urlfrontier.Urlfrontier.QueueList;
import crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.rocksdb.QueueMetadata;
import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic shared-service contract checks; backend operations remain independently verified.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class RootServiceConformance {
    static void check(boolean ok, String why) {
        if (!ok)
            throw new AssertionError(why);
    }
    static final class Reply<T> implements StreamObserver<T> {
        final List<T> rows = new CopyOnWriteArrayList<>();
        final AtomicInteger done = new AtomicInteger(), errors = new AtomicInteger();
        volatile Throwable error;
        public void onNext(T item) {
            rows.add(item);
        }
        public void onError(Throwable error) {
            this.error = error;
            errors.incrementAndGet();
        }
        public void onCompleted() {
            done.incrementAndGet();
        }
    }
    static final class Probe extends AbstractFrontierService {
        final AtomicInteger writes = new AtomicInteger(), reads = new AtomicInteger();
        final CountDownLatch occupied = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile boolean blockRead;
        Probe() {
            super(Map.of("read.thread.num", "1", "write.thread.num", "1"), "localhost", 0);
        }
        QueueMetadata seed(String key, String crawl) {
            QueueMetadata q = new QueueMetadata();
            q.incrementActive();
            getQueues().put(QueueWithinCrawl.get(key, crawl), q);
            return q;
        }
        void occupyWriter() {
            writeExecutorService.execute(() -> {
                occupied.countDown();
                await(release);
            });
        }
        void occupyReader() {
            readExecutorService.execute(() -> {
                occupied.countDown();
                await(release);
            });
        }
        boolean queuedRead() {
            return !((ThreadPoolExecutor) readExecutorService).getQueue().isEmpty();
        }
        void barrier() throws Exception {
            writeExecutorService.submit(() -> {}).get(3, TimeUnit.SECONDS);
        }
        protected AckMessage.Status putURLItem(URLItem value) {
            writes.incrementAndGet();
            return AckMessage.Status.OK;
        }
        protected int sendURLsForQueue(QueueInterface q, QueueWithinCrawl key, int max, int delay, long now,
            SynchronizedStreamObserver<URLInfo> out) {
            reads.incrementAndGet();
            if (blockRead) {
                occupied.countDown();
                await(release);
            }
            if (!out.tryTakingToken())
                return 0;
            out.onNext(URLInfo.newBuilder()
                    .setUrl("http://" + key.getQueue() + "/")
                    .setKey(key.getQueue())
                    .setCrawlID(key.getCrawlid())
                    .build());
            return 1;
        }
        public void getURLStatus(URLStatusRequest r, StreamObserver<URLItem> o) {
            throw new UnsupportedOperationException();
        }
        protected Iterator<URLItem> urlIterator(
            Map.Entry<QueueWithinCrawl, QueueInterface> e, long start, long max) {
            return Collections.singletonList(item()).iterator();
        }
    }
    static void await(CountDownLatch latch) {
        try {
            check(latch.await(5, TimeUnit.SECONDS), "latch timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    static URLItem item() {
        return URLItem.newBuilder()
            .setDiscovered(DiscoveredURLItem.newBuilder().setInfo(
                URLInfo.newBuilder().setUrl("http://q/").setKey("q").setCrawlID("c")))
            .build();
    }
    static void queries() throws Exception {
        try (Probe s = new Probe()) {
            s.seed("foreign", "other");
            s.seed("blocked", "c").setBlockedUntil(java.lang.Long.MAX_VALUE);
            s.seed("first", "c");
            s.seed("second", "c");
            s.seed("third", "c");
            Reply<QueueList> page = new Reply<>();
            s.listQueues(Pagination.newBuilder().setCrawlID("c").setStart(1).setSize(1).build(), page);
            check(page.rows.get(0).getValuesList().equals(List.of("second")),
                "pagination must filter before offset and respect exact size");
        }
        try (Probe s = new Probe()) {
            s.seed("a", "c").setActiveCount(Integer.MAX_VALUE);
            s.seed("b", "c").setActiveCount(Integer.MAX_VALUE);
            Reply<Stats> stats = new Reply<>();
            s.getStats(QueueWithinCrawlParams.newBuilder().setCrawlID("c").build(), stats);
            check(stats.rows.get(0).getSize() == 2L * Integer.MAX_VALUE, "stats active total overflow");
        }
        try (Probe s = new Probe()) {
            Reply<crawlercommons.urlfrontier.Urlfrontier.Long> result = new Reply<>();
            s.deleteQueue(
                QueueWithinCrawlParams.newBuilder().setCrawlID("c").setKey("absent").build(), result);
            check(result.rows.get(0).getValue() == 0, "missing queue deletion");
        }
    }
    static void unlockedListing() throws Exception {
        try (Probe s = new Probe()) {
            s.seed("q", "c");
            AtomicInteger delivered = new AtomicInteger();
            s.listURLs(
                crawlercommons.urlfrontier.Urlfrontier.ListUrlParams.newBuilder().setCrawlID("c").build(),
                new StreamObserver<URLItem>() {
                    public void onNext(URLItem value) {
                        check(!Thread.holdsLock(s.getQueues()), "listing callback holds registry");
                        delivered.incrementAndGet();
                    }
                    public void onError(Throwable error) {
                        throw new AssertionError(error);
                    }
                    public void onCompleted() {}
                });
            check(delivered.get() == 1, "listing row count");
        }
    }

    static void dispatch() throws Exception {
        try (Probe s = new Probe()) {
            s.seed("q", "");
            Reply<URLInfo> r = new Reply<>();
            s.getURLs(GetParams.newBuilder().setCrawlID("").setMaxQueues(1).build(), r);
            check(r.rows.size() == 1, "explicit default crawl was not normalized");
        }
        try (Probe s = new Probe()) {
            QueueMetadata q = s.seed("q", "c");
            q.setCrawlLimit(1);
            q.incrementCompleted();
            Reply<URLInfo> r = new Reply<>();
            s.getURLs(GetParams.newBuilder().setCrawlID("c").setKey("q").build(), r);
            check(r.rows.isEmpty() && s.reads.get() == 0, "named queue bypassed crawl limit");
        }
    }
    static void lateWrite() throws Exception {
        try (Probe s = new Probe()) {
            Reply<AckMessage> r = new Reply<>();
            StreamObserver<URLItem> in = s.putURLs(r);
            in.onCompleted();
            in.onNext(item());
            s.barrier();
            check(s.writes.get() == 0, "onNext after stream completion mutated backend");
        }
        try (Probe s = new Probe()) {
            s.occupyWriter();
            check(s.occupied.await(2, TimeUnit.SECONDS), "writer not occupied");
            Reply<AckMessage> r = new Reply<>();
            StreamObserver<URLItem> in = s.putURLs(r);
            in.onNext(item());
            in.onError(new RuntimeException("cancel input"));
            s.release.countDown();
            s.barrier();
            check(s.writes.get() == 0, "queued write executed after failed stream");
        }
    }
    static void cancellation() throws Exception {
        try (Probe s = new Probe();
            Context.CancellableContext context = Context.current().withCancellation()) {
            s.seed("q", "c");
            s.blockRead = true;
            Reply<URLInfo> r = new Reply<>();
            FutureTask<Void> caller = new FutureTask<>(() -> {
                context.run(() -> s.getURLs(GetParams.newBuilder().setCrawlID("c").build(), r));
                return null;
            });
            Thread thread = new Thread(caller, "root-cancel-check");
            thread.setDaemon(true);
            thread.start();
            try {
                check(s.occupied.await(2, TimeUnit.SECONDS), "read not started");
                context.cancel(null);
                try {
                    caller.get(1, TimeUnit.SECONDS);
                } catch (TimeoutException timeout) {
                    throw new AssertionError("cancelled RPC still waits on backend", timeout);
                }
                check(r.errors.get() == 1 && r.done.get() == 0, "cancelled read terminal contract");
            } finally {
                s.release.countDown();
                thread.join(2000);
            }
        }
    }
    static void queuedPolicy() throws Exception {
        for (boolean remove : new boolean[] {false, true}) {
            try (Probe s = new Probe()) {
                QueueMetadata queue = s.seed("q", "c");
                s.occupyReader();
                check(s.occupied.await(2, TimeUnit.SECONDS), "reader not occupied");
                Reply<URLInfo> reply = new Reply<>();
                FutureTask<Void> request = new FutureTask<>(() -> {
                    s.getURLs(GetParams.newBuilder().setCrawlID("c").setKey("q").build(), reply);
                    return null;
                });
                Thread caller = new Thread(request, "queued-policy-caller");
                caller.setDaemon(true);
                caller.start();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (!s.queuedRead() && System.nanoTime() < deadline) Thread.sleep(1);
                    check(s.queuedRead(), "request not queued");
                    if (remove)
                        s.getQueues().remove(QueueWithinCrawl.get("q", "c"));
                    else
                        queue.setBlockedUntil(java.lang.Long.MAX_VALUE);
                    s.release.countDown();
                    request.get(2, TimeUnit.SECONDS);
                    check(s.reads.get() == 0 && reply.rows.isEmpty() && reply.done.get() == 1,
                        "queued request used stale queue membership or policy");
                } finally {
                    s.release.countDown();
                    caller.interrupt();
                }
            }
        }
    }

    static void reentrant() throws Exception {
        try (Probe s = new Probe()) {
            s.seed("outer", "c");
            s.seed("inner", "c");
            Reply<URLInfo> nested = new Reply<>();
            FutureTask<Void> call = new FutureTask<>(() -> {
                s.getURLs(GetParams.newBuilder().setCrawlID("c").setKey("outer").build(),
                    new StreamObserver<URLInfo>() {
                        public void onNext(URLInfo value) {
                            s.getURLs(GetParams.newBuilder().setCrawlID("c").setKey("inner").build(), nested);
                        }
                        public void onError(Throwable error) {}
                        public void onCompleted() {}
                    });
                return null;
            });
            Thread caller = new Thread(call, "root-reentrant-caller");
            caller.setDaemon(true);
            caller.start();
            try {
                call.get(2, TimeUnit.SECONDS);
            } catch (TimeoutException deadlock) {
                throw new AssertionError("nested getURLs waits on its own worker pool", deadlock);
            } finally {
                caller.interrupt();
            }
            check(nested.rows.size() == 1 && nested.done.get() == 1, "nested named request failed");
        }
    }

    static void transport() {
        AtomicInteger errors = new AtomicInteger();
        SynchronizedStreamObserver<Integer> s =
            (SynchronizedStreamObserver<Integer>) SynchronizedStreamObserver.wrapping(
                new StreamObserver<Integer>() {
                    public void onNext(Integer value) {
                        throw new IllegalStateException("transport");
                    }
                    public void onError(Throwable error) {
                        errors.incrementAndGet();
                    }
                    public void onCompleted() {}
                },
                -1);
        try {
            s.onNext(1);
        } catch (IllegalStateException expected) {
        }
        s.onError(new RuntimeException("reclassified"));
        check(errors.get() == 0, "delivery exception reclassified as operation failure");
    }
    public static void main(String[] args) throws Exception {
        String mode = args.length > 0
                && Set.of("queries", "dispatch", "late-write", "cancel", "transport", "reentrant")
                       .contains(args[0])
            ? args[0]
            : "all";
        if (mode.equals("all") || mode.equals("queries")) {
            queries();
            unlockedListing();
        }
        if (mode.equals("all") || mode.equals("dispatch"))
            dispatch();
        if (mode.equals("all") || mode.equals("late-write"))
            lateWrite();
        if (mode.equals("all") || mode.equals("cancel"))
            cancellation();
        if (mode.equals("all") || mode.equals("transport"))
            transport();
        if (mode.equals("all") || mode.equals("reentrant")) {
            reentrant();
            queuedPolicy();
        }
        System.out.println("ROOT_SERVICE_PASS " + mode);
    }
}
