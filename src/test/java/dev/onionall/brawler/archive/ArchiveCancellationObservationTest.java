package dev.onionall.brawler.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.storm.tuple.Tuple;
import org.apache.stormcrawler.Metadata;
import org.apache.stormcrawler.parse.ParseResult;
import org.apache.stormcrawler.persistence.Status;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/** <b>Проверяет границу отмены между parser и локальным архивом.</b> */
public final class ArchiveCancellationObservationTest {
    private static final String HOST = "aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion";
    private static final String HTML_URL = "http://" + HOST + "/article";
    private static final String MARKDOWN_URL = "http://" + HOST + "/notes.md";
    private static final byte[] FIRST_HTML = "<html><body>First article.</body></html>".getBytes(StandardCharsets.UTF_8);

    @Rule public final TemporaryFolder sandbox = new TemporaryFolder();


    @Test public void explicitCancellationIsRecordedButGenericFailureIsNotRelabeled() throws Exception {
        Path root = sandbox.newFolder().toPath();
        String job = approve(root);
        var filter = configured(root, job);
        var cancelled = parsed(HTML_URL, "text/html");
        try {
            Thread.currentThread().interrupt();
            assertThrows(IllegalStateException.class, () -> filter.filter(HTML_URL, FIRST_HTML, null, cancelled));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        var cancelMetadata = cancelled.get(HTML_URL).getMetadata();
        assertTrue(ArchiveReceipt.isFailure(cancelMetadata));
        assertTrue(ArchiveReceipt.isCancellation(cancelMetadata));
        assertNull(cancelMetadata.getFirstValue("archive.committed"));

        var generic = parsed(HTML_URL, "application/octet-stream");
        assertThrows(IllegalStateException.class, () -> filter.filter(HTML_URL, FIRST_HTML, null, generic));
        var genericMetadata = generic.get(HTML_URL).getMetadata();
        assertTrue(ArchiveReceipt.isFailure(genericMetadata));
        assertFalse(ArchiveReceipt.isCancellation(genericMetadata));

        var bolt = localGate(root, job);
        observe(bolt, "status", cancelMetadata);
        observe(bolt, "status", genericMetadata);
        observe(bolt, "unrelated", cancelMetadata);
        try (var reopened = new ArchiveStore(root)) {
            assertEquals(0L, reopened.job(job).get("archived_pages"));
            var result = reopened.failureHistory(job, null, 20);
            var rows = (List<?>) result.get("rows");
            assertEquals(3, rows.size());
            assertEquals(1L, rows.stream().map(Map.class::cast)
                .filter(row -> "ARCHIVE_CANCELLED".equals(row.get("category"))
                    && "ARCHIVE".equals(row.get("phase"))).count());
            assertEquals(2L, rows.stream().map(Map.class::cast)
                .filter(row -> "TERMINAL_ERROR".equals(row.get("category"))).count());
        }
    }

    private static void observe(CapabilityArchiveStatusUpdaterBolt bolt, String stream, Metadata original) {
        Tuple parser = (Tuple) Proxy.newProxyInstance(Tuple.class.getClassLoader(), new Class<?>[]{Tuple.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getSourceComponent" -> "parse";
                case "getSourceStreamId" -> stream;
                case "getValueByField" -> "metadata".equals(args[0]) ? original : null;
                default -> throw new AssertionError(method.getName());
            });
        Metadata projected = new Metadata();
        projected.setValue("error.source", "content filtering");
        var error = assertThrows(IllegalStateException.class,
            () -> bolt.store(HTML_URL, Status.ERROR, projected, Optional.empty(), parser));
        assertEquals("Frontier updater not prepared", error.getMessage());
        assertEquals("content filtering", projected.getFirstValue("error.source"));
    }

    private static String approve(Path root) throws Exception {
        try (var store = new ArchiveStore(root)) {
            String job = (String) store.createPlan(List.of(HTML_URL, MARKDOWN_URL), 2, 3, "archive handoff fixture").get("plan_id");
            store.approvePlan(job);
            return job;
        }
    }

    private static ArchiveParseFilter configured(Path root, String job) {
        var conf = new HashMap<String, Object>();
        conf.put("archive.root", root.toString());
        conf.put("archive.job.id", job);
        conf.put("protocol.md.prefix", "protocol.");
        conf.put("tor.mode", "ONLY");
        conf.put("tor.socks.host", "127.0.0.1");
        conf.put("tor.socks.port", 1);
        conf.put("tor.allowed.hosts", List.of(HOST));
        conf.put("http.protocol.implementation", "dev.onionall.brawler.tor.TorProtocol");
        conf.put("https.protocol.implementation", "dev.onionall.brawler.tor.TorProtocol");
        var filter = new ArchiveParseFilter();
        filter.configure(conf, new ObjectMapper().createObjectNode(), "Archive-handoff-fixture");
        return filter;
    }

    private static ParseResult parsed(String url, String media) {
        var result = new ParseResult(List.of());
        var metadata = new Metadata();
        metadata.setValue("fetch.statusCode", "200");
        metadata.setValue("protocol.content-type", media);
        metadata.setValue("protocol.content-encoding", "identity");
        result.get(url).setMetadata(metadata);
        return result;
    }

    private static CapabilityArchiveStatusUpdaterBolt localGate(Path root, String job) {
        var bolt = new CapabilityArchiveStatusUpdaterBolt();
        // Real local admission only. An absent transport configuration stops prepare
        // before a channel or collector is opened; no credential or grant is synthesized.
        assertThrows(IllegalArgumentException.class,
            () -> bolt.prepare(Map.of("archive.root", root.toString(), "archive.job.id", job), null, null));
        return bolt;
    }

}
