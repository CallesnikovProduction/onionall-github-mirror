package dev.onionall.brawler.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Independent manifest-driven provider contracts over invented local bytes.
 *
 * <p>The transport accepts only exact fixture IDs and counts every operation;
 * discovered onion URLs remain metadata and are never resolved or followed.
 * Fixture labels predate these parsers. This is not live provider qualification,
 * catalog persistence, source approval or CRAWLER acquisition evidence.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ProviderCatalogTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ROOT = "/research/provider-planning/";

    private byte[] resource(String name) throws IOException {
        try (var stream = getClass().getResourceAsStream(ROOT + name)) {
            assertNotNull("Missing independent fixture " + name, stream);
            return stream.readAllBytes();
        }
    }

    private JsonNode manifest() throws IOException { return JSON.readTree(resource("manifest.json")); }

    private JsonNode caseById(String id) throws IOException {
        for (JsonNode item : manifest().required("provider_cases")) {
            if (item.required("id").asText().equals(id)) return item;
        }
        throw new AssertionError("Unknown fixture case " + id);
    }

    private ProviderCatalog.Source source(JsonNode item) {
        return new ProviderCatalog.Source(item.required("id").asText(),
            ProviderCatalog.Format.valueOf(item.required("provider_id").asText().toUpperCase(java.util.Locale.ROOT)),
            "fixture://" + item.required("id").asText(), true, Set.of("documentation"));
    }

    private List<ProviderCatalog.Source> sources(String... ids) throws IOException {
        var sources = new ArrayList<ProviderCatalog.Source>();
        for (String id : ids) sources.add(source(caseById(id)));
        return sources;
    }

    private ProviderCatalog.Request request(int limit, int reads, boolean dryRun) {
        return new ProviderCatalog.Request("Java 26 structured concurrency reference", limit, reads, 131072, 30000, dryRun);
    }

    private final class FixtureTransport implements ProviderTransport {
        final List<String> reads = new ArrayList<>();
        @Override public ProviderResponse get(String endpoint) throws IOException {
            assertTrue("Candidate target unexpectedly fetched: " + endpoint, endpoint.startsWith("fixture://"));
            JsonNode item = caseById(endpoint.substring("fixture://".length()));
            assertEquals("Exact fixture endpoint required", source(item).getEndpoint(), endpoint);
            reads.add(endpoint);
            return new ProviderResponse(item.required("http_status").asInt(), "text/html; charset=utf-8",
                resource(item.required("file").asText()), endpoint);
        }
    }

    private static JsonNode tree(Object value) { return JSON.valueToTree(value); }
    private static List<String> strings(JsonNode array) {
        var result = new ArrayList<String>();
        for (JsonNode value : array) result.add(value.asText());
        return result;
    }
    private static List<String> urls(JsonNode candidates) {
        var result = new ArrayList<String>();
        for (JsonNode candidate : candidates) result.add(candidate.required("canonical_url").asText());
        return result;
    }

    @Test public void sevenIndependentProviderCasesKeepTheirExactStatusesAndTargets() throws Exception {
        int count = 0;
        for (JsonNode item : manifest().required("provider_cases")) {
            FixtureTransport transport = new FixtureTransport();
            ProviderCatalog.Source source = source(item);
            JsonNode result = tree(ProviderCatalog.discover(request(20, 1, false), List.of(source), transport).toMap());
            assertEquals(item.required("id").asText(), item.required("expected_status").asText(),
                result.required("sources").get(0).required("status").asText());
            assertEquals(strings(item.required("expected_canonical_urls")), urls(result.required("candidates")));
            assertEquals(List.of(source.getEndpoint()), transport.reads);
            assertEquals(1, result.required("fixture_reads").asInt());
            assertEquals(0, result.required("network_requests").asInt());
            assertFalse(result.required("automatic_crawl_authorization").asBoolean(true));
            assertEquals("OFFLINE_FIXTURE_ONLY", result.required("qualification").asText());
            for (String field : List.of("expected_duplicate_count", "expected_invalid_count")) {
                if (item.has(field)) assertEquals(item.required(field).asInt(),
                    result.required("sources").get(0).required(field.substring("expected_".length())).asInt());
            }
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(resource(item.required("file").asText())));
            for (JsonNode candidate : result.required("candidates")) {
                assertFalse(candidate.required("selected").asBoolean(true));
                assertEquals("VALID", candidate.required("validation_status").asText());
                for (JsonNode evidence : candidate.required("provenance")) {
                    assertEquals(source.getId(), evidence.required("provider_id").asText());
                    assertEquals(source.getEndpoint(), evidence.required("response_url").asText());
                    assertEquals(digest, evidence.required("response_sha256").asText());
                    assertEquals("OFFLINE_FIXTURE", evidence.required("source_type").asText());
                    Instant.parse(evidence.required("discovered_at").asText());
                }
            }
            count++;
        }
        assertEquals(7, count);
    }

    @Test public void mergedCanonicalCandidatesRetainAllProvidersAndSameTitleDistinctUrls() throws Exception {
        FixtureTransport transport = new FixtureTransport();
        JsonNode merged = tree(ProviderCatalog.discover(request(20, 3, false),
            sources("ahmia", "torch", "directory"), transport).toMap());
        JsonNode expected = manifest().required("merge_expectations");
        JsonNode candidates = merged.required("candidates");
        assertEquals(expected.required("canonical_count").asInt(), candidates.size());
        assertEquals(candidates.size(), new HashSet<>(urls(candidates)).size());
        JsonNode shared = null;
        Map<String, String> titles = new HashMap<>();
        for (JsonNode candidate : candidates) {
            String url = candidate.required("canonical_url").asText();
            titles.put(url, candidate.required("title").asText());
            if (url.equals(expected.required("shared_canonical_url").asText())) shared = candidate;
        }
        assertNotNull(shared);
        Set<String> providerIds = new HashSet<>();
        Set<String> originalUrls = new HashSet<>();
        for (JsonNode evidence : shared.required("provenance")) {
            providerIds.add(evidence.required("provider_id").asText());
            originalUrls.add(evidence.required("original_result_url").asText());
        }
        assertEquals(new HashSet<>(strings(expected.required("shared_provider_ids"))), providerIds);
        assertTrue(originalUrls.containsAll(strings(caseById("ahmia").required("provenance_for_shared"))));
        List<String> distinct = strings(expected.required("same_title_distinct_urls"));
        assertEquals(2, distinct.size());
        assertNotEquals(distinct.get(0), distinct.get(1));
        assertTrue(titles.containsKey(distinct.get(0)) && titles.containsKey(distinct.get(1)));
        assertEquals(titles.get(distinct.get(0)), titles.get(distinct.get(1)));
        assertEquals(List.of("fixture://ahmia", "fixture://torch", "fixture://directory"), transport.reads);
        assertFalse(merged.required("automatic_crawl_authorization").asBoolean(true));
    }

    @Test public void dryRunAndAllInvalidConfigurationsFailBeforeTransport() throws Exception {
        var calls = new AtomicInteger();
        ProviderTransport forbidden = endpoint -> {
            calls.incrementAndGet();
            throw new AssertionError("Validation/dry-run reached transport");
        };
        List<ProviderCatalog.Source> valid = sources("ahmia", "torch", "directory");
        JsonNode dry = tree(ProviderCatalog.discover(request(20, 3, true), valid, forbidden).toMap());
        assertEquals(0, dry.required("fixture_reads").asInt());
        assertEquals(0, dry.required("candidates").size());
        for (JsonNode source : dry.required("sources")) assertEquals("DRY_RUN", source.required("status").asText());
        for (ProviderCatalog.Request invalid : List.of(
                new ProviderCatalog.Request("", 20, 3, 131072, 30000, false),
                new ProviderCatalog.Request("x\ny", 20, 3, 131072, 30000, false),
                new ProviderCatalog.Request("x".repeat(257), 20, 3, 131072, 30000, false),
                request(0, 3, false), request(21, 3, false), request(20, 0, false), request(20, 9, false),
                new ProviderCatalog.Request("query", 20, 3, 131073, 30000, false),
                new ProviderCatalog.Request("query", 20, 3, 131072, 30001, false))) {
            assertThrows(IllegalArgumentException.class, () -> ProviderCatalog.discover(invalid, valid, forbidden));
        }
        ProviderCatalog.Source unapproved = new ProviderCatalog.Source("unapproved", ProviderCatalog.Format.TORCH,
            "fixture://unapproved", false, Set.of());
        ProviderCatalog.Source realEndpoint = new ProviderCatalog.Source("real", ProviderCatalog.Format.TORCH,
            caseById("torch").required("endpoint").asText(), true, Set.of());
        ProviderCatalog.Source unrestrictedDirectory = new ProviderCatalog.Source("unrestricted", ProviderCatalog.Format.DIRECTORY,
            "fixture://unrestricted", true, Set.of());
        for (ProviderCatalog.Source invalid : List.of(unapproved, realEndpoint, unrestrictedDirectory)) {
            // A valid source precedes the bad one: validation must cover the entire request first.
            assertThrows(IllegalArgumentException.class, () -> ProviderCatalog.discover(request(20, 3, false),
                List.of(valid.get(0), invalid), forbidden));
        }
        assertThrows(IllegalArgumentException.class, () -> ProviderCatalog.discover(request(20, 3, false),
            List.of(valid.get(0), valid.get(0)), forbidden));
        assertEquals(0, calls.get());
        for (JsonNode source : tree(ProviderCatalog.sources())) {
            assertFalse(source.required("live_enabled").asBoolean(true));
            assertFalse(source.required("disabled_reason").asText().isBlank());
        }
    }

    @Test public void budgetsAndProviderOutagePreserveAlreadyObservedResults() throws Exception {
        FixtureTransport budgetTransport = new FixtureTransport();
        JsonNode budget = tree(ProviderCatalog.discover(request(20, 1, false),
            sources("ahmia", "torch", "directory"), budgetTransport).toMap());
        assertEquals(strings(caseById("ahmia").required("expected_canonical_urls")), urls(budget.required("candidates")));
        assertEquals(List.of("fixture://ahmia"), budgetTransport.reads);
        assertTrue(budget.required("truncated").asBoolean());
        assertEquals("BUDGET_EXHAUSTED", budget.required("sources").get(1).required("status").asText());
        assertEquals("BUDGET_EXHAUSTED", budget.required("sources").get(2).required("status").asText());

        FixtureTransport outageTransport = new FixtureTransport();
        JsonNode outage = tree(ProviderCatalog.discover(request(20, 3, false),
            sources("ahmia", "unavailable", "torch"), outageTransport).toMap());
        assertEquals(4, outage.required("candidates").size());
        assertEquals("UNAVAILABLE", outage.required("sources").get(1).required("status").asText());
        assertEquals("RESULTS", outage.required("sources").get(2).required("status").asText());
        assertEquals(3, outageTransport.reads.size());

        FixtureTransport good = new FixtureTransport();
        JsonNode thrownOutage = tree(ProviderCatalog.discover(request(20, 2, false), sources("unavailable", "ahmia"),
            endpoint -> { if (endpoint.equals("fixture://unavailable")) throw new IOException("Synthetic outage");
                return good.get(endpoint); }).toMap());
        assertEquals("UNAVAILABLE", thrownOutage.required("sources").get(0).required("status").asText());
        assertEquals(3, thrownOutage.required("candidates").size());

        FixtureTransport limitedTransport = new FixtureTransport();
        JsonNode limited = tree(ProviderCatalog.discover(request(1, 3, false),
            sources("ahmia", "torch", "directory"), limitedTransport).toMap());
        assertEquals(1, limited.required("candidates").size());
        assertTrue(limited.required("truncated").asBoolean());
        assertEquals(3, limitedTransport.reads.size());
    }

    @Test public void responseIdentityMimeAndSizeAreRejectedWithoutFollowingOrParsingTargets() throws Exception {
        var source = source(caseById("ahmia"));
        byte[] html = resource("provider-ahmia.html");
        for (ProviderResponse response : List.of(
                new ProviderResponse(200, "text/html", html, "fixture://other"),
                new ProviderResponse(200, "application/javascript", html, source.getEndpoint()),
                new ProviderResponse(200, "text/html", new byte[131073], source.getEndpoint()),
                new ProviderResponse(200, "text/html", new byte[0], source.getEndpoint()))) {
            JsonNode rejected = tree(ProviderCatalog.parse(source, response, 131072));
            assertEquals("RESPONSE_REJECTED", rejected.required("status").asText());
            assertEquals(0, rejected.required("candidates").size());
        }
    }

    @Test public void directoryAnchorLimitIsExplicitEvenWhenAll101LinksDeduplicateToOneCandidate() throws Exception {
        String target = manifest().required("merge_expectations").required("shared_canonical_url").asText();
        var html = new StringBuilder("<html><body><section data-category='documentation'>");
        for (int i = 0; i < 101; i++) html.append("<a href='").append(target).append("#occurrence-")
            .append(i).append("'>Observed duplicate ").append(i).append("</a>");
        html.append("</section></body></html>");
        var source = new ProviderCatalog.Source("directory", ProviderCatalog.Format.DIRECTORY,
            "fixture://directory-limit", true, Set.of("documentation"));
        var response = new ProviderResponse(200, "text/html; charset=utf-8",
            html.toString().getBytes(StandardCharsets.UTF_8), source.getEndpoint());
        JsonNode parsed = tree(ProviderCatalog.parse(source, response, 131072));
        assertEquals("RESULTS", parsed.required("status").asText());
        assertTrue(parsed.required("links_truncated").asBoolean());
        assertFalse(parsed.required("containers_truncated").asBoolean(true));
        assertEquals(1, parsed.required("candidates").size());
        assertEquals(99, parsed.required("duplicate_count").asInt());
        assertEquals(100, parsed.required("candidates").get(0).required("provenance").size());
        var reads = new AtomicInteger();
        JsonNode result = tree(ProviderCatalog.discover(request(20, 1, false), List.of(source), endpoint -> {
            assertEquals(source.getEndpoint(), endpoint);
            reads.incrementAndGet();
            return response;
        }).toMap());
        assertEquals(1, reads.get());
        assertEquals(1, result.required("candidates").size());
        assertTrue("Truncation must propagate even below candidate and request limits", result.required("truncated").asBoolean());
        assertTrue(result.required("sources").get(0).required("links_truncated").asBoolean());
    }
}
