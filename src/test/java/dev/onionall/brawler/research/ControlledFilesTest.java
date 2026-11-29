package dev.onionall.brawler.research;

import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.tor.OwnedFileSocksFixture;
import dev.onionall.brawler.tor.TorProtocol;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.storm.Config;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * Independent file lifecycle acceptance through real H2, immutable HTML and a
 * non-forwarding SOCKS origin. Hashes are pinned in the fixture, never computed
 * from production manifests. Publication faults affect only disposable catalogs.
 * @author РЎС‚РµС„Р°РЅ РљРѕР»РµСЃРЅРёРєРѕРІ
 * @author GPT-6.1 Sol
 */
public class ControlledFilesTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String BASE = "http://" + OwnedFileSocksFixture.HOST;
    private enum Fault { NONE, BEFORE_PUBLISHING_COMMIT, BEFORE_COMPLETED_COMMIT, COLLIDING_OBJECT }

    private static final class Backend implements ArchiveTaskOwner.Backend {
        final ArchiveStore store;
        final Path root;
        volatile Fault fault = Fault.NONE;
        Path collision;
        final java.util.concurrent.atomic.AtomicBoolean failureReadGate = new java.util.concurrent.atomic.AtomicBoolean();
        final CountDownLatch staleFailureObserved = new CountDownLatch(1), releaseStaleFailure = new CountDownLatch(1);
        Backend(Path root) throws IOException { this.root = root; store = new ArchiveStore(root); }
        public boolean exists(String id) throws IOException { return store.researchSessionExists(id); }
        public Map<String, Object> load(String id) throws IOException {
            var loaded = store.researchSession(id);
            if (!failureReadGate.get() || !id.equals(ControlledFiles.REGISTRY)) return loaded;
            var copy = new LinkedHashMap<String, Object>(loaded);
            copy.put("files", rows(loaded.get("files")).stream().map(row -> new LinkedHashMap<String, Object>(row) {
                @Override public Object get(Object key) {
                    Object observed = super.get(key);
                    if (key.equals("state") && failureReadGate.compareAndSet(true, false)) {
                        staleFailureObserved.countDown();
                        try {
                            if (!releaseStaleFailure.await(5, TimeUnit.SECONDS)) throw new AssertionError("Failure gate release missing");
                        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                    }
                    return observed;
                }
            }).toList());
            return copy;
        }
        public Map<String, Object> create(Map<String, ? extends Object> value) throws IOException { return store.createResearchSession(value); }
        public Map<String, Object> save(String id, long revision, Map<String, ? extends Object> value) throws IOException {
            String state = rows(value.get("files")).stream().map(row -> row.get("state").toString())
                .filter(candidate -> candidate.equals("PUBLISHING") || candidate.equals("COMPLETED")).findFirst().orElse("");
            if ((fault == Fault.BEFORE_PUBLISHING_COMMIT && state.equals("PUBLISHING")) ||
                (fault == Fault.BEFORE_COMPLETED_COMMIT && state.equals("COMPLETED"))) {
                fault = Fault.NONE;
                throw new IOException("Synthetic catalog fault before commit");
            }
            var saved = store.updateResearchSession(id, revision, value);
            if (fault == Fault.COLLIDING_OBJECT && state.equals("PUBLISHING")) {
                fault = Fault.NONE;
                var row = rows(value.get("files")).stream().filter(entry -> entry.get("state").equals("PUBLISHING")).findFirst().orElseThrow();
                collision = root.resolve("file-objects").resolve((String) row.get("object"));
                Files.writeString(collision, "operator-owned collision, never replace", StandardOpenOption.CREATE_NEW);
            }
            return saved;
        }
        public Map<String, Object> page(String id) throws IOException { return store.page(id); }
        public Map<String, Object> document(String id) throws IOException { return store.researchDocument(id); }
        public void close() throws IOException { store.close(); }
    }

    @SuppressWarnings("unchecked") private static List<Map<String, Object>> rows(Object value) { return (List<Map<String, Object>>) value; }
    @SuppressWarnings("unchecked") private static Map<String, Object> file(Map<String, Object> envelope) { return (Map<String, Object>) envelope.get("file"); }

    /** Counts active real Tor callbacks independently of the production permit. */
    private static final class CountingTransport implements ControlledFiles.Transport {
        final TorProtocol protocol = new TorProtocol();
        final AtomicInteger active = new AtomicInteger(), maximum = new AtomicInteger();
        final Map<String, AtomicInteger> hostActive = new ConcurrentHashMap<>(), hostMaximum = new ConcurrentHashMap<>();
        CountingTransport(OwnedFileSocksFixture source) {
            var config = new Config();
            config.putAll(Map.of("tor.mode", "ONLY", "tor.socks.host", "127.0.0.1", "tor.socks.port", source.port(),
                "tor.allowed.hosts", List.of(OwnedFileSocksFixture.HOST), "protocol.md.prefix", "protocol.",
                "http.agent.name", "OwnedFilePermitTest", "http.timeout", 10000, "http.content.limit", 1048576));
            protocol.configure(config);
        }
        @SuppressWarnings({"rawtypes", "unchecked"})
        @Override public void fetch(String url, kotlin.jvm.functions.Function3 consume) {
            String host = java.net.URI.create(url).getHost();
            try {
                protocol.stream(url, (status, headers, input) -> {
                    maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
                    int current = hostActive.computeIfAbsent(host, ignored -> new AtomicInteger()).incrementAndGet();
                    hostMaximum.computeIfAbsent(host, ignored -> new AtomicInteger()).accumulateAndGet(current, Math::max);
                    try { return consume.invoke(status, headers, input); }
                    finally { hostActive.get(host).decrementAndGet(); active.decrementAndGet(); }
                });
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
        public void close() { protocol.cleanup(); }
    }

    private final class Fixture implements AutoCloseable {
        final Path root = temporary.newFolder().toPath().resolve("archive");
        final OwnedFileSocksFixture source = new OwnedFileSocksFixture();
        final Path runtime = root.getParent().resolve("runtime.json");
        Backend backend = new Backend(root);
        ControlledFiles files = new ControlledFiles(root, backend);
        Fixture() throws Exception {
            Files.writeString(runtime, "{\"socks_host\":\"127.0.0.1\",\"socks_port\":" + source.port() + "}");
        }
        String discover(String... paths) throws Exception {
            String job = (String) backend.store.createPlan(List.of(BASE + "/source"), 0, 1, "owned-file-fixture").get("plan_id");
            backend.store.approvePlan(job);
            var html = new StringBuilder("<html><title>Operator-owned file fixture</title><body>");
            for (String path : paths) html.append("<a href='").append(path)
                .append("' type='application/pdf' download='../../outside.exe'>Explicit file observation</a>");
            html.append("</body></html>");
            String page = (String) backend.store.importHtml(job, BASE + "/source", html.toString().getBytes(StandardCharsets.UTF_8), List.of()).get("page_id");
            files.discover(page);
            return id(paths[0]);
        }
        String id(String path) {
            return (String) rows(files.list().get("files")).stream().filter(row -> (BASE + path).equals(row.get("target_url")))
                .findFirst().orElseThrow().get("file_id");
        }
        void approve(String id, String mime, long bytes, long disk, int requests) { files.approve(id, mime, bytes, disk, requests); }
        Map<String, Object> state(String id) { return file(files.inspect(id)); }
        void reopen() throws Exception { files.close(); backend = new Backend(root); files = new ControlledFiles(root, backend); }
        void inject(ControlledFiles.Transport transport) throws Exception {
            files.close(); backend = new Backend(root); files = new ControlledFiles(root, backend, transport);
        }
        public void close() throws Exception { try { files.close(); } finally { source.close(); } }
    }

    /** A failed transport must not overwrite a cancellation committed after its stale read. */
    @Test(timeout = 20_000) public void cancellationCannotBeOverwrittenByStaleTransportFailure() throws Exception {
        try (var fixture = new Fixture()) {
            String id = fixture.discover("/pdf");
            fixture.approve(id, "application/pdf", 4096, 16384, 1);
            var failureThreadId = new java.util.concurrent.atomic.AtomicLong();
            fixture.inject(new ControlledFiles.Transport() {
                @SuppressWarnings("rawtypes") public void fetch(String url, kotlin.jvm.functions.Function3 consume) {
                    failureThreadId.set(Thread.currentThread().threadId());
                    fixture.backend.failureReadGate.set(true);
                    throw new IllegalStateException("Owned synthetic transport failure");
                }
                public void close() {}
            });
            var executor = Executors.newSingleThreadExecutor();
            try {
                var failed = executor.submit(() -> fixture.files.download(id, fixture.runtime));
                assertTrue("Failure caught after stale state read", fixture.backend.staleFailureObserved.await(5, TimeUnit.SECONDS));
                var cancellation = new FutureTask<Map<String, Object>>(() -> fixture.files.cancel(id));
                var cancelThread = new Thread(cancellation, "owned-file-cancel-regression");
                cancelThread.start();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    boolean serializedBehindFailure = false;
                    var threads = java.lang.management.ManagementFactory.getThreadMXBean();
                    while (!cancellation.isDone() && System.nanoTime() < deadline) {
                        var info = threads.getThreadInfo(cancelThread.threadId());
                        if (info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == failureThreadId.get()) {
                            serializedBehindFailure = true;
                            break;
                        }
                        Thread.onSpinWait();
                    }
                    assertTrue("Cancel either committed or waits on exact failure monitor", cancellation.isDone() || serializedBehindFailure);
                    fixture.backend.releaseStaleFailure.countDown();
                    assertEquals("CANCELLED", file(cancellation.get(5, TimeUnit.SECONDS)).get("state"));
                    assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
                } finally {
                    fixture.backend.releaseStaleFailure.countDown();
                    cancelThread.join(5000);
                    assertFalse("Owned cancellation thread stopped", cancelThread.isAlive());
                }
                assertEquals("Durable operator cancellation must survive failed callback", "CANCELLED", fixture.state(id).get("state"));
                assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
                assertEquals(0, fixture.source.connections());
            } finally {
                fixture.backend.releaseStaleFailure.countDown();
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test(timeout = 20_000) public void discoveryNeedsApprovalAndKnownHashSurvivesRestartWithoutRequests() throws Exception {
        try (var fixture = new Fixture()) {
            String id = fixture.discover("/pdf");
            assertEquals("DISCOVERED", fixture.state(id).get("state"));
            assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
            assertEquals(0, fixture.source.connections());
            fixture.approve(id, "application/pdf", 4096, 16384, 1);
            var completed = file(fixture.files.download(id, fixture.runtime));
            assertEquals("COMPLETED", completed.get("state"));
            assertEquals(true, completed.get("downloaded"));
            assertEquals(true, completed.get("content_metadata_verified"));
            assertEquals("application/pdf", completed.get("content_type"));
            assertEquals(205L, ((Number) completed.get("content_length")).longValue());
            assertEquals(OwnedFileSocksFixture.PDF_SHA256, completed.get("sha256"));
            assertEquals(205L, ((Number) completed.get("size")).longValue());
            String name = (String) completed.get("object");
            assertTrue(name.matches("[a-f0-9-]{36}\\.bin"));
            assertArrayEquals(OwnedFileSocksFixture.resource("owned-document.pdf"), Files.readAllBytes(fixture.root.resolve("file-objects").resolve(name)));
            assertFalse(Files.exists(fixture.root.getParent().resolve("outside.exe")));
            fixture.reopen();
            assertEquals(true, fixture.files.read(id).get("offline_readback"));
            assertEquals(name, file(fixture.files.download(id, fixture.runtime)).get("object"));
            assertEquals(1, fixture.source.requests("/pdf"));
        }
    }

    @Test(timeout = 20_000) public void redirectsRecheckScopeBeforeAnyDeniedDestinationAndRespectRequestBudget() throws Exception {
        try (var fixture = new Fixture()) {
            String allowed = fixture.discover("/redirect", "/foreign");
            fixture.approve(allowed, "application/pdf", 4096, 16384, 2);
            assertEquals("COMPLETED", file(fixture.files.download(allowed, fixture.runtime)).get("state"));
            assertEquals(1, fixture.source.requests("/redirect")); assertEquals(1, fixture.source.requests("/pdf"));
            String denied = fixture.id("/foreign"); fixture.approve(denied, "application/pdf", 4096, 16384, 2);
            assertThrows(Exception.class, () -> fixture.files.download(denied, fixture.runtime));
            assertEquals("FAILED", fixture.state(denied).get("state"));
            assertEquals(0, fixture.source.hostRequests(OwnedFileSocksFixture.FOREIGN));
            assertEquals(0, fixture.source.requests("/never"));
            assertThrows(Exception.class, () -> fixture.files.read(denied));
        }
    }

    @Test(timeout = 20_000) public void unknownLengthCompletesButOversizeAndSignatureMismatchNeverBecomeReadable() throws Exception {
        try (var fixture = new Fixture()) {
            String unknown = fixture.discover("/unknown-length", "/oversized", "/wrong-mime");
            fixture.approve(unknown, "application/pdf", 4096, 32768, 1);
            assertEquals(OwnedFileSocksFixture.PDF_SHA256, file(fixture.files.download(unknown, fixture.runtime)).get("sha256"));
            for (String path : List.of("/oversized", "/wrong-mime")) {
                String id = fixture.id(path); fixture.approve(id, "application/pdf", 4096, 32768, 1);
                assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
                assertEquals("FAILED", fixture.state(id).get("state"));
                assertThrows(Exception.class, () -> fixture.files.read(id));
                assertEquals(1, fixture.source.requests(path));
            }
        }
    }

    @Test(timeout = 20_000) public void duplicateDownloadAndCancellationRetainIncompleteBytesWithoutPublishing() throws Exception {
        try (var fixture = new Fixture()) {
            String id = fixture.discover("/slow"); fixture.approve(id, "application/pdf", 4096, 16384, 1);
            var executor = Executors.newSingleThreadExecutor();
            try {
                Future<?> active = executor.submit(() -> fixture.files.download(id, fixture.runtime));
                fixture.source.awaitSlowStarted();
                assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
                fixture.files.cancel(id); fixture.source.releaseSlow();
                assertThrows(ExecutionException.class, () -> active.get(5, TimeUnit.SECONDS));
                assertEquals("CANCELLED", fixture.state(id).get("state"));
                assertThrows(Exception.class, () -> fixture.files.read(id));
                assertEquals(1, fixture.source.requests("/slow"));
                try (var paths = Files.list(fixture.root.resolve("file-objects"))) {
                    assertTrue(paths.noneMatch(path -> path.getFileName().toString().endsWith(".bin")));
                }
                fixture.reopen(); assertEquals("CANCELLED", fixture.state(id).get("state"));
            } finally { fixture.source.releaseSlow(); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }

    @Test(timeout = 20_000) public void existingDiskContentsAndReservationsDenyBeforeRequestAndAreNeverDeleted() throws Exception {
        try (var fixture = new Fixture()) {
            String first = fixture.discover("/pdf", "/text");
            fixture.approve(first, "application/pdf", 4096, 4096, 1);
            assertThrows(Exception.class, () -> fixture.approve(fixture.id("/text"), "text/plain", 1, 4096, 1));
            Path objects = Files.createDirectories(fixture.root.resolve("file-objects"));
            Path unknown = Files.write(objects.resolve("operator-owned.keep"), new byte[4096]);
            assertThrows(Exception.class, () -> fixture.files.download(first, fixture.runtime));
            assertEquals(0, fixture.source.connections()); assertEquals(4096, Files.size(unknown));
            assertEquals("APPROVED", fixture.state(first).get("state"));
        }
    }

    @Test(timeout = 20_000) public void noReplacePublicationPreservesCollisionAndRecoveryCannotAdoptItsBytes() throws Exception {
        try (var fixture = new Fixture()) {
            String id = fixture.discover("/pdf"); fixture.approve(id, "application/pdf", 4096, 16384, 1);
            fixture.backend.fault = Fault.COLLIDING_OBJECT;
            assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
            Path collision = fixture.backend.collision;
            assertEquals("operator-owned collision, never replace", Files.readString(collision));
            fixture.reopen();
            assertEquals("FAILED", fixture.state(id).get("state"));
            assertThrows(Exception.class, () -> fixture.files.read(id));
            assertEquals("operator-owned collision, never replace", Files.readString(collision));
            assertEquals(1, fixture.source.requests("/pdf"));
        }
    }

    @Test(timeout = 20_000) public void interruptedBeforePublicationKeepsPartialAndAfterPublicationRecoversExactObjectOffline() throws Exception {
        for (Fault fault : List.of(Fault.BEFORE_PUBLISHING_COMMIT, Fault.BEFORE_COMPLETED_COMMIT)) {
            try (var fixture = new Fixture()) {
                String id = fixture.discover("/pdf"); fixture.approve(id, "application/pdf", 4096, 16384, 1);
                fixture.backend.fault = fault;
                assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
                fixture.reopen();
                if (fault == Fault.BEFORE_COMPLETED_COMMIT) {
                    assertEquals("COMPLETED", fixture.state(id).get("state"));
                    assertEquals(OwnedFileSocksFixture.PDF_SHA256, file(fixture.files.read(id)).get("sha256"));
                } else {
                    assertEquals("FAILED", fixture.state(id).get("state"));
                    assertThrows(Exception.class, () -> fixture.files.read(id));
                    try (var paths = Files.list(fixture.root.resolve("file-objects"))) {
                        assertTrue(paths.anyMatch(path -> path.getFileName().toString().endsWith(".part")));
                    }
                }
                assertEquals(1, fixture.source.requests("/pdf"));
            }
        }
    }

    @Test(timeout = 20_000) public void identicalBytesAcrossDifferentUrlsShareOneCommittedObjectWithBothProvenances() throws Exception {
        try (var fixture = new Fixture()) {
            String first = fixture.discover("/pdf", "/pdf-alias");
            String second = fixture.id("/pdf-alias");
            assertNotEquals(first, second);
            fixture.approve(first, "application/pdf", 4096, 16384, 1);
            fixture.approve(second, "application/pdf", 4096, 16384, 1);
            var original = file(fixture.files.download(first, fixture.runtime));
            var alias = file(fixture.files.download(second, fixture.runtime));
            assertEquals(OwnedFileSocksFixture.PDF_SHA256, original.get("sha256"));
            assertEquals(original.get("sha256"), alias.get("sha256"));
            assertEquals("H05 must not commit a second copy of identical bytes", original.get("object"), alias.get("object"));
            var candidates = rows(fixture.files.list().get("files"));
            assertEquals(2, candidates.size());
            assertEquals(Set.of(BASE + "/pdf", BASE + "/pdf-alias"), candidates.stream().map(row -> row.get("target_url")).collect(java.util.stream.Collectors.toSet()));
            for (var row : candidates) assertFalse("Retain independent discovery provenance", rows(row.get("provenance")).isEmpty());
            try (var paths = Files.list(fixture.root.resolve("file-objects"))) {
                assertEquals(1, paths.filter(path -> path.getFileName().toString().endsWith(".bin")).count());
            }
            fixture.reopen();
            assertEquals(true, fixture.files.read(first).get("offline_readback"));
            assertEquals(true, fixture.files.read(second).get("offline_readback"));
            assertEquals(1, fixture.source.requests("/pdf")); assertEquals(1, fixture.source.requests("/pdf-alias"));
        }
    }

    @Test(timeout = 20_000) public void csvAndJsonRetainExactBytesAndKnownHashesAcrossSessionClose() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.discover("/csv", "/json");
            for (String kind : List.of("csv", "json")) {
                String id = fixture.id("/" + kind);
                fixture.approve(id, kind.equals("csv") ? "text/csv" : "application/json", 4096, 16384, 1);
                var stored = file(fixture.files.download(id, fixture.runtime));
                assertEquals("COMPLETED", stored.get("state"));
                assertEquals(kind.equals("csv") ? OwnedFileSocksFixture.CSV_SHA256 : OwnedFileSocksFixture.JSON_SHA256, stored.get("sha256"));
                assertArrayEquals(OwnedFileSocksFixture.resource("owned-data." + kind),
                    Files.readAllBytes(fixture.root.resolve("file-objects").resolve((String) stored.get("object"))));
            }
            fixture.reopen();
            for (String kind : List.of("csv", "json")) {
                assertEquals(true, fixture.files.read(fixture.id("/" + kind)).get("offline_readback"));
                assertEquals(1, fixture.source.requests("/" + kind));
            }
        }
    }

    @Test(timeout = 20_000) public void actualHeaderMismatchAndBinaryAfterPrefixFailBeforePublication() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.discover("/header-mismatch", "/late-binary");
            for (String path : List.of("/header-mismatch", "/late-binary")) {
                String id = fixture.id(path);
                fixture.approve(id, path.equals("/header-mismatch") ? "application/pdf" : "text/plain", 4096, 16384, 1);
                assertThrows(Exception.class, () -> fixture.files.download(id, fixture.runtime));
                assertEquals("FAILED", fixture.state(id).get("state"));
                assertEquals(path.equals("/header-mismatch") ? "FILE_MIME_MISMATCH" : "FILE_SIGNATURE_MISMATCH", fixture.state(id).get("reason"));
                assertThrows(Exception.class, () -> fixture.files.read(id));
                assertEquals(1, fixture.source.requests(path));
            }
            try (var paths = Files.list(fixture.root.resolve("file-objects"))) {
                assertTrue(paths.noneMatch(path -> path.getFileName().toString().endsWith(".bin")));
            }
        }
    }

    @Test(timeout = 30_000) public void distinctApprovedDownloadsShareOneGlobalAndPerHostPermitAndKeepBothHashes() throws Exception {
        try (var fixture = new Fixture(); var transport = new CountingTransport(fixture.source)) {
            String slow = fixture.discover("/slow", "/text"), text = fixture.id("/text");
            fixture.approve(slow, "application/pdf", 4096, 16384, 1);
            fixture.approve(text, "text/plain", 4096, 16384, 1);
            fixture.inject(transport);
            var executor = Executors.newFixedThreadPool(2);
            try {
                Future<Map<String, Object>> first = executor.submit(() -> fixture.files.download(slow, fixture.runtime));
                fixture.source.awaitSlowStarted();
                var submitted = new CountDownLatch(1);
                Future<Map<String, Object>> second = executor.submit(() -> {
                    submitted.countDown(); return fixture.files.download(text, fixture.runtime);
                });
                assertTrue(submitted.await(5, TimeUnit.SECONDS));
                assertThrows("Second distinct file must wait while the first owns the permit", TimeoutException.class,
                    () -> second.get(2, TimeUnit.SECONDS));
                assertEquals(0, fixture.source.requests("/text"));
                fixture.source.releaseSlow();
                assertEquals(OwnedFileSocksFixture.PDF_SHA256, file(first.get(5, TimeUnit.SECONDS)).get("sha256"));
                assertEquals(OwnedFileSocksFixture.TEXT_SHA256, file(second.get(5, TimeUnit.SECONDS)).get("sha256"));
                assertEquals(1, transport.maximum.get());
                assertEquals(1, transport.hostMaximum.get(OwnedFileSocksFixture.HOST).get());
                assertEquals(0, transport.active.get());
                assertEquals(1, fixture.source.requests("/slow")); assertEquals(1, fixture.source.requests("/text"));
                fixture.files.read(slow); fixture.files.read(text);
                assertEquals(2, fixture.source.connections());
                try (var objects = Files.list(fixture.root.resolve("file-objects"))) {
                    long storedBytes = 0;
                    for (Path object : objects.toList()) storedBytes += Files.size(object);
                    assertEquals("Only both exact committed bodies remain", 205L + 144L, storedBytes);
                    assertTrue(storedBytes <= 16384L);
                }
            } finally {
                fixture.source.releaseSlow(); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test(timeout = 30_000) public void cancellingQueuedDistinctDownloadPreventsItsRequestAndReleasesPermit() throws Exception {
        try (var fixture = new Fixture(); var transport = new CountingTransport(fixture.source)) {
            String slow = fixture.discover("/slow", "/text"), text = fixture.id("/text");
            fixture.approve(slow, "application/pdf", 4096, 16384, 1);
            fixture.approve(text, "text/plain", 4096, 16384, 1);
            fixture.inject(transport);
            var executor = Executors.newFixedThreadPool(2);
            try {
                Future<?> first = executor.submit(() -> fixture.files.download(slow, fixture.runtime));
                fixture.source.awaitSlowStarted();
                var submitted = new CountDownLatch(1);
                Future<?> queued = executor.submit(() -> { submitted.countDown(); return fixture.files.download(text, fixture.runtime); });
                assertTrue(submitted.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> queued.get(2, TimeUnit.SECONDS));
                fixture.files.cancel(text); fixture.source.releaseSlow();
                first.get(5, TimeUnit.SECONDS);
                assertThrows(ExecutionException.class, () -> queued.get(5, TimeUnit.SECONDS));
                assertEquals("CANCELLED", fixture.state(text).get("state"));
                assertEquals(0, fixture.source.requests("/text"));
                assertEquals(1, transport.maximum.get()); assertEquals(0, transport.active.get());
                assertEquals(OwnedFileSocksFixture.PDF_SHA256, file(fixture.files.read(slow)).get("sha256"));
                assertThrows(Exception.class, () -> fixture.files.read(text));
            } finally {
                fixture.source.releaseSlow(); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
}
