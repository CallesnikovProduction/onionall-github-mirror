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
import io.grpc.StatusRuntimeException;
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
import org.apache.commons.io.FileUtils;
import org.slf4j.LoggerFactory;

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
    private List<String> nodes;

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
        final int availableProcessor = Runtime.getRuntime().availableProcessors();
        LOG.info("Available processor(s) {}", availableProcessor);
        // by default uses 1/4 of the available processors
        final String defaultParallelism = Integer.toString(Math.max(availableProcessor / 4, 1));
        final int rthreadNum =
                Integer.parseInt(configuration.getOrDefault("read.thread.num", defaultParallelism));
        LOG.info("Using {} threads for reading from queues", rthreadNum);
        readExecutorService = Executors.newFixedThreadPool(rthreadNum);
        final int wthreadNum =
                Integer.parseInt(
                        configuration.getOrDefault("write.thread.num", defaultParallelism));
        writeExecutorService = Executors.newFixedThreadPool(wthreadNum);
        LOG.info("Using {} threads for writing to queues", wthreadNum);
    }

    public Map<QueueWithinCrawl, QueueInterface> getQueues() {
        return queues;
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
        this.defaultDelayForQueues = defaultDelayForQueues;
    }

    protected boolean isActive() {
        return active;
    }

    public String getAddress() {
        return address;
    }

    public void setNodes(List<String> n) {
        nodes = n;
        Collections.sort(nodes);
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
        int pos = -1;
        int sent = 0;

        crawlercommons.urlfrontier.Urlfrontier.QueueList.Builder list = QueueList.newBuilder();

        synchronized (getQueues()) {
            Iterator<Entry<QueueWithinCrawl, QueueInterface>> iterator =
                    getQueues().entrySet().iterator();

            while (iterator.hasNext() && sent <= maxQueues) {
                Entry<QueueWithinCrawl, QueueInterface> e = iterator.next();
                pos++;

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
                    if (pos >= start) {
                        list.addValues(e.getKey().getQueue());
                        sent++;
                    }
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
            countActive = q.countActive();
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

        int inProc = 0;
        int numQueues = 0;
        int size = 0;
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
                // TODO notify an error to the client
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
        // backed by the queues so can result in a
        // ConcurrentModificationException

        long now = Instant.now().getEpochSecond();

        synchronized (getQueues()) {
            for (QueueInterface q : _queues) {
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

        // put count completed as custom stats for now
        // add it as a proper field later?
        s.put("completed", completed);
        // same for active_queues
        s.put("active_queues", activeQueues);

        Stats stats =
                Stats.newBuilder()
                        .setNumberOfQueues(numQueues)
                        .setSize(size)
                        .setInProcess(inProc)
                        .putAllCounts(s)
                        .setCrawlID(normalisedCrawlID)
                        .build();
        responseObserver.onNext(stats);
        responseObserver.onCompleted();
    }

    /**
     * Один производитель на RPC. Повторный вызов из observer не ждёт свободного
     * потока того же read pool. Нет очереди фоновых задач, способных выдать URL
     * после завершения ответа. Независимые запросы выполняются параллельно.
     */
    @Override
    public void getURLs(GetParams request, StreamObserver<URLInfo> responseObserver) {
        int maxQueues = request.getMaxQueues() == 0 ? Integer.MAX_VALUE : request.getMaxQueues();
        int maxUrls = request.getMaxUrlsPerQueue() == 0
                ? Integer.MAX_VALUE : request.getMaxUrlsPerQueue();
        int seconds = request.getDelayRequestable() == 0 ? 30 : request.getDelayRequestable();
        SynchronizedStreamObserver<URLInfo> output =
                new SynchronizedStreamObserver<>(responseObserver, maxQueues);
        if (output.isCancelled()) return;
        if (maxQueues < 0 || maxUrls < 0 || seconds < 0) {
            output.onError(io.grpc.Status.INVALID_ARGUMENT
                    .withDescription("Negative GetURLs parameter").asRuntimeException());
            return;
        }

        getURLs_calls.inc();
        Summary.Timer timer = getURLs_Latency.startTimer();
        try {
            if (isActive() && !isClosing()) {
                dispatch(request, maxQueues, maxUrls, seconds, output);
            }
        } catch (RuntimeException failure) {
            // Не повторяем onNext и не раскрываем данные URL в ответе или журнале.
            LOG.warn("GetURLs delivery failed: {}", failure.getClass().getSimpleName());
            if (!output.isCancelled()) output.onError(io.grpc.Status.INTERNAL
                    .withDescription("GetURLs delivery failed").asRuntimeException());
            return;
        } finally {
            timer.observeDuration();
        }
        // Ошибка самого terminal callback не должна приводить ко второму terminal.
        if (!output.isCancelled()) output.onCompleted();
    }

    private void dispatch(GetParams request, int maxQueues, int maxUrls, int seconds,
                          SynchronizedStreamObserver<URLInfo> output) {
        String crawl = request.hasCrawlID() ? request.getCrawlID() : null;
        boolean keyed = !request.getKey().isEmpty();
        if (keyed && crawl == null) return;
        long now = Instant.now().getEpochSecond();
        Map<QueueWithinCrawl, QueueInterface> queues = getQueues();
        // Ограничиваем проход исходным размером: callback может менять состав очередей.
        int remaining = keyed ? 1 : queues.size();
        while (remaining-- > 0 && maxQueues > 0 && isActive() && !isClosing()
                && output.canDeliver()) {
            QueueWithinCrawl id;
            QueueInterface queue;
            if (keyed) {
                id = QueueWithinCrawl.get(request.getKey(), crawl);
                queue = queues.get(id);
                if (queue == null) return;
            } else {
                synchronized (queues) {
                    Iterator<Entry<QueueWithinCrawl, QueueInterface>> it = queues.entrySet().iterator();
                    if (!it.hasNext()) return;
                    Entry<QueueWithinCrawl, QueueInterface> head = it.next();
                    id = head.getKey();
                    queue = head.getValue();
                    it.remove();
                    queues.put(id, queue);
                }
                if (crawl != null && !id.getCrawlid().equals(crawl)) continue;
            }

            if (!eligible(queue, now) || queue.getInProcess(now) >= maxUrls) continue;
            int sent = sendURLsForQueue(queue, id, maxUrls, seconds, now, output);
            if (sent > 0) {
                getURLs_urls_count.inc(sent);
                maxQueues--;
            }
        }
    }

    /** Предварительный фильтр; RocksDB повторяет проверку в момент резервирования. */
    protected final boolean eligible(QueueInterface queue, long now) {
        int delay = queue.getDelay();
        if (delay == -1) delay = getDefaultDelayForQueues();
        return queue.getBlockedUntil() < now && !queue.isLimitReached()
                && queue.getLastProduced() + delay < now;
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

        if (nodes == null) {
            nodes = new ArrayList<>();
        }

        // by default return only this node.
        if (nodes.isEmpty()) {
            nodes.add(this.getAddress());
        }
        responseObserver.onNext(StringList.newBuilder().addAllValues(nodes).build());
        responseObserver.onCompleted();
    }

    @Override
    public StreamObserver<URLItem> putURLs(
            StreamObserver<crawlercommons.urlfrontier.Urlfrontier.AckMessage> responseObserver) {

        putURLs_calls.inc();

        StreamObserver<crawlercommons.urlfrontier.Urlfrontier.AckMessage> sso =
                SynchronizedStreamObserver.wrapping(responseObserver, -1);

        return new StreamObserver<URLItem>() {

            final AtomicInteger unacked = new AtomicInteger();

            @Override
            public void onNext(URLItem value) {
                String url;
                if (value.hasDiscovered()) {
                    url = value.getDiscovered().getInfo().getUrl();
                } else {
                    url = value.getKnown().getInfo().getUrl();
                }

                final Builder ack = AckMessage.newBuilder();
                if (value.getID() == null || value.getID().isEmpty()) {
                    ack.setID(url);
                } else {
                    ack.setID(value.getID());
                }

                // do not add new stuff if we are in the process of closing
                if (isClosing()) {
                    sso.onNext(ack.setStatus(Status.FAIL).build());
                    return;
                }

                unacked.incrementAndGet();

                writeExecutorService.execute(
                        () -> {
                            final Status status = putURLItem(value);
                            LOG.debug("putURL -> {} got status {}", url, status);
                            final AckMessage ackedMessage = ack.setStatus(status).build();
                            sso.onNext(ackedMessage);
                            unacked.decrementAndGet();
                        });
            }

            @Override
            public void onError(Throwable t) {
                if (t instanceof StatusRuntimeException) {
                    // ignore messages about the client having cancelled
                    if (((StatusRuntimeException) t)
                            .getStatus()
                            .getCode()
                            .equals(io.grpc.Status.Code.CANCELLED)) {
                        return;
                    }
                }
                LOG.error("Error reported {}", t.getMessage());
            }

            @Override
            public void onCompleted() {
                // will this ever get called if the client is constantly streaming?
                // check that all the work for this stream has ended
                while (unacked.get() != 0) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                sso.onCompleted();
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
        writeExecutorService.shutdown();
        readExecutorService.shutdown();
        try {
            if (!writeExecutorService.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                writeExecutorService.shutdownNow();
            }
            if (!readExecutorService.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                readExecutorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            writeExecutorService.shutdownNow();
            readExecutorService.shutdownNow();
        }
    }

    public abstract void getURLStatus(
            crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest request,
            io.grpc.stub.StreamObserver<URLItem> responseObserver);

    public void listURLs(
            crawlercommons.urlfrontier.Urlfrontier.ListUrlParams request,
            io.grpc.stub.StreamObserver<crawlercommons.urlfrontier.Urlfrontier.URLItem>
                    responseObserver) {

        long maxURLs = request.getSize();
        long start = request.getStart();
        String key = request.getKey();

        final String normalisedCrawlID = CrawlID.normaliseCrawlID(request.getCrawlID());

        // 100 by default
        if (maxURLs == 0) {
            maxURLs = 100;
        }

        LOG.info(
                "Received request to list URLs [size {}; start {}; crawlId {}, key {}]",
                maxURLs,
                start,
                normalisedCrawlID,
                key);

        long totalCount = -1;
        long sentCount = 0;

        synchronized (getQueues()) {
            Iterator<Entry<QueueWithinCrawl, QueueInterface>> qiterator =
                    getQueues().entrySet().iterator();

            while (qiterator.hasNext() && sentCount < maxURLs) {
                Entry<QueueWithinCrawl, QueueInterface> e = qiterator.next();

                // check that it is within the right crawlID
                if (!e.getKey().getCrawlid().equals(normalisedCrawlID)) {
                    continue;
                }

                // check that it is within the right key/queue
                if (key != null && !key.isEmpty() && !e.getKey().getQueue().equals(key)) {
                    continue;
                }

                Iterator<URLItem> urliter = urlIterator(e);

                while (urliter.hasNext()) {
                    totalCount++;
                    if (totalCount < start) {
                        urliter.next();
                    } else if (sentCount < maxURLs) {
                        responseObserver.onNext(urliter.next());
                        sentCount++;
                    } else {
                        break;
                    }
                }
            }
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
