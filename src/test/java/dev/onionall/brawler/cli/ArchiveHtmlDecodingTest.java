package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveParseFilter;
import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.content.HtmlDecoding;
import dev.onionall.brawler.tools.OnionSmoke;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.stormcrawler.Metadata;
import org.apache.stormcrawler.parse.ParseResult;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * <b>Проверяет декодирование не-UTF-8 HTML без изменения raw evidence.</b>
 *
 * <p>Проводит архивные наблюдения до локального CLI поиска, не выполняя fetch.
 *
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public class ArchiveHtmlDecodingTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private static final Charset CP1251 = Charset.forName("windows-1251");
    private static final String URL = OnionSmoke.URL;

    @Test public void httpCharsetWinsOverMetaAndBomWinsOverHttpCharset() throws Exception {
        byte[] conflictingMeta = ("<html><meta charset=utf-8><title>Страница</title>"
            + "<a href='/раздел'>Раздел</a>").getBytes(CP1251);
        var http = HtmlDecoding.parse(conflictingMeta, URL, 131072, "text/html; Charset=\"Windows-1251\"");
        assertEquals("Страница", http.title());
        assertEquals("/раздел", http.selectFirst("a").attr("href"));

        byte[] bom = ("\uFEFF<html><meta charset=windows-1251><title>Заголовок</title>"
            + "<a href='/шрифт'>Шрифт</a>").getBytes(StandardCharsets.UTF_8);
        var bomDocument = HtmlDecoding.parse(bom, URL, 131072, "text/html; charset=windows-1251");
        assertEquals(StandardCharsets.UTF_8, bomDocument.charset());
        assertEquals("Заголовок", bomDocument.title());
        assertEquals("/шрифт", bomDocument.selectFirst("a").attr("href"));
    }

    @Test public void unknownHttpCharsetConsultsMetaWithinTheByteLimit() throws Exception {
        byte[] html = "<html><meta charset=windows-1251><title>Архив</title>".getBytes(CP1251);
        assertEquals("Архив", HtmlDecoding.parse(html, URL, html.length, "text/html; charset=x-not-a-real-charset").title());
        assertThrows(IOException.class, () -> HtmlDecoding.parse(html, URL, html.length - 1, null));
        byte[] utf8 = "<html><title>Без метки</title>".getBytes(StandardCharsets.UTF_8);
        assertEquals("Без метки", HtmlDecoding.parse(utf8, URL, utf8.length, null).title());
    }

    @Test public void crawledHttpCharsetProducesSearchableTextAndPreservesOriginalBytes() throws Exception {
        Path root = temporary.newFolder().toPath();
        String id = approved(root);
        var filter = new ArchiveParseFilter();
        filter.configure(Map.of(
            "archive.root", root.toString(), "archive.job.id", id,
            "protocol.md.prefix", "protocol.",
            "http.protocol.implementation", "dev.onionall.brawler.tor.TorProtocol",
            "https.protocol.implementation", "dev.onionall.brawler.tor.TorProtocol",
            "tor.mode", "ONLY", "tor.socks.host", "127.0.0.1", "tor.socks.port", 1,
            "tor.allowed.hosts", List.of(OnionSmoke.HOST)),
            new ObjectMapper().createObjectNode(), "Archive");
        var parse = new ParseResult(List.of());
        var md = new Metadata();
        md.setValue("fetch.statusCode", "200");
        md.setValue("protocol.content-type", "text/html; charset=Windows-1251");
        parse.get(URL).setMetadata(md);
        byte[] raw = "<html><title>Наблюдение</title><p>Содержимое каталога</p></html>".getBytes(CP1251);
        filter.filter(URL, raw, null, parse);

        assertEquals("true", md.getFirstValue("archive.committed"));
        JsonNode rows = cli(root, "search-local", "Содержимое", "--job", id).path("results");
        assertEquals(1, rows.size());
        assertEquals("Наблюдение", rows.get(0).path("title").asText());
        assertEquals(md.getFirstValue("archive.page.id"), rows.get(0).path("page_id").asText());
        assertArrayEquals(raw, Files.readAllBytes(Path.of(rows.get(0).path("storage_location").asText())));
    }

    @Test public void manualMetaCharsetSurvivesImportAndCatalogReopen() throws Exception {
        Path root = temporary.newFolder().toPath();
        String id = approved(root);
        Path file = root.resolve("offline.html");
        byte[] raw = "<html><meta charset=windows-1251><title>Библиотека</title><p>Запись оглавления</p>".getBytes(CP1251);
        Files.write(file, raw);
        cli(root, "archive", "import", file.toString(), "--plan", id, "--url", URL);
        JsonNode rows = cli(root, "search-local", "оглавления", "--job", id).path("results");
        assertEquals(1, rows.size());
        assertEquals("Библиотека", rows.get(0).path("title").asText());
        assertEquals("MANUAL_IMPORT", rows.get(0).path("source_kind").asText());
        assertArrayEquals(raw, Files.readAllBytes(Path.of(rows.get(0).path("storage_location").asText())));
    }

    /**
     * <b>Создаёт допустимый план исключительно в локальном каталоге fixture.</b>
     *
     * @param root каталог fixture
     * @return ID утверждённого плана
     * @throws IOException если каталог недоступен
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static String approved(Path root) throws IOException {
        try (var store = new ArchiveStore(root)) {
            String id = (String) store.createPlan(List.of(URL), 1, 2, "charset-fixture").get("plan_id");
            store.approvePlan(id);
            return id;
        }
    }

    /**
     * <b>Запускает реальную локальную CLI-команду с запретом fetch.</b>
     *
     * @param root каталог fixture
     * @param command команда и аргументы
     * @return JSON-ответ успешного локального вызова
     * @throws IOException при некорректном JSON
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private static JsonNode cli(Path root, String... command) throws IOException {
        var args = new ArrayList<>(List.of("--json", "--archive-dir", root.toString()));
        args.addAll(List.of(command));
        var out = new StringWriter();
        var err = new StringWriter();
        int code = Onionall.execute(args.toArray(String[]::new), new PrintWriter(out, true),
            new PrintWriter(err, true), false, Map.of(),
            (config, url) -> { throw new AssertionError("HTML decoding tests must not fetch"); });
        assertEquals(err + "\n" + out, 0, code);
        return new ObjectMapper().readTree(out.toString());
    }
}
