package dev.onionall.brawler.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import dev.onionall.brawler.discovery.DiscoveryPlanner;
import dev.onionall.brawler.tools.OnionSmoke;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** <b>Проверяет query-only ссылки на входах локального импорта и discovery.</b> */
public final class QueryReferenceBoundaryTest {
    private static final String BASE = "http://" + OnionSmoke.HOST + "/thread/read?page=1";
    private static final String NEXT = "http://" + OnionSmoke.HOST + "/thread/read?page=2";

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void archiveImportKeepsTheDocumentPathForQueryOnlyLink() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Path catalog = directory.resolve("catalog");
        String job = cli(catalog, "crawl", "plan", "--seed", BASE,
                "--depth", "1", "--max-pages", "3").path("plan_id").asText();
        cli(catalog, "crawl", "approve", job);
        Path html = directory.resolve("thread.html");
        Files.writeString(html, "<!doctype html><title>Local thread</title><p><a href='?page=2'>Next</a></p>");
        cli(catalog, "archive", "import", html.toString(), "--plan", job, "--url", BASE);
        try (var store = new ArchiveStore(catalog)) {
            var links = (List<?>) store.links(job, 10).get("links");
            assertEquals(1, links.size());
            var edge = (Map<?, ?>) links.getFirst();
            assertEquals(NEXT, edge.get("target_url"));
            assertEquals("MANUAL_UNSCHEDULED", edge.get("disposition"));
        }
    }

    @Test
    public void localDiscoveryKeepsTheDocumentPathForQueryOnlyLink() {
        var config = Map.<String, Object>of("tor.mode", "ONLY",
                "tor.socks.host", "127.0.0.1", "tor.socks.port", 1,
                "tor.allowed.hosts", List.of(OnionSmoke.HOST));
        var planner = new DiscoveryPlanner(config, 3, 1, 10);
        var edge = planner.discover(BASE, 0, List.of("?page=2")).getFirst();
        assertEquals(NEXT, edge.getTarget());
        assertEquals("ADMITTED", edge.getResult());
    }

    private static JsonNode cli(Path catalog, String... command) throws Exception {
        var args = new ArrayList<>(List.of("--archive-dir", catalog.toString(), "--json"));
        args.addAll(List.of(command));
        var out = new StringWriter();
        var err = new StringWriter();
        int exit = Onionall.execute(args.toArray(String[]::new), new PrintWriter(out, true),
                new PrintWriter(err, true), false, Map.of("NO_COLOR", "1"),
                (config, url) -> { throw new AssertionError("This fixture must stay offline"); });
        assertEquals(out + err.toString(), 0, exit);
        assertTrue(err.toString(), err.toString().isBlank());
        return new ObjectMapper().readTree(out.toString());
    }
}
