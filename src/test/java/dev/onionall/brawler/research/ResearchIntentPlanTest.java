package dev.onionall.brawler.research;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Frozen synthetic holdout and independent atomic planning-budget contracts.
 *
 * <p>Expected labels come from the resource corpus, not production scores. Metrics
 * have explicit K cutoffs and complete labels; an empty relevant set has undefined
 * recall. Results qualify local lexical ranking only, not provider reachability,
 * acquisition, Frontier quota or full R100 acceptance.
 *
 * @author Стефан Колесников
 * @author GPT-6.1 Sol
 */
public class ResearchIntentPlanTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> INTENTS = List.of("DOCUMENTATION", "BOOK_PUBLICATION", "CODE", "PROJECT",
        "FORUM_THREAD", "PUBLIC_DISCUSSION", "QUOTATION", "FILE_DISCOVERY", "COMPARATIVE", "GENERAL");

    private JsonNode holdout() throws Exception {
        try (var source = getClass().getResourceAsStream("/research/provider-planning/ranking-holdout.json")) {
            assertNotNull(source);
            return JSON.readTree(source);
        }
    }

    private static JsonNode tree(Object value) { return JSON.valueToTree(value); }
    private static List<String> ids(JsonNode result) {
        var ids = new ArrayList<String>();
        for (JsonNode row : result.required("results")) ids.add(row.required("id").asText());
        return ids;
    }

    @Test public void everyExplicitIntentPreservesQueryAndBoundedNonAuthorizingPlan() {
        assertEquals(10, ResearchIntentPlan.Intent.values().length);
        String query = "  Operator supplied intent Ω  ";
        for (String name : INTENTS) {
            var plan = tree(ResearchIntentPlan.plan(query, ResearchIntentPlan.Intent.valueOf(name), 7, 2, 3));
            assertEquals(name, plan.required("intent").asText());
            assertEquals(query, plan.required("query").asText());
            assertEquals("OPERATOR_EXPLICIT", plan.required("intent_basis").asText());
            assertEquals(0, plan.required("ambiguous_intents").size());
            assertFalse(plan.required("clarification_required").asBoolean(true));
            assertEquals(List.of(query), JSON.convertValue(plan.required("query_variants"), new TypeReference<List<String>>() {}));
            assertEquals(7, plan.required("budget").required("max_pages").asInt());
            assertEquals(2, plan.required("budget").required("max_depth").asInt());
            assertEquals(3, plan.required("budget").required("request_limit").asInt());
            assertTrue(plan.required("budget").required("document_bytes").asInt() <= 131072);
            assertTrue(plan.required("budget").required("deadline_ms").asInt() <= 30000);
            assertFalse(plan.required("automatic_crawl_authorization").asBoolean(true));
            assertEquals(0, plan.required("network_requests").asInt());
        }
    }

    @Test public void ambiguousAndUnknownQueriesExplainGeneralFallbackWithoutGuessingApproval() {
        var ambiguous = tree(ResearchIntentPlan.plan("forum code project", null, 1, 0, 1));
        assertEquals("GENERAL", ambiguous.required("intent").asText());
        assertEquals("EXPLAINED_GENERAL_FALLBACK", ambiguous.required("intent_basis").asText());
        assertTrue(ambiguous.required("clarification_required").asBoolean());
        assertEquals(List.of("CODE", "FORUM_THREAD", "PROJECT"), JSON.convertValue(
            ambiguous.required("ambiguous_intents"), new TypeReference<List<String>>() {}));
        var unknown = tree(ResearchIntentPlan.plan("cobalt mercury observation", null, 1, 0, 1));
        assertEquals("GENERAL", unknown.required("intent").asText());
        assertEquals("EXPLAINED_GENERAL_FALLBACK", unknown.required("intent_basis").asText());
        assertFalse(unknown.required("clarification_required").asBoolean(true));
        assertFalse(unknown.required("automatic_crawl_authorization").asBoolean(true));
        assertThrows(IllegalArgumentException.class, () -> ResearchIntentPlan.plan(" ", null, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ResearchIntentPlan.plan("x\ny", null, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ResearchIntentPlan.plan("x".repeat(257), null, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ResearchIntentPlan.plan("query", null, 21, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> ResearchIntentPlan.plan("query", null, 1, 4, 1));
        assertThrows(IllegalArgumentException.class, () -> ResearchIntentPlan.plan("query", null, 1, 0, 9));
    }

    @Test public void frozenHoldoutMeetsExactLabelsAndReportsIndependentMetricsAtDeclaredK() throws Exception {
        JsonNode corpus = holdout();
        assertTrue(corpus.required("metric_contract").required("labels_complete").asBoolean());
        List<Map<String, Object>> documents = JSON.convertValue(corpus.required("documents"),
            new TypeReference<List<Map<String, Object>>>() {});
        assertEquals(8, documents.size());
        JsonNode unchanged = tree(documents);
        var summaries = new ArrayList<Map<String, Object>>();
        int count = 0;
        for (JsonNode example : corpus.required("cases")) {
            int k = example.required("k").asInt();
            String query = example.required("query").asText();
            JsonNode ranked = tree(ResearchIntentPlan.rank(query, documents, k));
            List<String> actual = ids(ranked);
            List<String> expected = JSON.convertValue(example.required("expected_top_ids"), new TypeReference<List<String>>() {});
            assertEquals(example.required("id").asText(), expected, actual);
            assertEquals(example.path("expected_status").asText("RESULTS"), ranked.required("status").asText());
            assertEquals(0, ranked.required("network_requests").asInt());
            assertEquals(k, ranked.required("k").asInt());
            for (JsonNode row : ranked.required("results")) {
                assertTrue(row.required("score").asDouble() > 0);
                assertFalse(row.required("score_explanation").required("title_terms").isEmpty());
                assertTrue(row.required("score_explanation").has("version_evidence"));
            }
            Map<String, Object> metrics = metrics(example, actual, corpus.required("metric_contract")
                .required("relevant_grade_minimum").asInt());
            assertEquals(example.required("expected_precision_at_k").asDouble(), (double) metrics.get("precision_at_k"), 1e-12);
            if (example.required("expected_recall_at_k").isNull()) assertNull(metrics.get("recall_at_k"));
            else assertEquals(example.required("expected_recall_at_k").asDouble(), (double) metrics.get("recall_at_k"), 1e-12);
            assertEquals(actual.isEmpty() ? 0.0 : 1.0, (double) metrics.get("mrr_at_k"), 1e-12);
            assertEquals(actual.isEmpty() ? 0.0 : 1.0, (double) metrics.get("ndcg_at_k"), 1e-12);
            summaries.add(metrics);
            var reversed = new ArrayList<>(documents);
            Collections.reverse(reversed);
            assertEquals("Input order changed ranking for " + query, actual,
                ids(tree(ResearchIntentPlan.rank(query, reversed, k))));
            count++;
        }
        assertEquals(4, count);
        assertEquals("Ranking mutated caller documents", unchanged, tree(documents));
        System.out.println(JSON.writeValueAsString(Map.of("evaluation", "FROZEN_SYNTHETIC_HOLDOUT",
            "cases", summaries, "qualification", "LOCAL_LEXICAL_RANKING_ONLY")));
    }

    /** Metric formulas follow the frozen corpus contract independently of production ranking. */
    private Map<String, Object> metrics(JsonNode example, List<String> actual, int relevantMinimum) {
        int k = example.required("k").asInt();
        Map<String, Integer> grades = JSON.convertValue(example.required("grades"), new TypeReference<Map<String, Integer>>() {});
        long relevant = grades.values().stream().filter(grade -> grade >= relevantMinimum).count();
        long selectedRelevant = 0;
        double reciprocalRank = 0;
        double dcg = 0;
        for (int rank = 1; rank <= Math.min(k, actual.size()); rank++) {
            assertTrue("Unlabelled result " + actual.get(rank - 1), grades.containsKey(actual.get(rank - 1)));
            int grade = grades.get(actual.get(rank - 1));
            if (grade >= relevantMinimum) {
                selectedRelevant++;
                if (reciprocalRank == 0) reciprocalRank = 1.0 / rank;
            }
            dcg += (Math.pow(2, grade) - 1) / (Math.log(rank + 1) / Math.log(2));
        }
        List<Integer> ideal = grades.values().stream().sorted(Comparator.reverseOrder()).limit(k).toList();
        double idcg = 0;
        for (int i = 0; i < ideal.size(); i++) idcg += (Math.pow(2, ideal.get(i)) - 1) / (Math.log(i + 2) / Math.log(2));
        var result = new LinkedHashMap<String, Object>();
        result.put("case_id", example.required("id").asText());
        result.put("k", k);
        result.put("precision_at_k", (double) selectedRelevant / k);
        result.put("recall_at_k", relevant == 0 ? null : (double) selectedRelevant / relevant);
        result.put("mrr_at_k", reciprocalRank);
        result.put("ndcg_at_k", idcg == 0 ? 0.0 : dcg / idcg);
        return result;
    }

    @Test public void conflictingRequestedVersionsAndContradictoryDocumentVersionsAreDenied() throws Exception {
        List<Map<String, Object>> documents = JSON.convertValue(holdout().required("documents"),
            new TypeReference<List<Map<String, Object>>>() {});
        assertThrows(IllegalArgumentException.class,
            () -> ResearchIntentPlan.rank("Java 25 versus Java 26 structured concurrency reference", documents, 1));
        Map<String, Object> conflict = new LinkedHashMap<>(documents.get(0));
        conflict.put("title", "Java 25 structured concurrency reference");
        JsonNode result = tree(ResearchIntentPlan.rank("Java 26 structured concurrency reference", List.of(conflict), 1));
        assertEquals("NO_RELEVANT_RESULT", result.required("status").asText());
        assertEquals(0, result.required("results").size());
    }

    @Test(timeout = 10_000)
    public void eightConcurrentProjectionCallersCannotExceedOrUnderflowParentBudget() throws Exception {
        var budget = new ResearchIntentPlan.ProjectionBudget(17);
        var barrier = new CyclicBarrier(8);
        var minimumObserved = new AtomicInteger(17);
        var work = new ArrayList<Callable<Integer>>();
        for (int i = 0; i < 8; i++) work.add(() -> {
            barrier.await(3, TimeUnit.SECONDS);
            int acquired = 0;
            for (int attempt = 0; attempt < 10; attempt++) {
                if (budget.acquire()) acquired++;
                minimumObserved.accumulateAndGet(budget.remaining(), Math::min);
            }
            return acquired;
        });
        try (var workers = Executors.newFixedThreadPool(8)) {
            var futures = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (var call : work) futures.add(workers.submit(call));
            int total = 0;
            for (var future : futures) total += future.get(5, TimeUnit.SECONDS);
            assertEquals(17, total);
            assertEquals(0, budget.remaining());
            assertTrue(minimumObserved.get() >= 0);
            assertFalse(budget.acquire());
        }
        assertThrows(IllegalArgumentException.class, () -> new ResearchIntentPlan.ProjectionBudget(0));
        assertThrows(IllegalArgumentException.class, () -> new ResearchIntentPlan.ProjectionBudget(101));
    }
}
