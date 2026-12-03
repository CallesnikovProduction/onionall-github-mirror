// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.cluster;

import com.google.common.cache.LoadingCache;
import crawlercommons.urlfrontier.Urlfrontier.*;
import crawlercommons.urlfrontier.service.*;
import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import io.grpc.stub.ServerCallStreamObserver;

/** Exercises channel ownership without remote calls or a persistent backend.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ClusterLifecycleConformance {
    private static final class Service extends DistributedFrontierService {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        boolean block;
        boolean hideMembership;
        @Override protected List<String> getNodes() { return hideMembership ? null : super.getNodes(); }
        Service() { super(Map.of("read.thread.num", "1", "write.thread.num", "1"), "localhost", 0); setNodes(new ArrayList<>(List.of(getAddress()))); clusterMode = true; }

        protected int deleteLocalQueue(QueueWithinCrawl key) { return 0; }
        protected long deleteLocalCrawl(String id) { return 0; }
        protected AckMessage.Status putURLItem(URLItem item) {
            entered.countDown();
            if (block) {
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return AckMessage.Status.OK;
            }
            throw new IllegalStateException("injected storage failure");
        }
        protected int sendURLsForQueue(QueueInterface queue, QueueWithinCrawl key, int max, int secs,
                long now, SynchronizedStreamObserver<URLInfo> observer) { return 0; }
        public void getURLStatus(URLStatusRequest request, StreamObserver<URLItem> observer) {}
        protected Iterator<URLItem> urlIterator(Map.Entry<QueueWithinCrawl, QueueInterface> queue,
                long start, long max) { return Collections.emptyIterator(); }
    }
    private static final class Response extends ServerCallStreamObserver<AckMessage> {
        final AtomicInteger errors = new AtomicInteger(), completed = new AtomicInteger();
        public void onNext(AckMessage value) {}
        public void onError(Throwable error) { errors.incrementAndGet(); }
        public void onCompleted() { completed.incrementAndGet(); }
        public boolean isCancelled() { return false; }
        public boolean isReady() { return true; }
        Runnable cancel = () -> {};
        public void setOnCancelHandler(Runnable handler) { cancel = handler; }
        public void setOnReadyHandler(Runnable handler) {}
        public void setCompression(String name) {}
        public void disableAutoInboundFlowControl() {}
        public void request(int count) {}
        public void setMessageCompression(boolean enabled) {}
    }
    private static void failedOrInterrupted(boolean interrupt) throws Exception {
        Service service = new Service(); service.block = interrupt;
        Response response = new Response();
        var stream = service.putURLs(response);
        stream.onNext(URLItem.newBuilder().setDiscovered(DiscoveredURLItem.newBuilder()
            .setInfo(URLInfo.newBuilder().setUrl("http://example.org/a").setKey("q").setCrawlID("c"))).build());
        if (!service.entered.await(3, TimeUnit.SECONDS)) throw new AssertionError("worker not started");
        long start = System.nanoTime();
        stream.onCompleted();
        if (System.nanoTime() - start > TimeUnit.MILLISECONDS.toNanos(100)) throw new AssertionError("half-close blocked");
        if (interrupt) response.cancel.run();
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (response.errors.get() == 0 && System.nanoTime() < end) Thread.sleep(5);
            if (response.errors.get() != 1 || response.completed.get() != 0) throw new AssertionError("exactly one terminal error required");
        } finally {
            service.release.countDown(); service.close();
        }
    }
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        failedOrInterrupted(false); failedOrInterrupted(true);
        try (Service local = new Service()) {
            local.clusterMode = false; local.hideMembership = true; local.block = true; local.release.countDown();
            Response result = new Response(); var stream = local.putURLs(result);
            stream.onNext(URLItem.newBuilder().setID("local").setDiscovered(DiscoveredURLItem.newBuilder()
                    .setInfo(URLInfo.newBuilder().setUrl("http://example.org/local"))).build());
            stream.onCompleted();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (result.completed.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            if (result.completed.get() != 1 || result.errors.get() != 0) throw new AssertionError("local mode required shard membership");
        }
        for (int invalid = 0; invalid < 3; invalid++) {
            try (Service broken = new Service()) {
                broken.setNodes(invalid == 0 ? List.of() : invalid == 1 ? List.of(" ")
                        : List.of(broken.getAddress(), broken.getAddress()));
                Response result = new Response();var stream = broken.putURLs(result);
                stream.onNext(URLItem.newBuilder().setDiscovered(DiscoveredURLItem.newBuilder()
                        .setInfo(URLInfo.newBuilder().setUrl("http://example.org/a").setKey("q"))).build());
                if (result.errors.get() != 1 || broken.entered.getCount() != 1) throw new AssertionError("invalid membership mutated storage");
            }
        }
        Service service = new Service();
        var field = DistributedFrontierService.class.getDeclaredField("channelCache");
        field.setAccessible(true);
        LoadingCache<String, ManagedChannel> cache = (LoadingCache<String, ManagedChannel>) field.get(service);
        ManagedChannel channel = cache.getUnchecked("localhost:1");
        service.close();
        if (!channel.isTerminated()) throw new AssertionError("close must finish termination of owned channel");
        ManagedChannel late = null;
        try {
            late = cache.getUnchecked("localhost:2");
            throw new AssertionError("closed service created a new channel");
        } catch (com.google.common.util.concurrent.UncheckedExecutionException expected) {
            if (!(expected.getCause() instanceof IllegalStateException)) throw expected;
        } finally {
            if (late != null) late.shutdownNow();
            service.close();
        }
        System.out.println("CLUSTER_LIFECYCLE_PASS channel-close no-late-channel worker-failure interrupt exactly-one-terminal");
    }
}
