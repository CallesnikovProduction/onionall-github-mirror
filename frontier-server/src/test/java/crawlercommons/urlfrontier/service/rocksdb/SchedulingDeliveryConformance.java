// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.DiscoveredURLItem;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.*;
import io.grpc.Context;
import io.grpc.stub.StreamObserver;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

/**
 * Native disposable-store checks for reservation ownership and unlocked transport delivery.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class SchedulingDeliveryConformance {
    private static final QueueWithinCrawl KEY = QueueWithinCrawl.get("example.org", "delivery");
    private static final long NOW = Instant.now().getEpochSecond();
    private static void check(boolean ok, String message) {
        if (!ok)
            throw new AssertionError(message);
    }
    private static URLInfo info(int i) {
        return URLInfo.newBuilder()
            .setKey("example.org")
            .setCrawlID("delivery")
            .setUrl(String.format(Locale.ROOT, "http://example.org/%04d", i))
            .build();
    }
    private static RocksDBService service(Path root, int count) {
        RocksDBService service =
            new RocksDBService(Map.of("rocksdb.path", root.toString()), "localhost", 7071);
        for (int i = 0; i < count; i++) {
            check(service.putURLItem(URLItem.newBuilder().setDiscovered(
                    DiscoveredURLItem.newBuilder().setInfo(info(i))).build()) == AckMessage.Status.OK,
                    "fixture insert");
            check(service.putURLItem(URLItem.newBuilder().setKnown(KnownURLItem.newBuilder()
                    .setInfo(info(i)).setRefetchableFromDate(NOW - 1)).build()) == AckMessage.Status.OK,
                    "fixture due date");
        }
        return service;
    }
    private static QueueMetadata queue(RocksDBService service) {
        return (QueueMetadata) service.getQueues().get(KEY);
    }
    @SuppressWarnings("unchecked")
    private static SynchronizedStreamObserver<URLInfo> observer(Consumer<URLInfo> next) {
        return (SynchronizedStreamObserver<URLInfo>) SynchronizedStreamObserver.wrapping(
            new StreamObserver<URLInfo>() {
                public void onNext(URLInfo value) {
                    next.accept(value);
                }
                public void onError(Throwable error) {
                    throw new AssertionError(error);
                }
                public void onCompleted() {}
            },
            1);
    }
    private static int send(RocksDBService s, int max, SynchronizedStreamObserver<URLInfo> observer) {
        return s.sendURLsForQueue(queue(s), KEY, max, 120, NOW, observer);
    }
    private static void completedCallback(Path root) throws Exception {
        try (RocksDBService s = service(root, 1)) {
            check(send(s, 1, observer(value -> {
                check(!Thread.holdsLock(s.admissionLock) && !Thread.holdsLock(queue(s))
                        && !Thread.holdsLock(s.getQueues()),
                    "callback holds scheduler locks");
                check(s.putURLItem(URLItem.newBuilder()
                              .setKnown(KnownURLItem.newBuilder().setInfo(value).setRefetchableFromDate(0))
                              .build())
                        == AckMessage.Status.OK,
                    "completion failed");
            })) == 1,
                "completion delivery count");
            check(queue(s).getInProcess(NOW) == 0, "completion callback resurrected lease");
        }
    }
    private static void terminal(Path root, boolean cancel) throws Exception {
        try (RocksDBService s = service(root, 2);
            Context.CancellableContext context = Context.current().withCancellation()) {
            AtomicInteger delivered = new AtomicInteger();
            AtomicReference<SynchronizedStreamObserver<URLInfo>> ref = new AtomicReference<>();
            Context previous = context.attach();
            try {
                ref.set(observer(value -> {
                    delivered.incrementAndGet();
                    if (cancel)
                        context.cancel(null);
                    else
                        ref.get().onCompleted();
                }));
            } finally {
                context.detach(previous);
            }
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                check(worker.submit(() -> send(s, 2, ref.get())).get(5, TimeUnit.SECONDS) == 1,
                    "suppressed row counted as delivered");
            } finally {
                worker.shutdownNow();
            }
            check(delivered.get() == 1 && queue(s).getInProcess(NOW) == 1, "undelivered row retained lease");
        }
    }
    private static void failure(Path root, boolean replace) throws Exception {
        try (RocksDBService s = service(root, 2)) {
            try {
                send(s, 2, observer(value -> {
                    if (replace)
                        queue(s).holdUntil(info(1).getUrl(), NOW + 120); // Same deadline, new owner.
                    throw new IllegalStateException("ambiguous transport");
                }));
                throw new AssertionError("missing delivery failure");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().equals("ambiguous transport"), "wrong failure");
            }
            check(queue(s).isHeld(info(0).getUrl(), NOW), "ambiguous attempted delivery lost lease");
            check(queue(s).isHeld(info(1).getUrl(), NOW) == replace,
                "rollback released newer owner or retained unattempted row");
        }
    }
    private static void concurrency(Path root) throws Exception {
        try (RocksDBService s = service(root, 2)) {
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            ExecutorService worker = Executors.newSingleThreadExecutor();
            try {
                Future<Integer> first = worker.submit(() -> send(s, 2, observer(value -> {
                    entered.countDown();
                    try {
                        check(release.await(5, TimeUnit.SECONDS), "blocked callback timeout");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                })));
                check(entered.await(5, TimeUnit.SECONDS), "callback not entered");
                check(send(s, 2, observer(value -> { throw new AssertionError("duplicate issuance"); })) == 0,
                    "concurrent request exceeded capacity");
                release.countDown();
                check(first.get(5, TimeUnit.SECONDS) == 2, "first batch count");
            } finally {
                release.countDown();
                worker.shutdownNow();
            }
        }
    }
    private static void revoked(Path root) throws Exception {
        try (RocksDBService s = service(root, 2)) {
            AtomicInteger deliveries = new AtomicInteger();
            check(send(s, 2, observer(value -> {
                deliveries.incrementAndGet();
                s.putURLItem(URLItem.newBuilder()
                        .setKnown(KnownURLItem.newBuilder().setInfo(info(1)).setRefetchableFromDate(0))
                        .build());
            })) == 1 && deliveries.get() == 1,
                "revoked preselected lease delivered");
        }
    }
    private static void cadence(Path root) throws Exception {
        try (RocksDBService s = service(root, 2)) {
            queue(s).setDelay(60);
            check(send(s, 1, observer(value -> {
                check(send(s, 2, observer(other -> { throw new AssertionError("reentrant cadence bypass"); }))
                        == 0,
                    "in-flight dispatch did not own queue cadence");
            })) == 1,
                "first cadence delivery");
            check(send(s, 2, observer(other -> { throw new AssertionError("post-delivery cadence bypass"); }))
                    == 0,
                "completed dispatch lost cadence");
        }
    }

    private static void expiration(Path root) throws Exception {
        try (RocksDBService s = service(root, 2)) {
            AtomicInteger delivered = new AtomicInteger();
            int sent = s.sendURLsForQueue(queue(s), KEY, 2, 1, NOW, observer(value -> {
                delivered.incrementAndGet();
                try { Thread.sleep(1100); }
                catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
            }));
            check(sent == 1 && delivered.get() == 1, "expired preselected lease delivered after slow callback");
            check(queue(s).getInProcess(NOW + 1) == 0, "expired lease remained active");
        }
    }

    private static void chunks(Path root) throws Exception {
        try (RocksDBService s = service(root, 300)) {
            Set<String> urls = new HashSet<>();
            check(send(s, 600, observer(value -> {
                check(urls.add(value.getUrl()), "duplicate across chunks");
                s.putURLItem(URLItem.newBuilder()
                        .setKnown(KnownURLItem.newBuilder().setInfo(value).setRefetchableFromDate(0))
                        .build());
            })) == 300,
                "bounded chunks lost rows");
            check(queue(s).getInProcess(NOW) == 0 && queue(s).getCountCompleted() == 300,
                "chunk completion state");
        }
    }
    private static void bounds(Path root) throws Exception {
        try (RocksDBService s = service(root, 1)) {
            for (GetParams request : List.of(GetParams.newBuilder().setMaxQueues(-1).build(),
                     GetParams.newBuilder().setMaxUrlsPerQueue(-1).build(),
                     GetParams.newBuilder().setDelayRequestable(-1).build())) {
                AtomicInteger errors = new AtomicInteger();
                s.getURLs(request, new StreamObserver<URLInfo>() {
                    public void onNext(URLInfo value) {
                        throw new AssertionError("invalid request issued URL");
                    }
                    public void onCompleted() {
                        throw new AssertionError("invalid request completed successfully");
                    }
                    public void onError(Throwable error) {
                        check(io.grpc.Status.fromThrowable(error).getCode()
                                == io.grpc.Status.Code.INVALID_ARGUMENT,
                            "wrong negative-bound status");
                        errors.incrementAndGet();
                    }
                });
                check(errors.get() == 1, "negative-bound terminal count");
            }
            try {
                s.sendURLsForQueue(queue(s), KEY, 1, 120, Long.MAX_VALUE, observer(value -> {}));
                throw new AssertionError("lease deadline overflow");
            } catch (ArithmeticException expected) {
            }
            check(queue(s).getInProcess(NOW) == 0, "invalid bounds mutated leases");
        }
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of(args[0]), "delivery-");
        completedCallback(root.resolve("completed"));
        terminal(root.resolve("terminal"), false);
        terminal(root.resolve("cancel"), true);
        failure(root.resolve("failure"), false);
        failure(root.resolve("replacement"), true);
        concurrency(root.resolve("concurrent"));
        revoked(root.resolve("revoked"));
        cadence(root.resolve("cadence"));
        expiration(root.resolve("expiration"));
        chunks(root.resolve("chunks"));
        bounds(root.resolve("bounds"));
        System.out.println("SCHEDULING_DELIVERY_PASS reentrant unlocked terminal cancellation ownership "
                           + "failure concurrent chunks bounds");
    }
}
