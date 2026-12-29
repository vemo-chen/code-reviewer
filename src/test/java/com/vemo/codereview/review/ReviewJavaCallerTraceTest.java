package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.ReviewRepositoryQueries;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ReviewJavaCallerTraceTest {
    private static final String HEAD = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String BASE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String TARGET = "src/domain/OrderService.java";
    private static final String API = "src/http/OrderController.java";
    private final Map<String, String> files = new LinkedHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();
    private final PromptFilePayload target = new PromptFilePayload();

    private ReviewRepositoryQueries session(String expectedRef, int budget) {
        target.setFilePath(TARGET);
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(HEAD);
        context.setTargetRef(BASE);
        context.setSupportedFileExtensions("java");
        return new ReviewRepositoryQueries(context, new ChangeReviewFilter(), new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                assertEquals(expectedRef, ref);
                return new ArrayList<>(files.keySet());
            }
            public String read(String path, String ref) {
                assertEquals(expectedRef, ref);
                assertFalse(path.contains("secrets") || path.endsWith(".js"));
                reads.incrementAndGet();
                return files.get(path);
            }
        }, 204800, budget);
    }

    private ObjectNode trace() {
        return new ObjectMapper().createObjectNode().put("op", "TRACE_CALLERS").put("targetId", 1).put("term", "save");
    }

    private String execute(ReviewRepositoryQueries session, ObjectNode request) {
        return session.execute(request, Collections.singletonList(target), "Q1");
    }

    private void chain() {
        files.put(TARGET, "class OrderService { void save(int id) {} }");
        files.put(API, "class OrderController {\n OrderService service;\n void submit(int id) {\n"
            + "  String apiKey = \"redact-me\";\n  this.service.save(id);\n }\n}");
        files.put("src/jobs/OrderWorker.java", "class OrderWorker { void run(OrderController api) { api.submit(1); } }");
        files.put("src/Queue.java", "class Queue { void begin() { new OrderWorker().run(null); } }");
        files.put("src/Bootstrap.java", "class Bootstrap { void start(Queue queue) { queue.begin(); } }");
        files.put("src/Unrelated.java", "class Unrelated { void noise(OtherService other) { other.save(1); } }");
        files.put("src/secrets/Leak.java", "forbidden");
        files.put("client.js", "forbidden");
    }

    @Test
    void followsTypedCallsOnlyToThreeHopsWithPinnedEvidence() {
        chain();
        ReviewRepositoryQueries queries = session(BASE, 32);
        String status = execute(queries, trace().put("side", "BASE"));
        assertEquals("Q1 TRACE_CALLERS MATCH 3 WITHIN_INDEX", status);
        List<ReviewCodeSnippet> hits = target.getRelatedSnippets();
        assertTrue(hits.get(0).getTitle().contains("hop 1"));
        assertTrue(hits.get(0).getTitle().contains("OrderController.submit"));
        assertTrue(hits.get(0).getTitle().contains("inferred"));
        assertTrue(hits.get(0).getContent().contains("void submit"));
        assertTrue(hits.get(0).getContent().contains("this.service.save(id)"));
        assertFalse(hits.get(0).getContent().contains("redact-me"));
        assertTrue(hits.get(1).getTitle().contains("hop 2"));
        assertTrue(hits.get(1).getContent().contains("api.submit(1)"));
        assertTrue(hits.get(2).getTitle().contains("hop 3"));
        assertTrue(hits.get(2).getContent().contains("new OrderWorker().run"));
        for (ReviewCodeSnippet hit : hits) assertTrue(hit.getTitle().contains("@" + BASE));
        assertEquals(6, reads.get());
    }

    @Test
    void prioritizesActualArgumentsOfChangedOverloadWithinTheExistingHitCap() {
        files.put(TARGET, "class OrderService {\n void save() {}\n void save(int first, int count) {\n"
            + "  for (int i = first; i < count; i++) {}\n }\n}");
        files.put(API, "class OrderController { OrderService service;\n void submit() {\n"
            + "  service.save(); service.save(); service.save(); service.save();\n"
            + "  service.save(0, 5);\n }\n}");
        target.setDiffChunks(Collections.singletonList("@@ -4 +4 @@\n-  work();\n+  for (int i = first; i < count; i++) {}\n"));
        execute(session(HEAD, 8), trace());
        List<ReviewCodeSnippet> snippets = target.getRelatedSnippets();
        assertEquals(4, snippets.size());
        assertTrue(snippets.get(0).getTitle().contains("first=0"), snippets.get(0).getTitle());
        assertTrue(snippets.get(0).getTitle().contains("count=5"));
        assertEquals(2, reads.get());
    }

    @Test
    void doesNotInferArgumentValuesForAmbiguousReceiversOrLiteralSecrets() {
        files.put(TARGET, "class OrderService { void save(String text, int size) {} }");
        files.put(API, "class OrderController { OrderService store; void submit() {\n"
            + "  store.save(\"synthetic\", 2);\n  unresolved.save(\"unknown\", 6);\n} }");
        execute(session(HEAD, 8), trace());
        List<ReviewCodeSnippet> snippets = target.getRelatedSnippets();
        assertTrue(snippets.get(0).getTitle().contains("size=2"));
        assertFalse(snippets.get(0).getTitle().contains("synthetic"));
        assertFalse(snippets.get(1).getTitle().contains("size=6"));
    }

    @Test
    void doesNotPropagateAmbiguousOverloadsOrUnresolvedReceivers() {
        files.put(TARGET, "class OrderService { void save(String s) {} void save(int i) {} }");
        files.put(API, "class OrderController { OrderService store; void submit() { store.save(1); } }");
        files.put("src/Other.java", "class Other { void send() { unknown.save(1); } }");
        files.put("src/Queue.java", "class Queue { void begin(OrderController c, Other o) { c.submit(); o.send(); } }");
        assertTrue(execute(session(HEAD, 32), trace()).contains("MATCH 2"));
        assertTrue(target.getRelatedSnippets().get(0).getTitle().contains("ambiguous overload"));
        assertTrue(target.getRelatedSnippets().get(1).getTitle().contains("possible"));
    }

    @Test
    void doesNotCrossOverloadsOfTheCallerOrRevisitCycles() {
        files.put(TARGET, "class OrderService { void save() { new OrderController().submit(); } }");
        files.put(API, "class OrderController { OrderService store; void submit() { store.save(); } void submit(int id) {} }");
        files.put("src/Noise.java", "class Noise { void run(OrderController c) { c.submit(3); } }");
        assertTrue(execute(session(HEAD, 32), trace()).contains("MATCH 1"));
        assertEquals(1, target.getRelatedSnippets().size());
    }

    @Test
    void keepsExplicitPathAndValidationBoundariesAcrossHops() {
        chain();
        ReviewRepositoryQueries queries = session(HEAD, 32);
        assertTrue(execute(queries, trace().put("target", TARGET)).contains("DENIED"));
        assertTrue(execute(queries, trace().put("side", "branch")).contains("DENIED"));
        assertTrue(execute(queries, trace().put("term", "save()")).contains("DENIED"));
        assertTrue(execute(queries, trace().put("path", "src/secrets/Leak.java")).contains("DENIED"));
        assertEquals(0, reads.get());
        ObjectNode exact = trace().put("target", TARGET).put("path", API);
        exact.remove("targetId");
        assertTrue(execute(queries, exact).contains("MATCH 1"));
        assertEquals(1, reads.get());
    }

    @Test
    void prioritizesRelatedTypesAboveSameFolderNoiseAndRespectsReadLimits() {
        for (int i = 0; i < 40; i++) {
            files.put("src/domain/Noise" + i + "Service.java", "class Noise { void extra() { other.save(1); } }");
        }
        chain();
        ReviewRepositoryQueries queries = session(HEAD, 13);
        String status = execute(queries, trace().put("op", "FIND_CALLERS"));
        assertTrue(status.contains("LIMIT"));
        assertEquals(12, reads.get());
        assertTrue(target.getRelatedSnippets().get(0).getTitle().contains(API));
        assertTrue(execute(queries, trace()).contains("LIMIT"));
        assertEquals(13, reads.get());
    }

    @Test
    void rejectsExplicitlyDifferentPackagesAndFollowsTypedLocals() {
        files.put(TARGET, "package domain; class OrderService { void save() {} }");
        files.put(API, "package api; import domain.OrderService; class OrderController {"
            + " void run() { OrderService service = new OrderService(); service.save(); } }");
        files.put("src/Noise.java", "package other; import unrelated.OrderService; class Noise {"
            + " void unrelated(OrderService target) { target.save(); } }");
        files.put("src/Other.java", "class Other { void other(unrelated.OrderService target) { target.save(); } }");
        assertTrue(execute(session(HEAD, 32), trace()).contains("MATCH 1"));
        assertTrue(target.getRelatedSnippets().get(0).getTitle().contains("OrderController.run"));
    }

    @Test
    void keepsCallLineWhenPrecedingContextExceedsExcerptBudget() {
        files.put(TARGET, "class OrderService { void save() {} }");
        files.put(API, "class OrderController {\n void submit(OrderService service) {\n // "
            + String.join("", Collections.nCopies(3600, "x")) + "\n service.save();\n }\n}");
        assertEquals("Q1 TRACE_CALLERS MATCH 1 LIMIT_OR_UNAVAILABLE", execute(session(HEAD, 32), trace()));
        ReviewCodeSnippet hit = target.getRelatedSnippets().get(0);
        assertTrue(hit.getContent().contains("service.save();"));
        assertEquals(4, hit.getStartLine().intValue());
        assertTrue(hit.getContent().length() <= 3500);
    }

    @Test
    void concurrentQueriesShareOnlyTheTaskLocalFileBudget() {
        chain();
        ReviewRepositoryQueries queries = session(HEAD, 2);
        List<CompletableFuture<Void>> jobs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            jobs.add(CompletableFuture.runAsync(() -> assertTrue(execute(queries, trace()).contains("MATCH"))));
        }
        jobs.forEach(CompletableFuture::join);
        assertEquals(2, reads.get());
    }
}
