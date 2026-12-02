// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/** Verifies the alternate sharded wrapper owns initialization and shutdown, not Admission policy.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ShardedLifecycleConformance {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Service extends ShardedRocksDBService {
        Service(Map<String, String> config) { super(config, "localhost", 7071); }
        int readers() { return ((ThreadPoolExecutor) readExecutorService).getCorePoolSize(); }
        int writers() { return ((ThreadPoolExecutor) writeExecutorService).getCorePoolSize(); }
        void blockWriter(java.util.concurrent.CountDownLatch entered, java.util.concurrent.CountDownLatch release) {
            writeExecutorService.execute(() -> {
                entered.countDown();
                while (release.getCount() != 0) {
                    try { release.await(); } catch (InterruptedException ignored) {
                        // Deliberately emulate a native call that cannot immediately honor cancellation.
                    }
                }
            });
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = args.length == 0 ? Files.createTempDirectory("sharded-conformance-")
                : Files.createDirectories(Path.of(args[0]));
        for (String nodes : new String[] {"", "localhost:7071,", "other:7071", "localhost:7071,localhost:7071"}) {
            Path invalid = root.resolve("invalid-" + Integer.toUnsignedString(nodes.hashCode()));
            try {
                new Service(Map.of("rocksdb.path", invalid.toString(), "nodes", nodes));
                throw new AssertionError("Invalid nodes accepted");
            } catch (IllegalArgumentException expected) {}
            check(!Files.exists(invalid.resolve("CURRENT")), "invalid nodes opened native database");
        }
        Path missing = root.resolve("missing");
        try {
            new Service(Map.of("rocksdb.path", missing.toString()));
            throw new AssertionError("Missing nodes accepted");
        } catch (IllegalArgumentException expected) {}
        check(!Files.exists(missing.resolve("CURRENT")), "missing nodes opened native database");
        Path valid = root.resolve("valid");
        Map<String, String> config = Map.of("rocksdb.path", valid.toString(), "nodes", "localhost:7071",
                "read.thread.num", "1", "write.thread.num", "2");
        Service service = new Service(config);
        check(service.readers() == 1 && service.writers() == 2, "sharded wrapper discarded configuration");
        service.close(); service.close();
        try (RocksDBService reopened = new RocksDBService(config, "localhost", 7071)) {
            check(reopened.getQueues().isEmpty(), "unexpected local persisted queue");
        }
        Path busy = root.resolve("busy");
        Map<String, String> busyConfig = Map.of("rocksdb.path", busy.toString(), "nodes", "localhost:7071",
                "read.thread.num", "1", "write.thread.num", "1");
        Service waiting = new Service(busyConfig);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        waiting.blockWriter(entered, release);
        check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "worker never started");
        try {
            try {
                waiting.close();
                throw new AssertionError("Shutdown reported success with a live worker");
            } catch (java.io.IOException expected) {}
            try (RocksDBService unexpected = new RocksDBService(busyConfig, "localhost", 7071)) {
                throw new AssertionError("Failed worker shutdown released its database");
            } catch (IllegalStateException expected) {}
        } finally {
            release.countDown();
            waiting.close();
        }
        try (RocksDBService reopened = new RocksDBService(busyConfig, "localhost", 7071)) {
            check(reopened.getQueues().isEmpty(), "retry shutdown left state unavailable");
        }
        System.out.println("SHARDED_LIFECYCLE_CONFORMANCE_PASS validation configuration shutdown failure-retry reopen");
    }
}
