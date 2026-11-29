package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * Actual abrupt owner-process restart over a disposable archive and authenticated IPC.
 *
 * <p>The killed task is observed COMPLETED before force termination. This is an
 * offline committed-result recovery check, not a kill-during-RUNNING, power-loss,
 * PID-namespace or crawler/Frontier recovery claim. No foreign PID is signalled.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class OwnerProcessRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String URL =
        "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private record Owner(Process process, Instant born, int port) {}

    @Test(timeout = 50_000)
    public void abruptOwnedProcessDeathRetainsCommittedTaskAndIdempotencyWithoutChangingSource() throws Exception {
        Path work = temporary.newFolder().toPath();
        Path archive = work.resolve("archive");
        byte[] html = "<html><title>Process recovery fixture</title><body>Immutable pinned evidence Ω</body></html>"
            .getBytes(StandardCharsets.UTF_8);
        String page, snapshot, job;
        Path blob;
        try (var store = new ArchiveStore(archive)) {
            job = (String) store.createPlan(List.of(URL), 0, 1, "offline-process-recovery").get("plan_id");
            store.approvePlan(job);
            var saved = store.importHtml(job, URL, html, List.of());
            page = (String) saved.get("page_id");
            snapshot = (String) saved.get("snapshot_id");
            blob = Path.of((String) saved.get("storage_location"));
        }
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String capability = HexFormat.of().formatHex(random);
        Path token = work.resolve("owner-capability");
        if (Files.getFileAttributeView(work, PosixFileAttributeView.class) != null) {
            Files.createFile(token, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(token);
        }
        Files.writeString(token, capability, StandardCharsets.US_ASCII);

        Owner first = launch(work, archive, token, "first");
        String task;
        JsonNode result;
        try {
            JsonNode accepted = request(first, capability, "submit", Map.of("key", "abrupt-restart-key",
                "page_id", page, "snapshot_id", snapshot));
            task = accepted.required("task_id").asText();
            assertEquals("PINNED_ARCHIVE_DOCUMENT_ONLY", accepted.required("scope").asText());
            assertEquals("COMPLETED", request(first, capability, "wait", Map.of("task_id", task, "millis", 3000))
                .required("state").asText());
            result = request(first, capability, "result", Map.of("task_id", task)).required("result");
            assertEquals(snapshot, result.required("snapshot_id").asText());
            assertEquals("UNTRUSTED_SOURCE_DATA", result.required("content_trust").asText());
            assertFalse(request(first, capability, "status", Map.of("task_id", task))
                .required("crawl_completed_verified").asBoolean(true));
            killExact(first);
        } finally {
            if (first.process.isAlive()) killExact(first);
        }

        // A separate JVM owns H2 only after the first process has actually exited.
        Owner second = launch(work, archive, token, "second");
        try {
            assertNotEquals(first.process.pid(), second.process.pid());
            assertEquals("COMPLETED", request(second, capability, "status", Map.of("task_id", task))
                .required("state").asText());
            assertEquals(result, request(second, capability, "result", Map.of("task_id", task)).required("result"));
            assertEquals(task, request(second, capability, "submit", Map.of("key", "abrupt-restart-key",
                "page_id", page, "snapshot_id", snapshot)).required("task_id").asText());
            assertTrue(request(second, capability, "stop", Map.of()).required("stop_requested").asBoolean());
            assertTrue("Restarted owner did not stop", second.process.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, second.process.exitValue());
        } finally {
            if (second.process.isAlive()) killExact(second);
        }
        assertArrayEquals(html, Files.readAllBytes(blob));
        try (var store = new ArchiveStore(archive)) {
            var restored = store.page(page);
            assertEquals(snapshot, restored.get("snapshot_id"));
            assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(html)),
                restored.get("content_hash"));
            assertEquals(1L, store.job(job).get("snapshots"));
            assertEquals(1, ((List<?>) restored.get("history")).size());
        }
    }

    /** JVM argfile keeps native Windows classpaths bounded and preserves spaces. */
    private Owner launch(Path work, Path archive, Path token, String label) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String nativeDirectory = System.getProperty("onionall.content.directory");
        if (nativeDirectory == null) {
            String library = System.getProperty("onionall.content.library");
            assertNotNull("Native content path must be explicit in the test JVM", library);
            nativeDirectory = Path.of(library).toAbsolutePath().getParent().toString();
        }
        Path args = work.resolve(label + ".args");
        Files.writeString(args, "--enable-native-access=ALL-UNNAMED\n"
            + quote("-Donionall.content.directory=" + Path.of(nativeDirectory).toAbsolutePath()) + "\n-cp\n"
            + quote(classpath) + "\ndev.onionall.brawler.cli.Onionall\n", StandardCharsets.UTF_8);
        Path java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");
        Path stdout = work.resolve(label + ".stdout.jsonl");
        Path stderr = work.resolve(label + ".stderr.txt");
        Process process = new ProcessBuilder(java.toString(), "@" + args, "--json", "--archive-dir", archive.toString(),
            "owner", "--port", "0", "--token-file", token.toString(), "serve", "--lifetime-seconds", "90")
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        Instant born = process.info().startInstant().orElseThrow(() -> new AssertionError("Owned process birth unavailable"));
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < until) {
                assertTrue("Owner exited before readiness: " + Files.readString(stderr), process.isAlive());
                for (String line : Files.readAllLines(stdout, StandardCharsets.UTF_8)) {
                    try {
                        JsonNode ready = JSON.readTree(line);
                        if (ready != null && ready.path("owner_ready").asBoolean()) {
                            int port = ready.required("port").asInt();
                            assertTrue(port > 0 && port <= 65535);
                            return new Owner(process, born, port);
                        }
                    } catch (com.fasterxml.jackson.core.JsonProcessingException partialLine) {
                        // Redirected JSON may be observed while its first line is still being written.
                    }
                }
                Thread.sleep(20);
            }
            throw new AssertionError("Owner readiness timed out: " + Files.readString(stderr));
        } catch (Throwable failure) {
            killExact(new Owner(process, born, 0));
            throw failure;
        }
    }

    private static String quote(String argument) {
        return "\"" + argument.replace('\\', '/').replace("\"", "\\\"") + "\"";
    }

    private JsonNode request(Owner owner, String capability, String operation, Map<String, Object> fields) throws Exception {
        var request = new LinkedHashMap<String, Object>(fields);
        request.put("op", operation);
        request.put("auth", capability);
        byte[] payload = JSON.writeValueAsBytes(request);
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", owner.port), 2000);
            socket.setSoTimeout(5000);
            var output = new DataOutputStream(socket.getOutputStream());
            output.writeInt(payload.length);
            output.write(payload);
            output.flush();
            var input = new DataInputStream(socket.getInputStream());
            int size = input.readInt();
            assertTrue(size > 0 && size <= 131072);
            byte[] response = input.readNBytes(size);
            assertEquals(size, response.length);
            JsonNode reply = JSON.readTree(response);
            assertTrue("Owner rejected operation " + operation + ": " + reply, reply.required("ok").asBoolean());
            return reply.required("value");
        }
    }

    /** Signal only our still-live Process with the recorded birth identity. */
    private static void killExact(Owner owner) throws Exception {
        if (!owner.process.isAlive()) return;
        assertEquals("Owned process identity changed", owner.born, owner.process.info().startInstant().orElseThrow());
        owner.process.destroyForcibly();
        assertTrue("Owned owner process survived force termination", owner.process.waitFor(5, TimeUnit.SECONDS));
    }
}
