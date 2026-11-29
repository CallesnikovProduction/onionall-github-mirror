package dev.onionall.brawler.tor;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Synthetic SOCKS5 origin: serves only local fixture bytes and never forwards.
 * Request counters and pinned literal hashes are independent of production storage.
 * Slow-response release is an explicit latch, not a timing-based fixture transition.
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public final class OwnedFileSocksFixture implements AutoCloseable {
    public static final String HOST = "aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion";
    public static final String FOREIGN = "aibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibejsqd.onion";
    public static final String PDF_SHA256 = "bdc9c2f4e213f9340eba7a2c44b5b94931c76583ac67a1ac9bb6d3468ebf09da";
    public static final String TEXT_SHA256 = "1fbfcf6bb1330441d2977fb9f2f74bc2ec2b41386dcba70af5bee08943552354";
    public static final String CSV_SHA256 = "f414814d0c8c42c528c06efca7a8b2bab1dd7ec6563b5ee5fda1fcf1ac30a4bb";
    public static final String JSON_SHA256 = "2138b64ee485e40724af90002c36840f3bbfd026094ddbea1479ad5738e33d30";
    private final ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "owned-file-socks-fixture"); thread.setDaemon(true); return thread;
    });
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> paths = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hosts = new ConcurrentHashMap<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final CountDownLatch slowStarted = new CountDownLatch(1), slowRelease = new CountDownLatch(1);
    private final List<Throwable> failures = new CopyOnWriteArrayList<>();
    private volatile boolean closed;

    public OwnedFileSocksFixture() throws IOException {
        executor.submit(() -> {
            while (!closed) {
                try {
                    Socket socket = server.accept(); sockets.add(socket); connections.incrementAndGet();
                    executor.submit(() -> serve(socket));
                } catch (IOException e) { if (!closed) failures.add(e); }
            }
        });
    }
    public int port() { return server.getLocalPort(); }
    public int connections() { return connections.get(); }
    public int requests(String path) { return paths.getOrDefault(path, new AtomicInteger()).get(); }
    public int hostRequests(String host) { return hosts.getOrDefault(host, new AtomicInteger()).get(); }
    public void awaitSlowStarted() throws InterruptedException {
        if (!slowStarted.await(5, TimeUnit.SECONDS)) throw new AssertionError("Slow fixture request did not reach body");
    }
    public void releaseSlow() { slowRelease.countDown(); }
    public static byte[] resource(String name) throws IOException {
        try (InputStream input = OwnedFileSocksFixture.class.getResourceAsStream("/research/files/" + name)) {
            if (input == null) throw new IOException("Missing owned fixture resource");
            return input.readAllBytes();
        }
    }
    private static byte[] exact(InputStream input, int length) throws IOException {
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new EOFException();
        return bytes;
    }
    private static String line(InputStream input) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (int count = 0; count < 8192; count++) {
            int value = input.read(); if (value < 0) throw new EOFException();
            if (value == '\n') return bytes.toString(StandardCharsets.US_ASCII).replaceFirst("\\r$", "");
            bytes.write(value);
        }
        throw new IOException("Fixture header limit");
    }
    private static void headers(OutputStream out, int status, String fields) throws IOException {
        out.write(("HTTP/1.1 " + status + " Fixture\r\nConnection: close\r\n" + fields + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
    private void serve(Socket socket) {
        try (socket) {
            socket.setSoTimeout(5000);
            var input = socket.getInputStream(); var output = socket.getOutputStream();
            byte[] greeting = exact(input, 2);
            if (greeting[0] != 5) throw new IOException("Expected SOCKS5 greeting");
            exact(input, greeting[1] & 255); output.write(new byte[]{5, 0}); output.flush();
            byte[] connect = exact(input, 4);
            if (connect[0] != 5 || connect[1] != 1 || connect[3] != 3) throw new IOException("Expected unresolved SOCKS domain");
            int length = input.read(); if (length < 1) throw new EOFException();
            String host = new String(exact(input, length), StandardCharsets.US_ASCII);
            exact(input, 2); hosts.computeIfAbsent(host, ignored -> new AtomicInteger()).incrementAndGet();
            output.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 80}); output.flush();
            String request = line(input);
            for (int count = 0; count < 100 && !line(input).isEmpty(); count++) {
                if (count == 99) throw new IOException("Fixture header count limit");
            }
            String path = request.split(" ")[1];
            paths.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
            if (!HOST.equals(host)) { headers(output, 403, "Content-Length: 0\r\n"); return; }
            if (path.equals("/redirect") || path.equals("/foreign")) {
                String target = path.equals("/redirect") ? "/pdf" : "http://" + FOREIGN + "/never";
                headers(output, 302, "Location: " + target + "\r\nContent-Length: 0\r\n"); return;
            }
            byte[] body = path.equals("/text") ? resource("owned-notes.txt") :
                path.equals("/csv") ? resource("owned-data.csv") :
                path.equals("/json") ? resource("owned-data.json") :
                path.equals("/wrong-mime") ? resource("misleading-pdf.txt") : resource("owned-document.pdf");
            String type = switch (path) {
                case "/text", "/late-binary" -> "text/plain; charset=utf-8";
                case "/csv" -> "text/csv; charset=utf-8";
                case "/json" -> "application/json";
                case "/header-mismatch" -> "text/html";
                default -> "application/pdf";
            };
            if (path.equals("/late-binary")) {
                body = new byte[601]; Arrays.fill(body, (byte) 'a'); body[600] = (byte) 0xff;
            }
            if (path.equals("/oversized")) body = new byte[1048577];
            String fields = "Content-Type: " + type + "\r\nContent-Disposition: attachment; filename=\"../../outside.exe\"\r\n";
            if (!path.equals("/unknown-length")) fields += "Content-Length: " + body.length + "\r\n";
            headers(output, 200, fields);
            if (path.equals("/slow")) {
                output.write(body, 0, 9); output.flush(); slowStarted.countDown();
                if (!slowRelease.await(10, TimeUnit.SECONDS)) throw new IOException("Slow fixture release deadline");
                output.write(body, 9, body.length - 9);
            } else output.write(body);
            output.flush();
        } catch (IOException expectedDisconnect) {
            // Cancellation and oversized-response rejection intentionally close sockets early.
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (Throwable failure) { failures.add(failure); }
        finally { sockets.remove(socket); }
    }
    @Override public void close() throws Exception {
        closed = true; slowRelease.countDown(); server.close();
        for (Socket socket : sockets) socket.close();
        executor.shutdownNow();
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) throw new AssertionError("Owned fixture did not stop");
        if (!failures.isEmpty()) throw new AssertionError("Owned fixture failed", failures.getFirst());
    }
}
