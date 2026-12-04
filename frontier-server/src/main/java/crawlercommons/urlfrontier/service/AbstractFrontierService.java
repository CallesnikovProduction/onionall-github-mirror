// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Builder;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.BlockQueueParams;
import crawlercommons.urlfrontier.Urlfrontier.Boolean;
import crawlercommons.urlfrontier.Urlfrontier.Empty;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.Local;
import crawlercommons.urlfrontier.Urlfrontier.LogLevelParams;
import crawlercommons.urlfrontier.Urlfrontier.QueueDelayParams;
import crawlercommons.urlfrontier.Urlfrontier.QueueList;
import crawlercommons.urlfrontier.Urlfrontier.Stats;
import crawlercommons.urlfrontier.Urlfrontier.StringList;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.stub.StreamObserver;
import io.prometheus.client.Counter;
import io.prometheus.client.Summary;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.commons.io.FileUtils;
import org.slf4j.LoggerFactory;

/**
 * Shared RPC orchestration and queue policy; storage transitions belong to the selected backend.
 * Worker pools outlive admitted tasks. No response callback may run under the queue registry monitor.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public abstract class AbstractFrontierService
        extends crawlercommons.urlfrontier.URLFrontierGrpc.URLFrontierImplBase
        implements Closeable {

    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(AbstractFrontierService.class);

    protected static final Counter getURLs_calls =
            Counter.build()
                    .name("frontier_getURLs_calls_total")
                    .help("Number of times getURLs has been called.")
                    .register();

    protected static final Counter getURLs_urls_count =
            Counter.build()
                    .name("frontier_getURLs_total")
                    .help("Number of URLs returned.")
                    .register();

    protected static final Summary getURLs_Latency =
            Summary.build()
                    .name("frontier_getURLs_latency_seconds")
                    .help("getURLs latency in seconds.")
                    .register();

    protected static final Counter putURLs_calls =
            Counter.build()
                    .name("frontier_putURLs_calls_total")
                    .help("Number of times putURLs has been called.")
                    .register();

    protected static final Counter putURLs_urls_count =
            Counter.build()
                    .name("frontier_putURLs_total")
                    .help("Number of URLs sent to the Frontier")
                    .register();

    protected static final Counter putURLs_discovered_count =
            Counter.build()
                    .name("frontier_putURLs_discovered_total")
                    .help("Count of discovered URLs sent to the Frontier")
                    .labelNames("discovered")
                    .register();

    protected static final Counter putURLs_alreadyknown_count =
            Counter.build()
                    .name("frontier_putURLs_ignored_total")
                    .help("Number of discovered URLs already known to the Frontier")
                    .register();

    protected static final Counter putURLs_completed_count =
            Counter.build()
                    .name("frontier_putURLs_completed_total")
                    .help("Number of completed URLs")
                    .register();

    private volatile boolean active = true;

    private volatile int defaultDelayForQueues = 1;

    // used for reporting itself in a cluster setup
    protected final String address;

    // known nodes in a cluster setup
    private volatile List<String> nodes;

    // in memory map of metadata for each queue
    private final Map<QueueWithinCrawl, QueueInterface> queues =
            Collections.synchronizedMap(new LinkedHashMap<>());

    protected final ExecutorService readExecutorService;
    protected final ExecutorService writeExecutorService;

    protected AbstractFrontierService(String host, int port) {
        this(Collections.emptyMap(), host, port);
    }

    protected AbstractFrontierService(
            final Map<String, String> configuration, String host, int port) {
        address = host + ":" + port;
        nodes = Collections.singletonList(address);
        final int availableProcessor = Runtime.getRuntime().availableProcessors();
        LOG.info("Available processor(s) {}", availableProcessor);
        // by default uses 1/4 of the available processors
        final String defaultParallelism = Integer.toString(Math.max(availableProcessor / 4, 1));
        final int rthreadNum =
                Integer.parseInt(configuration.getOrDefault("read.thread.num", defaultParallelism));
        LOG.info("Using {} threads for reading from queues", rthreadNum);
        final int wthreadNum =
                Integer.parseInt(
                        configuration.getOrDefault("write.thread.num", defaultParallelism));
        if (rthreadNum <= 0 || wthreadNum <= 0)
            throw new IllegalArgumentException("Worker counts must be positive");
        readExecutorService = Executors.newFixedThreadPool(rthreadNum);
        writeExecutorService = Executors.newFixedThreadPool(wthreadNum);
        LOG.info("Using {} threads for writing to queues", wthreadNum);
    }

    public Map<QueueWithinCrawl, QueueInterface> getQueues() {
        return queues;
    }

    /** Reentrant reads from a backend callback must not wait on their own saturated pool. */
    private final ThreadLocal<java.lang.Boolean> dispatchingRead = new ThreadLocal<>();

    private void executeRead(Runnable work) {
        if (java.lang.Boolean.TRUE.equals(dispatchingRead.get())) { work.run(); return; }
        readExecutorService.execute(() -> {
            dispatchingRead.set(true);
            try { work.run(); } finally { dispatchingRead.remove(); }
        });
    }

    private volatile boolean closing = false;

    protected boolean isClosing() {
        return closing;
    }

    public int getDefaultDelayForQueues() {
        return defaultDelayForQueues;
    }

    protected List<String> getNodes() {
        return nodes;
    }

    public void setDefaultDelayForQueues(int defaultDelayForQueues) {
        if (defaultDelayForQueues < 0) throw new IllegalArgumentException("Negative default queue delay");
        this.defaultDelayForQueues = defaultDelayForQueues;
    }

    protected boolean isActive() {
        return active;
    }

    public String getAddress() {
        return address;
    }

    public void setNodes(List<String> n) {
        List<String> snapshot = new ArrayList<>(n);
        Collections.sort(snapshot);
        nodes = Collections.unmodifiableList(snapshot);
        LOG.debug(address);
        int pos = 0;
        for (String node : nodes) {
            LOG.info("Node {}: {}", pos, node);
            pos++;
        }
    }

    public void createOrCleanDirectory(String path) {
        try {
            File file = new File(path);
            if (file.isDirectory()) {
                FileUtils.cleanDirectory(file);
            } else {
                FileUtils.forceMkdir(file);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void listCrawls(
            crawlercommons.urlfrontier.Urlfrontier.Local request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.StringList>
                    responseObserver) {

        Set<String> crawlIDs = new HashSet<>();

        synchronized (getQueues()) {
            Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                    getQueues().entrySet().iterator();
            while (iterator.hasNext()) {
                Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();
                crawlIDs.add(e.getKey().getCrawlid());
            }
        }
        responseObserver.onNext(StringList.newBuilder().addAllValues(crawlIDs).build());
        responseObserver.onCompleted();
    }

    @Override
    public void deleteCrawl(
            crawlercommons.urlfrontier.Urlfrontier.DeleteCrawlMessage crawlID,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver) {
        long total = -1;

        if (!isClosing()) {
            total = 0;
            final String normalisedCrawlID = CrawlID.normaliseCrawlID(crawlID.getValue());

            final Set<QueueWithinCrawl> toDelete = new HashSet<>();

            synchronized (getQueues()) {
                Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                        getQueues().entrySet().iterator();
                while (iterator.hasNext()) {
                    Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();
                    QueueWithinCrawl qwc = e.getKey();
                    if (qwc.getCrawlid().equals(normalisedCrawlID)) {
                        toDelete.add(qwc);
                    }
                }

                for (QueueWithinCrawl quid : toDelete) {
                    QueueInterface q = getQueues().remove(quid);
                    total += q.countActive();
                }
            }
        }
        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder().setValue(total).build());
        responseObserver.onCompleted();
    }

    @Override
    public void setActive(
            crawlercommons.urlfrontier.Urlfrontier.Active request,
            StreamObserver<Empty> responseObserver) {
        active = request.getState();
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void getActive(Local request, StreamObserver<Boolean> responseObserver) {
        responseObserver.onNext(Boolean.newBuilder().setState(active).build());
        responseObserver.onCompleted();
    }

    protected String provideMissingKey(final String url) {
        String host = url;
        // find protocol part
        int protocolPos = host.indexOf("://");
        if (protocolPos != -1) {
            host = url.substring(protocolPos + 3);
        }

        int port = host.indexOf(":");
        if (port != -1) {
            host = host.substring(0, port);
        }

        int sep = host.indexOf("/");
        if (sep != -1) {
            host = host.substring(0, sep);
        }

        sep = host.indexOf("?");
        if (sep != -1) {
            host = host.substring(0, sep);
        }

        sep = host.indexOf("&");
        if (sep != -1) {
            host = host.substring(0, sep);
        }

        if (host.length() == 0) return null;

        return host;
    }

    @Override
    public void listQueues(
            crawlercommons.urlfrontier.Urlfrontier.Pagination request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.QueueList>
                    responseObserver) {

        long maxQueues = request.getSize();
        long start = request.getStart();

        boolean include_inactive = request.getIncludeInactive();

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        // 100 by default
        if (maxQueues == 0) {
            maxQueues = 100;
        }

        LOG.info(
                "Received request to list queues [size {}; start {}; inactive {}]",
                maxQueues,
                start,
                include_inactive);

        long now = Instant.now().getEpochSecond();
        long skip = start;
        long sent = 0;
        if (start < 0 || maxQueues < 0) {
            responseObserver.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException()); return;
        }

        crawlercommons.urlfrontier.Urlfrontier.QueueList.Builder list = QueueList.newBuilder();

        synchronized (getQueues()) {
            Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                    getQueues().entrySet().iterator();

            while (iterator.hasNext() && sent < maxQueues) {
                Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();

                // check that it is within the right crawlID
                if (!e.getKey().getCrawlid().equals(normalisedCrawlID)) {
                    continue;
                }

                // check that it isn't blocked
                if (!include_inactive && e.getValue().getBlockedUntil() >= now) {
                    continue;
                }

                // ignore the nextfetchdate
                if (include_inactive || e.getValue().countActive() > 0) {
                    if (skip > 0) { skip--; continue; }
                    list.addValues(e.getKey().getQueue());
                    sent++;
                }
            }
        }
        responseObserver.onNext(list.build());
        responseObserver.onCompleted();
    }

    @Override
    public void blockQueueUntil(BlockQueueParams request, StreamObserver<Empty> responseObserver) {
        if (!isClosing()) {
            QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
            QueueInterface queue = getQueues().get(qwc);
            if (queue != null) {
                queue.setBlockedUntil(request.getTime());
            }
        }
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void setDelay(QueueDelayParams request, StreamObserver<Empty> responseObserver) {
        if (request.getDelayRequestable() < (request.getKey().isEmpty() ? 0 : -1)) {
            responseObserver.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException()); return;
        }
        if (!isClosing()) {
            if (request.getKey().isEmpty()) {
                setDefaultDelayForQueues(request.getDelayRequestable());
            } else {
                QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
                QueueInterface queue = getQueues().get(qwc);
                if (queue != null) {
                    queue.setDelay(request.getDelayRequestable());
                }
            }
        }
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    /**
     *
     *
     * <pre>
     * * Delete the queue based on the key in parameter *
     * </pre>
     */
    @Override
    public void deleteQueue(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.Long>
                    responseObserver) {
        long countActive = -1;
        if (!isClosing()) {
            QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
            QueueInterface q = getQueues().remove(qwc);
            countActive = q == null ? 0 : q.countActive();
        }
        responseObserver.onNext(
                crawlercommons.urlfrontier.Urlfrontier.Long.newBuilder()
                        .setValue(countActive)
                        .build());
        responseObserver.onCompleted();
    }

    @Override
    public void getStats(
            crawlercommons.urlfrontier.Urlfrontier.QueueWithinCrawlParams request,
            StreamObserver<Stats> responseObserver) {
        LOG.info("Received stats request");

        final Map<String, Long> s = new HashMap<>();

        long inProc = 0;
        int numQueues = 0;
        long size = 0;
        long completed = 0;
        long activeQueues = 0;

        List<QueueInterface> _queues = new LinkedList<>();

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        // specific queue?
        if (!request.getKey().isEmpty()) {
            QueueWithinCrawl qwc = QueueWithinCrawl.get(request.getKey(), request.getCrawlID());
            QueueInterface q = getQueues().get(qwc);
            if (q != null) {
                _queues.add(q);
            } else {
                responseObserver.onError(io.grpc.Status.NOT_FOUND.asRuntimeException());
                return;
            }
        }
        // all the queues within the crawlID
        else {

            synchronized (getQueues()) {
                // check that the queues belong to the crawlid specified
                Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                        getQueues().entrySet().iterator();
                while (iterator.hasNext()) {
                    Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();
                    QueueWithinCrawl qwc = e.getKey();
                    if (qwc.getCrawlid().equals(normalisedCrawlID)) {
                        _queues.add(e.getValue());
                    }
                }
            }
        }

        long now = Instant.now().getEpochSecond();

        synchronized (getQueues()) {
            for (QueueInterface q : _queues) {
                synchronized (q) {
                final int inProcForQ = q.getInProcess(now);
                final int activeForQ = q.countActive();
                if (inProcForQ > 0 || activeForQ > 0) {
                    activeQueues++;
                }
                inProc += inProcForQ;
                numQueues++;
                size += activeForQ;
                completed += q.getCountCompleted();
                }
            }
        }

        // put count completed as custom stats for now
        // add it as a proper field later?
        s.put("completed", completed);
        // same for active_queues
        s.put("active_queues", activeQueues);

        if (inProc > Integer.MAX_VALUE) {
            responseObserver.onError(io.grpc.Status.RESOURCE_EXHAUSTED
                    .withDescription("In-process count exceeds the protobuf range").asRuntimeException()); return;
        }
        Stats stats =
                Stats.newBuilder()
                        .setNumberOfQueues(numQueues)
                        .setSize(size)
                        .setInProcess((int) inProc)
                        .putAllCounts(s)
                        .setCrawlID(normalisedCrawlID)
                        .build();
        responseObserver.onNext(stats);
        responseObserver.onCompleted();
    }

    /** Copies identities/metadata, never live map entries; membership changes cannot extend a request. */
    private List<Entry<QueueWithinCrawl, QueueInterface>> queueSnapshot() {
        List<Entry<QueueWithinCrawl, QueueInterface>> result = new ArrayList<>();
        synchronized (getQueues()) {
            for (Entry<QueueWithinCrawl, QueueInterface> entry : getQueues().entrySet())
                result.add(new java.util.AbstractMap.SimpleImmutableEntry<>(entry));
        }
        return result;
    }

    private boolean requestable(QueueInterface queue, long now, int maximum) {
        synchronized (queue) {
            int delay = queue.getDelay() == -1 ? getDefaultDelayForQueues() : queue.getDelay();
            return queue.getBlockedUntil() < now && !queue.isLimitReached()
                    && queue.getLastProduced() < now - (long) delay && queue.getInProcess(now) < maximum;
        }
    }

    private static void workFinished(AtomicInteger pending, Object monitor) {
        synchronized (monitor) { pending.decrementAndGet(); monitor.notifyAll(); }
    }

    /** Shutdown may discard queued tasks; cancellation must not wait for backend completion. */
    private boolean awaitWork(AtomicInteger pending, Object monitor,
            SynchronizedStreamObserver<?> output, Context context) {
        while (pending.get() != 0) {
            if (context.isCancelled()) {
                output.onError(Contexts.statusFromCancelled(context).asRuntimeException()); return false;
            }
            if (isClosing()) {
                output.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException()); return false;
            }
            if (output.isStopped()) return false;
            try {
                synchronized (monitor) { if (pending.get() != 0) monitor.wait(100); }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                output.onError(io.grpc.Status.CANCELLED.asRuntimeException()); return false;
            }
        }
        if (context.isCancelled()) {
            output.onError(Contexts.statusFromCancelled(context).asRuntimeException()); return false;
        }
        if (isClosing()) {
            output.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException()); return false;
        }
        return !output.isStopped();
    }

    @Override
    public void getURLs(GetParams request, StreamObserver<URLInfo> responseObserver) {
        if (isClosing()) { responseObserver.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException()); return; }
        if (request.getMaxQueues() < 0 || request.getMaxUrlsPerQueue() < 0 || request.getDelayRequestable() < 0) {
            responseObserver.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException()); return;
        }
        if (!isActive()) { responseObserver.onCompleted(); return; }
        getURLs_calls.inc();
        Summary.Timer timer = getURLs_Latency.startTimer();
        try {
            int maxQueues = request.getMaxQueues() == 0 ? Integer.MAX_VALUE : request.getMaxQueues();
            int maxURLs = request.getMaxUrlsPerQueue() == 0 ? Integer.MAX_VALUE : request.getMaxUrlsPerQueue();
            int leaseSeconds = request.getDelayRequestable() == 0 ? 30 : request.getDelayRequestable();
            String crawl = request.hasCrawlID() ? CrawlID.normaliseCrawlID(request.getCrawlID()) : null;
            SynchronizedStreamObserver<URLInfo> output = (SynchronizedStreamObserver<URLInfo>)
                    SynchronizedStreamObserver.wrapping(responseObserver, maxQueues);
            if (!request.getKey().isEmpty() && crawl == null) { output.onCompleted(); return; }
            Context context = Context.current();
            AtomicInteger pending = new AtomicInteger(), queuesSent = new AtomicInteger();
            AtomicLong sent = new AtomicLong();
            Object monitor = new Object();
            for (Entry<QueueWithinCrawl, QueueInterface> entry : queueSnapshot()) {
                if (queuesSent.get() >= maxQueues || output.isStopped()) break;
                QueueWithinCrawl identity = entry.getKey();
                QueueInterface queue = entry.getValue();
                if (crawl != null && !identity.getCrawlid().equals(crawl)) continue;
                if (!request.getKey().isEmpty() && !identity.getQueue().equals(request.getKey())) continue;
                synchronized (getQueues()) {
                    if (getQueues().get(identity) != queue) continue;
                    getQueues().remove(identity); getQueues().put(identity, queue);
                }
                if (!requestable(queue, Instant.now().getEpochSecond(), maxURLs)) continue;
                pending.incrementAndGet();
                try {
                    executeRead(() -> {
                        try {
                            if (isClosing() || output.isStopped()) return;
                            synchronized (getQueues()) {
                                if (getQueues().get(identity) != queue) return;
                            }
                            if (!requestable(queue, Instant.now().getEpochSecond(), maxURLs)) return;
                            int count = sendURLsForQueue(queue, identity, maxURLs, leaseSeconds,
                                    Instant.now().getEpochSecond(), output);
                            if (count > 0) {
                                synchronized (queue) {
                                    queue.setLastProduced(Math.max(queue.getLastProduced(), Instant.now().getEpochSecond()));
                                }
                                sent.addAndGet(count); queuesSent.incrementAndGet();
                            }
                        } catch (RuntimeException failure) {
                            output.onError(io.grpc.Status.INTERNAL.withDescription("Queue read failed").asRuntimeException());
                        } finally { workFinished(pending, monitor); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException stopping) {
                    workFinished(pending, monitor);
                    output.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException()); break;
                }
            }
            if (awaitWork(pending, monitor, output, context)) output.onCompleted();
            getURLs_urls_count.inc(sent.get());
        } finally { timer.observeDuration(); }
    }

    protected abstract int sendURLsForQueue(
            QueueInterface queue,
            QueueWithinCrawl key,
            int maxURLsPerQueue,
            int secsUntilRequestable,
            long now,
            SynchronizedStreamObserver<URLInfo> responseObserver);

    @Override
    public void setLogLevel(LogLevelParams request, StreamObserver<Empty> responseObserver) {
        LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        ch.qos.logback.classic.Logger logger = loggerContext.getLogger(request.getPackage());
        logger.setLevel(Level.toLevel(request.getLevel().toString()));
        LOG.info("Log level for {} set to {}", request.getPackage(), request.getLevel().toString());
        responseObserver.onNext(Empty.getDefaultInstance());
        responseObserver.onCompleted();
    }

    @Override
    public void listNodes(Empty request, StreamObserver<StringList> responseObserver) {

        List<String> snapshot = nodes;
        if (snapshot.isEmpty()) snapshot = Collections.singletonList(address);
        responseObserver.onNext(StringList.newBuilder().addAllValues(snapshot).build());
        responseObserver.onCompleted();
    }

    @Override
    public StreamObserver<URLItem> putURLs(StreamObserver<AckMessage> responseObserver) {
        putURLs_calls.inc();
        SynchronizedStreamObserver<AckMessage> output = (SynchronizedStreamObserver<AckMessage>)
                SynchronizedStreamObserver.wrapping(responseObserver, -1);
        Context context = Context.current();
        return new StreamObserver<URLItem>() {
            private final AtomicInteger pending = new AtomicInteger();
            private final Object monitor = new Object();
            private boolean inputClosed;

            public void onNext(URLItem value) {
                synchronized (this) {
                    if (inputClosed) return;
                    pending.incrementAndGet();
                }
                String url = value.hasDiscovered() ? value.getDiscovered().getInfo().getUrl()
                        : value.getKnown().getInfo().getUrl();
                Builder ack = AckMessage.newBuilder().setID(value.getID().isEmpty() ? url : value.getID());
                if (isClosing() || output.isStopped()) {
                    workFinished(pending, monitor);
                    if (isClosing()) output.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
                    return;
                }
                try {
                    writeExecutorService.execute(() -> {
                        try {
                            if (isClosing() || output.isStopped()) return;
                            final Status status;
                            try { status = putURLItem(value); }
                            catch (RuntimeException failure) {
                                output.onError(io.grpc.Status.INTERNAL.withDescription("URL write failed").asRuntimeException()); return;
                            }
                            output.onNext(ack.setStatus(status).build());
                        } finally { workFinished(pending, monitor); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException stopping) {
                    workFinished(pending, monitor);
                    output.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
                }
            }

            public void onError(Throwable failure) {
                synchronized (this) { inputClosed = true; }
                output.onError(failure);
            }

            public void onCompleted() {
                synchronized (this) { if (inputClosed) return; inputClosed = true; }
                if (awaitWork(pending, monitor, output, context)) output.onCompleted();
            }
        };
    }

    /**
     * logic for handling an individual item, returns a status indicating whether the addition has
     * succeeded
     */
    protected abstract AckMessage.Status putURLItem(URLItem value);

    @Override
    public void close() throws IOException {
        closing = true;
        writeExecutorService.shutdown(); readExecutorService.shutdown();
        boolean interrupted = false;
        try {
            if (!writeExecutorService.awaitTermination(500, TimeUnit.MILLISECONDS)) writeExecutorService.shutdownNow();
            if (!readExecutorService.awaitTermination(500, TimeUnit.MILLISECONDS)) readExecutorService.shutdownNow();
        } catch (InterruptedException e) {
            interrupted = true;
            writeExecutorService.shutdownNow(); readExecutorService.shutdownNow();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            for (ExecutorService executor : new ExecutorService[] {writeExecutorService, readExecutorService}) {
                while (!executor.isTerminated()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) throw new IOException("Frontier workers did not terminate; storage must remain open");
                    try { executor.awaitTermination(left, TimeUnit.NANOSECONDS); }
                    catch (InterruptedException e) { interrupted = true; executor.shutdownNow(); }
                }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    public abstract void getURLStatus(
            crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest request,
            io.grpc.stub.StreamObserver<URLItem> responseObserver);

    /** Streams a weakly consistent queue snapshot without holding registry locks during delivery. */
    public void listURLs(crawlercommons.urlfrontier.Urlfrontier.ListUrlParams request,
            StreamObserver<URLItem> responseObserver) {
        if (request.getStart() < 0 || request.getSize() < 0) {
            responseObserver.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException()); return;
        }
        long skip = request.getStart(), sent = 0;
        long maximum = request.getSize() == 0 ? 100 : request.getSize();
        String crawl = CrawlID.normaliseCrawlID(request.getCrawlID());
        for (Entry<QueueWithinCrawl, QueueInterface> entry : queueSnapshot()) {
            if (!entry.getKey().getCrawlid().equals(crawl)
                    || (!request.getKey().isEmpty() && !entry.getKey().getQueue().equals(request.getKey()))) continue;
            final Iterator<URLItem> cursor;
            try { cursor = urlIterator(entry); }
            catch (RuntimeException failure) {
                responseObserver.onError(io.grpc.Status.INTERNAL.withDescription("URL listing unavailable").asRuntimeException()); return;
            }
            while (sent < maximum) {
                if (Context.current().isCancelled()) return;
                final URLItem item;
                try { if (!cursor.hasNext()) break; item = cursor.next(); }
                catch (RuntimeException failure) {
                    responseObserver.onError(io.grpc.Status.INTERNAL.withDescription("URL listing unavailable").asRuntimeException()); return;
                }
                if (skip > 0) { skip--; continue; }
                responseObserver.onNext(item); sent++;
            }
            if (sent >= maximum) break;
        }
        responseObserver.onCompleted();
    }

    protected Iterator<URLItem> urlIterator(Entry<QueueWithinCrawl, QueueInterface> qentry) {
        return urlIterator(qentry, 0L, Long.MAX_VALUE);
    }

    protected abstract Iterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long max);

    /**
     * Builds an URLItem for listURLs (used by fetchURLItems, avoids builder instantiation for every
     * URL)
     *
     * @param builder The URLItem builder
     * @param kbuilder The KnownURLItem builder
     * @param info URLInfo
     * @param refetch refetch date from Epoch in seconds
     * @return
     */
    public static URLItem buildURLItem(
            URLItem.Builder builder, KnownURLItem.Builder kbuilder, URLInfo info, long refetch) {
        builder.clear();
        kbuilder.clear();

        kbuilder.setInfo(info);
        kbuilder.setRefetchableFromDate(refetch);
        builder.setKnown(kbuilder.build());

        return builder.build();
    }
}
