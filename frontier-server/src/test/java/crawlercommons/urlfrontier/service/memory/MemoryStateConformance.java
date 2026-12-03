// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.memory;
import crawlercommons.urlfrontier.Urlfrontier.*;
import crawlercommons.urlfrontier.service.*;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.*;

/**
 * Regression checks for memory identity, state, ordered leases and bounded detached pages.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class MemoryStateConformance {
    static void check(boolean v, String s) {
        if (!v)
            throw new AssertionError(s);
    }
    static URLItem value(String name, long due) {
        return URLItem.newBuilder()
            .setKnown(KnownURLItem.newBuilder()
                    .setInfo(
                        URLInfo.newBuilder().setKey("q").setCrawlID("c").setUrl("http://example.org/" + name))
                    .setRefetchableFromDate(due))
            .build();
    }
    static final class Service extends MemoryFrontierService {
        Service() {
            super("localhost", 0);
        }
        void put(String name, long due) {
            check(putURLItem(value(name, due)) == AckMessage.Status.OK, "put");
        }
        URLQueue queue() {
            return (URLQueue) getQueues().get(QueueWithinCrawl.get("q", "c"));
        }
        int send(int max, StreamObserver<URLInfo> out) {
            return sendURLsForQueue(queue(), QueueWithinCrawl.get("q", "c"), max, 20, 100,
                (SynchronizedStreamObserver<URLInfo>) SynchronizedStreamObserver.wrapping(out, -1));
        }
        List<URLItem> page(long start, long size) {
            var i = urlIterator(
                new AbstractMap.SimpleEntry<>(QueueWithinCrawl.get("q", "c"), queue()), start, size);
            var result = new ArrayList<URLItem>();
            i.forEachRemaining(result::add);
            return result;
        }
    }
    static StreamObserver<URLInfo> collect(List<String> result) {
        return new StreamObserver<>() {
            public void onNext(URLInfo i) {
                result.add(i.getUrl());
            }
            public void onError(Throwable t) {
                throw new AssertionError(t);
            }
            public void onCompleted() {}
        };
    }
    static void identity() {
        InternalURL a = InternalURL.from(value("a", 1)).url;
        check(!a.equals(null) && !a.equals("a"), "identity rejects null/unrelated");
        check(a.equals(InternalURL.from(value("a", 2)).url), "identity independent from schedule");
        URLQueue q = new URLQueue(a);
        check(!q.contains(null) && !q.contains("a"), "contains type safety");
    }
    static void transitions() throws Exception {
        try (Service s = new Service()) {
            s.put("x", 0);
            s.put("x", 2);
            check(s.queue().countActive() == 1 && s.queue().getCountCompleted() == 0
                    && !s.queue().isCompleted("http://example.org/x"),
                "completed rescheduled in both states");
            s.put("x", 0);
            s.put("x", 0);
            check(
                s.queue().countActive() == 0 && s.queue().getCountCompleted() == 1, "idempotent completion");
        }
    }
    static void ordered() throws Exception {
        try (Service s = new Service()) {
            s.put("first", 1);
            s.put("later", 10);
            s.put("second", 2);
            s.queue().iterator().next().reserve(101);
            List<String> rows = new ArrayList<>();
            check(s.send(2, collect(rows)) == 1 && rows.get(0).endsWith("second"),
                "limited batch must select earliest eligible");
            check(s.queue().getInProcess(101) == 1, "lease expires at deadline");
        }
    }
    static void pages() throws Exception {
        try (Service s = new Service()) {
            s.put("z", 1);
            s.put("a", 1);
            s.put("m", 0);
            var p = s.page(0, 1);
            check(p.get(0).getKnown().getInfo().getUrl().endsWith("a"), "stable lexical pagination");
            check(s.page(1, 1).get(0).getKnown().getInfo().getUrl().endsWith("m"),
                "completed/active global order");
            s.put("b", 1);
            check(p.size() == 1 && p.get(0).getKnown().getInfo().getUrl().endsWith("a"), "detached page");
            check(
                s.page(java.lang.Long.MAX_VALUE, java.lang.Long.MAX_VALUE).isEmpty(), "pagination overflow");
        }
    }
    static void callbacks() throws Exception {
        try (Service s = new Service()) {
            s.put("a", 1);
            s.put("b", 2);
            ExecutorService other = Executors.newSingleThreadExecutor();
            try {
                s.send(2, new StreamObserver<URLInfo>() {
                    public void onNext(URLInfo row) {
                        try {
                            other.submit(() -> s.put("c", 3)).get(2, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new AssertionError("callback holds queue/registry lock", e);
                        }
                        throw new IllegalStateException("delivery failed");
                    }
                    public void onError(Throwable t) {}
                    public void onCompleted() {}
                });
                throw new AssertionError("delivery failure swallowed");
            } catch (IllegalStateException expected) {
                check(s.queue().getInProcess(100) == 1, "undelivered batch lease retained");
            } finally {
                other.shutdownNow();
            }
        }
    }

    static void validationAndLimits() throws Exception {
        try (Service service = new Service()) {
            try {
                service.putURLItem(URLItem.getDefaultInstance());
                throw new AssertionError("empty payload accepted");
            } catch (IllegalArgumentException expected) {
                check(service.getQueues().isEmpty(), "invalid item published queue");
            }
            java.util.concurrent.atomic.AtomicReference<Throwable> rejected =
                new java.util.concurrent.atomic.AtomicReference<>();
            service.getURLs(
                GetParams.newBuilder().setDelayRequestable(-1).build(), new StreamObserver<URLInfo>() {
                    public void onNext(URLInfo value) {
                        throw new AssertionError("negative lease emitted data");
                    }
                    public void onError(Throwable failure) {
                        rejected.set(failure);
                    }
                    public void onCompleted() {
                        throw new AssertionError("negative lease reported success");
                    }
                });
            check(io.grpc.Status.fromThrowable(rejected.get()).getCode()
                    == io.grpc.Status.Code.INVALID_ARGUMENT,
                "negative lease must be rejected before scheduling");
            service.put("a", 1);
            service.put("b", 2);
            service.queue().setCrawlLimit(1);
            try {
                service.queue().setCrawlLimit(-1);
                throw new AssertionError("negative limit accepted");
            } catch (IllegalArgumentException expected) {
            }
            List<String> sent = new ArrayList<>();
            check(service.send(10, collect(sent)) == 1, "batch exceeds remaining crawl limit");
            service.close();
            check(service.putURLItem(value("closed", 1)) == AckMessage.Status.FAIL,
                "write accepted after close");
        }
    }
    static void metadataPage() throws Exception {
        try (Service service = new Service()) {
            service.put("a", 1);
            service.put("z", 2);
            for (InternalURL item : service.queue())
                if (item.url.endsWith("z")) {
                    var field = InternalURL.class.getDeclaredField("serialised");
                    field.setAccessible(true);
                    java.util.Arrays.fill((byte[]) field.get(item), (byte) 255);
                }
            check(service.page(0, 1).get(0).getKnown().getInfo().getUrl().endsWith("a"),
                "decoded metadata outside requested page");
            List<URLItem> page = new ArrayList<>();
            service.listURLs(ListUrlParams.newBuilder().setCrawlID("c").setKey("q").setSize(1).build(),
                new StreamObserver<URLItem>() {
                    public void onNext(URLItem item) {
                        page.add(item);
                    }
                    public void onError(Throwable error) {
                        throw new AssertionError("RPC decoded unrequested row", error);
                    }
                    public void onCompleted() {}
                });
            check(page.size() == 1, "RPC page limit");
            try {
                service.page(1, 1);
                throw new AssertionError("corrupt selected metadata accepted");
            } catch (IllegalStateException expected) {
            }
        }
    }

    static URLQueue restored(URLQueue queue) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        synchronized (queue) {
            try (var output = new java.io.ObjectOutputStream(bytes)) {
                output.writeObject(queue);
            }
        }
        try (var input =
                 new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray()))) {
            return (URLQueue) input.readObject();
        }
    }

    static void queueSerialization() throws Exception {
        InternalURL active = InternalURL.from(value("active", 5)).url;
        Object owner = active.reserve(500);
        URLQueue queue = new URLQueue(active);
        queue.addToCompleted("http://example.org/done");
        queue.setCrawlLimit(2);
        queue.setBlockedUntil(300);
        queue.setDelay(7);
        queue.setLastProduced(9);
        URLQueue copy = restored(queue);
        check(copy.countActive() == 1 && copy.getCountCompleted() == 1 && copy.getInProcess(100) == 1,
            "queue serialization lost heap/completed/lease state");
        check(copy.getBlockedUntil() == 300 && copy.getDelay() == 7 && copy.getLastProduced() == 9,
            "queue serialization lost scheduling metadata");
        check(copy.capacity(100, 10) == 0, "serialized positive crawl limit lost");
        InternalURL decoded = copy.peek();
        decoded.release(owner);
        decoded.release(null);
        check(decoded.leaseExpiresAt() == 500, "old owner released deserialized reservation");
        copy.setCrawlLimit(0);
        copy = restored(copy);
        check(copy.capacity(100, 10) == 9, "serialized unlimited limit lost");
        try {
            copy.setCrawlLimit(-1);
            throw new AssertionError("negative crawl limit accepted");
        } catch (IllegalArgumentException expected) {
        }
        var field = URLQueue.class.getDeclaredField("crawlLimit");
        field.setAccessible(true);
        field.setInt(copy, -1);
        try {
            restored(copy);
            throw new AssertionError("invalid serialized limit accepted");
        } catch (java.io.InvalidObjectException expected) {
        }
    }

    static void leaseOwnership() throws Exception {
        try (Service service = new Service()) {
            service.put("a", 1);
            service.put("b", 2);
            InternalURL later = null;
            for (InternalURL item : service.queue())
                if (item.url.endsWith("b"))
                    later = item;
            final InternalURL second = later;
            Object[] replacement = new Object[1];
            try {
                service.send(2, new StreamObserver<URLInfo>() {
                    public void onNext(URLInfo info) {
                        synchronized (service.queue()) {
                            replacement[0] = second.reserve(120);
                        }
                        throw new IllegalStateException("ambiguous publication");
                    }
                    public void onError(Throwable error) {
                        throw new AssertionError(error);
                    }
                    public void onCompleted() {}
                });
                throw new AssertionError("publication failure swallowed");
            } catch (IllegalStateException expected) {
            }
            check(service.queue().getInProcess(100) == 2,
                "rollback cleared a newer lease with identical expiry");
            second.release(new Object());
            check(second.leaseExpiresAt() == 120, "foreign lease release");
            second.release(replacement[0]);
            check(second.leaseExpiresAt() == -1, "owner cannot release its lease");
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("identity"))
            identity();
        else if (args.length > 0 && args[0].equals("transition"))
            transitions();
        else {
            identity();
            transitions();
            ordered();
            pages();
            callbacks();
            validationAndLimits();
            queueSerialization();
            leaseOwnership();
            metadataPage();
        }
        System.out.println("MEMORY_STATE_PASS identity transitions ordered-lease pagination callbacks");
    }
}
