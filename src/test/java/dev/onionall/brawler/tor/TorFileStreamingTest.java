package dev.onionall.brawler.tor;

import java.io.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

/** Streaming acceptance uses owned SOCKS bytes, not a direct client or real Tor. */
public class TorFileStreamingTest {
    private TorProtocol protocol(OwnedFileSocksFixture fixture, int limit) {
        var config = TorPolicyTest.configuration(OwnedFileSocksFixture.HOST, fixture.port());
        config.put("http.content.limit", limit);
        var protocol = new TorProtocol(); protocol.configure(config); return protocol;
    }
    private static byte[] read(InputStream input) {
        try { return input.readAllBytes(); } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static String url(String path) { return "http://" + OwnedFileSocksFixture.HOST + path; }

    @Test(timeout = 15_000) public void knownBytesAndUnknownLengthReadToExactPinnedHashesAndEscapedStreamCloses() throws Exception {
        try (var fixture = new OwnedFileSocksFixture()) {
            var protocol = protocol(fixture, 4096);
            try {
                var escaped = new AtomicReference<InputStream>();
                byte[] pdf = protocol.stream(url("/pdf"), (status, headers, body) -> {
                    assertEquals(200, status.intValue());
                    assertEquals("application/pdf", headers.get("content-type").getFirst());
                    escaped.set(body); return read(body);
                });
                assertEquals(205, pdf.length); assertEquals(OwnedFileSocksFixture.PDF_SHA256, hash(pdf));
                assertThrows(IOException.class, () -> escaped.get().read());
                byte[] unknown = protocol.stream(url("/unknown-length"), (status, headers, body) -> {
                    assertFalse(headers.containsKey("content-length")); return read(body);
                });
                assertArrayEquals(pdf, unknown);
                byte[] text = protocol.stream(url("/text"), (status, headers, body) -> read(body));
                assertEquals(144, text.length); assertEquals(OwnedFileSocksFixture.TEXT_SHA256, hash(text));
                assertEquals(1, fixture.requests("/pdf")); assertEquals(1, fixture.requests("/unknown-length"));
                assertEquals(1, fixture.requests("/text"));
            } finally { protocol.cleanup(); }
        }
    }

    @Test(timeout = 15_000) public void redirectsNeverFollowAndForeignRedirectNeverReachesConsumerOrDestination() throws Exception {
        try (var fixture = new OwnedFileSocksFixture()) {
            var protocol = protocol(fixture, 4096);
            try {
                assertEquals(302, (int) protocol.stream(url("/redirect"), (status, headers, body) -> {
                    assertEquals(url("/pdf"), headers.get("location").getFirst()); return status;
                }));
                assertEquals(0, fixture.requests("/pdf"));
                assertEquals("SCOPE_REJECTED", assertThrows(IOException.class, () -> protocol.stream(url("/foreign"),
                    (status, headers, body) -> { fail("Foreign Location escaped validation"); return status; })).getMessage());
                assertEquals(0, fixture.hostRequests(OwnedFileSocksFixture.FOREIGN));
                assertEquals(0, fixture.requests("/never"));
                assertEquals(2, fixture.connections());
            } finally { protocol.cleanup(); }
        }
    }

    @Test(timeout = 15_000) public void configuredLimitAppliesToBulkReadsAndSkipWithoutDeliveringExtraBytes() throws Exception {
        try (var fixture = new OwnedFileSocksFixture()) {
            var protocol = protocol(fixture, 64);
            try {
                var bulk = assertThrows(UncheckedIOException.class, () -> protocol.stream(url("/pdf"), (status, headers, body) -> read(body)));
                assertEquals("BODY_LIMIT_EXCEEDED", bulk.getCause().getMessage());
                var skip = assertThrows(UncheckedIOException.class, () -> protocol.stream(url("/pdf"), (status, headers, body) -> {
                    try { return body.skip(65); } catch (IOException e) { throw new UncheckedIOException(e); }
                }));
                assertEquals("BODY_LIMIT_EXCEEDED", skip.getCause().getMessage());
                assertEquals(2, fixture.requests("/pdf"));
            } finally { protocol.cleanup(); }
        }
    }

    @Test(timeout = 15_000) public void cleanupCancelsActiveStreamAndRetainsNoCallOrTransparentRetry() throws Exception {
        try (var fixture = new OwnedFileSocksFixture()) {
            var protocol = protocol(fixture, 4096);
            var executor = Executors.newSingleThreadExecutor();
            try {
                Future<byte[]> active = executor.submit(() -> protocol.stream(url("/slow"), (status, headers, body) -> read(body)));
                fixture.awaitSlowStarted(); protocol.cleanup();
                assertThrows(ExecutionException.class, () -> active.get(5, TimeUnit.SECONDS));
                fixture.releaseSlow();
                assertEquals(1, fixture.requests("/slow")); assertEquals(1, fixture.connections());
                var calls = TorProtocol.class.getDeclaredField("calls"); calls.setAccessible(true);
                assertTrue(((java.util.Set<?>) calls.get(protocol)).isEmpty());
                assertEquals("PROTOCOL_CLOSED", assertThrows(IOException.class,
                    () -> protocol.stream(url("/pdf"), (status, headers, body) -> read(body))).getMessage());
                assertEquals(0, fixture.requests("/pdf"));
            } finally { protocol.cleanup(); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); }
        }
    }
}
