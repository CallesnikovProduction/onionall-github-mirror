// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.rocksdb.*;

/**
 * Owns one database and its native handles, including failed initialization cleanup.
 * Column-family order and names are the existing on-disk contract. Consumers borrow named handles.
 * The service owns this object; it is not a second storage or consistency boundary.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
final class FrontierStorage implements AutoCloseable {
    RocksDB db;
    ColumnFamilyHandle urls, scheduled, metadata, ledger;
    Statistics statistics;
    private BloomFilter filter;
    private final List<ColumnFamilyHandle> handles = new ArrayList<>();
    private boolean closed;

    static FrontierStorage open(Map<String, String> config) {
        FrontierStorage storage = new FrontierStorage();
        try {
            storage.initialize(config);
            return storage;
        } catch (RuntimeException | Error failure) {
            try {
                storage.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        } catch (RocksDBException failure) {
            try {
                storage.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw new IllegalStateException("Cannot initialize Frontier storage", failure);
        }
    }

    private void initialize(Map<String, String> config) throws RocksDBException {
        if (config.containsKey("rocksdb.purge"))
            throw new IllegalArgumentException("Purge is disabled on the durable admission candidate");
        String path = config.getOrDefault("rocksdb.path", "./rocksdb");
        if (Files.exists(Path.of(path, "CURRENT"))) {
            try (Options options = new Options()) {
                boolean admission = RocksDB.listColumnFamilies(options, path)
                                        .stream()
                                        .anyMatch(name -> Arrays.equals(name, bytes("onionallAdmissionV1")));
                if (!admission && !"copy-only".equals(config.get("admission.migrate")))
                    throw new IllegalArgumentException(
                        "Admission schema migration requires explicit copy-only opt-in on a fresh isolated "
                        + "copy; stock2.4 rollback is incompatible");
            }
        }
        if (config.containsKey("rocksdb.stats")) {
            statistics = new Statistics();
            statistics.setStatsLevel(StatsLevel.ALL);
        }
        try (ColumnFamilyOptions cf = new ColumnFamilyOptions(); DBOptions options = new DBOptions()) {
            cf.optimizeUniversalStyleCompaction();
            if (config.containsKey("rocksdb.max_bytes_for_level_base"))
                cf.setMaxBytesForLevelBase(Long.parseLong(config.get("rocksdb.max_bytes_for_level_base")));
            if (config.containsKey("rocksdb.bloom.filters")) {
                filter = new BloomFilter(10, false);
                cf.setTableFormatConfig(new BlockBasedTableConfig().setFilterPolicy(filter));
            }
            options.setCreateIfMissing(true).setCreateMissingColumnFamilies(true);
            if (config.containsKey("rocksdb.max_background_jobs"))
                options.setMaxBackgroundJobs(Integer.parseInt(config.get("rocksdb.max_background_jobs")));
            if (config.containsKey("rocksdb.max_subcompactions"))
                options.setMaxSubcompactions(Integer.parseInt(config.get("rocksdb.max_subcompactions")));
            if (statistics != null)
                options.setStatistics(statistics);
            db = RocksDB.open(options, path,
                Arrays.asList(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cf),
                    new ColumnFamilyDescriptor(bytes("queues"), cf),
                    new ColumnFamilyDescriptor(bytes("queueInfos"), cf),
                    new ColumnFamilyDescriptor(bytes("onionallAdmissionV1"), cf)),
                handles);
            urls = handles.get(0);
            scheduled = handles.get(1);
            metadata = handles.get(2);
            ledger = handles.get(3);
        }
    }

    private static byte[] bytes(String name) {
        return name.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed)
            return;
        IOException failure = null;
        if (db != null && db.isOwningHandle())
            try {
                db.syncWal();
            } catch (RocksDBException | RuntimeException e) {
                failure = new IOException("Cannot sync Frontier WAL", e);
            }
        for (ColumnFamilyHandle handle : handles) try {
                if (handle.isOwningHandle())
                    handle.close();
            } catch (RuntimeException e) {
                failure = accumulate(failure, e);
            }
        if (db != null && db.isOwningHandle())
            try {
                db.closeE();
            } catch (RocksDBException | RuntimeException e) {
                failure = accumulate(failure, e);
            }
        if (statistics != null && statistics.isOwningHandle())
            try {
                statistics.close();
            } catch (RuntimeException e) {
                failure = accumulate(failure, e);
            }
        if (filter != null && filter.isOwningHandle())
            try {
                filter.close();
            } catch (RuntimeException e) {
                failure = accumulate(failure, e);
            }
        closed = (db == null || !db.isOwningHandle())
            && handles.stream().noneMatch(ColumnFamilyHandle::isOwningHandle)
            && (statistics == null || !statistics.isOwningHandle())
            && (filter == null || !filter.isOwningHandle());
        if (!closed && failure == null)
            failure = new IOException("Frontier native resources remain owned");
        if (failure != null)
            throw failure;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    private static IOException accumulate(IOException failure, Exception next) {
        if (failure == null)
            return new IOException("Cannot release Frontier native resource", next);
        failure.addSuppressed(next);
        return failure;
    }
}
