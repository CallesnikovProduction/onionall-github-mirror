package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>Проверяет полноту ограниченной выборки локального каталога через CLI.</b>
 *
 * <p>Сохраняет синтетические документы в одноразовой H2. Не запускает
 * обход и запрещает сетевой вызов из CLI.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class ArchiveTruncationContractTest {
    /** Синтетический seed: используется только для валидации URL. */
    private static final String ORIGIN =
        "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";
    /** Буквальная подстрока одновременно для HTML и Markdown. */
    private static final String TOPIC = "Window marker";
    /** Запрос с проверкой версии, а не простым поиском подстроки. */
    private static final String VERSION_QUERY = "Java 25 " + TOPIC + " documentation";

    /** Изолированный каталог на каждый тест. */
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    /** Ровно N строк дают false; смесь N+1 строк не меняет порядок префикса. */
    @Test public void mergedCatalogWindowDistinguishesExactSizeAndOverflow() throws Exception {
        Path archive = temporary.newFolder().toPath().resolve("catalog");
        String job;
        try (var store = new ArchiveStore(archive)) {
            job = approvedPlan(store, "mixed", 3);
            importHtml(store, job, "html-one", TOPIC);
        }

        JsonNode only = cli(archive, "search-local", TOPIC, "--job", job, "--limit", "1");
        assertEquals(1, only.path("results").size());
        assertEquals(ORIGIN + "html-one", only.at("/results/0/canonical_url").asText());
        assertBoolean(only, "truncated", false);
        assertBoolean(cli(archive, "research", "search", "--query", TOPIC, "--job", job,
            "--limit", "1"), "may_be_truncated", false);

        try (var store = new ArchiveStore(archive)) {
            store.importDocument(job, ORIGIN + "markdown-one", "text/markdown",
                ("# " + TOPIC + "\n\nSynthetic text.\n").getBytes(StandardCharsets.UTF_8));
            importHtml(store, job, "html-two", TOPIC);
        }
        JsonNode exact = cli(archive, "search-local", TOPIC, "--job", job, "--limit", "3");
        JsonNode capped = cli(archive, "search-local", TOPIC, "--job", job, "--limit", "2");
        assertEquals(3, exact.path("results").size());
        assertEquals(2, capped.path("results").size());
        assertTrue(exact.path("results").toString().contains(ORIGIN + "markdown-one"));
        assertBoolean(exact, "truncated", false);
        assertBoolean(capped, "truncated", true);
        assertEquals(exact.at("/results/0"), capped.at("/results/0"));
        assertEquals(exact.at("/results/1"), capped.at("/results/1"));

        JsonNode researchExact = cli(archive, "research", "search", "--query", TOPIC,
            "--job", job, "--limit", "3");
        assertEquals(exact.path("results"), researchExact.path("results"));
        assertBoolean(researchExact, "truncated", false);
        assertBoolean(researchExact, "may_be_truncated", false);
    }

    /** Кандидат за пределом окна делает полноту неизвестной, а не отрицательной. */
    @Test public void versionedSearchMarksCompletenessUnknownBeyondCandidateCap() throws Exception {
        Path archive = temporary.newFolder().toPath().resolve("catalog");
        String firstJob;
        try (var store = new ArchiveStore(archive)) {
            firstJob = approvedPlan(store, "older", 51);
            // Only this record has the requested edition, and it is stored first.
            importHtml(store, firstJob, "qualified", "JDK 25 " + TOPIC);
            String secondJob = approvedPlan(store, "newer", 50);
            assertNotEquals(firstJob, secondJob);
            for (int index = 0; index < 50; index++) {
                importHtml(store, firstJob, "first-" + index, "JDK 21 " + TOPIC);
                importHtml(store, secondJob, "second-" + index, "JDK 21 " + TOPIC);
            }
        }

        JsonNode exact = cli(archive, "research", "search", "--query", VERSION_QUERY,
            "--job", firstJob, "--limit", "1");
        assertEquals("jvm-release", exact.path("search_mode").asText());
        assertEquals(51, exact.path("examined_candidates").asInt(-1));
        assertEquals(1, exact.path("results").size());
        assertEquals(ORIGIN + "qualified", exact.at("/results/0/canonical_url").asText());
        assertBoolean(exact, "candidate_may_be_truncated", false);
        assertBoolean(exact, "may_be_truncated", false);
        assertBoolean(exact, "truncated", false);

        JsonNode capped = cli(archive, "research", "search", "--query", VERSION_QUERY, "--limit", "1");
        assertEquals("jvm-release", capped.path("search_mode").asText());
        assertEquals(100, capped.path("candidate_limit").asInt(-1));
        assertEquals(100, capped.path("examined_candidates").asInt(-1));
        assertEquals(0, capped.path("results").size());
        assertBoolean(capped, "candidate_may_be_truncated", true);
        assertBoolean(capped, "may_be_truncated", true);
        assertTrue("truncated must be present and explicitly unknown", capped.path("truncated").isNull());
        assertEquals(0, capped.path("network_requests").asInt(-1));
    }

    /** Создаёт и утверждает план только для локального импорта фикстуры. */
    private static String approvedPlan(ArchiveStore store, String seed, int budget) throws Exception {
        String job = (String) store.createPlan(List.of(ORIGIN + seed), 0, budget, null).get("plan_id");
        store.approvePlan(job);
        return job;
    }

    /** Сохраняет минимальный документ вместо сетевой загрузки. */
    private static void importHtml(ArchiveStore store, String job, String path, String title) throws Exception {
        var html = ("<!doctype html><html><title>" + title + "</title><body>Synthetic sample.</body></html>")
            .getBytes(StandardCharsets.UTF_8);
        store.importHtml(job, ORIGIN + path, html, List.of());
    }

    /** Вызывает настоящий CLI, проверяет завершение и возвращает его JSON. */
    private static JsonNode cli(Path archive, String... command) throws Exception {
        var args = new ArrayList<>(List.of("--json", "--archive-dir", archive.toString()));
        args.addAll(List.of(command));
        var output = new StringWriter();
        var errors = new StringWriter();
        int code = Onionall.execute(args.toArray(String[]::new), new PrintWriter(output, true),
            new PrintWriter(errors, true), false, Map.of(),
            (config, url) -> { throw new AssertionError("Local archive test must not fetch: " + url); });
        assertEquals(output + "\n" + errors, 0, code);
        assertEquals("", errors.toString());
        return new ObjectMapper().readTree(output.toString());
    }

    /** Не принимает отсутствующие, null или строковые значения за Boolean. */
    private static void assertBoolean(JsonNode response, String key, boolean expected) {
        JsonNode value = response.path(key);
        assertTrue(key + " must be a boolean: " + response, value.isBoolean());
        assertEquals(key, expected, value.booleanValue());
    }
}
