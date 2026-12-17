package dev.onionall.brawler.archive.internal;

import dev.onionall.brawler.archive.ArchiveResearchBundle;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import static dev.onionall.brawler.archive.internal.ArchiveSupport.*;

/**
 * <b>Guarded capture verified документов и последующий standalone export.</b>
 *
 * <p>JDBC и blob reads завершаются до filesystem output; manifest не является
 * scheduling/result authority. Capture bounded, omissions явно обозначены.
 *
 * @author GPT-6.1 Sol
 * @author Stephan Kolesnikov
 * @author GPT-6.3 Astra
 */
public final class ResearchExportService {
    /**
     * <b>Контекст архива.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final ArchiveContext context;
    /**
     * <b>Хранилище версий.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final SnapshotRepository snapshots;
    /**
     * <b>Текстовые документы.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final DocumentRepository documents;
    /**
     * <b>Хранилище планов.</b>
     *
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private final PlanRepository plans;

    /**
     * <b>Связывает Archive read-side компоненты без собственного JDBC lifecycle.</b>
     *
     * @param context единый владелец persistence
     * @param snapshots HTML evidence
     * @param documents text evidence
     * @param plans плановые границы
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public ResearchExportService(ArchiveContext context, SnapshotRepository snapshots,
            DocumentRepository documents, PlanRepository plans) {
        this.context = context;
        this.snapshots = snapshots;
        this.documents = documents;
        this.plans = plans;
    }

    /**
     * <b>Читает latest text либо HTML как явно типизированное research evidence.</b>
     *
     * @param id text-document/page UUID
     * @return verified projection; unknown fields nullable
     * @throws IOException при неизвестном/повреждённом документе
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Map<String, Object> document(String id) throws IOException {
        return context.consistentRead(() -> {
            var text = documents.find(id);
            return text != null ? text : snapshots.researchDocument(id);
        });
    }

    /**
     * <b>Экспортирует максимум100 verified latest documents; существующий destination запрещён.</b>
     *
     * @param jobId план
     * @param destination новый каталог
     * @param limit 1..100
     * @return complete manifest
     * @throws IOException при отказе validation/capture/export
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    public Map<String, Object> export(String jobId, Path destination, int limit) throws IOException {
        Capture capture = context.consistentRead(() -> {
            bound(limit); plans.plan(jobId);
            var candidates = new ArrayList<Map<String, Object>>();
            @SuppressWarnings("unchecked")
            var html = (List<Map<String, Object>>) snapshots.pages(jobId, 100).get("pages");
            candidates.addAll(html); candidates.addAll(documents.list(jobId, 100));
            candidates.sort(Comparator.<Map<String, Object>, java.time.Instant>comparing(
                row -> java.time.Instant.parse((String) row.get("recorded_at"))).thenComparing(row -> (String) row.get("page_id")));
            boolean truncated = candidates.size() > limit;
            var result = new ArrayList<Map<String, Object>>();
            for (var candidate : candidates.subList(0, Math.min(limit, candidates.size()))) {
                result.add(document((String) candidate.get("page_id")));
            }
            return new Capture(result, truncated);
        });
        return ArchiveResearchBundle.write(destination, jobId, capture.documents(), capture.truncated());
    }

    /**
     * <b>Immutable capture отделён от filesystem output lifecycle.</b>
     *
     * <p>Собирает сохранённые версии; не делает новых сетевых запросов.
     *
     * @param documents текстовые документы
     * @param truncated признак усечения
     * @author Stephan Kolesnikov
     * @author GPT-6.3 Astra
     */
    private record Capture(List<Map<String, Object>> documents, boolean truncated) {}
}
