package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>Проверяет, что research CLI сохраняет признак усечения архива.</b>
 *
 * <p>Использует реальный одноразовый каталог H2, не обращаясь к сети.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class ResearchWindowCoverageTest {
    /** Синтетический origin для локальной валидации URL. */
    private static final String ORIGIN =
        "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";
    /** Одноразовый каталог. */
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    /** Ровно заполненные окна полны; 101-е наблюдение усекает только окно ссылок. */
    @Test public void planResultsLinksAndFilesUseTheArchiveCoverage() throws Exception {
        Path archive = temporary.newFolder().toPath().resolve("catalog");
        String job;
        try (var store = new ArchiveStore(archive)) {
            job = (String) store.createPlan(List.of(ORIGIN), 0, 100, null).get("plan_id");
            store.approvePlan(job);
            var links = IntStream.range(0, 100)
                .mapToObj(index -> metadataLink(index, "2020-01-01T00:00:00Z"))
                .toList();
            store.importHtml(job, ORIGIN, html("first version"), links);
            for (int index = 1; index < 100; index++) {
                store.importHtml(job, ORIGIN + "page-" + index, html("local fixture"), List.of());
            }
            assertEquals(false, store.links(job, 100).get("truncated"));
            assertEquals(false, store.pages(job, 100).get("truncated"));
        }

        JsonNode results = research(archive, job, "results");
        JsonNode links = research(archive, job, "links");
        JsonNode files = research(archive, job, "files");
        assertEquals(100, results.path("pages").size());
        assertEquals(100, links.path("links").size());
        assertEquals(100, files.path("file_candidates").size());
        assertBoolean(results, "pages_may_be_truncated", false);
        assertBoolean(results, "links_may_be_truncated", false);
        assertBoolean(links, "may_be_truncated", false);
        assertBoolean(files, "may_be_truncated", false);

        try (var store = new ArchiveStore(archive)) {
            store.importHtml(job, ORIGIN, html("new version of the same page"),
                List.of(metadataLink(100, "2020-01-02T00:00:00Z")));
            assertEquals(true, store.links(job, 100).get("truncated"));
            assertEquals(false, store.pages(job, 100).get("truncated"));
        }

        JsonNode boundedResults = research(archive, job, "results");
        JsonNode boundedLinks = research(archive, job, "links");
        JsonNode boundedFiles = research(archive, job, "files");
        assertEquals(100, boundedResults.path("pages").size());
        assertEquals(links.path("links"), boundedLinks.path("links"));
        assertEquals(files.path("file_candidates"), boundedFiles.path("file_candidates"));
        assertBoolean(boundedResults, "pages_may_be_truncated", false);
        assertBoolean(boundedResults, "links_may_be_truncated", true);
        assertBoolean(boundedLinks, "may_be_truncated", true);
        assertBoolean(boundedFiles, "may_be_truncated", true);
        assertEquals(0, boundedFiles.path("binary_downloads").asInt(-1));
    }

    /** Делает метаданные синтетической ссылки, не создавая файл. */
    private static Map<String, Object> metadataLink(int index, String observedAt) {
        return Map.of("target_url", ORIGIN + "fixture-" + index + ".zip",
            "disposition", "METADATA_ONLY", "discovered_at", observedAt);
    }

    /** Кодирует минимальный HTML для прямого локального импорта. */
    private static byte[] html(String body) {
        return ("<!doctype html><html><body>" + body + "</body></html>").getBytes(StandardCharsets.UTF_8);
    }

    /** Вызывает публичный CLI с проверкой кода выхода и запретом fetch. */
    private static JsonNode research(Path archive, String job, String command) throws Exception {
        var args = List.of("--json", "--archive-dir", archive.toString(), "research", command, job);
        var output = new StringWriter();
        var errors = new StringWriter();
        int code = Onionall.execute(args.toArray(String[]::new), new PrintWriter(output, true),
            new PrintWriter(errors, true), false, Map.of(),
            (config, url) -> { throw new AssertionError("Offline fixture must not fetch: " + url); });
        assertEquals(output + "\n" + errors, 0, code);
        assertEquals("", errors.toString());
        return new ObjectMapper().readTree(output.toString());
    }

    /** Проверяет явный Boolean, а не значение по умолчанию для отсутствующего поля. */
    private static void assertBoolean(JsonNode document, String field, boolean expected) {
        JsonNode value = document.path(field);
        assertTrue(field + " must be a boolean", value.isBoolean());
        assertEquals(field, expected, value.booleanValue());
    }
}
