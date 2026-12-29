package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.ReviewRepositoryQueries;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReviewRepositoryQueriesTest {
    private static final String HEAD = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String BASE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String TARGET = "src/OrderService.java";
    private final AtomicInteger reads = new AtomicInteger();
    private final ReviewPromptPayload.PromptFilePayload target = new ReviewPromptPayload.PromptFilePayload();
    private final ReviewExecutionContext context = new ReviewExecutionContext();
    private final ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
        public List<String> paths(String ref) {
            assertTrue(HEAD.equals(ref) || BASE.equals(ref));
            return Arrays.asList("src/OrderController.java", "src/Other.java", ".env", "target/Secret.java",
                "../other/Leak.java", "src/Other.ts", ".git/config", "src/Unavailable.java");
        }
        public String read(String path, String ref) {
            reads.incrementAndGet();
            if (path.endsWith("Unavailable.java")) throw new IllegalStateException("sensitive error");
            if (path.equals("src/Other.java")) return "class Other { void loadOrder() {} }";
            assertEquals("src/OrderController.java", path);
            return BASE.equals(ref) ? "class Before {}" :
                "class OrderController {\n void submit() {\n  orders.loadOrder();\n }\n String apiKey = \"secret-marker\";\n}";
        }
    };
    private ReviewRepositoryQueries session;

    @BeforeEach
    void setup() {
        context.setTargetType("commit");
        context.setSourceRef(HEAD);
        context.setTargetRef(BASE);
        context.setSupportedFileExtensions("java");
        target.setFilePath(TARGET);
        session = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 204800, 16);
    }

    @Test
    void onlyAcceptsUnambiguousOneBasedBatchIds() {
        ObjectNode byId = request("FIND_CALLERS", "loadOrder");
        assertTrue(query(byId.put("targetId", 1)).contains("DENIED"));
        byId.remove("target");
        assertTrue(query(byId.put("targetId", 0)).contains("DENIED"));
        assertTrue(query(byId.put("targetId", 2)).contains("DENIED"));
        assertTrue(query(byId.put("targetId", "1")).contains("DENIED"));
        assertTrue(query(byId.put("targetId", 1).put("path", "../other/Leak.java")).contains("DENIED"));
        assertEquals(0, reads.get());
        byId.remove("path");
        assertTrue(query(byId).contains("MATCH 1"));
    }

    @Test
    void resolvesRealCallsNotDeclarationsAndUsesTheSameSnapshotWithinABatch() {
        String status = query(request("FIND_CALLERS", "loadOrder"));
        assertTrue(status.contains("MATCH"));
        assertEquals(1, target.getRelatedSnippets().size());
        assertTrue(target.getRelatedSnippets().get(0).getTitle().contains("submit"));
        assertTrue(target.getRelatedSnippets().get(0).getContent().contains("orders.loadOrder();"));
        assertFalse(target.getRelatedSnippets().get(0).getContent().contains("secret-marker"));
        int count = reads.get();
        query(request("SEARCH", "orders.loadOrder"));
        assertEquals(count, reads.get());
        assertFalse(status.contains("sensitive error"));
    }

    @Test
    void restrictsReadsToThePinnedSideSourcePolicyAndCurrentTarget() {
        for (String invalid : Arrays.asList("../other/Leak.java", "src/Other.ts", ".env", "target/Secret.java",
                "/absolute/Repo.java", "https://host/Leak.java", "src/NotListed.java", "src/credentials.java", "config/Key.java")) {
            assertTrue(query(request("READ_FILE", "").put("path", invalid)).contains("DENIED"));
        }
        assertTrue(query(request("SEARCH", "x").put("target", "other.java")).contains("DENIED"));
        assertTrue(query(request("SEARCH", "x").put("side", "main")).contains("DENIED"));
        assertTrue(query(request("EXEC", "test")).contains("DENIED"));
        assertEquals(0, reads.get());
        assertTrue(query(request("READ_FILE", "").put("path", "src/OrderController.java")
            .put("start", 1).put("end", 1).put("side", "BASE")).contains("MATCH"));
        assertEquals("class Before {}", target.getRelatedSnippets().get(0).getContent());
        assertTrue(target.getRelatedSnippets().get(0).getTitle().contains(BASE));
        assertEquals(1, reads.get());
    }

    @Test
    void prioritizesChangedReferencesEvenWhenOnlyOneReadIsAvailable() {
        GitLabChangesPayload.Change change = new GitLabChangesPayload.Change();
        change.setNewPath("src/Other.java");
        change.setDiff("+  service.refreshTotals();");
        GitLabChangesPayload changes = new GitLabChangesPayload();
        changes.setChanges(Collections.singletonList(change));
        context.setMergeRequestChanges(changes);
        session = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return Arrays.asList("src/First.java", TARGET, "src/Other.java");
            }
            public String read(String path, String ref) {
                assertEquals("src/Other.java", path);
                reads.incrementAndGet();
                return "class Other { void save() { service.refreshTotals(); } }";
            }
        }, 204800, 1);
        assertTrue(query(request("FIND_CALLERS", "refreshTotals")).contains("MATCH 1"));
        assertEquals(1, reads.get());
    }

    @Test
    void reportsPartialResultsAndDoesNotReadFilesDuringListing() {
        String listing = query(request("LIST_FILES", "Controller"));
        assertTrue(listing.contains("src/OrderController.java"));
        assertFalse(listing.contains("Other.ts"));
        assertEquals(0, reads.get());
        session = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 204800, 1);
        assertTrue(query(request("SEARCH", "notPresent")).contains("LIMIT"));
        assertTrue(reads.get() <= 1);
        assertTrue(query(request("READ_FILE", "").put("path", "src/OrderController.java")
            .put("start", -2)).contains("DENIED"));
    }

    private ObjectNode request(String op, String term) {
        return new ObjectMapper().createObjectNode().put("op", op).put("target", TARGET).put("term", term);
    }

    private String query(ObjectNode query) {
        return session.execute(query, Collections.singletonList(target), "Q1");
    }
}
