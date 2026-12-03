// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.cluster;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.cache.RemovalListener;
import com.google.common.cache.RemovalNotification;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.URLFrontierGrpc;
import crawlercommons.urlfrontier.URLFrontierGrpc.URLFrontierBlockingStub;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage;
import crawlercommons.urlfrontier.Urlfrontier.Empty;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.Local;
import crawlercommons.urlfrontier.Urlfrontier.LogLevelParams;
import crawlercommons.urlfrontier.Urlfrontier.Pagination;
import crawlercommons.urlfrontier.Urlfrontier.QueueList;
import crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.StringList;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.service.AbstractFrontierService;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/**
 * Alternative upstream shard forwarding; it is not the authenticated Admission backend.
 * Owns every outbound channel independently of cache publication so shutdown cannot
 * strand a channel loaded concurrently. Each incoming stream owns its pending acknowledgements.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public abstract class DistributedFrontierService extends AbstractFrontierService {

    public DistributedFrontierService(
            final Map<String, String> configuration, String host, int port) {
        super(configuration, host, port);
    }

    // no explicit config
    public DistributedFrontierService(String host, int port) {
        this(new HashMap<String, String>(), host, port);
    }

    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(DistributedFrontierService.class);

    protected boolean clusterMode = false;

    private final Object channelLifecycle = new Object();
    private final Set<ManagedChannel> ownedChannels = new HashSet<>();
    private boolean channelsClosed;


    private final CacheLoader<String, ManagedChannel> channelLoader =
            new CacheLoader<>() {
                @Override
                public ManagedChannel load(String target) {
                    synchronized (channelLifecycle) {
                        if (channelsClosed || isClosing()) throw new IllegalStateException("Frontier is closing");
                        ManagedChannel channel = ManagedChannelBuilder.forTarget(target).usePlaintext().build();
                        ownedChannels.add(channel);
                        return channel;
                    }
                }
            };

    private final RemovalListener<String, ManagedChannel> channelRemovalListener =
            new RemovalListener<String, ManagedChannel>() {
                @Override
                public void onRemoval(RemovalNotification<String, ManagedChannel> n) {
                    synchronized (channelLifecycle) {
                        n.getValue().shutdownNow();
                        if (n.getValue().isTerminated()) ownedChannels.remove(n.getValue());
                    }
                }
            };

    private LoadingCache<String, ManagedChannel> channelCache =
            CacheBuilder.newBuilder().maximumSize(1024).expireAfterAccess(1, TimeUnit.MINUTES)
                    .removalListener(channelRemovalListener).build(channelLoader);

    private URLFrontierBlockingStub getFrontier(String target) {
        return URLFrontierGrpc.newBlockingStub(channelCache.getUnchecked(target));
    }

    private final ShardWriteCoordinator writes = new ShardWriteCoordinator(this::routeForWrite,
            this::putURLItem, target -> channelCache.getUnchecked(target), writeExecutorService,
            this::acknowledgementTimeoutMillis, () -> {
                channelCache.cleanUp();
                synchronized (channelLifecycle) { ownedChannels.removeIf(ManagedChannel::isTerminated); }
            });

    long acknowledgementTimeoutMillis() { return 60000; }

    private ShardWriteCoordinator.Route routeForWrite(URLItem value) {
        URLInfo info = value.hasDiscovered() ? value.getDiscovered().getInfo() : value.getKnown().getInfo();
        String key = info.getKey().isEmpty() ? provideMissingKey(info.getUrl()) : info.getKey();
        if (key == null) return null;
        String crawl = CrawlID.normaliseCrawlID(info.getCrawlID());
        info = info.toBuilder().setKey(key).setCrawlID(crawl).build();
        URLItem normalized = value.hasDiscovered()
                ? value.toBuilder().setDiscovered(value.getDiscovered().toBuilder().setInfo(info)).build()
                : value.toBuilder().setKnown(value.getKnown().toBuilder().setInfo(info)).build();
        java.util.List<String> nodes = getNodes(); // immutable membership generation, captured once
        if (nodes == null || nodes.isEmpty() || nodes.stream().anyMatch(node -> node == null || node.isBlank())
                || new HashSet<>(nodes).size() != nodes.size() || !nodes.contains(address))
            throw new IllegalStateException("Current Frontier must be present in shard membership");
        int partition = Math.abs(QueueWithinCrawl.get(key, crawl).toString().hashCode() % nodes.size());
        String target = nodes.get(partition);
        return new ShardWriteCoordinator.Route(target.equals(address) ? null : target, normalized);
    }

    /** Delete the queue based on the key in parameter */
    @Override
    public void deleteQueue(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> responseObserver) {
        if (request.getLocal() || !clusterMode) {
            localDeletion(() -> deleteLocalQueue(QueueWithinCrawl.get(request.getKey(), request.getCrawlID())), responseObserver);
            return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier).deleteQueue(request, responseObserver,
                () -> deleteLocalQueue(QueueWithinCrawl.get(request.getKey(), request.getCrawlID())));
    }

    private static void localDeletion(java.util.function.LongSupplier operation,
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long> observer) {
        final long count;
        try {
            count = operation.getAsLong();
            if (count < 0) throw new IllegalStateException("Deletion did not complete");
        } catch (RuntimeException failed) {
            observer.onError(io.grpc.Status.UNAVAILABLE.withDescription("Local deletion failed").asRuntimeException());
            return;
        }
        observer.onNext(crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(count).build());
        observer.onCompleted();
    }

    protected abstract int deleteLocalQueue(final QueueWithinCrawl qc);

    @Override
    public void deleteCrawl(
            crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage message,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver) {
        if (!clusterMode) { super.deleteCrawl(message, responseObserver); return; }
        if (message.getLocal()) {
            localDeletion(() -> deleteLocalCrawl(CrawlID.normaliseCrawlID(message.getValue())), responseObserver); return;
        }
        new ClusterOperations(getNodes(), address, this::getFrontier).deleteCrawl(message, responseObserver,
                () -> deleteLocalCrawl(CrawlID.normaliseCrawlID(message.getValue())));
    }

    protected abstract long deleteLocalCrawl(String crawlID);

    @Override
    public void getStats(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<Stats> responseObserver) {
        if (request.getLocal() || !clusterMode) { super.getStats(request, responseObserver); return; }
        new ClusterOperations(getNodes(), address, this::getFrontier).getStats(request, responseObserver,
                observer -> super.getStats(request.toBuilder().setLocal(true).build(), observer));
    }

    @Override
    public void setLogLevel(LogLevelParams request, StreamObserver<Empty> responseObserver) {
        if (request.getLocal() || !clusterMode) { super.setLogLevel(request, responseObserver); return; }
        new ClusterOperations(getNodes(), address, this::getFrontier).setLogLevel(request, responseObserver,
                observer -> super.setLogLevel(request.toBuilder().setLocal(true).build(), observer));
    }

    @Override
    public void listCrawls(
            crawlercommons.urlfrontier.Urlfrontier.Local request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.StringList>
                    responseObserver) {
        if (request.getLocal() || !clusterMode) { super.listCrawls(request, responseObserver); return; }
        new ClusterOperations(getNodes(), address, this::getFrontier).listCrawls(request, responseObserver,
                observer -> super.listCrawls(request.toBuilder().setLocal(true).build(), observer));
    }

    public void listQueues(
            crawlercommons.urlfrontier.Urlfrontier.Pagination request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.QueueList>
                    responseObserver) {
        if (request.getLocal() || !clusterMode) { super.listQueues(request, responseObserver); return; }
        new ClusterOperations(getNodes(), address, this::getFrontier).listQueues(request, responseObserver,
                observer -> super.listQueues(request.toBuilder().setLocal(true).setStart(0)
                        .setSize(ClusterOperations.LIST_LIMIT + 1).build(), observer));
    }

    @Override
    public void close() throws IOException {
        synchronized (channelLifecycle) { channelsClosed = true; }
        IOException failure = null;
        try { writes.close(); } catch (IOException stopping) { failure = stopping; }
        try { super.close(); } catch (IOException stopping) { if (failure == null) failure = stopping; else failure.addSuppressed(stopping); }
        Set<ManagedChannel> closing;
        synchronized (channelLifecycle) {
            closing = new HashSet<>(ownedChannels);
            for (ManagedChannel channel : closing) channel.shutdownNow();
        }
        channelCache.invalidateAll();
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            for (ManagedChannel channel : closing) {
                while (!channel.isTerminated()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        IOException timeout = new IOException("Frontier channel did not terminate");
                        if (failure == null) failure = timeout; else failure.addSuppressed(timeout);
                        break;
                    }
                    try { channel.awaitTermination(remaining, TimeUnit.NANOSECONDS); }
                    catch (InterruptedException cancelled) { interrupted = true; }
                }
                if (channel.isTerminated()) synchronized (channelLifecycle) { ownedChannels.remove(channel); }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
        if (failure != null) throw failure;
    }

    /** Routes each write against one membership snapshot; non-cluster mode retains the local implementation. */
    @Override public StreamObserver<URLItem> putURLs(StreamObserver<AckMessage> responseObserver) {
        if (!clusterMode) return super.putURLs(responseObserver);
        putURLs_calls.inc();
        return writes.open(responseObserver);
    }

    protected abstract Status putURLItem(URLItem item);
}
