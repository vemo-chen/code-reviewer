package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.model.ReviewSummary;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ReviewVerifierTest {
    private static final String HEAD = "1111111111111111111111111111111111111111";
    private static final String BASE = "2222222222222222222222222222222222222222";
    private static final String QUERY = "src/Query.java";
    private static final String CALLER = "src/Handler.java";
    private static final String CURRENT = "class Query {\n Object load() {\n  return null;\n }\n"
        + " Object load(int key) { return key; }\n}";
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReviewVerifier verifier = new ReviewVerifier(mapper);
    private final ReviewPromptPayload prompt = new ReviewPromptPayload();
    private final ReviewSummary summary = new ReviewSummary();
    private final ReviewExecutionContext context = new ReviewExecutionContext();
    private final Map<String, String> sources = new LinkedHashMap<>();
    private final List<String> reads = new ArrayList<>();
    private final List<String> trace = new ArrayList<>();
    private final ObjectNode first = mapper.createObjectNode();
    private final ReviewRepositoryQueries.Source repository = new ReviewRepositoryQueries.Source() {
        public List<String> paths(String ref) {
            return new ArrayList<>(sources.keySet());
        }
        public String read(String path, String ref) {
            reads.add(path);
            if (HEAD.equals(ref)) return sources.get(path);
            assertEquals(BASE, ref);
            return CURRENT.replace("return null;", "return new Object();");
        }
    };
    private ReviewRepositoryQueries queries;

    @BeforeEach
    void setup() {
        context.setSourceRef(HEAD);
        context.setTargetRef(BASE);
        context.setSupportedFileExtensions("java");
        sources.put(QUERY, CURRENT);
        sources.put(CALLER, "class Handler {\n Query query;\n void run() {\n  query.load().toString();\n }\n}");
        queries = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), repository, 8192, 8);
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath(QUERY);
        file.setDiffChunks(Collections.singletonList("@@ -3 +3 @@\n-  return new Object();\n+  return null;\n"));
        prompt.setFiles(Collections.singletonList(file));
        prompt.setReviewBackground("Team rules");
        prompt.setUserPrompt("private review draft");
        summary.setComments(new ArrayList<>());
        summary.setSummary("first summary");
        first.put("suggestedScore", 86).putArray("verdicts");
        add("UNCERTAIN", "missing-null-guard");
    }

    private ObjectNode add(String decision, String root) {
        ReviewCommentDraft draft = new ReviewCommentDraft();
        draft.setFilePath(QUERY);
        draft.setSeverity("HIGH");
        draft.setLine(3);
        draft.setEvidenceType("DIFF_ONLY");
        draft.setMessage("load 返回空导致调用方解引用失败");
        draft.setSuggestion("hidden suggestion");
        summary.getComments().add(draft);
        ObjectNode verdict = first.withArray("verdicts").addObject().put("id", summary.getComments().size())
            .put("decision", decision).put("root", root).put("reason", "earlier rationale");
        verdict.putObject("gap").put("kind", "CALLER").put("owner", "Handler").put("method", "run").put("arity", 0);
        return verdict;
    }

    private ReviewVerifier.FollowUp follow() {
        return verifier.followUp(prompt, summary, first, queries, trace);
    }

    private ObjectNode second(String decision, int line, String quote) {
        ObjectNode result = mapper.createObjectNode().put("suggestedScore", 1);
        result.putArray("verdicts").addObject().put("id", 1).put("decision", decision)
            .put("reason", "新返回值为 null，调用端直接解引用").put("countercheck", "实际调用零参重载且无非空保护")
            .put("line", line).put("quote", quote);
        return result;
    }

    @Test
    void asksOnlyAboutAbsentIdsWithoutSharingPriorOpinionsOrRescoringTheBatch() throws Exception {
        summary.setSuggestedScore(63);
        for (int i = 2; i <= 5; i++) add("UNCERTAIN", "root" + i);
        summary.getComments().get(2).setMessage("already reviewed");
        summary.getComments().get(4).setMappingStatus("LINKED");
        summary.getComments().get(4).setOldLine(7);
        first.putArray("verdicts").addObject().put("id", 3).put("decision", "REFUTE").put("reason", "private reason");
        ReviewVerifier.Recovery pass = verifier.missing(prompt, summary, first);
        assertNotNull(pass);
        assertEquals(new LinkedHashSet<>(Arrays.asList(1, 2, 4, 5)), pass.ids());
        assertSame(prompt.getFiles(), pass.prompt().getFiles());
        String request = pass.prompt().getUserPrompt();
        assertTrue(request.contains("Team rules"));
        assertFalse(request.contains("already reviewed") || request.contains("private")
            || request.contains("hidden suggestion") || request.contains("suggestedScore"));
        JsonNode claims = mapper.readTree(request.substring(request.indexOf("Hypotheses:\n") + "Hypotheses:\n".length()));
        assertEquals(4, claims.size());
        assertEquals(4, claims.get(2).path("id").intValue());
        assertEquals(7, claims.get(3).path("oldLine").intValue());
        ObjectNode response = mapper.createObjectNode().put("suggestedScore", 100);
        for (int id : Arrays.asList(5, 4, 1, 2)) {
            response.withArray("verdicts").addObject().put("id", id).put("decision", id == 2 ? "REFUTE" : "CONFIRM")
                .put("reason", "private rationale");
        }
        JsonNode merged = verifier.merge(pass, response, trace);
        assertEquals(1, first.get("verdicts").size());
        assertEquals(86, first.path("suggestedScore").intValue());
        assertFalse(merged.has("suggestedScore"));
        assertNull(verifier.missing(prompt, summary, merged));
        verifier.apply(summary, merged, trace);
        assertEquals(63, summary.getSuggestedScore());
        assertEquals(3, summary.getComments().size());
        assertTrue(trace.containsAll(Arrays.asList("C1 CONFIRM", "C2 REFUTE", "C3 REFUTE", "C4 CONFIRM", "C5 CONFIRM")));
        assertFalse(trace.toString().contains("private"));
        assertTrue(reads.isEmpty());
    }

    @Test
    void neverReopensAnExistingIdOrAcceptsAmbiguousReplyNumbering() {
        add("CONFIRM", "first").put("reason", "");
        add("REFUTE", "invalid");
        ((ObjectNode) first.at("/verdicts/2")).put("id", 1);
        ReviewVerifier.Recovery pass = verifier.missing(prompt, summary, first);
        assertEquals(Collections.singleton(3), pass.ids());
        assertFalse(pass.prompt().getUserPrompt().contains("\"id\":1"));
        assertSame(first, verifier.merge(pass, null, trace));
        assertSame(first, verifier.merge(pass, mapper.createObjectNode(), trace));
        ObjectNode response = mapper.createObjectNode();
        ObjectNode row = response.putArray("verdicts").addObject().put("decision", "CONFIRM").put("reason", "reason");
        for (ObjectNode invalid : Arrays.asList(row.deepCopy().put("id", 1), row.deepCopy().put("id", 3),
                row.deepCopy().put("id", "3"), row.deepCopy().put("id", 4))) {
            response.putArray("verdicts").add(row.deepCopy().put("id", 3)).add(invalid);
            assertSame(first, verifier.merge(pass, response, trace));
        }
        row.put("id", 3);
        for (ObjectNode invalid : Arrays.asList(row.deepCopy().put("decision", "YES"), row.deepCopy().put("reason", " "),
                row.deepCopy().put("reason", 12))) {
            response.putArray("verdicts").add(invalid);
            assertSame(first, verifier.merge(pass, response, trace));
        }
        response.putArray("verdicts").add(row);
        summary.getComments().get(2).setEvidenceType("NEEDS_CONFIRMATION");
        verifier.apply(summary, verifier.merge(pass, response, trace), trace);
        assertTrue(trace.containsAll(Arrays.asList("C1 UNCERTAIN", "C2 UNCERTAIN", "C3 UNCERTAIN")));
    }

    @Test
    void trustsNeitherAnUnparseableFirstReplyNorAnUnverifiedRecoveryDelta() {
        assertNull(verifier.missing(prompt, summary, null));
        assertNull(verifier.missing(prompt, summary, mapper.createObjectNode()));
        ((ObjectNode) first.at("/verdicts/0")).put("decision", "REFUTE");
        add("UNCERTAIN", "second");
        first.withArray("verdicts").remove(1);
        ReviewBaselineEvidence baseline = new ReviewBaselineEvidence();
        baseline.collect(queries, prompt.getFiles(), summary.getComments());
        ReviewVerifier.Recovery pass = verifier.missing(prompt, summary, first);
        ObjectNode response = mapper.createObjectNode();
        response.putArray("verdicts").addObject().put("id", 2).put("decision", "CONFIRM").put("reason", "缺少基线证据");
        JsonNode merged = verifier.merge(pass, response, trace);
        baseline.check(merged, trace);
        verifier.apply(summary, merged, trace);
        assertTrue(trace.contains("BASE_DETAIL C2 CONFIRM MISSING_DELTA"));
        assertEquals("NEEDS_CONFIRMATION", summary.getComments().get(0).getEvidenceType());
        assertEquals("CONFIRM", response.at("/verdicts/0/decision").asText());
    }

    @Test
    void acceptsConciseSpecificCounterchecksOnlyAlongsideAnExactCitation() {
        ReviewVerifier.FollowUp pass = follow();
        ObjectNode response = second("CONFIRM", 4, "query.load().toString();");
        ObjectNode row = (ObjectNode) response.at("/verdicts/0");
        row.put("countercheck", "未判空");
        assertEquals("CONFIRM", verifier.resolve(pass, response, trace).at("/verdicts/0/decision").asText());
        row.put("line", 3);
        assertEquals(first, verifier.resolve(pass, response, trace));
        row.put("line", 4);
        for (String invalid : Arrays.asList(" ", "……", "x", "好", "已核实", "没有反证", "同上。", "NEW", "GUARD",
                row.path("quote").asText(), row.path("reason").asText() + "。")) {
            row.put("countercheck", invalid);
            assertEquals(first, verifier.resolve(pass, response, trace), invalid);
        }
    }

    @Test
    void onlyAnIndependentlyCitedBaselineComparisonCanSubstituteForARepeatedNewCode() {
        ReviewBaselineEvidence baseline = new ReviewBaselineEvidence();
        baseline.collect(queries, prompt.getFiles(), summary.getComments());
        ((ObjectNode) first.at("/verdicts/0")).put("decision", "CONFIRM");
        baseline.check(first, trace);
        ReviewVerifier.FollowUp pass = verifier.followUp(prompt, summary, first, queries, trace, baseline);
        assertTrue(trace.contains("BASE_RECHECK C1"));
        String quote = "return new Object();";
        ObjectNode response = second("CONFIRM", 3, quote);
        ObjectNode row = (ObjectNode) response.at("/verdicts/0");
        row.put("counterCode", "NEW").put("countercheck", "NEW");
        assertEquals(first, verifier.resolve(pass, response, trace));
        ObjectNode delta = row.putObject("delta").put("kind", "REGRESSION").put("input", "load()")
            .put("before", "非空实例").put("after", "null").put("baseLine", 3);
        row.put("quote", "return somethingElse();");
        assertEquals(first, verifier.resolve(pass, response, trace));
        row.put("quote", quote);
        for (ObjectNode invalid : Arrays.asList(delta.deepCopy().put("baseLine", 4), delta.deepCopy().put("input", ""),
                delta.deepCopy().put("before", "null"))) {
            row.set("delta", invalid);
            assertEquals(first, verifier.resolve(pass, response, trace));
        }
        row.set("delta", delta);
        baseline.check(response, trace, true);
        JsonNode result = verifier.resolve(pass, response, trace);
        assertEquals("CONFIRM", result.at("/verdicts/0/decision").asText());
        assertTrue(trace.contains("RECHECK_DETAIL C1 DELTA_COUNTERCHECK"));
        assertFalse(result.has("suggestedScore"));
    }

    @Test
    void canDisableRecoveryAndClaimFocusIndependently() {
        String key = "review.experiment.recovery";
        String focus = "review.experiment.claimFocus";
        String saved = System.setProperty(key, "false");
        String priorFocus = System.setProperty(focus, "false");
        try {
            add("UNCERTAIN", "another");
            first.withArray("verdicts").remove(1);
            assertNull(verifier.missing(prompt, summary, first));
            ReviewVerifier.FollowUp pass = follow();
            ObjectNode response = second("CONFIRM", 4, "query.load().toString();");
            ((ObjectNode) response.at("/verdicts/0")).put("countercheck", "未判空");
            assertEquals(first, verifier.resolve(pass, response, trace));
            String original = verifier.prepare(prompt, summary).getSystemPrompt();
            System.setProperty(focus, "true");
            assertNotEquals(original, verifier.prepare(prompt, summary).getSystemPrompt());
            assertNotEquals(pass.prompt().getSystemPrompt(), follow().prompt().getSystemPrompt());
            assertNull(verifier.missing(prompt, summary, first));
        } finally {
            if (saved == null) System.clearProperty(key);
            else System.setProperty(key, saved);
            if (priorFocus == null) System.clearProperty(focus);
            else System.setProperty(focus, priorFocus);
        }
    }

    @Test
    void rechecksDistinctRootsWithoutPriorOpinionsOrChangingOtherVerdicts() {
        add("UNCERTAIN", "missing-null-guard");
        add("CONFIRM", "different");
        add("REFUTE", "other");
        ReviewVerifier.FollowUp pass = follow();
        assertNotNull(pass);
        assertTrue(pass.prompt().getSystemPrompt().contains("independent evidence recheck"));
        String request = pass.prompt().getUserPrompt();
        assertTrue(request.contains("Team rules"));
        assertTrue(request.contains("4|  query.load().toString();"));
        assertFalse(request.contains("earlier rationale"));
        assertFalse(request.contains("hidden suggestion"));
        assertFalse(request.contains("first summary"));
        assertFalse(request.contains("private review draft"));
        assertFalse(request.contains("\"id\":2"));
        JsonNode result = verifier.resolve(pass, second("CONFIRM", 4, "query.load().toString();"), trace);
        assertEquals("UNCERTAIN", first.at("/verdicts/0/decision").asText());
        assertEquals("CONFIRM", result.at("/verdicts/0/decision").asText());
        assertEquals("UNCERTAIN", result.at("/verdicts/1/decision").asText());
        assertEquals("CONFIRM", result.at("/verdicts/2/decision").asText());
        assertEquals("REFUTE", result.at("/verdicts/3/decision").asText());
        assertFalse(result.has("suggestedScore"));
        assertEquals(86, first.get("suggestedScore").intValue());
        verifier.apply(summary, result, trace);
        assertEquals(3, summary.getComments().size());
        assertEquals("NEEDS_CONFIRMATION", summary.getComments().get(1).getEvidenceType());
        assertFalse(trace.toString().contains("Handler"));
        assertFalse(trace.toString().contains("earlier rationale"));
        assertTrue(trace.contains("RECHECK_EVIDENCE 1 OF 1"));
        assertEquals(Arrays.asList(QUERY, CALLER), reads);
    }

    @Test
    void promotionCannotOverrideTheDraftWithAnOutdatedCleanScore() {
        first.put("suggestedScore", 100);
        summary.setSuggestedScore(65);
        JsonNode result = verifier.resolve(follow(), second("CONFIRM", 4, "query.load().toString();"), trace);
        verifier.apply(summary, result, trace);
        assertEquals(65, summary.getSuggestedScore());
        assertEquals("HIGH", summary.getRiskLevel());
    }

    @ParameterizedTest
    @ValueSource(strings = {"private void run(){ query.load().toString(); }",
        "void run(){ if (false) query.load().toString(); }",
        "void run(){ if (true) return; query.load().toString(); }"})
    void neverOffersUnreachableCallerAsAdditionalEvidence(String method) {
        sources.put(CALLER, "class Handler {\n Query query;\n " + method + "\n}");
        assertNull(follow());
    }

    @Test
    void onlyAcceptsInRangeExactCitationsWithAnIndependentCountercheck() {
        ReviewVerifier.FollowUp pass = follow();
        ObjectNode noCheck = second("CONFIRM", 4, "query.load().toString();");
        ((ObjectNode) noCheck.at("/verdicts/0")).remove("countercheck");
        ObjectNode duplicate = second("CONFIRM", 4, "query.load().toString();");
        duplicate.withArray("verdicts").add(duplicate.at("/verdicts/0").deepCopy());
        ObjectNode unknown = second("REFUTE", 4, "query.load().toString();");
        ((ObjectNode) unknown.at("/verdicts/0")).put("id", 9);
        for (ObjectNode response : Arrays.asList(noCheck, duplicate, unknown, second("CONFIRM", 3, "return null;"),
                second("REFUTE", 4, "made up"), second("CONFIRM", 2, "Query query;"))) {
            assertEquals(first, verifier.resolve(pass, response, trace));
        }
    }

    @Test
    void canRefuteWithAnActualGuardAndDoesNotExposeRedactedSource() {
        sources.put(CALLER, "class Handler {\n Query query;\n void run() {\n  String apiKey = \"hidden-marker\";\n"
            + "  Object found = query.load();\n  if (found == null) return;\n  found.toString();\n }\n}");
        ReviewVerifier.FollowUp pass = follow();
        assertNotNull(pass);
        assertFalse(pass.prompt().getUserPrompt().contains("hidden-marker"));
        ObjectNode result = second("REFUTE", 6, "if (found == null) return;");
        ((ObjectNode) result.at("/verdicts/0")).put("reason", "读取为空则提前返回").put("countercheck", "确认调用方解引用之前的空值守卫");
        verifier.apply(summary, verifier.resolve(pass, result, trace), trace);
        assertTrue(summary.getComments().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Other query; void run(){ query.load(); }", "Query query; void run(){ query.load(1); }",
        "Query query; void run(){ other(); }", "void run(){ unknown().load(); }"})
    void doesNotInferEntryFromAnotherReceiverOrOverload(String body) {
        sources.put(CALLER, "class Handler { " + body + " }");
        assertNull(follow());
    }

    @Test
    void skipsNullGapsAndUntrustedSelectorsWithoutInitiatingReads() {
        ObjectNode row = (ObjectNode) first.at("/verdicts/0");
        row.putNull("gap");
        assertNull(follow());
        row.putObject("gap").put("kind", "WRITE").put("owner", "../Handler").put("method", "run");
        assertNull(follow());
        assertTrue(reads.isEmpty());
    }

    @Test
    void clipsLargeCallerAroundVerifiedInvocationAndUsesAbsoluteCitationCoordinates() {
        String prefix = String.join("\n", Collections.nCopies(95, "  ping();"));
        sources.put(CALLER, "class Handler {\n Query query;\n void run() {\n" + prefix
            + "\n  query.load().toString();\n }\n}");
        ReviewVerifier.FollowUp pass = follow();
        assertNotNull(pass);
        assertTrue(pass.prompt().getUserPrompt().contains("Partial method Handler.run"));
        assertTrue(pass.prompt().getUserPrompt().contains("99|  query.load().toString();"));
        assertFalse(pass.prompt().getUserPrompt().contains("30|  ping();"));
        assertEquals(first, verifier.resolve(pass, second("CONFIRM", 30, "ping();"), trace));
        JsonNode result = verifier.resolve(pass, second("CONFIRM", 99, "query.load().toString();"), trace);
        assertEquals("CONFIRM", result.at("/verdicts/0/decision").asText());
    }

    @Test
    void locatesSpecificGuardOverloadAndShowsTheCallInAnOutOfWindowHelper() {
        sources.put(QUERY, CURRENT.replace(" Object load(int key) { return key; }",
            " Handler handler;\n boolean check() {\n  return handler.accept(1);\n }"));
        sources.put(CALLER, "class Handler {\n boolean accept() { return false; }\n"
            + " boolean accept(int n) { return n > 0; }\n}");
        ObjectNode gap = (ObjectNode) first.at("/verdicts/0/gap");
        gap.put("kind", "GUARD").put("method", "accept").remove("arity");
        assertNull(follow());
        gap.put("arity", 1);
        ReviewVerifier.FollowUp pass = follow();
        assertNotNull(pass);
        String body = pass.prompt().getUserPrompt();
        assertTrue(body.contains("return handler.accept(1);"));
        assertTrue(body.contains("boolean accept(int n)"));
        assertFalse(body.contains("accept() { return false; }"));
    }

    @Test
    void requiresUniqueFocusInAnOversizeWriteAndDoesNotRescanTheRepository() {
        sources.put(CALLER, "class Handler {\n void run() {\n"
            + String.join("\n", Collections.nCopies(100, "  ping();")) + "\n  saveRow();\n }\n}");
        ObjectNode gap = (ObjectNode) first.at("/verdicts/0/gap");
        gap.put("kind", "WRITE").put("focus", "ping");
        assertNull(follow());
        gap.put("focus", "saveRow");
        assertTrue(follow().prompt().getUserPrompt().contains("103|  saveRow();"));
        assertEquals(Arrays.asList(QUERY, CALLER), reads);
    }

    @Test
    void lodgesNoAppealForMalformedMissingAmbiguousOrUnlocatedVerdicts() {
        ReviewCommentDraft claim = summary.getComments().get(0);
        claim.setLine(null);
        assertNull(follow());
        claim.setLine(3);
        claim.setEvidenceType("NEEDS_CONFIRMATION");
        assertNull(follow());
        claim.setEvidenceType("DIFF_ONLY");
        ObjectNode row = (ObjectNode) first.at("/verdicts/0");
        row.put("reason", "");
        assertNull(follow());
        row.put("reason", "unsure");
        first.withArray("verdicts").add(row.deepCopy());
        assertNull(follow());
        assertTrue(reads.isEmpty());
    }

    @Test
    void usesPreviousSignatureForMissingHintsButNeverAnUnpinnedBranchOrMismatchedHead() {
        ((ObjectNode) first.at("/verdicts/0")).remove("gap");
        assertTrue(follow().prompt().getUserPrompt().contains("\"side\":\"BASE\""));
        context.setTargetRef("develop");
        queries = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), repository, 8192, 8);
        assertNull(follow());
        context.setTargetRef(BASE);
        sources.put(QUERY, CURRENT.replace("return null;", "return lost;"));
        queries = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), repository, 8192, 8);
        assertNull(follow());
    }

    @Test
    void preservesReadSlotsWithinTaskLimitWithoutReducingSmallBudgets() {
        for (int i = 0; i < 9; i++) sources.put("T" + i + ".java", "class T" + i + " {}");
        queries.reserveForVerification();
        for (int i = 0; i < 9; i++) queries.readHeadSource("T" + i + ".java");
        assertEquals(6, reads.size());
        assertNotNull(follow());
        queries.reserveForVerification();
        assertNull(queries.verificationSource("T7.java", false));
        assertEquals(8, reads.size());
        ReviewRepositoryQueries small = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), repository, 8192, 3);
        small.reserveForVerification();
        for (int i = 0; i < 3; i++) assertNotNull(small.readHeadSource("T" + i + ".java"));
    }
}
