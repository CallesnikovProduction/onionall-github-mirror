// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

import crawlercommons.urlfrontier.service.rocksdb.RocksDBService;
import io.grpc.Server;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.rocksdb.RocksDB;

/**
 * <b>Checks normal shutdown order at the actual URLFrontierServer boundary.</b>
 *
 * <p>A socket-free drain double controls transport termination. The owned backend
 * is real disposable RocksDB. No RPC endpoint, external source or worker starts.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class FrontierGracefulStopConformance {
    /**
     * <b>Checks graceful drain, bounded escalation and conservative retry.</b>
     *
     * @param args existing temporary parent path
     * @throws Exception if a lifecycle assertion or backend reopen fails
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of(args[0]), "frontier-graceful-");
        if (args.length > 1 && "workers".equals(args[1])) {
            checkPendingWorker(root.resolve("worker-timeout"), false);
            checkPendingWorker(root.resolve("interrupted-stop"), true);
            System.out.println("FRONTIER_WORKER_STOP_PASS bounded-timeout interrupts retained-handle retry-reopen");
            return;
        }
        check(root.resolve("graceful"), 1, 1, 0);
        check(root.resolve("forced"), 2, 2, 1);
        check(root.resolve("retry"), 3, 3, 1);
        System.out.println("FRONTIER_GRACEFUL_STOP_PASS bounded-transport-first conservative-retry real-RocksDB-reopen");
    }

    /**
     * Checks that a normal executor operation can delay releasing its owner even
     * after receiving an interrupt. The test never accesses a released handle.
     */
    private static void checkPendingWorker(Path db, boolean interruptCaller) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        try (WorkerBackend backend = new WorkerBackend(db)) {
            Future<?> operation = backend.holdWrite(entered, finish);
            try {
                require("test write became active", entered.await(4, TimeUnit.SECONDS));
                if (interruptCaller) Thread.currentThread().interrupt();
                try {
                    backend.close();
                    throw new AssertionError("close returned success while the owned write was still active");
                } catch (IOException expected) {
                    require("timeout is visible, not a success", expected.getMessage().contains("executor"));
                    require("native handle remains owned until the write exits", backend.ownsStorage());
                    require("caller interruption is not swallowed",
                        Thread.currentThread().isInterrupted() == interruptCaller);
                }
            } finally {
                if (interruptCaller) Thread.interrupted();
                finish.countDown();
                operation.get(4, TimeUnit.SECONDS);
            }
        }
        try (RocksDBService reopened = new RocksDBService(
                Map.of("rocksdb.path", db.toString()), "localhost", 0)) {
            require("DB can be reopened after pending write finished", reopened != null);
        }
    }

    /** Checks real backend ownership throughout one prescribed terminal sequence. */
    private static void check(Path db, int finishOn, int waits, int forces) throws Exception {
        DrainTransport transport = new DrainTransport(finishOn);
        URLFrontierServer server = new URLFrontierServer();
        try (OwnedBackend backend = new OwnedBackend(db, transport)) {
            inject(server, "server", transport);
            inject(server, "service", backend);
            server.stop();
            require("intake stopped", transport.shutdowns == 1);
            if (finishOn > 2) {
                require("backend stays open after both bounded waits failed", backend.closes == 0);
                require("a forced attempt followed a graceful timeout", transport.forces == 1);
                server.stop();
            }
            require("waited until confirmed transport termination", transport.waits == waits);
            require("force attempted only as needed", transport.forces == forces);
            require("closed backend exactly once after transport termination",
                transport.terminated && backend.closes == 1 && !backend.earlyClose);
            server.stop();
            require("completed stop is idempotent", backend.closes == 1);
            try (RocksDBService reopened = new RocksDBService(
                    Map.of("rocksdb.path", db.toString()), "localhost", 0)) {
                require("original DB can be reopened after stop", reopened != null);
            }
        }
    }

    /** Installs owned test doubles without changing production visibility. */
    private static void inject(URLFrontierServer owner, String field, Object value) throws Exception {
        var target = URLFrontierServer.class.getDeclaredField(field);
        target.setAccessible(true);
        target.set(owner, value);
    }

    /** Gives an observed lifecycle mismatch a finite, specific failure. */
    private static void require(String description, boolean met) {
        if (!met) {
            throw new AssertionError(description);
        }
    }

    /** Transport fixture with deterministic termination on a prescribed wait. */
    private static final class DrainTransport extends Server {
        private final int finishOn;
        private int shutdowns;
        private int forces;
        private int waits;
        private boolean terminated;

        private DrainTransport(int finishOn) { this.finishOn = finishOn; }

        @Override public Server start() { return this; }
        @Override public int getPort() { return 0; }
        @Override public boolean isShutdown() { return shutdowns > 0 || forces > 0; }
        @Override public boolean isTerminated() { return terminated; }
        @Override public Server shutdown() { shutdowns++; return this; }
        @Override public Server shutdownNow() { forces++; return this; }

        @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
            require("rejected an unbounded transport wait",
                unit.toNanos(timeout) > 0 && unit.toNanos(timeout) <= TimeUnit.SECONDS.toNanos(10));
            require("stopped intake before awaiting transport", isShutdown());
            terminated = ++waits >= finishOn;
            return terminated;
        }

        @Override public void awaitTermination() {
            throw new AssertionError("Normal stop used an unbounded transport wait");
        }
    }

    /** Owns actual RocksDB and records whether the server closes it prematurely. */
    private static final class OwnedBackend extends RocksDBService {
        private final DrainTransport transport;
        private int closes;
        private boolean earlyClose;

        private OwnedBackend(Path db, DrainTransport transport) {
            super(Map.of("rocksdb.path", db.toString()), "localhost", 0);
            this.transport = transport;
        }

        @Override public void close() throws IOException {
            if (closes++ == 0) {
                earlyClose = !transport.isTerminated();
                super.close();
            }
        }
    }

    /** Supplies a bounded, socket-free work barrier in the owned write executor. */
    private static final class WorkerBackend extends RocksDBService {
        private WorkerBackend(Path db) {
            super(Map.of("rocksdb.path", db.toString()), "localhost", 0);
        }

        private boolean ownsStorage() throws ReflectiveOperationException {
            var storage = RocksDBService.class.getDeclaredField("rocksDB");
            storage.setAccessible(true);
            return ((RocksDB) storage.get(this)).isOwningHandle();
        }

        private Future<?> holdWrite(CountDownLatch entered, CountDownLatch finish) {
            return writeExecutorService.submit(() -> {
                boolean interrupted = false;
                entered.countDown();
                try {
                    for (;;) {
                        try {
                            require("test write released by its owner", finish.await(4, TimeUnit.SECONDS));
                            return;
                        } catch (InterruptedException signal) {
                            interrupted = true;
                        }
                    }
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            });
        }
    }
}
