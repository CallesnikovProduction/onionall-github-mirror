// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service;

import crawlercommons.urlfrontier.service.rocksdb.RocksDBService;
import io.grpc.Server;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import picocli.CommandLine;

/**
 * Verifies startup ownership and serialization with stop on disposable native stores.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ServerStartupConformance {
    private static final String TOKEN = "server-startup-test-capability-0000000000";
    private static final CountDownLatch ENTERED = new CountDownLatch(1);
    private static final CountDownLatch RELEASE = new CountDownLatch(1);
    private static void check(boolean ok, String message) {
        if (!ok)
            throw new AssertionError(message);
    }
    public static final class Gated extends RocksDBService {
        public Gated(Map<String, String> config, String host, int port) {
            super(gate(config), host, port);
        }
        private static Map<String, String> gate(Map<String, String> config) {
            ENTERED.countDown();
            try {
                check(RELEASE.await(10, TimeUnit.SECONDS), "constructor gate deadline");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError(error);
            }
            return config;
        }
    }
    private static URLFrontierServer command(Path path, String... extra) {
        URLFrontierServer owner = new URLFrontierServer();
        java.util.List<String> arguments =
            new java.util.ArrayList<>(java.util.List.of("--port", "0", "rocksdb.path=" + path));
        arguments.addAll(java.util.List.of(extra));
        new CommandLine(owner).parseArgs(arguments.toArray(new String[0]));
        return owner;
    }
    private static Server server(URLFrontierServer owner) throws Exception {
        Field field = URLFrontierServer.class.getDeclaredField("server");
        field.setAccessible(true);
        synchronized (owner) {
            return (Server) field.get(owner);
        }
    }
    private static Thread start(URLFrontierServer owner, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try {
                owner.start();
            } catch (Throwable error) {
                failure.set(error);
            }
        }, "server-startup-test");
        thread.start();
        return thread;
    }
    private static Server awaitServer(URLFrontierServer owner, AtomicReference<Throwable> failure)
        throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (failure.get() != null)
                throw new AssertionError("startup failed", failure.get());
            Server active = server(owner);
            if (active != null)
                try {
                    if (active.getPort() > 0)
                        return active;
                } catch (IllegalStateException notStarted) { /* Native bind is not published yet. */
                }
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("server startup deadline");
    }
    private static void repeatedStart(Path root) throws Exception {
        URLFrontierServer owner = command(root.resolve("repeated"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread original = start(owner, failure);
        try {
            Server active = awaitServer(owner, failure);
            try {
                owner.start();
                throw new AssertionError("concurrent start accepted");
            } catch (IllegalStateException expected) {
                check(expected.getMessage().contains("owned"), "wrong rejection");
            }
            check(!active.isShutdown() && original.isAlive(), "rejected start stopped the active owner");
        } finally {
            owner.stop();
            original.join(5000);
        }
        check(!original.isAlive() && failure.get() == null, "original start did not finish cleanly");
        // A fully released lifecycle remains reusable; rejecting concurrent starts is not a permanent poison.
        AtomicReference<Throwable> retryFailure = new AtomicReference<>();
        Thread retry = start(owner, retryFailure);
        try {
            awaitServer(owner, retryFailure);
        } finally {
            owner.stop();
            retry.join(5000);
        }
        check(!retry.isAlive() && retryFailure.get() == null, "released owner could not restart");
    }
    private static void stopDuringStartup(Path root) throws Exception {
        URLFrontierServer owner =
            command(root.resolve("startup-stop"), "implementation=" + Gated.class.getName());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread initializing = start(owner, failure);
        CountDownLatch stopping = new CountDownLatch(1);
        FutureTask<Void> stop = new FutureTask<>(() -> {
            stopping.countDown();
            owner.stop();
            return null;
        });
        Thread stopper = new Thread(stop, "server-stop-test");
        boolean returnedBeforePublication = false;
        try {
            check(ENTERED.await(5, TimeUnit.SECONDS), "constructor did not enter");
            stopper.start();
            check(stopping.await(5, TimeUnit.SECONDS), "stop did not enter");
            try {
                stop.get(100, TimeUnit.MILLISECONDS);
                returnedBeforePublication = true;
            } catch (TimeoutException
                    expected) { /* Initialization retains ownership until resources are published. */
            }
            RELEASE.countDown();
            stop.get(5, TimeUnit.SECONDS);
            initializing.join(5000);
            check(!returnedBeforePublication, "stop returned while resources could still be created");
            check(!initializing.isAlive() && failure.get() == null, "startup/stop did not finish cleanly");
            check(server(owner) == null, "server resurrected after stop completed");
        } finally {
            RELEASE.countDown();
            owner.stop();
            initializing.join(5000);
            stopper.join(5000);
        }
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectories(root);
        if (args.length > 1) {
            repeatedStart(root);
            stopDuringStartup(root);
            System.out.println(
                "SERVER_STARTUP_PASS single-owner restart startup-stop-serialization safe-publication");
            return;
        }
        ProcessBuilder process =
            new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                ServerStartupConformance.class.getName(), root.toString(), "child")
                .inheritIO();
        process.environment().put("ONIONALL_ADMISSION_TOKEN", TOKEN);
        Process child = process.start();
        check(child.waitFor(30, TimeUnit.SECONDS) && child.exitValue() == 0, "startup child failed");
    }
}
