// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.memory;

import com.google.protobuf.InvalidProtocolBufferException;
import crawlercommons.urlfrontier.CrawlID;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage;
import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.GetParams;
import crawlercommons.urlfrontier.Urlfrontier.KnownURLItem;
import crawlercommons.urlfrontier.Urlfrontier.ListUrlParams;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.AbstractFrontierService;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import io.grpc.stub.StreamObserver;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.PriorityQueue;
import java.util.function.BiConsumer;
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
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(MemoryFrontierService.class);

    public MemoryFrontierService(final Map<String, String> configuration, String host, int port) {
        super(configuration, host, port);
    }

    // no explicit config
    public MemoryFrontierService(String host, int port) {
        this(new HashMap<String, String>(), host, port);
    }

    /** Rejects invalid scheduling bounds before the shared RPC path can reserve URLs. */
    @Override
    public void getURLs(GetParams request, StreamObserver<URLInfo> observer) {
        if (request.getMaxQueues() < 0 || request.getMaxUrlsPerQueue() < 0
            || request.getDelayRequestable() < 0) {
            observer.onError(io.grpc.Status.INVALID_ARGUMENT.withDescription("Negative scheduling bounds")
                    .asRuntimeException());
            return;
        }
        super.getURLs(request, observer);
    }

    @Override
    protected int sendURLsForQueue(QueueInterface queue, QueueWithinCrawl prefixed_key, int maxURLsPerQueue,
        int secsUntilRequestable, long now, SynchronizedStreamObserver<URLInfo> responseObserver) {
        if (isClosing())
            return 0;
        if (secsUntilRequestable <= 0)
            throw new IllegalArgumentException("Lease duration must be positive");
        URLQueue memoryQueue = (URLQueue) queue;
        List<InternalURL> selected;
        List<URLInfo> payloads = new ArrayList<>();
        List<Object> owners = new ArrayList<>();
        synchronized (memoryQueue) {
            int available = memoryQueue.capacity(now, maxURLsPerQueue);
            if (available == 0)
                return 0;
            var candidates = new PriorityQueue<InternalURL>(Comparator.reverseOrder());
            for (InternalURL item : memoryQueue) {
                if (item.nextFetchDate > now || item.leaseExpiresAt() > now)
                    continue;
                if (candidates.size() < available)
                    candidates.add(item);
                else if (item.compareTo(candidates.peek()) < 0) {
                    candidates.poll();
                    candidates.add(item);
                }
            }
            selected = new ArrayList<>(candidates);
            selected.sort(Comparator.naturalOrder());
            try {
                for (InternalURL item : selected) payloads.add(item.toURLInfo(prefixed_key));
            } catch (InvalidProtocolBufferException invalid) {
                throw new IllegalStateException("Invalid stored URL metadata", invalid);
            }
            if (selected.isEmpty() || !responseObserver.tryTakingToken())
                return 0;
            for (InternalURL item : selected)
                owners.add(item.reserve(Math.addExact(now, secsUntilRequestable)));
        }
        for (int index = 0; index < selected.size(); index++) {
            try {
                responseObserver.onNext(payloads.get(index));
            } catch (RuntimeException | Error failed) {
                // The attempted delivery is ambiguous; retain its lease, release only unattempted rows.
                synchronized (memoryQueue) {
                    for (int pending = index + 1; pending < selected.size(); pending++) {
                        InternalURL item = selected.get(pending);
                        item.release(owners.get(pending));
                    }
                }
                throw failed;
            }
        }
        return selected.size();
    }

    @Override
    protected AckMessage.Status putURLItem(URLItem value) {
        if (isClosing())
            return Status.FAIL;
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
            if (isClosing())
                return Status.FAIL;
            URLQueue queue = (URLQueue) getQueues().get(qk);
            if (queue == null)
                queue = new URLQueue();

            synchronized (queue) {
                if (discovered && queue.contains(iu)) {
                    putURLs_alreadyknown_count.inc();
                    return Status.SKIPPED;
                }

                // add the new item
                // unless it is an update and it's nextFetchDate is 0 == NEVER
                if (!discovered && iu.nextFetchDate == 0) {
                    putURLs_completed_count.inc();
                    queue.addToCompleted(iu.url);
                } else {
                    queue.reschedule(iu);
                }
                getQueues().putIfAbsent(qk, queue);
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
        List<Entry<String, InternalURL>> rows;
        QueueWithinCrawl identity =
            new QueueWithinCrawl(qentry.getKey().getQueue(), qentry.getKey().getCrawlid());
        synchronized (queue) {
            long total = (long) queue.size() + queue.getCountCompleted();
            long from = Math.min(Math.max(0, start), total);
            long count = Math.min(Math.max(0, maxURLs), total - from);
            if (count == 0)
                return Collections.emptyIterator();
            int keep = Math.toIntExact(from + count);
            Comparator<Map.Entry<String, InternalURL>> order = Map.Entry.comparingByKey();
            var selected = new PriorityQueue<Map.Entry<String, InternalURL>>(order.reversed());
            BiConsumer<String, InternalURL> offer = (url, item) -> {
                if (selected.size() == keep && url.compareTo(selected.peek().getKey()) >= 0)
                    return;
                if (selected.size() == keep)
                    selected.poll();
                selected.add(new SimpleImmutableEntry<>(url, item));
            };
            queue.visitCompleted(url -> offer.accept(url, null));
            for (InternalURL item : queue) offer.accept(item.url, item);
            var sorted = new ArrayList<>(selected);
            sorted.sort(order);
            rows = new ArrayList<>(sorted.subList((int) from, sorted.size()));
        }
        Iterator<Entry<String, InternalURL>> cursor = rows.iterator();
        return new Iterator<>() {
            public boolean hasNext() {
                return cursor.hasNext();
            }
            public URLItem next() {
                Entry<String, InternalURL> row = cursor.next();
                InternalURL item = row.getValue();
                try {
                    URLInfo info = item == null ? URLInfo.newBuilder()
                                                      .setUrl(row.getKey())
                                                      .setKey(identity.getQueue())
                                                      .setCrawlID(identity.getCrawlid())
                                                      .build()
                                                : item.toURLInfo(identity);
                    return buildURLItem(URLItem.newBuilder(), KnownURLItem.newBuilder(), info,
                        item == null ? 0 : item.nextFetchDate);
                } catch (InvalidProtocolBufferException invalid) {
                    throw new IllegalStateException("Invalid stored URL metadata", invalid);
                }
            }
        };
    }

    @Override
    public void listURLs(ListUrlParams request, StreamObserver<URLItem> output) {
        List<URLItem> page = new ArrayList<>();
        List<Iterator<URLItem>> cursors = new ArrayList<>();
        long skip = Math.max(0, request.getStart()),
             remaining = request.getSize() == 0 ? 100 : Math.max(0, request.getSize());
        try {
            synchronized (getQueues()) {
                var entries = new ArrayList<>(getQueues().entrySet());
                entries.sort(Map.Entry.comparingByKey());
                for (var entry : entries) {
                    if (remaining == 0)
                        break;
                    if (!entry.getKey().getCrawlid().equals(CrawlID.normaliseCrawlID(request.getCrawlID()))
                        || (!request.getKey().isEmpty()
                            && !entry.getKey().getQueue().equals(request.getKey())))
                        continue;
                    URLQueue queue = (URLQueue) entry.getValue();
                    synchronized (queue) {
                        long size = (long) queue.size() + queue.getCountCompleted();
                        if (skip >= size) {
                            skip -= size;
                            continue;
                        }
                        long count = Math.min(remaining, size - skip);
                        cursors.add(urlIterator(entry, skip, count));
                        skip = 0;
                        remaining -= count;
                    }
                }
            }
            for (Iterator<URLItem> cursor : cursors) cursor.forEachRemaining(page::add);
        } catch (RuntimeException invalid) {
            output.onError(
                io.grpc.Status.INTERNAL.withDescription("Memory listing unavailable").asRuntimeException());
            return;
        }
        for (URLItem item : page) output.onNext(item);
        output.onCompleted();
    }
}
