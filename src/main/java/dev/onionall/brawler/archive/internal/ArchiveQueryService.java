package dev.onionall.brawler.archive.internal;

import dev.onionall.brawler.archive.ArchiveReceipt;
import dev.onionall.brawler.tor.TorPolicy;
import java.io.IOException;
import java.sql.*;
import java.util.*;
import static dev.onionall.brawler.archive.internal.ArchiveSupport.*;

/**
 * <b>Каталожные проекции, поиск и экспорт.</b>
 *
 * <p>Комбинирует serializableRead-side данные под ownership context. Не задаёт scheduling policy и не управляет транзакциями.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class ArchiveQueryService {
    /**
     * <b>Контекст архива.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final ArchiveContext context;
    /**
     * <b>Хранилище планов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final PlanRepository plans;
    /**
     * <b>Наблюдения.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final ObservationRepository observations;
    /**
     * <b>Хранилище версий.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final SnapshotRepository snapshots;
    /**
     * <b>Граф сохранённых связей.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final GraphRepository graph;
    /**
     * <b>Текстовые документы.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final DocumentRepository documents;

    /**
     * <b>Собирает serializableRead-side проекции одного catalog.</b>
     *
     * @param context единый владелец JDBC
     * @param plans источник specification
     * @param observations источник cached status/admission
     * @param snapshots источник page metadata
     * @param graph источник связей
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public ArchiveQueryService(ArchiveContext context, PlanRepository plans, ObservationRepository observations,
            SnapshotRepository snapshots, GraphRepository graph) {
        this.context = context;
        this.plans = plans;
        this.observations = observations;
        this.snapshots = snapshots;
        this.graph = graph;
        this.documents = new DocumentRepository(context, plans);
    }

    /**
     * <b>Проверяет точную версию CRAWLER независимо от порядка доставки статусов.</b>
     *
     * <p>Ровно одна immutable запись по первичному ключу и один bounded blob.
     * Не загружает историю и не подменяет старую версию последним снимком.
     *
     * @param job одобренное задание
     * @param url URL из статуса, нормализуемый по тем же правилам, что и при записи
     * @param receipt ссылка на версию HTML либо текстового документа
     * @throws IOException при расхождении идентичности, области или байтов
     * @throws SQLException при ошибке чтения каталога
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public void verifyReceipt(String job, String url, ArchiveReceipt receipt) throws IOException, SQLException {
        String canonical = normalize(url, (String) plans.approved(job).get("origin"));
        boolean text = receipt.getDocumentFormat() != null;
        String tables = text
                ? "archive_document_pages_v1 p JOIN archive_document_versions_v1 s"
                : "pages p JOIN snapshots s";
        String sql = "SELECT s.content_size FROM " + tables + " ON s.page_id=p.id"
                + " WHERE p.job_id=? AND p.canonical_url=? AND p.id=? AND s.id=? AND s.content_hash=?"
                + " AND s.source_kind='CRAWLER' AND s.http_status BETWEEN 200 AND 299"
                + (text ? " AND s.document_format=?" : "");
        int size;
        try (var query = context.connection().prepareStatement(sql)) {
            query.setString(1, job);
            query.setString(2, canonical);
            query.setString(3, receipt.getPageId());
            query.setString(4, receipt.getSnapshotId());
            query.setString(5, receipt.getDigest());
            if (text) {
                query.setString(6, receipt.getDocumentFormat());
            }
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IOException("Archive receipt does not match a crawler snapshot");
                }
                size = rows.getInt(1);
            }
        }
        new BlobStore(context.objects(), text ? ".txt" : ".html").verify(receipt.getDigest(), size);
    }

    /**
     * <b>Формирует сводную каталожную проекцию задания.</b>
     *
     * <p>Объединяет authoritative plan specification, cached observations,
     * счётчики страниц и snapshots, агрегаты ошибок и последнее failure
     * observation. Не запрашивает текущее состояние Frontier.
     *
     * <p>Failure aggregates не являются счётчиком fetch attempts;
     * cached observations не доказывают текущее execution state.
     *
     * @param id идентификатор crawl-плана
     * @return сводная карта задания
     * @throws IOException при неизвестном плане или ошибке чтения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Map<String, Object> job(String id) throws IOException {
        return context.consistentRead(() -> jobInternal(id));
    }

    /**
     * <b>Строит проекцию под общим catalog_guard без nested transaction.</b>
     *
     * @param id идентификатор
     * @return сохранённое описание задания
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private Map<String, Object> jobInternal(String id) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>(plans.plan(id));
        Set<String> specification = new HashSet<>(result.keySet());
        specification.removeAll(Set.of("state", "admission", "admission_basis"));
        // Protect actual plan keys too: future specification fields remain authoritative.
        observations.admissionObservation(id).forEach((key, value) -> {
            if (!PLAN_AUTHORITY_FIELDS.contains(key) && !specification.contains(key)) {
                result.put(key, value);
            }
        });
        try {
            result.put("archived_pages", archivedUrlCount(context.connection(), id));
            result.put("html_pages", count(context.connection(), "SELECT COUNT(*) FROM pages WHERE job_id=?", id));
            result.put("archived_documents", count(context.connection(), "SELECT COUNT(*) FROM archive_document_pages_v1 WHERE job_id=?", id));
            result.put("document_versions", count(context.connection(), "SELECT COUNT(*) FROM archive_document_versions_v1 v JOIN archive_document_pages_v1 p ON p.id=v.page_id WHERE p.job_id=?", id));
            result.put("snapshots",
                count(context.connection(), "SELECT COUNT(*) FROM snapshots s JOIN pages p ON p.id=s.page_id WHERE p.job_id=?", id));
            result.put("failures", count(context.connection(), "SELECT COUNT(*) FROM failures WHERE job_id=?", id));
            List<Map<String, Object>> failures = new ArrayList<>();
            try (PreparedStatement query = context.connection().prepareStatement("SELECT id,canonical_url,category,occurred_at FROM failures WHERE job_id=? ORDER BY CAST(occurred_at AS TIMESTAMP(9) WITH TIME ZONE) DESC,id LIMIT 100")) {
                query.setString(1, id);
                try (ResultSet rs = query.executeQuery()) {
                    while (rs.next()) {
                        failures.add(
                                Map.of(
                                        "failure_id", rs.getString(1),
                                        "url", rs.getString(2),
                                        "category", rs.getString(3),
                                        "occurred_at", rs.getString(4)
                                )
                        );
                    }
                }
            }
            result.put("failure_records", failures);
            result.put("failure_count_basis", "LEGACY_UNIQUE_URL_CATEGORY");
            result.put("failure_observation_count",
                count(context.connection(), "SELECT COUNT(*) FROM failure_observations_v1 WHERE job_id=?", id));
            result.put("fetch_attempt_count", null);
            try (var query = context.connection().prepareStatement("SELECT * FROM failure_observations_v1 WHERE job_id=? ORDER BY observation_seq DESC LIMIT 1")) {
                query.setString(1, id);
                try (var row = query.executeQuery()) {
                    result.put("latest_failure_observation", row.next() ? FailureRepository.failureObservationRow(row) : null);
                }
            }
            result.put("scheduling_owner", "URLFrontier");
            result.put("archive_owner", "local catalog");
            return result;
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /**
     * <b>Ищет по URL, title и extracted_text каталога.</b>
     *
     * <p>Использует literal LOCATE и bounded результат; не вызывает search provider.
     *
     * @param query поисковая строка
     * @param jobId идентификатор задания
     * @param limit максимальный размер результата
     * @return карта результатов
     * @throws IOException при ошибке операции или нарушении контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Map<String, Object> search(
            String query,
            String jobId,
            int limit
    ) throws IOException {
        return search(query, jobId, null, limit);
    }

    /**
     * <b>Ищет по последним snapshots локального каталога.</b>
     *
     * <p>Выполняет literal substring search по URL, title и extracted_text.
     * Поиск ограничен latest snapshot каждой страницы; исторические версии
     * не участвуют. SQL-фильтры применяются до LIMIT.
     *
     * <p>LIMIT ограничивает размер ответа, но не стоимость сканирования
     * каталога. {@code truncated} означает наличие других совпадений в
     * согласованной локальной выборке, а не полноту сайта.
     *
     * @param query непустая поисковая подстрока
     * @param jobId идентификатор задания либо null
     * @param host точный onion v3 hostname либо null
     * @param limit максимум 1..100 результатов
     * @return результаты поиска по локальному каталогу
     * @throws IOException при некорректных фильтрах или ошибке чтения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Map<String, Object> search(
            String query,
            String jobId,
            String host,
            int limit
    ) throws IOException {
        return context.consistentRead(() -> searchInternal(query, jobId, host, limit));
    }

    /**
     * <b>Собирает bounded HTML/text search под единым cooperating-writer guard.</b>
     *
     * @param query поисковый запрос
     * @param jobId идентификатор задания
     * @param host имя узла
     * @param limit предельное количество элементов
     * @return выборка совпавших локальных записей
     * @throws IOException при ошибке ввода-вывода или проверки данных
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private Map<String, Object> searchInternal(String query, String jobId, String host, int limit) throws IOException {
        bound(limit);
        bounded(query, 256, "search query");
        if (query.isBlank()) {
            throw new IOException("Search query is empty");
        }
        if (jobId != null) {
            plans.plan(jobId);
        }
        if (host != null) {
            host = host.toLowerCase(Locale.ROOT);
            if (!TorPolicy.validOnion(host)) {
                throw new IOException("Require a valid onion host filter");
            }
        }
        // Each source is ordered by the same keys as the merged catalog view.
        // One lookahead per source proves truncation without counting the catalog.
        int fetchLimit = limit + 1;
        List<Map<String, Object>> result = new ArrayList<>(snapshots.search(query, jobId, host, fetchLimit));
        result.addAll(documents.search(query, jobId, host, fetchLimit));
        result.sort(Comparator.<Map<String, Object>, java.time.Instant>comparing(
            row -> java.time.Instant.parse((String) row.get("recorded_at"))).reversed()
            .thenComparing(row -> (String) row.get("page_id")));
        boolean truncated = result.size() > limit;
        if (truncated) {
            result.subList(limit, result.size()).clear();
        }
        return Map.of(
                "query", query,
                "results", result,
                "limit", limit,
                "provider", "local-archive",
                "truncated", truncated
        );
    }

    /**
     * <b>Формирует bounded экспорт локальных метаданных.</b>
     *
     * <p>Читает страницы и граф из каталога; файл публикует вызывающий код.
     *
     * <p>Удерживает общий catalog_guard на протяжении всех component reads.
     * Сотрудничающие Archive writers не могут изменить rows между job/pages/links;
     * прямые SQL writers, обходящие guard, не входят в поддерживаемую модель.
     * В {@code truncated} и признаках отдельных разделов отражается только
     * усечение читаемых метаданных; полнота сайта не определяется.
     *
     * @param jobId идентификатор задания
     * @param limit максимальный размер результата
     * @return карта экспортируемых данных
     * @throws IOException при ошибке операции или нарушении контракта
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Map<String, Object> exportSummary(
            String jobId,
            int limit
    ) throws IOException {
        return context.consistentRead(() -> {
            var job = jobInternal(jobId);
            var pages = snapshots.pages(jobId, limit);
            var links = graph.links(jobId, limit);
            var documentWindow = documents.listWindow(jobId, limit);
            boolean pagesTruncated = Boolean.TRUE.equals(pages.get("truncated"));
            boolean linksTruncated = Boolean.TRUE.equals(links.get("truncated"));
            return Map.of(
                    "job", job,
                    "pages", pages.get("pages"),
                    "links", links.get("links"),
                    "documents", documentWindow.rows(),
                    "limit", limit,
                    "pages_truncated", pagesTruncated,
                    "links_truncated", linksTruncated,
                    "documents_truncated", documentWindow.truncated(),
                    "truncated", pagesTruncated || linksTruncated || documentWindow.truncated()
            );
        });
    }

}
