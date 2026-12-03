// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import crawlercommons.urlfrontier.Urlfrontier.URLInfo;
import crawlercommons.urlfrontier.service.QueueInterface;
import crawlercommons.urlfrontier.service.QueueWithinCrawl;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.rocksdb.*;

/**
 * Validates actual native rows independently of counters and injects native-close failure.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class StorageIntegrityConformance {
    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }
    private static final class Store implements AutoCloseable {
        final RocksDB db;
        final List<ColumnFamilyHandle> handles = new ArrayList<>();
        final UrlIndex index;
        final Map<QueueWithinCrawl, QueueInterface> queues = new LinkedHashMap<>();
        final QueueRecovery recovery;
        Store(Path path) throws Exception {
            RocksDB.loadLibrary();
            try (DBOptions options =
                     new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true);
                ColumnFamilyOptions cf = new ColumnFamilyOptions()) {
                db = RocksDB.open(options, path.toString(),
                    List.of(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cf),
                        new ColumnFamilyDescriptor("queues".getBytes(StandardCharsets.UTF_8), cf),
                        new ColumnFamilyDescriptor("queueInfos".getBytes(StandardCharsets.UTF_8), cf)),
                    handles);
            }
            index = new UrlIndex(db, handles.get(0), handles.get(1), handles.get(2));
            recovery = new QueueRecovery(db, handles.get(0), handles.get(1), handles.get(2), queues);
        }
        void put(QueueWithinCrawl queue, String url) throws Exception {
            byte[] scheduled = index.schedulingKey(queue, 42, url);
            db.put(handles.get(0), index.existenceKey(queue, url), scheduled);
            db.put(handles.get(1), scheduled,
                URLInfo.newBuilder()
                    .setKey(queue.getQueue())
                    .setCrawlID(queue.getCrawlid())
                    .setUrl(url)
                    .build()
                    .toByteArray());
        }
        public void close() {
            for (ColumnFamilyHandle handle : handles) handle.close();
            db.close();
        }
    }
    private static void payload(Path root) throws Exception {
        try (Store store = new Store(root.resolve("payload"))) {
            QueueWithinCrawl queue = QueueWithinCrawl.get("q_é", "c_1");
            String url = "http://example.org/a_b?x=%5F";
            store.put(queue, url);
            store.recovery.scan(true);
            store.db.put(store.handles.get(1), store.index.schedulingKey(queue, 42, url),
                URLInfo.newBuilder()
                    .setKey(queue.getQueue())
                    .setCrawlID(queue.getCrawlid())
                    .setUrl("http://example.org/wrong")
                    .build()
                    .toByteArray());
            try {
                store.index.read(queue, url);
                throw new AssertionError("URLInfo identity accepted");
            } catch (IllegalStateException expected) {
            }
            int before = store.queues.get(queue).countActive();
            try {
                store.recovery.scan(true);
                throw new AssertionError("corrupt payload accepted by recovery");
            } catch (IllegalStateException expected) {
            }
            check(store.queues.size() == 1 && store.queues.get(queue).countActive() == before,
                "failed recovery published partial counters");
        }
    }
    private static void recovery(Path root) throws Exception {
        try (Store store = new Store(root.resolve("recovery"))) {
            QueueWithinCrawl queue = QueueWithinCrawl.get("q", "c");
            store.put(queue, "http://example.org/a");
            store.recovery.scan(true);
            store.recovery.scan(true);
            check(store.queues.get(queue).countActive() == 1, "repeated scan accumulated counts");
            store.db.put(store.handles.get(2), queue.toString().getBytes(StandardCharsets.UTF_8),
                ByteBuffer.allocate(8).putInt(99).putInt(99).array());
            store.queues.clear();
            store.recovery.recover();
            check(store.queues.get(queue).countActive() == 1
                    && store.queues.get(queue).getCountCompleted() == 0,
                "cached checkpoint treated as authority");
        }
    }
    private static void keysAndDelete(Path root) throws Exception {
        try (Store store = new Store(root.resolve("keys"))) {
            QueueWithinCrawl q = QueueWithinCrawl.get("q_é", "c_1");
            String url = "http://example.org/a_b?encoded=%5F";
            for (long epoch : new long[] {-1, 0, 42, 10000000000L, Long.MAX_VALUE}) {
                byte[] key = store.index.schedulingKey(q, epoch, url);
                check(UrlIndex.scheduledEpoch(q, key) == epoch && UrlIndex.scheduledUrl(q, key).equals(url),
                    "legacy key roundtrip");
            }
            try {
                store.index.existenceKey(QueueWithinCrawl.get("literal%5F", "c"), url);
                throw new AssertionError("ambiguous queue encoding accepted");
            } catch (IllegalArgumentException expected) {
            }
            try {
                UrlIndex.scheduledEpoch(q, (q + "_42_" + url).getBytes(StandardCharsets.UTF_8));
                throw new AssertionError("noncanonical date accepted");
            } catch (IllegalStateException expected) {
            }
            QueueWithinCrawl one = QueueWithinCrawl.get("q1", "c"),
                             adjacent = QueueWithinCrawl.get("q10", "c"),
                             other = QueueWithinCrawl.get("q1", "c0");
            store.put(one, url);
            store.put(adjacent, url);
            store.put(other, url);
            store.index.delete(one, null, null);
            store.recovery.scan(true);
            check(!store.queues.containsKey(one) && store.queues.containsKey(adjacent)
                    && store.queues.containsKey(other),
                "queue prefix delete crossed boundary");
            store.index.delete(null, "c", null);
            store.recovery.scan(true);
            check(store.queues.size() == 1 && store.queues.containsKey(other),
                "crawl prefix delete crossed boundary");
        }
    }
    private static final class Fault extends RocksDB {
        boolean closeCalled;
        Fault() {
            super(0);
        }
        public void syncWal() {
            throw new IllegalStateException("injected unchecked WAL failure");
        }
        public void closeE() {
            closeCalled = true;
            disOwnNativeHandle();
        }
    }
    private static void closeFailure() throws Exception {
        RocksDB.loadLibrary();
        Fault db = new Fault();
        FrontierStorage storage = new FrontierStorage();
        storage.db = db;
        try {
            storage.close();
            throw new AssertionError("WAL failure hidden");
        } catch (IOException expected) {
            check(db.closeCalled && !db.isOwningHandle() && storage.isClosed(),
                "WAL error skipped native cleanup");
            check(expected.getCause() instanceof IllegalStateException, "primary failure lost");
        } finally {
            db.closeE();
        }
        storage.close();
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of(args[0]), "storage-integrity-");
        if (args.length > 1 && args[1].equals("payload"))
            payload(root);
        else {
            payload(root);
            recovery(root);
            keysAndDelete(root);
            closeFailure();
        }
        System.out.println(
            "STORAGE_INTEGRITY_PASS payload pointer keys atomic-recovery checkpoint prefix-delete cleanup");
    }
}
