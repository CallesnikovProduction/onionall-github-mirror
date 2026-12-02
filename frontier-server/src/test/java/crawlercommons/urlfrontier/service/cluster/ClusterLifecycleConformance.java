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
        Service() { super(Map.of("read.thread.num", "1", "write.thread.num", "1"), "localhost", 0); setNodes(new ArrayList<>(List.of(getAddress()))); }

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
        public void setOnCancelHandler(Runnable handler) {}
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
        Thread completion = new Thread(stream::onCompleted); completion.setDaemon(true);
        completion.start();
        if (interrupt) completion.interrupt();
        try {
            completion.join(1000);
            if (completion.isAlive()) throw new AssertionError("cluster completion hung after " + (interrupt ? "interrupt" : "worker failure"));
            if (response.errors.get() != 1 || response.completed.get() != 0) throw new AssertionError("exactly one terminal error required");
            if (interrupt && !completion.isInterrupted()) throw new AssertionError("lost interrupt status");
        } finally {
            service.release.countDown(); completion.interrupt(); service.close();
        }
    }
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        failedOrInterrupted(false); failedOrInterrupted(true);
        Service service = new Service();
        var field = DistributedFrontierService.class.getDeclaredField("channelCache");
        field.setAccessible(true);
        LoadingCache<String, ManagedChannel> cache = (LoadingCache<String, ManagedChannel>) field.get(service);
        ManagedChannel channel = cache.getUnchecked("localhost:1");
        var observersField = DistributedFrontierService.class.getDeclaredField("observercache");
        observersField.setAccessible(true);
        LoadingCache<Integer, StreamObserver<URLItem>> observers =
            (LoadingCache<Integer, StreamObserver<URLItem>>) observersField.get(service);
        AtomicInteger streamsClosed = new AtomicInteger();
        observers.put(0, new StreamObserver<URLItem>() {
            public void onNext(URLItem item) {}
            public void onError(Throwable error) {}
            public void onCompleted() { streamsClosed.incrementAndGet(); }
        });
        service.close();
        if (streamsClosed.get() != 1) throw new AssertionError("close must finish cached forwarded stream");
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
