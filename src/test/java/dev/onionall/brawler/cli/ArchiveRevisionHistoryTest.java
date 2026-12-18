package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>Проверяет границы истории и readback точных версий в настоящем локальном CLI.</b>
 *
 * <p>Использует только одноразовую H2 и синтетические документы. Сетевой
 * запрос или выполнение содержимого не входит в проверку.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class ArchiveRevisionHistoryTest {
    /** <b>Синтетический origin для локальной валидации URL.</b> */
    private static final String ORIGIN =
        "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/";

    /** <b>Одноразовый каталог на каждый сценарий.</b> */
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    /** <b>Проверяет 100/+1 версий HTML без увеличения числа URL.</b> */
    @Test public void htmlHistoryDoesNotReplaceTheSelectedSnapshot() throws Exception {
        checkHistoryBoundary(false);
    }

    /** <b>Проверяет 100/+1 версий Markdown без увеличения числа URL.</b> */
    @Test public void markdownHistoryDoesNotReplaceTheSelectedSnapshot() throws Exception {
        checkHistoryBoundary(true);
    }

    /**
     * <b>Проверяет ограничение проекции, продолжение и чтение старых байтов после reopen.</b>
     *
     * @param markdown использовать документ Markdown вместо HTML
     * @throws Exception при ошибке локального каталога или CLI
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private void checkHistoryBoundary(boolean markdown) throws Exception {
        Path archive = temporary.newFolder().toPath().resolve("catalog");
        var committed = new ArrayList<Map<String, Object>>();
        String job;
        try (var store = new ArchiveStore(archive)) {
            job = approved(store);
            for (int version = 0; version < 100; version++) {
                committed.add(importRevision(store, job, markdown, version));
            }
        }
        String page = (String) committed.getFirst().get("page_id");
        JsonNode exact = pageShow(archive, page);
        assertPreview(exact, false);
        assertTrue(exact.path("history_next_cursor").isNull());
        JsonNode exactHistory = cliOk(archive, "page", "history", page, "--limit", "100");
        assertEquals(exact.path("history"), exactHistory.path("history"));
        assertBoolean(exactHistory, "truncated", false);
        assertTrue(exactHistory.path("next_cursor").isNull());

        try (var store = new ArchiveStore(archive)) {
            committed.add(importRevision(store, job, markdown, 100));
            assertEquals(1L, store.job(job).get("archived_pages"));
        }
        Map<String, Object> newest = committed.getLast();
        JsonNode capped = pageShow(archive, page);
        assertPreview(capped, true);
        assertEquals(newest.get("snapshot_id"), capped.path("snapshot_id").asText());
        assertEquals(newest.get("content_hash"), capped.path("content_hash").asText());
        assertVerifiedContent(capped, markdown, 100);

        String cursor = capped.path("history_next_cursor").asText();
        assertEquals(capped.at("/history/99/snapshot_id").asText(), cursor);
        JsonNode rest = cliOk(archive, "page", "history", page, "--after", cursor, "--limit", "1");
        assertEquals(1, rest.path("history").size());
        assertEquals("LIVE_KEYSET", rest.path("view").asText());
        assertBoolean(rest, "truncated", false);
        assertTrue(rest.path("next_cursor").isNull());

        var yielded = new ArrayList<String>();
        for (JsonNode window : List.of(capped, rest)) {
            window.path("history").forEach(row -> yielded.add(row.path("snapshot_id").asText()));
        }
        var ordered = Comparator.<Map<String, Object>, Instant>comparing(
            record -> Instant.parse((String) record.get("recorded_at")))
            .thenComparing(record -> (String) record.get("snapshot_id"));
        assertEquals(committed.stream().sorted(ordered).map(record -> record.get("snapshot_id")).toList(), yielded);
        assertEquals(101, new HashSet<>(yielded).size());

        Map<String, Object> earlier = committed.getFirst();
        String earlierId = (String) earlier.get("snapshot_id");
        assertNotEquals(newest.get("snapshot_id"), earlierId);
        JsonNode pinned = cliOk(archive, "page", "show", page, "--snapshot", earlierId);
        assertEquals(earlierId, pinned.path("snapshot_id").asText());
        assertEquals(earlier.get("content_hash"), pinned.path("content_hash").asText());
        assertVerifiedContent(pinned, markdown, 0);
        assertEquals(capped.path("history"), pinned.path("history"));
        assertEquals(newest.get("snapshot_id"), pageShow(archive, page).path("snapshot_id").asText());
    }

    /** <b>Проверяет точность наносекунд и привязку курсора и версии к конкретной странице.</b> */
    @Test public void cursorKeepsNanosecondOrderAndRejectsForeignVersions() throws Exception {
        Path archive = temporary.newFolder().toPath().resolve("catalog");
        var revisions = new ArrayList<Map<String, Object>>();
        Map<String, Object> foreign;
        try (var store = new ArchiveStore(archive)) {
            String job = approved(store);
            for (int index = 0; index < 4; index++) {
                revisions.add(importRevision(store, job, false, index));
            }
            // A valid cursor from a different page must not be accepted.
            String otherJob = approved(store);
            foreign = importRevision(store, otherJob, false, 0);
        }

        String[] clocks = {
            "2024-01-01T00:00:00Z", "2024-01-01T00:00:00.000000001Z",
            "2023-12-31T19:00:00.000000001-05:00", "2024-01-01T00:00:00.000000011Z"
        };
        try (var db = DriverManager.getConnection(
                "jdbc:h2:file:" + archive.resolve("catalog") + ";AUTO_SERVER=FALSE", "sa", "");
             var update = db.prepareStatement("UPDATE snapshots SET recorded_at=? WHERE id=?")) {
            for (int index = 0; index < clocks.length; index++) {
                update.setString(1, clocks[index]);
                update.setString(2, (String) revisions.get(index).get("snapshot_id"));
                assertEquals(1, update.executeUpdate());
            }
        }

        String page = (String) revisions.getFirst().get("page_id");
        String tiedOne = (String) revisions.get(1).get("snapshot_id");
        String tiedTwo = (String) revisions.get(2).get("snapshot_id");
        String tieFirst = tiedOne.compareTo(tiedTwo) < 0 ? tiedOne : tiedTwo;
        String tieLast = tiedOne.compareTo(tiedTwo) < 0 ? tiedTwo : tiedOne;
        JsonNode first = cliOk(archive, "page", "history", page, "--limit", "2");
        assertEquals(revisions.getFirst().get("snapshot_id"), first.at("/history/0/snapshot_id").asText());
        assertEquals(tieFirst, first.at("/history/1/snapshot_id").asText());
        assertBoolean(first, "truncated", true);
        JsonNode second = cliOk(archive, "page", "history", page,
            "--limit", "2", "--after", first.path("next_cursor").asText());
        assertEquals(tieLast, second.at("/history/0/snapshot_id").asText());
        assertEquals(revisions.getLast().get("snapshot_id"), second.at("/history/1/snapshot_id").asText());
        assertBoolean(second, "truncated", false);

        String foreignSnapshot = (String) foreign.get("snapshot_id");
        assertNotEquals(0, cli(archive, "page", "history", page, "--after", foreignSnapshot).code());
        assertNotEquals(0, cli(archive, "page", "show", page, "--snapshot", foreignSnapshot).code());
        assertNotEquals(0, cli(archive, "page", "history", page, "--limit", "101").code());
    }

    /** <b>Отклоняет повреждённый старый blob, не подменяя его проверенной текущей версией.</b> */
    @Test public void historicalBlobCorruptionIsNotMaskedByValidLatest() throws Exception {
        for (boolean markdown : List.of(false, true)) {
            Path archive = temporary.newFolder().toPath().resolve("catalog");
            Map<String, Object> earlier;
            Map<String, Object> latest;
            try (var store = new ArchiveStore(archive)) {
                String job = approved(store);
                earlier = importRevision(store, job, markdown, 0);
                latest = importRevision(store, job, markdown, 1);
            }
            String page = (String) earlier.get("page_id");
            String pin = (String) earlier.get("snapshot_id");
            // Same byte count, different SHA-256: a length-only check cannot pass.
            byte[] damaged = fixtureBytes(markdown, 0);
            damaged[damaged.length - 2] ^= 1;
            Files.write(Path.of((String) earlier.get("storage_location")), damaged);

            Result rejected = cli(archive, "page", "show", page, "--snapshot", pin);
            assertNotEquals(0, rejected.code());
            assertFalse(rejected.output().contains("Fixture revision 0."));
            JsonNode current = pageShow(archive, page);
            assertEquals(latest.get("snapshot_id"), current.path("snapshot_id").asText());
            assertVerifiedContent(current, markdown, 1);
        }
    }

    /** <b>Утверждает синтетический одностраничный план только для ручного импорта.</b> */
    private static String approved(ArchiveStore store) throws Exception {
        String job = (String) store.createPlan(List.of(ORIGIN), 0, 1, null).get("plan_id");
        store.approvePlan(job);
        return job;
    }

    /** <b>Импортирует новую версию того же URL посредством production API.</b> */
    private static Map<String, Object> importRevision(ArchiveStore store, String job, boolean markdown, int version)
            throws Exception {
        byte[] source = fixtureBytes(markdown, version);
        return markdown ? store.importDocument(job, ORIGIN, "text/markdown", source)
            : store.importHtml(job, ORIGIN, source, List.of());
    }

    /** <b>Воссоздаёт исходные байты независимо от каталога и ответа CLI.</b> */
    private static byte[] fixtureBytes(boolean markdown, int version) {
        String body = "Fixture revision " + version + ".";
        String source = markdown ? "# " + body + "\n"
            : "<!doctype html><html><body>" + body + "</body></html>";
        return source.getBytes(StandardCharsets.UTF_8);
    }

    /** <b>Проверяет cap и явный признак живой выдачи.</b> */
    private static void assertPreview(JsonNode page, boolean truncated) {
        assertEquals(100, page.path("history").size());
        assertEquals(100, page.path("history_limit").asInt(-1));
        assertEquals("LIVE_KEYSET", page.path("history_view").asText());
        assertBoolean(page, "history_truncated", truncated);
    }

    /** <b>Проверяет точный текст, источник на диске и собственный SHA-256 исходных байтов.</b> */
    private static void assertVerifiedContent(JsonNode page, boolean markdown, int version) throws Exception {
        String body = "Fixture revision " + version + ".";
        assertEquals(markdown ? "# " + body + "\n" : body,
            page.path(markdown ? "source_text" : "text").asText());
        byte[] expected = fixtureBytes(markdown, version);
        String expectedDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expected));
        assertEquals(expectedDigest, page.path("content_hash").asText());
        assertArrayEquals(expected, Files.readAllBytes(Path.of(page.path("storage_location").asText())));
    }

    /** <b>Не принимает отсутствующий или строковый признак за Boolean.</b> */
    private static void assertBoolean(JsonNode result, String key, boolean expected) {
        JsonNode value = result.path(key);
        assertTrue(key + " must be a boolean", value.isBoolean());
        assertEquals(key, expected, value.booleanValue());
    }

    /** <b>Читает текущую версию через публичный CLI.</b> */
    private static JsonNode pageShow(Path archive, String page) throws Exception {
        return cliOk(archive, "page", "show", page);
    }

    /** <b>Проверяет успешное завершение CLI и разбирает его JSON.</b> */
    private static JsonNode cliOk(Path archive, String... command) throws Exception {
        Result result = cli(archive, command);
        assertEquals(result.output() + "\n" + result.errors(), 0, result.code());
        assertEquals("", result.errors());
        return new ObjectMapper().readTree(result.output());
    }

    /** <b>Вызывает публичный CLI и запрещает любой fetch.</b> */
    private static Result cli(Path archive, String... command) throws Exception {
        var args = new ArrayList<>(List.of("--json", "--archive-dir", archive.toString()));
        args.addAll(List.of(command));
        var output = new StringWriter();
        var errors = new StringWriter();
        int code = Onionall.execute(args.toArray(String[]::new), new PrintWriter(output, true),
            new PrintWriter(errors, true), false, Map.of(),
            (config, url) -> { throw new AssertionError("Archive history fixture must not fetch: " + url); });
        return new Result(code, output.toString(), errors.toString());
    }

    /**
     * <b>Наблюдаемый результат одного вызова CLI.</b>
     *
     * @param code код возврата
     * @param output стандартный вывод
     * @param errors диагностический вывод
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private record Result(int code, String output, String errors) {}
}
