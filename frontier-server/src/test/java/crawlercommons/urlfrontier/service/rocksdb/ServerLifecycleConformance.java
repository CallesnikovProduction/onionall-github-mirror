// SPDX-License-Identifier: Apache-2.0
package crawlercommons.urlfrontier.service.rocksdb;

import com.google.gson.JsonObject;
import com.google.protobuf.*;
import crawlercommons.urlfrontier.service.URLFrontierServer;
import io.grpc.*;
import io.grpc.stub.*;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine;

/** Checks CLI preflight, failed initialization cleanup and RPC drain before storage close.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class ServerLifecycleConformance {
    private static final String TOKEN = "server-lifecycle-capability-0000000000000";
    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
    private static void field(URLFrontierServer owner, String name, Object value) throws Exception {
        Field f = URLFrontierServer.class.getDeclaredField(name); f.setAccessible(true); f.set(owner, value);
    }
    private static URLFrontierServer command(String... args) {
        URLFrontierServer owner = new URLFrontierServer(); new CommandLine(owner).parseArgs(args); return owner;
    }
    private static final class Probe extends RocksDBService {
        Probe(Path path) { super(Map.of("rocksdb.path", path.toString()), "localhost", 0); }
        boolean stopping() { return isClosing(); }
    }
    public static final class NoMap extends RocksDBService {
        public NoMap(String host, int port) {
            super(Map.of("rocksdb.path", System.getProperty("server.test.no-map")), host, port);
            throw new AssertionError("Configuration was silently dropped");
        }
    }
    private static void configValues() throws Exception {
        java.lang.reflect.Method add = URLFrontierServer.class.getDeclaredMethod("addToConfig", Map.class, String.class);
        add.setAccessible(true);
        Map<String, String> values = new HashMap<>();
        for (String line : new String[]{null, "", "   ", " # comment", " key = first ", "key=last=value"}) add.invoke(null, values, line);
        check(values.equals(Map.of("key", "last=value")), "Whitespace, comments or duplicate-key precedence changed");
    }
    private static final class InterruptedServer extends Server {
        boolean stopped, forced;
        public Server start() { return this; }
        public Server shutdown() { stopped = true; return this; }
        public Server shutdownNow() { forced = true; return this; }
        public boolean isShutdown() { return stopped; }
        public boolean isTerminated() { return forced; }
        public boolean awaitTermination(long time, TimeUnit unit) throws InterruptedException {
            if (Thread.interrupted()) throw new InterruptedException();
            return forced;
        }
        public void awaitTermination() throws InterruptedException { awaitTermination(1, TimeUnit.SECONDS); }
    }
    private static void interruptedStop(Path root) throws Exception {
        Probe service = new Probe(root.resolve("interrupted-stop"));
        InterruptedServer server = new InterruptedServer();
        URLFrontierServer owner = new URLFrontierServer(); field(owner, "server", server); field(owner, "service", service);
        try {
            Thread.currentThread().interrupt();
            owner.stop();
            check(server.forced && Thread.currentThread().isInterrupted(), "Interrupted stop lost cancellation or interrupt status");
            check(service.stopping(), "Interrupted stop failed to close drained storage");
        } finally { Thread.interrupted(); service.close(); }
    }
    private static void failedStartup(Path root) throws Exception {
        URLFrontierServer missing = command("--config", root.resolve("missing.conf").toString());
        try { missing.start(); throw new AssertionError("Missing configuration accepted"); }
        catch (java.io.IOException expected) {}
        for (String entry : List.of("no-equals", "=value", "key=")) {
            Path config = Files.createTempFile(root, "invalid-", ".conf"); Files.writeString(config, entry);
            try { command("--config", config.toString()).start(); throw new AssertionError("Malformed configuration accepted"); }
            catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains("1"), "Missing configuration line number");
            }
        }
        Path unused = root.resolve("no-map-must-not-open");
        System.setProperty("server.test.no-map", unused.toString());
        try {
            command("implementation=" + NoMap.class.getName(), "rocksdb.path=" + unused).start();
            throw new AssertionError("Operational configuration silently dropped");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains("Map constructor"), "Unexpected constructor failure");
            check(!Files.exists(unused), "Fallback constructor opened storage");
        }
        Path database = root.resolve("bind-failure");
        try (ServerSocket occupied = new ServerSocket(0)) {
            URLFrontierServer owner = command("--port", Integer.toString(occupied.getLocalPort()), "rocksdb.path=" + database);
            try { owner.start(); throw new AssertionError("Occupied port accepted"); }
            catch (java.io.IOException expected) {}
            owner.stop();
            try (Probe reopened = new Probe(database)) { check(!reopened.stopping(), "Failed-start database could not reopen"); }
        }
    }
    private static void drain(Path root) throws Exception {
        Probe service = new Probe(root.resolve("drain"));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ServerServiceDefinition blocking = ServerServiceDefinition.builder("onionall.frontier.admission.v1.Admission")
                .addMethod(AdmissionRpc.COMMAND, ServerCalls.asyncUnaryCall((request, observer) -> {
                    entered.countDown();
                    try {
                        check(release.await(10, TimeUnit.SECONDS), "Release deadline");
                        observer.onNext(BytesValue.getDefaultInstance()); observer.onCompleted();
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); observer.onError(e); }
                })).build();
        Server server = io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forAddress(new java.net.InetSocketAddress("127.0.0.1", 0))
                .addService(blocking).build().start();
        URLFrontierServer owner = new URLFrontierServer(); field(owner, "server", server); field(owner, "service", service);
        ManagedChannel channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> rpc = pool.submit(() -> ClientCalls.blockingUnaryCall(channel, AdmissionRpc.COMMAND,
                    CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), BytesValue.getDefaultInstance()));
            check(entered.await(5, TimeUnit.SECONDS), "RPC did not enter");
            Future<?> stop = pool.submit(owner::stop);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!server.isShutdown() && System.nanoTime() < deadline) Thread.yield();
            check(server.isShutdown(), "Server did not stop accepting RPCs");
            check(!service.stopping(), "Storage closed before active RPC drained");
            check(!stop.isDone(), "Stop returned before RPC drained");
            release.countDown(); rpc.get(5, TimeUnit.SECONDS); stop.get(5, TimeUnit.SECONDS);
            check(service.stopping(), "Storage was not closed after drain"); owner.stop();
        } finally {
            release.countDown(); channel.shutdownNow(); server.shutdownNow();
            pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS);
            channel.awaitTermination(5, TimeUnit.SECONDS); server.awaitTermination(5, TimeUnit.SECONDS); service.close();
        }
    }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]); Files.createDirectories(root);
        if (args.length == 2 && args[1].equals("startup-child")) { failedStartup(root); return; }
        URLFrontierServer help = new URLFrontierServer();
        check(new CommandLine(help).parseArgs("-h").isUsageHelpRequested(), "-h is not standard help");
        check(new CommandLine(new URLFrontierServer()).parseArgs("--help").isUsageHelpRequested(), "--help unavailable");
        command("-H", "localhost"); command("--hostname", "localhost");
        ProcessBuilder child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                ServerLifecycleConformance.class.getName(), root.resolve("startup").toString(), "startup-child").inheritIO();
        child.environment().put("ONIONALL_ADMISSION_TOKEN", TOKEN);
        Process process = child.start();
        check(process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0, "Startup cleanup child failed");
        configValues();
        drain(root);
        interruptedStop(root);
        System.out.println("SERVER_LIFECYCLE_PASS CLI-help configuration-errors bind-failure-cleanup RPC-drain idempotent-stop interrupt-and-force");
    }
}
