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

/** Runs the production parser archive callback and local FETCHED admission without a transport. */
public final class ArchiveAckBoundaryAuditTest {
    private static final String HOST = "aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion";
    private static final String HTML_URL = "http://" + HOST + "/article";
    private static final String MARKDOWN_URL = "http://" + HOST + "/notes.md";
    private static final byte[] FIRST_HTML = "<html><body>First article.</body></html>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SECOND_HTML = "<html><body>Updated article.</body></html>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] MARKDOWN = "# Evidence\n\nA local test document.\n".getBytes(StandardCharsets.UTF_8);

    @Rule public final TemporaryFolder sandbox = new TemporaryFolder();

    @Test public void replayAfterLocalReopenReusesBothCommittedVersions() throws Exception {
        Path root = sandbox.newFolder().toPath();
        String job = approve(root);
        ArchiveParseFilter first = configured(root, job);
        ArchiveReceipt html = ArchiveReceipt.read(run(first, HTML_URL, "text/html", FIRST_HTML));
        ArchiveReceipt markdown = ArchiveReceipt.read(run(first, MARKDOWN_URL, "text/markdown", MARKDOWN));
        try (var reopened = new ArchiveStore(root)) {
            reopened.verifyReceipt(job, HTML_URL, html);
            reopened.verifyReceipt(job, MARKDOWN_URL, markdown);
        }

        // No ACK is retained or sent by this fixture. The scheduler is not running.
        ArchiveParseFilter retry = configured(root, job);
        Metadata replayedHtml = run(retry, HTML_URL, "text/html", FIRST_HTML);
        Metadata replayedMarkdown = run(retry, MARKDOWN_URL, "text/markdown", MARKDOWN);
        assertSameVersion(html, ArchiveReceipt.read(replayedHtml));
        assertSameVersion(markdown, ArchiveReceipt.read(replayedMarkdown));
        assertEquals("MARKDOWN", markdown.getDocumentFormat());
        assertNull(html.getDocumentFormat());

        var unavailableTransport = localGate(root, job);
        assertEquals("Frontier updater not prepared",
            gate(unavailableTransport, HTML_URL, replayedHtml).getMessage());
        assertEquals("Frontier updater not prepared",
            gate(unavailableTransport, MARKDOWN_URL, replayedMarkdown).getMessage());
        try (var reopened = new ArchiveStore(root)) {
            var counts = reopened.job(job);
            assertEquals(2L, counts.get("archived_pages"));
            assertEquals(1L, counts.get("snapshots"));
            assertEquals(1L, counts.get("document_versions"));
        }

        ArchiveReceipt newer = ArchiveReceipt.read(run(retry, HTML_URL, "text/html", SECOND_HTML));
        assertNotEquals(html.getSnapshotId(), newer.getSnapshotId());
        try (var reopened = new ArchiveStore(root)) {
            reopened.verifyReceipt(job, HTML_URL, html);
            reopened.verifyReceipt(job, HTML_URL, newer);
            assertEquals(2L, reopened.job(job).get("snapshots"));
        }
    }

    @Test public void cancelledCallbackDoesNotEmitReceiptOrTouchCatalog() throws Exception {
        Path root = sandbox.newFolder().toPath();
        String job = approve(root);
        var filter = configured(root, job);
        var result = parsed(HTML_URL, "text/html");
        boolean interrupted;
        try {
            Thread.currentThread().interrupt();
            assertThrows(IllegalStateException.class, () -> filter.filter(HTML_URL, FIRST_HTML, null, result));
            interrupted = Thread.currentThread().isInterrupted();
        } finally {
            Thread.interrupted();
        }
        var metadata = result.get(HTML_URL).getMetadata();
        assertTrue("the callback must leave interruption observable to its owner", interrupted);
        assertTrue(ArchiveReceipt.isFailure(metadata));
        assertNull(metadata.getFirstValue("archive.committed"));
        assertEquals("Unverified archive receipt for FETCHED", gate(localGate(root, job), HTML_URL, metadata).getMessage());
        try (var reopened = new ArchiveStore(root)) {
            assertEquals(0L, reopened.job(job).get("archived_pages"));
            assertEquals(0L, reopened.job(job).get("snapshots"));
            assertEquals(0L, reopened.job(job).get("document_versions"));
        }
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

    private static Metadata run(ArchiveParseFilter filter, String url, String media, byte[] body) {
        var result = parsed(url, media);
        filter.filter(url, body, null, result);
        return result.get(url).getMetadata();
    }

    private static CapabilityArchiveStatusUpdaterBolt localGate(Path root, String job) {
        var bolt = new CapabilityArchiveStatusUpdaterBolt();
        // Real local admission only. An absent transport configuration stops prepare
        // before a channel or collector is opened; no credential or grant is synthesized.
        assertThrows(IllegalArgumentException.class,
            () -> bolt.prepare(Map.of("archive.root", root.toString(), "archive.job.id", job), null, null));
        return bolt;
    }

    private static IllegalStateException gate(CapabilityArchiveStatusUpdaterBolt bolt, String url, Metadata original) {
        Tuple index = (Tuple) Proxy.newProxyInstance(Tuple.class.getClassLoader(), new Class<?>[]{Tuple.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "getSourceComponent" -> "index";
                case "getSourceStreamId" -> "status";
                case "getValueByField" -> "metadata".equals(args[0]) ? original : null;
                default -> throw new AssertionError(method.getName());
            });
        return assertThrows(IllegalStateException.class, () -> bolt.store(url, Status.FETCHED, new Metadata(), Optional.empty(), index));
    }

    private static void assertSameVersion(ArchiveReceipt before, ArchiveReceipt after) {
        assertEquals(before.getPageId(), after.getPageId());
        assertEquals(before.getSnapshotId(), after.getSnapshotId());
        assertEquals(before.getDigest(), after.getDigest());
        assertEquals(before.getDocumentFormat(), after.getDocumentFormat());
    }
}
