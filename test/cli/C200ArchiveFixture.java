import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onionall.brawler.archive.ArchiveStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Source-mode disposable corpus builder using the real archive API. All HTML is
 * generated here, imported as MANUAL_IMPORT, and independently hashed. No requests,
 * source approval, schema changes or capacity overrides are performed.
 * Authors: Стефан Колесников and GPT-6.1 Sol.
 */
class C200ArchiveFixture {
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--verify-catalog")) {
            var json = new ObjectMapper();
            Path index = Path.of(args[1]).toAbsolutePath().normalize();
            var metadata = json.readTree(index.toFile());
            byte[] bytes = Files.readAllBytes(index.resolveSibling("document-hashes.json"));
            if (!metadata.path("complete").asBoolean() || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).equals(metadata.path("documents_manifest_sha256").asText())) throw new AssertionError("Manifest identity mismatch");
            var manifest = json.readTree(bytes);
            if (manifest.size() != metadata.path("requested_documents").asInt() || manifest.size() != metadata.path("imported_documents").asInt()) throw new AssertionError("Manifest count mismatch");
            var expected = new HashSet<Map<String, Object>>();
            var jobs = new HashSet<String>();
            var pages = new HashSet<String>();
            var snapshots = new HashSet<String>();
            var urls = new HashSet<String>();
            for (int i = 0; i < manifest.size(); i++) {
                var row = manifest.get(i);
                var identity = new LinkedHashMap<String, Object>();
                for (String key : List.of("page_id", "snapshot_id", "job_id", "content_hash", "source_url")) identity.put(key, row.path(key).asText());
                if (row.path("index").asInt(-1) != i || !row.path("source_url").asText().equals("http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/corpus/" + i)) throw new AssertionError("Manifest source mismatch");
                if (!pages.add(row.path("page_id").asText()) || !snapshots.add(row.path("snapshot_id").asText()) || !urls.add(row.path("source_url").asText())) throw new AssertionError("Duplicate manifest identity");
                identity.put("source_kind", "MANUAL_IMPORT");
                expected.add(identity); jobs.add(row.path("job_id").asText());
            }
            var actual = new HashSet<Map<String, Object>>();
            int read = 0;
            try (var archive = new ArchiveStore(index.resolveSibling("archive"))) {
                for (String job : jobs) {
                    for (Object value : (List<?>) archive.pages(job, 100).get("pages")) {
                        var row = (Map<?, ?>) value;
                        var identity = new LinkedHashMap<String, Object>();
                        for (String key : List.of("page_id", "snapshot_id", "job_id", "content_hash", "source_url", "source_kind")) identity.put(key, row.get(key));
                        if (!Objects.equals(row.get("canonical_url"), row.get("source_url"))) throw new AssertionError("Catalog URL mismatch");
                        if (!actual.add(identity)) throw new AssertionError("Duplicate catalog identity");
                        read++;
                    }
                }
            }
            if (!actual.equals(expected) || read != manifest.size()) throw new AssertionError("Durable catalog differs from manifest");
            System.out.println(json.writeValueAsString(Map.of("documents_verified", read, "jobs_verified", jobs.size(), "exact_catalog_identity_sets", true, "source_kind", "MANUAL_IMPORT", "network_requests", 0)));
            return;
        }
        if (args.length == 2 && args[0].equals("--events")) {
            var json = new ObjectMapper();
            try (var paths = Files.walk(Path.of(args[1]), 2)) {
                for (Path result : paths.filter(path -> path.getFileName().toString().equals("result.json")).toList()) {
                    if (!json.readTree(result.toFile()).has("accepted")) continue;
                    var events = new ArrayList<Map<String, Object>>();
                    try (var archive = new ArchiveStore(result.getParent().resolve("archive"))) {
                        var registry = archive.researchSession("e9fd74f5-046b-4f81-80e0-e9f62c31ed46");
                        for (Object value : (List<?>) registry.get("tasks")) {
                            var task = (Map<?, ?>) value;
                            var event = new LinkedHashMap<String, Object>();
                            for (String key : List.of("task_id", "state", "accepted_at", "started_at", "finished_at", "queue_wait_nanos"))
                                event.put(key, task.get(key));
                            events.add(event);
                        }
                    }
                    Path eventFile = result.resolveSibling("events.json");
                    byte[] eventBytes = json.writeValueAsBytes(events);
                    if (Files.exists(eventFile)) {
                        if (!Arrays.equals(eventBytes, Files.readAllBytes(eventFile))) throw new IllegalStateException("Persisted event readback changed");
                    } else Files.write(eventFile, eventBytes, StandardOpenOption.CREATE_NEW);
                }
            }
            return;
        }
        Path root = Path.of(args[0]).toAbsolutePath().normalize();
        int count = Integer.parseInt(args[1]);
        int chunk = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        if (!Set.of(0, 1000).contains(chunk)) throw new IllegalArgumentException("Unsupported ownership chunk");
        if (!Set.of(100, 1000, 10000).contains(count) || Files.exists(root)) throw new IllegalArgumentException("Fresh bounded corpus required");
        var output = new LinkedHashMap<String, Object>();
        var samples = new ArrayList<Map<String, Object>>();
        var documents = new ArrayList<Map<String, Object>>();
        int imported = 0;
        int ownershipChunks = 1;
        long peakCatalog = 0;
        output.put("requested_documents", count);
        output.put("source_kind", "MANUAL_IMPORT");
        output.put("network_requests", 0);
        output.put("preparation_strategy", chunk == 0 ? "ONE_SEQUENTIAL_ARCHIVE_STORE_LIFETIME" : "SEQUENTIAL_CLOSE_REOPEN_EVERY_1000_IMPORTS");
        var archive = new ArchiveStore(root);
        try {
            String job = null;
            for (int index = 0; index < count; index++) {
                if (chunk > 0 && index > 0 && index % chunk == 0) {
                    archive.close();
                    archive = new ArchiveStore(root);
                    ownershipChunks++;
                }
                // Keep headroom for the owner registry and fail closed before its physical cap.
                if (Files.exists(root.resolve("catalog.mv.db")) && Files.size(root.resolve("catalog.mv.db")) > 112L * 1024 * 1024) {
                    output.put("stop_reason", "CATALOG_HEADROOM_THRESHOLD"); break;
                }
                String url = "http://aeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaeaqcaibaea37ead.onion/corpus/" + index;
                if (index % 100 == 0) {
                    job = (String) archive.createPlan(List.of(url), 0, 100, "owned-c200-corpus").get("plan_id");
                    archive.approvePlan(job);
                }
                String marker = "C200_DOC_" + String.format(Locale.ROOT, "%05d", index);
                byte[] bytes = ("<html><title>" + marker + " local evidence</title><body><h1>" + marker +
                    "</h1><p>" + "Owned immutable evidence Ω. ".repeat(32) + "</p></body></html>").getBytes(StandardCharsets.UTF_8);
                String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                var saved = archive.importHtml(job, url, bytes, List.of());
                if (!expected.equals(saved.get("content_hash")) || !"MANUAL_IMPORT".equals(saved.get("source_kind"))) throw new AssertionError("Corpus identity mismatch");
                documents.add(Map.of("index", index, "page_id", saved.get("page_id"), "snapshot_id", saved.get("snapshot_id"),
                    "job_id", job, "content_hash", expected, "source_url", url));
                if (samples.size() < 32 && index == samples.size() * (count - 1) / 31) samples.add(Map.of("page_id", saved.get("page_id"), "snapshot_id", saved.get("snapshot_id"),
                    "job_id", job, "content_hash", expected, "marker", marker));
                imported++;
                peakCatalog = Math.max(peakCatalog, Files.size(root.resolve("catalog.mv.db")));
            }
        } catch (Exception failure) {
            output.put("stop_reason", "ARCHIVE_BOUND_OR_BUILD_FAILURE");
            output.put("error_type", failure.getClass().getSimpleName());
        } finally { archive.close(); }
        output.put("imported_documents", imported);
        output.put("complete", imported == count);
        output.put("samples", samples);
        output.put("ownership_chunks", ownershipChunks);
        output.put("catalog_peak_bytes_observed", peakCatalog);
        output.put("catalog_bytes_after_close", Files.size(root.resolve("catalog.mv.db")));
        byte[] hashes = new ObjectMapper().writeValueAsBytes(documents);
        Path manifest = Path.of(args[2]).resolveSibling("document-hashes.json");
        Files.write(manifest, hashes, StandardOpenOption.CREATE_NEW);
        output.put("documents_manifest", manifest.getFileName().toString());
        output.put("documents_manifest_sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(hashes)));
        byte[] summary = new ObjectMapper().writeValueAsBytes(output);
        Files.write(Path.of(args[2]), summary, StandardOpenOption.CREATE_NEW);
        System.out.println(new String(summary, StandardCharsets.UTF_8));
        if (imported != count) System.exit(2);
    }
}
