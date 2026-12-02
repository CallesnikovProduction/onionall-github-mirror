// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.AbstractFrontierService;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import io.grpc.stub.StreamObserver;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * A simple implementation of a URL Frontier service using in memory data structures. Useful for
 * testing the API.
 *
 * <p>Compound heap and lease operations synchronize on the queue. The registry is
 * acquired before a queue when both are needed; list iterators detach a snapshot.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class MemoryFrontierService extends AbstractFrontierService {

    private static final org.slf4j.Logger LOG =
            LoggerFactory.getLogger(MemoryFrontierService.class);

    public MemoryFrontierService(final Map<String, String> configuration, String host, int port) {
        super(configuration, host, port);
    }

    // no explicit config
    public MemoryFrontierService(String host, int port) {
        this(new HashMap<String, String>(), host, port);
    }

    /**
     * @return true if at least one URL has been sent for this queue, false otherwise
     */
    @Override
    protected int sendURLsForQueue(
            QueueInterface queue,
            QueueWithinCrawl prefixed_key,
            int maxURLsPerQueue,
            int secsUntilRequestable,
            long now,
            SynchronizedStreamObserver<URLInfo> responseObserver) {
        URLQueue memoryQueue = (URLQueue) queue;
        synchronized (memoryQueue) {
            int available = Math.max(0, maxURLsPerQueue - memoryQueue.getInProcess(now));
            int sent = 0;
            // A PriorityQueue iterator is heap order, not sorted order. Inspect every entry.
            for (InternalURL item : memoryQueue) {
                if (sent >= available) break;
                if (item.nextFetchDate > now || item.heldUntil > now) continue;
                try {
                    URLInfo info = item.toURLInfo(prefixed_key);
                    if (sent == 0 && !responseObserver.tryTakingToken()) return 0;
                    responseObserver.onNext(info);
                    item.heldUntil = now + secsUntilRequestable;
                    sent++;
                } catch (InvalidProtocolBufferException e) {
                    LOG.error("Caught unlikely error", e);
                }
            }
            return sent;
        }
    }

    @Override
    protected AckMessage.Status putURLItem(URLItem value) {

        InternalURL.Parsed parsed = InternalURL.from(value);

        String key = parsed.key;
        boolean discovered = parsed.discovered;
        InternalURL iu = parsed.url;

        putURLs_urls_count.inc();

        putURLs_discovered_count.labels(Boolean.toString(discovered)).inc();

        // has a queue key been defined? if not use the hostname
        if (key.equals("")) {
            LOG.debug("key missing for {}", iu.url);
            key = provideMissingKey(iu.url);
            if (key == null) {
                LOG.error("Malformed URL {}", iu.url);
                return Status.SKIPPED;
            }
        }

        // check that the key is not too long
        if (key.length() > 255) {
            LOG.error("Key too long: {}", key);
            return Status.SKIPPED;
        }

        QueueWithinCrawl qk = QueueWithinCrawl.get(key, iu.crawlID);

        // get the priority queue or create one
        synchronized (getQueues()) {
            URLQueue queue = (URLQueue) getQueues().get(qk);
            if (queue == null) {
                queue = new URLQueue(iu);
                if (!discovered && iu.nextFetchDate == 0) {
                    queue.clear();
                    queue.addToCompleted(iu.url);
                    putURLs_completed_count.inc();
                }
                getQueues().put(qk, queue);
                return Status.OK;
            }

            synchronized (queue) {
                // check whether the URL already exists
                if (queue.contains(iu)) {
                    if (discovered) {
                        putURLs_alreadyknown_count.inc();
                        // we already discovered it - so no need for it
                        return Status.SKIPPED;
                    } else {
                        // overwrite the existing version
                        queue.remove(iu);
                    }
                }

                // add the new item
                // unless it is an update and it's nextFetchDate is 0 == NEVER
                if (!discovered && iu.nextFetchDate == 0) {
                    putURLs_completed_count.inc();
                    queue.addToCompleted(iu.url);
                } else {
                    queue.add(iu);
                }
            }
        }
        return Status.OK;
    }

    @Override
    public void getURLStatus(URLStatusRequest request, StreamObserver<URLItem> responseObserver) {

        String crawlId = request.getCrawlID();
        String url = request.getUrl();
        String key = request.getKey();

        // has a queue key been defined? if not use the hostname
        if (key == null || key.equals("")) {
            LOG.debug("key missing for {}", url);
            key = provideMissingKey(url);
            if (key == null) {
                LOG.error("Malformed URL {}", url);
                responseObserver.onError(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException());
                return;
            }
        }

        LOG.info("getURLStatus crawlId={} key={} url={}", crawlId, key, url);

        QueueWithinCrawl qwc = QueueWithinCrawl.get(key, crawlId);
        URLQueue queue = (URLQueue) getQueues().get(qwc);
        if (queue == null) {
            LOG.error("Could not find queue for Crawl={}, queue={}", crawlId, key);
            responseObserver.onError(io.grpc.Status.NOT_FOUND.asRuntimeException());
            return;
        }

        URLItem result = null;
        try {
            synchronized (queue) {
                if (queue.isCompleted(url)) {
                    URLInfo info = URLInfo.newBuilder().setCrawlID(crawlId).setKey(key).setUrl(url).build();
                    result = buildURLItem(URLItem.newBuilder(), KnownURLItem.newBuilder(), info, 0);
                } else {
                    for (InternalURL item : queue) {
                        if (url.equals(item.url)) {
                            result = buildURLItem(URLItem.newBuilder(), KnownURLItem.newBuilder(),
                                    item.toURLInfo(qwc), item.nextFetchDate);
                            break;
                        }
                    }
                }
            }
        } catch (InvalidProtocolBufferException e) {
            responseObserver.onError(io.grpc.Status.fromThrowable(e).asRuntimeException());
            return;
        }
        if (result == null) {
            responseObserver.onError(io.grpc.Status.NOT_FOUND.asRuntimeException());
        } else {
            responseObserver.onNext(result);
            responseObserver.onCompleted();
        }
    }

    public Iterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long maxURLs) {
        URLQueue queue = (URLQueue) qentry.getValue();
        List<URLItem> snapshot = new ArrayList<>();
        synchronized (queue) {
            for (String url : queue.getCompleted()) {
                URLInfo info = URLInfo.newBuilder().setCrawlID(qentry.getKey().getCrawlid())
                        .setKey(qentry.getKey().getQueue()).setUrl(url).build();
                snapshot.add(buildURLItem(URLItem.newBuilder(), KnownURLItem.newBuilder(), info, 0));
            }
            for (InternalURL item : queue) {
                try {
                    snapshot.add(buildURLItem(URLItem.newBuilder(), KnownURLItem.newBuilder(),
                            item.toURLInfo(qentry.getKey()), item.nextFetchDate));
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalStateException("Invalid stored URL metadata", e);
                }
            }
        }
        int from = (int) Math.min(Math.max(0L, start), snapshot.size());
        int count = (int) Math.min(Math.max(0L, maxURLs), snapshot.size() - from);
        return snapshot.subList(from, from + count).iterator();
    }
}
