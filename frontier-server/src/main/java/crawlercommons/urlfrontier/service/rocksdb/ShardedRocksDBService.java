// SPDX-FileCopyrightText: 2020 Crawler-commons
// SPDX-License-Identifier: Apache-2.0

package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.Urlfrontier.AckMessage.Status;
import crawlercommons.urlfrontier.Urlfrontier.ListUrlParams;
import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.Urlfrontier.URLItem;
import crawlercommons.urlfrontier.Urlfrontier.URLStatusRequest;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import crawlercommons.urlfrontier.service.SynchronizedStreamObserver;
import crawlercommons.urlfrontier.service.cluster.DistributedFrontierService;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

/**
 * Started with a pre-set and definitive list of nodes, forwards incoming data to each node based on
 * a hash of the queue
 */
public class ShardedRocksDBService extends DistributedFrontierService {

    private final RocksDBService instance;

    public ShardedRocksDBService(
            final Map<String, String> configuration,
            String host,
            int port
    ) {
        super(validatedConfiguration(configuration, host, port), host, port);
        RocksDBService opened = null;
        try {
            final List<String> nodes = new ArrayList<>();
            for (String node : configuration.get("nodes").split(",", -1)) nodes.add(node.trim());
            opened = new RocksDBService(configuration, host, port);
            instance = opened;
            clusterMode = nodes.size() > 1;
            setNodes(nodes);
        } catch (RuntimeException | Error failure) {
            // No work is published during construction, so these are exclusively owned resources.
            try { super.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            if (opened != null) try { opened.close(); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static Map<String, String> validatedConfiguration(Map<String, String> configuration,
            String host, int port) {
        String nodes = configuration.get("nodes");
        if (nodes == null || nodes.isBlank())
            throw new IllegalArgumentException("ShardedRocksDBService requires configuration 'nodes'");
        boolean local = false;
        java.util.Set<String> unique = new java.util.HashSet<>();
        for (String node : nodes.split(",", -1)) {
            if (node.trim().isEmpty()) throw new IllegalArgumentException("Empty sharded node address");
            if (!unique.add(node.trim())) throw new IllegalArgumentException("Duplicate sharded node address");
            local |= node.trim().equals(host + ":" + port);
        }
        if (!local) throw new IllegalArgumentException("Local sharded node address is missing");
        return configuration;
    }

    @Override
    protected int deleteLocalQueue(QueueWithinCrawl qc) {
        return instance.deleteLocalQueue(qc);
    }

    @Override
    protected long deleteLocalCrawl(String crawlID) {
        return instance.deleteLocalCrawl(crawlID);
    }

    @Override
    protected int sendURLsForQueue(
            QueueInterface queue,
            QueueWithinCrawl key,
            int maxURLsPerQueue,
            int secsUntilRequestable,
            long now,
            SynchronizedStreamObserver<URLInfo> responseObserver) {
        return instance.sendURLsForQueue(
                queue, key, maxURLsPerQueue, secsUntilRequestable, now, responseObserver);
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        try { super.close(); } catch (IOException stopping) { failure = stopping; }
        // A failed shutdown must not close native storage underneath a live local worker.
        if (!readExecutorService.isTerminated() || !writeExecutorService.isTerminated()) {
            if (failure != null) throw failure;
            throw new IOException("Sharded Frontier workers have not terminated");
        }
        try { instance.close(); } catch (IOException closing) {
            if (failure == null) failure = closing; else failure.addSuppressed(closing);
        }
        if (failure != null) throw failure;
    }

    @Override
    protected Status putURLItem(URLItem item) {
        return instance.putURLItem(item);
    }

    @Override
    public Map<QueueWithinCrawl, QueueInterface> getQueues() {
        return instance.getQueues();
    }

    @Override
    // TODO Implementation of getURLStatus for ShardedRocksDB
    public void getURLStatus(URLStatusRequest request, StreamObserver<URLItem> responseObserver) {
        responseObserver.onError(io.grpc.Status.UNIMPLEMENTED.asException());
    }

    @Override
    // TODO Implementation of listURLs for ShardedRocksDB
    public void listURLs(ListUrlParams request, StreamObserver<URLItem> responseObserver) {
        responseObserver.onError(io.grpc.Status.UNIMPLEMENTED.asException());
    }

    @Override
    // TODO Implementation of urlIterator for ShardedRocksDB
    protected Iterator<URLItem> urlIterator(
            Entry<QueueWithinCrawl, QueueInterface> qentry, long start, long max) {
        throw new UnsupportedOperationException(
                "Feature not implemented for ShardedRocksDB backend");
    }
}
