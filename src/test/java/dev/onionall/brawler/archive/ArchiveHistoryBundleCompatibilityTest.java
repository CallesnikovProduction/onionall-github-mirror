package dev.onionall.brawler.archive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

/**
 * <b>Проверяет совместимость bundle с ограниченной историей HTML и Markdown.</b>
 *
 * <p>Пишет версии только через ArchiveStore в отдельную H2, повторно открывает
 * каталог и сравнивает выбранную версию, содержимое файлов и обещания полноты.</p>
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class ArchiveHistoryBundleCompatibilityTest {
    private static final String ORIGIN =
            "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";
    private static final int REVISIONS = 102;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * <b>Ограничение истории не меняет выбранный snapshot и не теряет source bytes.</b>
     *
     * @throws Exception если каталог или публикация не проходят условия проверки
     */
    @Test public void boundedHistorySurvivesVerifiedExportAcrossReopen() throws Exception {
        Path temp = Files.createTempDirectory("archive-versioned-bundle-");
        Path catalog = temp.resolve("catalog");
        Path firstOutput = temp.resolve("bundle-first");
        Path secondOutput = temp.resolve("bundle-second");
        String job;
        Map<String, Map<String, Object>> expected = new HashMap<>();
        Map<String, byte[]> sourceBytes = new HashMap<>();
        try (ArchiveStore archive = new ArchiveStore(catalog)) {
            job = (String) archive.createPlan(List.of(ORIGIN), 2, 2,
                    "controlled-history-bundle-fixture").get("plan_id");
            archive.approvePlan(job);
            for (int i = 1; i <= REVISIONS; i++) {
                byte[] html = ("<html><title>History fixture HTML " + i
                        + "</title><body><p>HTML revision " + i + ".</p></body></html>")
                        .getBytes(StandardCharsets.UTF_8);
                byte[] markdown = ("# History fixture MD " + i + "\r\n\r\n"
                        + "Revision " + i + " with UTF-8 🧅.\r\n").getBytes(StandardCharsets.UTF_8);
                expected.put("HTML", archive.importHtml(job, ORIGIN + "entry",
                        html, List.of()));
                expected.put("MARKDOWN", archive.importDocument(job, ORIGIN + "entry.md",
                        "text/markdown; charset=UTF-8", markdown));
                sourceBytes.put("HTML", html);
                sourceBytes.put("MARKDOWN", markdown);
            }
            assertEquals(2L, archive.job(job).get("archived_pages"));
        }

        try (ArchiveStore archive = new ArchiveStore(catalog)) {
            archive.exportResearch(job, firstOutput, 2);
        }
        try (ArchiveStore archive = new ArchiveStore(catalog)) {
            archive.exportResearch(job, secondOutput, 2);
        }

        JsonNode manifest = mapper.readTree(firstOutput.resolve("manifest.json").toFile());
        JsonNode repeatManifest = mapper.readTree(secondOutput.resolve("manifest.json").toFile());
        assertEquals(1, manifest.path("schema_version").asInt());
        assertEquals(job, manifest.path("job_id").asText());
        assertEquals(2, manifest.path("document_count").asInt());
        assertTrue("document-window flag must remain explicit", manifest.path("truncated").isBoolean());
        assertFalse("revision truncation is independent of omitted documents", manifest.path("truncated").asBoolean());
        assertEquals(manifest.path("documents"), repeatManifest.path("documents"));
        assertTrue(Files.isRegularFile(firstOutput.resolve("research-index.md")));
        assertFalse(Files.exists(firstOutput.resolve("INCOMPLETE")));
        assertEquals(2, manifest.path("documents").size());

        for (JsonNode entry : manifest.path("documents")) {
            String format = entry.path("document_format").asText();
            Map<String, Object> selected = expected.get(format);
            assertNotNull("bundle omitted known format identity: " + format, selected);
            String snapshot = (String) selected.get("snapshot_id");
            byte[] original = sourceBytes.get(format);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
            assertEquals(selected.get("content_hash"), digest);
            assertEquals(selected.get("page_id"), entry.path("document_id").asText());
            assertEquals(snapshot, entry.path("snapshot_id").asText());
            assertEquals(digest, entry.path("content_hash").asText());
            String jsonName = entry.path("json").asText();
            String markdownName = entry.path("markdown").asText();
            JsonNode evidence = mapper.readTree(firstOutput.resolve(jsonName).toFile());
            assertEquals(snapshot, evidence.path("snapshot_id").asText());
            assertEquals(digest, evidence.path("content_hash").asText());
            assertEquals("MANUAL_IMPORT", evidence.path("source_kind").asText());
            assertTrue(evidence.path("fetched_at").isNull());
            assertEquals(selected.get("recorded_at"), evidence.path("recorded_at").asText());
            assertTrue("legacy embedded history remains an array", evidence.path("history").isArray());
            assertEquals("bundle must keep the same bounded inline history", 100, evidence.path("history").size());
            assertEquals(100, evidence.path("history_limit").asInt());
            assertTrue("embedded history must declare that more history exists",
                    evidence.path("history_truncated").asBoolean(false));
            assertEquals("LIVE_KEYSET", evidence.path("history_view").asText());
            assertEquals("the bundle cursor refers to the last included revision",
                    evidence.path("history").get(99).path("snapshot_id").asText(),
                    evidence.path("history_next_cursor").asText());
            assertEquals(evidence, mapper.readTree(secondOutput.resolve(jsonName).toFile()));

            String markdown = Files.readString(firstOutput.resolve(markdownName));
            assertTrue(markdown.contains("snapshot_id: \"" + snapshot + "\""));
            assertTrue(markdown.contains("content_hash: \"" + digest + "\""));
            assertEquals(markdown, Files.readString(secondOutput.resolve(markdownName)));
            assertArrayEquals("stored source bytes unchanged", original,
                    Files.readAllBytes(Path.of((String) selected.get("storage_location"))));
            if ("MARKDOWN".equals(format)) {
                String rawName = jsonName.substring(0, jsonName.length() - ".json".length()) + ".source.txt";
                assertArrayEquals("Markdown source keeps CRLF and UTF-8 bytes", original,
                        Files.readAllBytes(firstOutput.resolve(rawName)));
                assertArrayEquals(original, Files.readAllBytes(secondOutput.resolve(rawName)));
            }
        }
    }
}
