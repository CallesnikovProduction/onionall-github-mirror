package dev.onionall.brawler.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Independent invented CSV corpus; the owner's original 72 KiB topic file stays outside Git.
 * Validates identities, exact rubric/Unicode values, explicit lossy intent mapping and
 * strict intake boundaries. Pure-adapter dependency checks and zero output counters
 * are not a host-wide traffic monitor or permission to execute the campaign.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class R200CampaignPreparationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HEADER = "objective_id,theme,query,intent,expected_evidence,source_policy,download_policy";
    private static final String CAMPAIGN = "independent-thematic-tr200";

    private List<List<String>> rows() {
        var rows = new ArrayList<List<String>>();
        for (int n = 1; n <= 200; n++) {
            String intent = n <= 64 ? "DOCUMENTATION" : n <= 148 ? "PUBLIC_DISCUSSION" : n <= 180 ? "COMPARATIVE"
                : n <= 190 ? "PROJECT" : "BOOK_PUBLICATION";
            rows.add(new ArrayList<>(List.of(String.format(java.util.Locale.ROOT, "TR200-%03d", n),
                "Invented theme " + ((n - 1) / 10), "How should fixture " + n + " preserve \"quoted\", Unicode Ω evidence?", intent,
                "Original independent criterion " + n + ": preserve evidence, not invented results.",
                "EXPLICIT_APPROVED_PUBLIC_READ_ONLY", "DISCOVER_ONLY")));
        }
        return rows;
    }

    private byte[] csv(List<List<String>> rows) {
        var text = new StringBuilder(HEADER + "\r\n");
        for (List<String> row : rows) {
            text.append(row.stream().map(value -> "\"" + value.replace("\"", "\"\"") + "\"")
                .collect(java.util.stream.Collectors.joining(","))).append("\r\n");
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    private JsonNode prepare(byte[] csv) { return JSON.valueToTree(R200CampaignPreparation.prepare(csv, CAMPAIGN)); }

    @Test public void preservesExact200IdsAnd20ThemesWithoutClaimingNativeSupportForNarrowed52() throws Exception {
        List<List<String>> rows = rows(); byte[] input = csv(rows);
        JsonNode result = prepare(input);
        assertEquals("PARTIAL", result.required("status").asText());
        assertEquals("PARTIAL", result.required("stage_a_status").asText());
        assertEquals("VALID", result.required("batch_schema_status").asText());
        assertEquals(200, result.required("objective_count").asInt());
        assertEquals(20, result.required("themes").size());
        for (JsonNode count : result.required("themes")) assertEquals(10, count.asInt());
        assertEquals(148, result.required("native_intake_objectives").asInt());
        assertEquals(52, result.required("narrowed_objectives").asInt());
        assertFalse(result.required("semantics_full_supported").asBoolean(true));
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)), result.required("input_sha256").asText());
        assertEquals(CAMPAIGN, result.required("manifest").required("batchId").asText());
        assertTrue(result.required("csv_record_roundtrip_verified").asBoolean());
        var actualIds = new HashSet<String>();
        JsonNode objectives = result.required("manifest").required("objectives");
        JsonNode rubric = result.required("rubric").required("objectives");
        assertEquals(200, objectives.size()); assertEquals(200, rubric.size());
        for (int n = 0; n < 200; n++) {
            JsonNode objective = objectives.get(n), criterion = rubric.get(n);
            List<String> expected = rows.get(n);
            assertTrue(actualIds.add(objective.required("id").asText()));
            assertEquals(expected.get(0), objective.required("id").asText());
            assertEquals(expected.get(2), objective.required("query").asText());
            assertEquals(expected.get(3), criterion.required("suggested_intent").asText());
            assertEquals(expected.get(4), criterion.required("expected_evidence").asText());
            assertEquals(expected.get(1), criterion.required("theme").asText());
            boolean supported = n < 148;
            assertEquals(supported, criterion.required("semantics_full_supported").asBoolean());
            assertEquals(supported ? "EXISTING_INTAKE_MAPPING" : "NARROWED_TO_DOCUMENTATION_EVIDENCE_ONLY",
                criterion.required("adaptation").asText());
            assertEquals(n >= 64 && n < 148 ? "FORUM_RESEARCH" : "DOCUMENTATION_RESEARCH", objective.required("intent").asText());
            assertEquals(1, objective.required("budget").required("globalPages").asInt());
            assertEquals(1, objective.required("budget").required("pagesPerSeed").asInt());
            assertEquals(240, objective.required("budget").required("totalSeconds").asInt());
            assertEquals(30, objective.required("budget").required("sliceSeconds").asInt());
            assertEquals("approved-sources", objective.required("sourcePolicy").asText());
            assertEquals("DISCOVER_ONLY", objective.required("downloadPolicy").asText());
        }
        assertEquals(200, actualIds.size());
        Map<String, Object> validated = ResearchBatchValidation.validate(JSON.writeValueAsBytes(result.required("manifest")));
        assertEquals(true, validated.get("valid"));
        assertEquals(200, validated.get("objective_count"));
    }

    @Test public void budgetProposalDoesNotRaiseShared100CapOrGrantApprovalOrCreatePartitions() throws Exception {
        JsonNode result = prepare(csv(rows()));
        assertEquals(200, result.required("campaign_aggregate_pages_proposed").asInt());
        assertFalse(result.required("aggregate_budget_approved").asBoolean(true));
        assertEquals("NOT_EXPRESSIBLE_WITH_CURRENT_MAX_100", result.required("shared_budget_validation").asText());
        assertFalse(result.required("automatic_partitioning").asBoolean(true));
        assertFalse(result.required("manifest").has("budget"));
        assertTrue(result.required("dry_run").asBoolean());
        assertEquals("NOT_STARTED", result.required("execution").asText());
        assertEquals("NOT_GRANTED", result.required("source_approval").asText());
        assertEquals(0, result.required("live_objectives_executed").asInt());
        for (String counter : List.of("network_requests", "crawl_starts", "download_requests", "persistent_writes"))
            assertEquals(counter, 0, result.required(counter).asInt());
        // The adapter's compiled dependency boundary cannot instantiate the application's
        // transport/archive/process collaborators. Actual CLI spies are a separate gate.
        byte[] code;
        try (var input = getClass().getResourceAsStream("/dev/onionall/brawler/research/R200CampaignPreparation.class")) {
            assertNotNull(input); code = input.readAllBytes();
        }
        String constants = new String(code, StandardCharsets.ISO_8859_1);
        for (String forbidden : List.of("ProviderTransport", "ArchiveTaskOwner", "TorProtocol", "ArchiveStore",
                "java/net/Socket", "java/lang/ProcessBuilder", "java/nio/file/Files")) assertFalse(forbidden, constants.contains(forbidden));
    }

    @Test public void rfc4180UnicodeCommaQuoteAndQuotedNewlineRoundTripAsData() throws Exception {
        List<List<String>> rows = rows();
        rows.get(0).set(4, "First line, \"quoted\" Ω\r\nSecond line of an evidence criterion.");
        byte[] ordinary = csv(rows);
        byte[] withBom = new byte[ordinary.length + 3];
        withBom[0] = (byte) 0xef; withBom[1] = (byte) 0xbb; withBom[2] = (byte) 0xbf;
        System.arraycopy(ordinary, 0, withBom, 3, ordinary.length);
        JsonNode result = prepare(withBom);
        assertEquals(rows.get(0).get(4), result.required("rubric").required("objectives").get(0).required("expected_evidence").asText());
        assertEquals(rows.get(0).get(2), result.required("manifest").required("objectives").get(0).required("query").asText());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(withBom)), result.required("input_sha256").asText());
        assertTrue(result.required("csv_record_roundtrip_verified").asBoolean());
        assertEquals(200, prepare(new String(ordinary, StandardCharsets.UTF_8).replace("\r\n", "\n")
            .getBytes(StandardCharsets.UTF_8)).required("objective_count").asInt());
    }

    @Test public void strictIdsQuestionsThemesIntentAndPoliciesRejectWithoutRewritingSource() {
        for (int mutation = 0; mutation < 8; mutation++) {
            List<List<String>> changed = rows();
            switch (mutation) {
                case 0 -> changed.get(1).set(0, changed.get(0).get(0));
                case 1 -> changed.get(1).set(2, changed.get(0).get(2).toUpperCase(java.util.Locale.ROOT));
                case 2 -> changed.get(10).set(1, changed.get(0).get(1));
                case 3 -> changed.get(0).set(3, "CODE");
                case 4 -> changed.get(0).set(5, "APPROVAL_FROM_SOURCE_TEXT");
                case 5 -> changed.get(0).set(6, "DOWNLOAD_ALL");
                case 6 -> changed.get(0).set(2, "control\nquery");
                case 7 -> changed.get(0).set(0, "TR200-201");
                default -> throw new AssertionError();
            }
            byte[] original = csv(changed), before = original.clone();
            assertThrows(IllegalArgumentException.class, () -> prepare(original));
            assertArrayEquals(before, original);
        }
        assertThrows(IllegalArgumentException.class, () -> prepare(csv(rows().subList(0, 199))));
        List<List<String>> extra = rows(); extra.add(new ArrayList<>(extra.get(0)));
        assertThrows(IllegalArgumentException.class, () -> prepare(csv(extra)));
        assertThrows(IllegalArgumentException.class, () -> R200CampaignPreparation.prepare(csv(rows()), "technical-research-r200"));
        assertThrows(IllegalArgumentException.class, () -> R200CampaignPreparation.prepare(csv(rows()), "../campaign"));
    }

    @Test public void malformedUtf8QuotingHeaderAndBoundsFailClosed() {
        assertThrows(IllegalArgumentException.class, () -> prepare(new byte[] {(byte) 0xc3, 0x28}));
        assertThrows(IllegalArgumentException.class, () -> prepare(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> prepare(new byte[R200CampaignPreparation.MAX_CSV_BYTES + 1]));
        assertThrows(IllegalArgumentException.class, () -> prepare((HEADER + "\r\n\"unterminated").getBytes(StandardCharsets.UTF_8)));
        String valid = new String(csv(rows()), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> prepare(valid.replace("download_policy", "unknown_column").getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> prepare(valid.replaceFirst("\"TR200-001\"", "\"TR200-001\"x").getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> prepare(valid.replaceFirst("\r\n", "\r").getBytes(StandardCharsets.UTF_8)));
        List<List<String>> huge = rows(); huge.get(0).set(4, "x".repeat(2049));
        assertThrows(IllegalArgumentException.class, () -> prepare(csv(huge)));
    }
}
