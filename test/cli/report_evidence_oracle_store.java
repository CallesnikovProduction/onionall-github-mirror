import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Independent witness for a small, closed qualification fixture. Reads a disposable copy of
 * its catalog with JDBC in read-only mode and applies the locator's named JSoup projection to
 * immutable bytes. The classpath contains third-party jars only and never starts the application.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
class ReportEvidenceOracleStore {
    public static void main(String[] args) throws Exception {
        Path database = Path.of(args[0]).toAbsolutePath();
        Path objects = Path.of(args[1]).toRealPath();
        try (Connection db = DriverManager.getConnection(
                "jdbc:h2:file:" + database + ";IFEXISTS=TRUE;ACCESS_MODE_DATA=r", "sa", "")) {
            List<Map<String, Object>> snapshots = rows(db, """
                    SELECT 'HTML' document_format, s.id snapshot_id, p.id page_id, p.job_id, p.latest_snapshot, p.canonical_url,
                           s.source_url, s.source_kind, s.content_hash, s.content_size, s.http_status,
                           s.fetched_at, s.recorded_at, s.extracted_text, j.approved
                    FROM snapshots s JOIN pages p ON p.id=s.page_id JOIN crawl_plans j ON j.id=p.job_id
                    UNION ALL
                    SELECT s.document_format, s.id, p.id, p.job_id, p.latest_version, p.canonical_url,
                           s.source_url, s.source_kind, s.content_hash, s.content_size, s.http_status,
                           s.fetched_at, s.recorded_at, s.extracted_text, j.approved
                    FROM archive_document_versions_v1 s JOIN archive_document_pages_v1 p ON p.id=s.page_id
                    JOIN crawl_plans j ON j.id=p.job_id ORDER BY page_id, snapshot_id
                    """);
            for (Map<String, Object> row : snapshots) {
                String digest = (String) row.get("content_hash");
                if (!digest.matches("[0-9a-f]{64}")) {
                    throw new IllegalArgumentException("Invalid stored digest");
                }
                boolean html = switch ((String) row.get("document_format")) {
                    case "HTML" -> true;
                    case "MARKDOWN", "PLAIN_TEXT" -> false;
                    default -> throw new IllegalStateException("Unexpected document format");
                };
                Path file = objects.resolve(digest + (html ? ".html" : ".txt"));
                int size = ((Number) row.get("content_size")).intValue();
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || size < 1 || size > 131072
                        || Files.size(file) != size) {
                    throw new IllegalStateException("Missing or inconsistent fixture blob");
                }
                byte[] raw = Files.readAllBytes(file);
                String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
                String projection = html ? Jsoup.parse(new String(raw, StandardCharsets.UTF_8)).text()
                        : StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
                if (!actual.equals(digest) || !projection.equals(row.get("extracted_text"))) {
                    throw new IllegalStateException("Stored digest or text differs from immutable fixture bytes");
                }
            }
            List<Map<String, Object>> edges = rows(db, """
                    SELECT l.snapshot_id, l.ordinal, l.source_url, l.target_url, l.disposition,
                           l.discovered_at, l.discovery_time_basis, s.page_id source_page_id, p.job_id,
                           t.id target_page_id
                    FROM page_links l JOIN snapshots s ON s.id=l.snapshot_id JOIN pages p ON p.id=s.page_id
                    LEFT JOIN pages t ON t.job_id=p.job_id AND t.canonical_url=l.target_url
                    ORDER BY l.snapshot_id, l.ordinal
                    """);
            var mapper = new ObjectMapper();
            var files = mapper.createArrayNode();
            try (var query = db.prepareStatement("SELECT document_json FROM research_sessions_v1 WHERE session_id=?")) {
                query.setString(1, "6a27b771-8b71-4f34-9149-a2d6fde1702d");
                try (var result = query.executeQuery()) {
                    if (result.next()) {
                        var registry = mapper.readTree(result.getString(1));
                        var entries = registry.path("files");
                        if (!"controlled-files-v1".equals(registry.path("kind").asText())
                                || !entries.isArray() || entries.size() > 200) {
                            throw new IllegalStateException("Unexpected file manifest in fixture");
                        }
                        for (var entry : entries) {
                            var selected = files.addObject();
                            for (String key : List.of("file_id", "job_id", "source_page_id", "source_url", "target_url",
                                    "provenance", "state", "approval", "sha256", "size", "object", "content_type",
                                    "file_source_kind", "downloaded")) {
                                selected.set(key, entry.path(key));
                            }
                        }
                    }
                }
            }
            System.out.println(mapper.writeValueAsString(Map.of("snapshots", snapshots, "edges", edges, "files", files)));
        }
    }

    private static List<Map<String, Object>> rows(Connection db, String sql) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (var statement = db.createStatement(); var result = statement.executeQuery(sql)) {
            var columns = result.getMetaData();
            while (result.next()) {
                if (rows.size() >= 512) {
                    throw new IllegalStateException("Expected a small evidence fixture");
                }
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= columns.getColumnCount(); i++) {
                    String name = columns.getColumnLabel(i).toLowerCase(Locale.ROOT);
                    row.put(name, name.equals("extracted_text") ? result.getString(i) : result.getObject(i));
                }
                rows.add(row);
            }
        }
        return rows;
    }
}
