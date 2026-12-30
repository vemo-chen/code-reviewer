package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.ReviewBatchAggregator;
import com.vemo.codereview.review.service.ReviewCommentLocator;
import com.vemo.codereview.review.service.ReviewInvestigationService;
import com.vemo.codereview.review.service.ReviewRepositoryQueries;
import com.vemo.codereview.review.service.ReviewResponseParser;
import com.vemo.codereview.review.service.ReviewScoreService;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewInvestigationServiceTest {
    private static final String HEAD = "1111111111111111111111111111111111111111";
    private static final String CALL = "{\"queries\":[{\"op\":\"FIND_CALLERS\",\"target\":\"A.java\",\"term\":\"loadOrder\"}]}";
    private static final String DRAFT = "{\"suggestedScore\":31,\"summary\":\"first-summary-sentinel\","
        + "\"riskLevel\":\"CRITICAL\",\"comments\":[{\"filePath\":\"A.java\",\"line\":1,"
        + "\"message\":\"订单为空时抛异常\",\"severity\":\"HIGH\",\"category\":\"项目硬性规范\","
        + "\"suggestion\":\"first-suggestion-sentinel\",\"evidenceType\":\"DIFF_ONLY\"}]}";
    private final AppProperties properties = new AppProperties();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReviewRepositoryQueries.Source source = mock(ReviewRepositoryQueries.Source.class);
    private final ReviewExecutionContext context = new ReviewExecutionContext();
    private final ReviewPromptPayload prompt = new ReviewPromptPayload();
    private final ReviewInvestigationService service = new ReviewInvestigationService(properties, new ChangeReviewFilter(),
        null, mapper, new ReviewResponseParser(mapper), new ReviewCommentLocator(new DiffHunkParser()));

    @BeforeEach
    void setup() {
        properties.getReviewContext().getInvestigationProjectIds().add(21L);
        properties.getReviewContext().setOmissionReviewEnabled(false);
        context.setProjectId(21L);
        context.setSourceRef(HEAD);
        prompt.setSystemPrompt("Initial role");
        prompt.setUserPrompt("Initial task");
        prompt.setReviewBackground("Team rules");
        ReviewPromptPayload.PromptFilePayload file = new ReviewPromptPayload.PromptFilePayload();
        file.setFilePath("A.java");
        file.setDiffChunks(Collections.singletonList("@@ -0,0 +1 @@\n+Order loadOrder() { return null; }\n"));
        prompt.setFiles(Collections.singletonList(file));
        when(source.paths(HEAD)).thenReturn(Collections.singletonList("Caller.java"));
        when(source.read("Caller.java", HEAD)).thenReturn("class Caller { void run() { loadOrder().save(); } }");
    }

    @Test
    void requiresProjectOptInAndNeverReadsWhenProjectContextDisabled() {
        context.setProjectId(22L);
        assertNull(service.open(context, true, source));
        context.setProjectId(21L);
        ReviewBatchOutput output = service.open(context, false, source).review(prompt, true, turn -> {
            assertFalse(turn.getSystemPrompt().contains("FIND_CALLERS"));
            return reply("{\"comments\":[]}");
        });
        assertTrue(output.getSummary().getComments().isEmpty());
        assertEquals(1, output.getInvestigationTrace().size());
        verifyNoInteractions(source);
    }

    @Test
    void anAssignedTaskNeedsNoSecondAllowlistAndStillHonorsTheContextSwitch() {
        properties.getReviewContext().getInvestigationProjectIds().clear();
        assertNotNull(service.openForV2Task(context, true, 77L, "unused", null));
        ReviewBatchOutput output = service.openForV2Task(context, false, 77L, "unused", null)
            .review(prompt, true, turn -> {
                assertFalse(turn.getSystemPrompt().contains("FIND_CALLERS"));
                return reply("{\"comments\":[]}");
            });
        assertEquals(1, output.getInvestigationTrace().size());
        context.setProjectId(null);
        assertNull(service.openForV2Task(context, true, 77L, "unused", null));
    }

    @Test
    void separatesEvidencePlanningFromReviewAndKeepsExactDiffForValidation() {
        AtomicInteger turns = new AtomicInteger();
        String patch = "@@ -7,2 +7,2 @@\n-void old() {}\n class A {\n+  void run() {}\n";
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(patch));
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            String rendered = turn.getFiles().get(0).getDiffChunks().get(0);
            assertTrue(rendered.contains("+8|  void run() {}"));
            assertTrue(rendered.contains("-void old() {}"));
            if (turns.incrementAndGet() == 1) {
                assertTrue(turn.getSystemPrompt().contains("evidence planner"));
                assertTrue(turn.getUserPrompt().contains("1 = A.java"));
                assertFalse(turn.getUserPrompt().contains("Initial task"));
                return reply("{\"queries\":[]}");
            }
            assertTrue(turn.getUserPrompt().contains("Initial task"));
            assertTrue(turn.getSystemPrompt().contains("Omit existingCode"));
            return reply("{\"comments\":[]}");
        });
        assertEquals(patch, prompt.getFiles().get(0).getDiffChunks().get(0));
        assertEquals(2, turns.get());
        assertEquals(10, output.getAdditionalInputTokens());
        verifyNoInteractions(source);
    }

    @Test
    void numbersOnlyCompleteHunksAndLeavesHeadersAndEndMarkersUntouched() {
        String first = "diff --git a/A.java b/A.java\n--- a/A.java\n+++ b/A.java\n@@ -0,0 +1 @@\n"
            + "+int a;\r\n@@ -5 +6 @@\n-abc\n+def\n\\ No newline at end of file\n";
        String incomplete = "@@ -2 +2,2 @@\n-x\n+y\n";
        prompt.getFiles().get(0).setDiffChunks(java.util.Arrays.asList(first, incomplete));
        service.open(context, true, source).review(prompt, true, turn -> {
            assertEquals(first.replace("+int a;", "+1|int a;").replace("+def", "+6|def"),
                turn.getFiles().get(0).getDiffChunks().get(0));
            assertEquals(incomplete, turn.getFiles().get(0).getDiffChunks().get(1));
            return reply("{\"comments\":[]}");
        });
        assertEquals(first, prompt.getFiles().get(0).getDiffChunks().get(0));
    }

    @Test
    void tracesCallersRechecksInAFreshConversationAndCountsAllFourTurns() {
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            int index = turns.incrementAndGet();
            if (index == 1) return reply(CALL);
            assertTrue(turn.getFiles().get(0).getRelatedSnippets().get(0).getContent().contains("loadOrder().save()"));
            if (index == 2) return reply(DRAFT);
            assertTrue(turn.getSystemPrompt().contains("independent verifier"));
            assertTrue(turn.getUserPrompt().contains("Team rules"));
            assertTrue(turn.getUserPrompt().contains("订单为空时抛异常"));
            assertFalse(turn.getUserPrompt().contains("first-summary-sentinel"));
            assertFalse(turn.getUserPrompt().contains("first-suggestion-sentinel"));
            assertFalse(turn.getUserPrompt().contains("CRITICAL"));
            if (index == 3) return reply(CALL);
            return reply("{\"suggestedScore\":91,\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"调用方直接解引用\"}]}");
        });
        assertEquals(4, turns.get());
        verify(source, times(1)).read("Caller.java", HEAD);
        assertEquals(1, output.getSummary().getComments().size());
        assertEquals("HIGH", output.getSummary().getRiskLevel());
        assertEquals(91, output.getSummary().getSuggestedScore());
        assertTrue(output.getInvestigationTrace().contains("C1 CONFIRM"));
        assertFalse(output.getInvestigationTrace().toString().contains("Caller.java"));
        com.vemo.codereview.review.model.AggregatedReviewOutput result =
            new ReviewBatchAggregator(new ReviewScoreService(), mapper).aggregate(Collections.singletonList(output));
        assertEquals(40, result.getInputTokens());
        assertEquals(20, result.getOutputTokens());
        assertEquals(6, result.getSummary().getDeductionScore());
    }

    @Test
    void refutedFindingsDoNotPolluteScoresRiskOrSummary() {
        properties.getReviewContext().setMaxExtraModelCalls(1);
        AtomicInteger turns = new AtomicInteger();
        ReviewSummary summary = service.open(context, true, source).review(prompt, true, turn ->
            turns.incrementAndGet() == 1 ? reply(DRAFT)
                : reply("{\"suggestedScore\":98,\"verdicts\":[{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"有前置保护\"}]}"))
            .getSummary();
        new ReviewScoreService().applyScores(summary);
        assertEquals(0, summary.getComments().size());
        assertEquals(98, summary.getFinalScore());
        assertEquals("LOW", summary.getRiskLevel());
        assertFalse(summary.getSummary().contains("sentinel"));
        assertFalse(summary.getAdvice().contains("sentinel"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "broken", "{\"verdicts\":[{\"id\":2,\"decision\":\"CONFIRM\",\"reason\":\"x\"}]}",
        "{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\"}]}",
        "{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"x\"},{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"y\"}]}"})
    void ambiguousMissingOrMalformedVerdictsRemainPending(String json) {
        properties.getReviewContext().setMaxExtraModelCalls(1);
        AtomicInteger turns = new AtomicInteger();
        ReviewSummary summary = service.open(context, true, source).review(prompt, true,
            turn -> reply(turns.incrementAndGet() == 1 ? DRAFT : json)).getSummary();
        assertEquals("NEEDS_CONFIRMATION", summary.getComments().get(0).getEvidenceType());
        new ReviewScoreService().applyScores(summary);
        assertEquals(0, summary.getDeductionScore());
    }

    @Test
    void confirmationCannotOverrideAnUnverifiedLocation() {
        properties.getReviewContext().setMaxExtraModelCalls(1);
        AtomicInteger turns = new AtomicInteger();
        ReviewSummary summary = service.open(context, true, source).review(prompt, true,
            turn -> reply(turns.incrementAndGet() == 1 ? DRAFT.replace("\"line\":1", "\"line\":2")
                : "{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"x\"}]}")).getSummary();
        assertEquals("NEEDS_CONFIRMATION", summary.getComments().get(0).getEvidenceType());
        assertNull(summary.getComments().get(0).getLine());
    }

    @Test
    void cannotLoopOnQueriesOrTreatExhaustedRequestsAsCleanReviews() {
        AtomicInteger turns = new AtomicInteger();
        DomainException failure = assertThrows(DomainException.class, () ->
            service.open(context, true, source).review(prompt, true, turn -> {
                turns.incrementAndGet();
                return reply(CALL);
            }));
        assertEquals("REVIEW_RESULT_PARSE_ERROR", failure.getCode());
        assertEquals(3, turns.get());
        verify(source, times(1)).read("Caller.java", HEAD);
    }

    @Test
    void verifierTimeoutCannotPromoteFirstPassFindings() {
        properties.getReviewContext().setMaxExtraModelCalls(1);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            if (turns.incrementAndGet() == 1) return reply(DRAFT);
            throw new DomainException("LLM_IO_ERROR", "sensitive detail");
        });
        assertTrue(output.getInvestigationTrace().contains("VERIFY_UNAVAILABLE"));
        assertEquals("NEEDS_CONFIRMATION", output.getSummary().getComments().get(0).getEvidenceType());
    }

    @Test
    void resolvesCommitParentOnceAndUsesItOnlyForBaseQueries() {
        String base = "2222222222222222222222222222222222222222";
        context.setTargetType("commit");
        when(source.firstParent(HEAD)).thenReturn(base);
        when(source.paths(base)).thenReturn(Collections.singletonList("Caller.java"));
        when(source.read("Caller.java", base)).thenReturn("class Caller {}");
        String read = "{\"queries\":[{\"op\":\"READ_FILE\",\"side\":\"BASE\",\"target\":\"A.java\",\"path\":\"Caller.java\"}]}";
        AtomicInteger turns = new AtomicInteger();
        service.open(context, true, source).review(prompt, true, turn ->
            reply(turns.incrementAndGet() <= 2 ? read : "{\"comments\":[]}"));
        verify(source).firstParent(HEAD);
        verify(source).read("Caller.java", base);
        verify(source, never()).read("Caller.java", HEAD);
    }

    @Test
    void enforcesExtraCallBudgetAcrossBatchesAndDoesNotTrustUnverifiedResults() {
        properties.getReviewContext().setMaxExtraModelCalls(1);
        ReviewInvestigationService.Session session = service.open(context, true, source);
        AtomicInteger turns = new AtomicInteger();
        session.review(prompt, true, turn -> reply(turns.incrementAndGet() == 1
            ? DRAFT : "{\"verdicts\":[{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"校验通过\"}]}"));
        ReviewBatchOutput limited = session.review(prompt, true, turn -> {
            assertFalse(turn.getSystemPrompt().contains("FIND_CALLERS"));
            turns.incrementAndGet();
            return reply(DRAFT);
        });
        assertEquals(3, turns.get());
        assertTrue(limited.getInvestigationTrace().contains("VERIFY_BUDGET_LIMIT"));
        assertEquals("NEEDS_CONFIRMATION", limited.getSummary().getComments().get(0).getEvidenceType());
    }

    @Test
    void contradictoryVerdictsCannotOverrideScore() {
        properties.getReviewContext().setMaxExtraModelCalls(1);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn ->
            reply(turns.incrementAndGet() == 1 ? DRAFT : "{\"suggestedScore\":0,\"verdicts\":["
                + "{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"x\"},{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"y\"}]}"));
        assertEquals(31, result.getSummary().getSuggestedScore());
        assertTrue(result.getInvestigationTrace().contains("C1 UNCERTAIN"));
    }

    @Test
    void finalReviewRetainsExistingJsonRepair() {
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn ->
            reply("{\"summary\":\"旧版本返回\"ok\"。\",\"comments\":[]}"));
        assertEquals("旧版本返回\"ok\"。", output.getSummary().getSummary());
    }

    @Test
    void independentPassCanDiscoverAnIssueEvenAfterAnEmptyFirstReview() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            switch (turns.incrementAndGet()) {
                case 1: return reply("{\"queries\":[]}");
                case 2: return reply("{\"summary\":\"empty-first-sentinel\",\"comments\":[]}");
                case 3:
                    assertTrue(turn.getSystemPrompt().contains("independent omission"));
                    assertFalse(turn.getUserPrompt().contains("empty-first-sentinel"));
                    assertTrue(turn.getUserPrompt().contains("Team rules"));
                    assertTrue(turn.getSystemPrompt().contains("TRACE_CALLERS"));
                    return reply(DRAFT);
                case 4:
                    assertTrue(turn.getSystemPrompt().contains("independent verifier"));
                    assertTrue(turn.getUserPrompt().contains("订单为空时抛异常"));
                    return reply("{\"suggestedScore\":82,\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"空指针\"}]}");
                default: throw new AssertionError();
            }
        });
        assertEquals(4, turns.get());
        assertEquals(30, result.getAdditionalInputTokens());
        assertEquals(1, result.getSummary().getComments().size());
        assertEquals("HIGH", result.getSummary().getRiskLevel());
        assertEquals(82, result.getSummary().getSuggestedScore());
        assertTrue(result.getInvestigationTrace().contains("GAP_ADDED 1"));
    }

    @Test
    void independentPassDoesNotSeeClaimsAndPreservesDistinctFailuresOnTheSameLine() {
        properties.getReviewContext().setMaxExtraModelCalls(2);
        properties.getReviewContext().setOmissionReviewEnabled(true);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            if (turns.incrementAndGet() == 1) return reply(DRAFT);
            if (turns.get() == 2) {
                assertFalse(turn.getUserPrompt().contains("订单为空时抛异常"));
                assertFalse(turn.getUserPrompt().contains("first-summary-sentinel"));
                assertFalse(turn.getUserPrompt().contains("first-suggestion-sentinel"));
                return reply(DRAFT.replace("订单为空时抛异常", "其他订单状态被覆盖"));
            }
            return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"已校验\"},"
                + "{\"id\":2,\"decision\":\"CONFIRM\",\"reason\":\"更新未检查版本\"}]}");
        });
        assertEquals(1, result.getSummary().getComments().size());
        assertEquals("其他订单状态被覆盖", result.getSummary().getComments().get(0).getMessage());
    }

    @Test
    void distinguishesOmittedAndRejectedHintsWithoutLoggingUntrustedInput() {
        properties.getReviewContext().setMaxExtraModelCalls(0);
        String drafts = "{\"comments\":[{\"filePath\":\"A.java\",\"line\":\"sentinel\",\"message\":\"private\"},"
            + "{\"filePath\":\"A.java\",\"line\":null,\"message\":\"private\"}]}";
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> reply(drafts));
        String trace = result.getInvestigationTrace().toString();
        assertTrue(trace.contains("C1 OLD 0 RAW 0 NEW 0 INVALID_LINE INPUT_PENDING FILE 1"));
        assertTrue(trace.contains("C2 OLD 0 RAW 0 NEW 0 MISSING INPUT_PENDING FILE 1"));
        assertFalse(trace.contains("sentinel"));
        assertFalse(trace.contains("private"));
        assertFalse(trace.contains("A.java"));
    }

    @Test
    void tracksDroppedAndRefutedCandidatesWithoutRetainingTheirText() throws Exception {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(2);
        AtomicInteger calls = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            switch (calls.incrementAndGet()) {
                case 1: return reply(DRAFT);
                case 2: return reply(DRAFT.replace("}]}", "},{\"filePath\":\"A.java\",\"line\":77,"
                    + "\"message\":\"sensitive-other\"}]}"));
                default: return reply("{\"verdicts\":[{\"id\":2,\"decision\":\"CONFIRM\",\"reason\":\"sensitive-check\"},"
                    + "{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"sensitive-refutation\"}]}");
            }
        });
        String log = output.getInvestigationTrace().toString();
        assertTrue(log.contains("SOURCE REVIEW 1 C1 OLD 0 RAW 1 NEW 1"));
        assertTrue(log.contains("SOURCE GAP 1 DUPLICATE"));
        assertTrue(log.contains("SOURCE GAP 2 C2 OLD 0 RAW 77 NEW 0"));
        assertTrue(log.contains("VERDICT VERIFY C2 CONFIRM"));
        assertTrue(log.contains("VERDICT VERIFY C1 REFUTE"));
        assertTrue(log.contains("C1 REFUTE"));
        assertTrue(log.contains("C2 UNCERTAIN"));
        assertFalse(log.contains("sensitive"));
        assertFalse(log.contains("A.java"));
        assertFalse(log.contains("订单"));
        assertFalse(log.contains("sentinel"));
        String raw = new ReviewBatchAggregator(new ReviewScoreService(), mapper)
            .aggregate(Collections.singletonList(output)).getRawResponse();
        assertTrue(raw.contains("AGGREGATE C2 PENDING"));
        assertFalse(raw.contains("AGGREGATE C1"));
        assertFalse(mapper.writeValueAsString(output.getSummary()).contains("investigationId"));
    }

    @Test
    void failedOrOutOfScopePassCannotEraseOrConfirmTheFirstReview() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(2);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            if (turns.incrementAndGet() == 1) return reply(DRAFT);
            if (turns.get() == 2) return reply(DRAFT.replace("A.java", "B.java"));
            return reply("{\"verdicts\":[]}");
        });
        assertTrue(result.getInvestigationTrace().contains("GAP_UNAVAILABLE"));
        assertTrue(result.getInvestigationTrace().contains("SOURCE GAP 1 INVALID_BATCH RAW 1"));
        assertEquals(3, turns.get());
        assertEquals(1, result.getSummary().getComments().size());
        assertEquals("NEEDS_CONFIRMATION", result.getSummary().getComments().get(0).getEvidenceType());
    }

    @Test
    void reservesVerificationWhenOnlyOneExtraCallIsLeft() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(1);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            if (turns.incrementAndGet() == 1) return reply(DRAFT);
            assertTrue(turn.getSystemPrompt().contains("independent verifier"));
            return reply("{\"verdicts\":[]}");
        });
        assertEquals(2, turns.get());
        assertTrue(result.getInvestigationTrace().contains("GAP_BUDGET_LIMIT"));
    }

    @Test
    void pathReviewChecksEarlySideEffectsWithoutSeeingEarlierConclusions() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(3);
        String sourceText = "class A {\n void run(boolean cached, boolean allowed) {\n"
            + "  if (cached) { publish(); return; }\n  if (!allowed) return;\n  send();\n }\n}";
        when(source.paths(HEAD)).thenReturn(Collections.singletonList("A.java"));
        when(source.read("A.java", HEAD)).thenReturn(sourceText);
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(
            "@@ -3,2 +3,3 @@\n   if (cached) { publish(); return; }\n+  if (!allowed) return;\n   send();\n"));
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            int index = turns.incrementAndGet();
            if (index == 1) return reply("{\"summary\":\"draft-sentinel\",\"comments\":[]}");
            if (index == 2) return reply("{\"comments\":[]}");
            assertTrue(turn.getUserPrompt().contains("publish"));
            assertFalse(turn.getUserPrompt().contains("draft-sentinel"));
            if (index == 3) {
                assertTrue(turn.getSystemPrompt().contains("path review"));
                return reply(DRAFT.replace("\"line\":1", "\"line\":4"));
            }
            assertTrue(turn.getSystemPrompt().contains("independent verifier"));
            return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"已定位到新增行\"}]}");
        });
        assertEquals(4, turns.get());
        assertEquals(30, result.getAdditionalInputTokens());
        assertTrue(result.getInvestigationTrace().contains("CONTROL_FLOW"));
        assertTrue(result.getInvestigationTrace().contains("POLICY_ADDED 1"));
        assertEquals(4, result.getSummary().getComments().get(0).getLine());
        verify(source, times(1)).read("A.java", HEAD);
    }

    @Test
    void pathReviewIsOptionalAndItsFailureDoesNotUseTheVerifierSlot() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(3);
        when(source.paths(HEAD)).thenReturn(Collections.singletonList("A.java"));
        when(source.read("A.java", HEAD)).thenReturn(
            "class A { void run(){ if(cached){ publish(); return; }\n if(!allowed) return;\n send(); }}");
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList("@@ -1,0 +2 @@\n+ if(!allowed) return;\n"));
        for (boolean enabled : new boolean[]{false, true}) {
            properties.getReviewContext().setPathReviewEnabled(enabled);
            AtomicInteger verifications = new AtomicInteger();
            ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
                String system = turn.getSystemPrompt();
                if (system.contains("evidence planner")) return reply("{\"queries\":[]}");
                if (system.contains("independent omission")) return reply("{\"comments\":[]}");
                if (system.contains("path review")) return reply(DRAFT.replace("A.java", "Other.java"));
                if (system.contains("independent verifier")) {
                    verifications.incrementAndGet();
                    return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"定位有效\"}]}");
                }
                return reply(DRAFT.replace("\"line\":1", "\"line\":2"));
            });
            assertEquals(enabled, result.getInvestigationTrace().contains("POLICY_UNAVAILABLE"));
            assertEquals(1, verifications.get());
            assertEquals(1, result.getSummary().getComments().size());
            assertEquals("DIFF_ONLY", result.getSummary().getComments().get(0).getEvidenceType());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    void isolatesPolicyCoverageFromEventClaimsWhenBudgetAllows(int calls) {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(calls);
        String code = "class A {\n void run(boolean cached, boolean allowed) {\n"
            + "  if (cached) { publish(); return; }\n  if (!allowed) return;\n  send();\n }\n"
            + " void receive(Event incoming, Event previous, Job job) {\n"
            + "  boolean versionChanged = !incoming.getVersion().equals(previous.getVersion());\n"
            + "  if (!versionChanged) { sync(job, incoming); return; }\n }\n"
            + " void sync(Job job, Event incoming) {\n"
            + "  boolean different = !Objects.equals(job.getLabel(), incoming.getLabel());\n"
            + "  if (!different) return;\n  patch.set(\"label\", incoming.getLabel());\n  queue.update(patch);\n }\n}";
        when(source.paths(HEAD)).thenReturn(Collections.singletonList("A.java"));
        when(source.read("A.java", HEAD)).thenReturn(code);
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(
            "@@ -3,2 +3,3 @@\n   if (cached) { publish(); return; }\n+  if (!allowed) return;\n   send();\n"
            + "@@ -7,0 +9 @@\n+  if (!versionChanged) { sync(job, incoming); return; }\n"));
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            int index = turns.incrementAndGet();
            String question = turn.getUserPrompt();
            if (index <= 2) return reply("{\"comments\":[]}");
            if (index == 3) {
                assertTrue(question.contains("多事件反例"), question);
                return reply(DRAFT.replace("\"line\":1", "\"line\":9"));
            }
            if (calls == 4 && index == 4) {
                assertTrue(question.contains("新契约覆盖不全"));
                assertTrue(question.contains("publish"));
                assertFalse(question.contains("多事件反例") || question.contains("订单为空时抛异常"));
                return reply(DRAFT.replace("\"line\":1", "\"line\":4").replace("订单为空时抛异常", "缓存命中后仍发送"));
            }
            assertTrue(turn.getSystemPrompt().contains("independent verifier"));
            assertEquals(calls == 4, question.contains("缓存命中后仍发送"));
            return reply("{\"verdicts\":[]}");
        });
        assertEquals(calls + 1, turns.get());
        assertEquals(calls == 4, result.getInvestigationTrace().contains("POLICY_ADDED 1"));
        assertEquals(calls - 2, result.getSummary().getComments().size());
        assertTrue(result.getSummary().getComments().stream()
            .allMatch(c -> "NEEDS_CONFIRMATION".equals(c.getEvidenceType())));
    }

    @Test
    void batchPlanningUsesTheLowerOfReviewAndModelLimits() {
        ReviewInvestigationService.Session session = service.open(context, true, source);
        assertEquals(6144, session.reviewOutputLimit(64000));
        assertEquals(2048, session.reviewOutputLimit(2048));
        assertNull(session.reviewOutputLimit(null));
        assertEquals(0, session.reviewOutputLimit(0));
        properties.getReviewContext().getOutputLimits().setReview(0);
        assertEquals(64000, session.reviewOutputLimit(64000));
    }

    @Test
    void neverUsesAnIncompletePlanningResponseAsTheReview() {
        for (String plan : Arrays.asList(null, "", "not JSON", "{\"queries\":", "{\"queries\":{}}",
                "{\"comments\":[]}", DRAFT)) {
            AtomicInteger turns = new AtomicInteger();
            ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
                if (turns.incrementAndGet() == 1) return reply(plan);
                assertEquals(6144, turn.getOutputTokenLimit());
                assertTrue(turn.getUserPrompt().contains("Initial task"));
                return reply("{\"summary\":\"complete\",\"comments\":[]}");
            });
            assertEquals(2, turns.get());
            assertEquals(10, output.getAdditionalInputTokens());
            assertTrue(output.getInvestigationTrace().contains("PLAN_INVALID"));
            assertEquals("complete", output.getSummary().getSummary());
        }
    }

    @Test
    void limitsEachPhaseAndRestoresOriginalEvidenceAfterATruncatedPlan() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(3);
        prompt.getFiles().get(0).setContextStatus("AVAILABLE");
        ReviewCodeSnippet snippet = new ReviewCodeSnippet();
        snippet.setContent("original-evidence");
        prompt.getFiles().get(0).setContextSnippets(Collections.singletonList(snippet));
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            int i = turns.incrementAndGet();
            assertEquals(Arrays.asList(1024, 6144, 4608, 4096).get(i - 1), turn.getOutputTokenLimit());
            if (i == 1) {
                assertNull(turn.getFiles().get(0).getContextSnippets());
                ChatCompletionResponse plan = reply("{\"queries\":[");
                plan.getChoices().get(0).setFinishReason("length");
                return plan;
            }
            assertSame(snippet, turn.getFiles().get(0).getContextSnippets().get(0));
            if (i == 2) return reply(DRAFT);
            if (i == 3) return reply("{\"comments\":[]}");
            return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"证据充分\"}]}");
        });
        assertEquals(4, turns.get());
        assertTrue(output.getInvestigationTrace().contains("PLAN_TRUNCATED"));
        assertEquals(15, output.getAdditionalOutputTokens());
        assertEquals(1, output.getSummary().getComments().size());
        assertNull(prompt.getOutputTokenLimit());
    }

    @Test
    void truncatedChecklistCannotPromoteOrErasePrimaryFindings() {
        properties.getReviewContext().setOmissionReviewEnabled(true);
        properties.getReviewContext().setMaxExtraModelCalls(2);
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            if (turns.incrementAndGet() == 1) return reply(DRAFT);
            ChatCompletionResponse response = reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"截断\"}]}");
            response.getChoices().get(0).setFinishReason("length");
            return response;
        });
        assertEquals(3, turns.get());
        assertTrue(output.getInvestigationTrace().contains("GAP_TRUNCATED"));
        assertTrue(output.getInvestigationTrace().contains("VERIFY_TRUNCATED"));
        assertEquals("NEEDS_CONFIRMATION", output.getSummary().getComments().get(0).getEvidenceType());
        assertEquals(10, output.getAdditionalOutputTokens());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pairedVerdictUsesSameInputEvidenceWithoutAnExtraModelTurn(boolean supported) {
        String base = "2222222222222222222222222222222222222222";
        context.setTargetRef(base);
        properties.getReviewContext().setMaxExtraModelCalls(1);
        when(source.paths(HEAD)).thenReturn(Collections.singletonList("A.java"));
        when(source.paths(base)).thenReturn(Collections.singletonList("A.java"));
        when(source.read("A.java", HEAD)).thenReturn("class A {\n Object loadOrder() {\n  return null;\n }\n}");
        when(source.read("A.java", base)).thenReturn("class A {\n Object loadOrder() {\n  return new Object();\n }\n}");
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(
            "@@ -3 +3 @@\n-  return new Object();\n+  return null;\n"));
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            if (turns.incrementAndGet() == 1) return reply(DRAFT.replace("\"line\":1", "\"line\":3"));
            assertTrue(turn.getUserPrompt().contains("B3|return new Object();"));
            assertTrue(turn.getUserPrompt().contains("H3|return null;"));
            String delta = supported ? ",\"delta\":{\"kind\":\"REGRESSION\",\"input\":\"loadOrder()\","
                + "\"baseLine\":3,\"before\":\"object\",\"after\":\"null\"}" : "";
            return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"调用方解引用\"" + delta + "}]}");
        });
        assertEquals(2, turns.get());
        assertTrue(output.getInvestigationTrace().contains("BASE_COMPARISON 1"));
        assertEquals(!supported, output.getInvestigationTrace().contains("BASE_UNSUPPORTED C1"));
        assertEquals(supported ? "DIFF_ONLY" : "NEEDS_CONFIRMATION",
            output.getSummary().getComments().get(0).getEvidenceType());
        assertFalse(output.getInvestigationTrace().toString().contains("loadOrder"));
        verify(source).read("A.java", base);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void evidenceRecheckOnlyUsesAnAvailableSlotAndTheSpecificCaller(int budget) {
        properties.getReviewContext().setMaxExtraModelCalls(budget);
        when(source.paths(HEAD)).thenReturn(Arrays.asList("A.java", "Handler.java"));
        when(source.read("A.java", HEAD)).thenReturn("class A {\n Object loadOrder() {\n  return null;\n }\n}");
        when(source.read("Handler.java", HEAD)).thenReturn(
            "class Handler {\n A query;\n void run() {\n  query.loadOrder().toString();\n }\n}");
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(
            "@@ -3 +3 @@\n-  return new Object();\n+  return null;\n"));
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            int index = turns.incrementAndGet();
            if (index == 1) return reply("{\"queries\":[]}");
            if (index == 2) return reply(DRAFT.replace("\"line\":1", "\"line\":3"));
            if (index == 3) return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"UNCERTAIN\","
                + "\"reason\":\"previous-rationale\",\"gap\":{\"kind\":\"CALLER\",\"owner\":\"Handler\","
                + "\"method\":\"run\",\"arity\":0}}]}");
            assertEquals(2048, turn.getOutputTokenLimit());
            assertTrue(turn.getFiles().isEmpty());
            assertTrue(turn.getUserPrompt().contains("query.loadOrder().toString();"));
            assertFalse(turn.getUserPrompt().contains("previous-rationale"));
            return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"下游直接使用可能为空的返回值\","
                + "\"countercheck\":\"调用方在解引用前未检查返回值\",\"line\":4,\"quote\":\"query.loadOrder().toString();\"}]}");
        });
        assertEquals(budget + 1, turns.get());
        assertEquals(budget * 5, output.getAdditionalOutputTokens());
        assertEquals(budget == 3, output.getInvestigationTrace().contains("RECHECK_TURN"));
        assertEquals(budget == 3 ? "DIFF_ONLY" : "NEEDS_CONFIRMATION",
            output.getSummary().getComments().get(0).getEvidenceType());
    }

    @ParameterizedTest
    @ValueSource(strings = {"VALID", "WRONG_QUOTE", "UNSEEN", "SAME", "SAME_OUTCOME", "MISSING_DELTA"})
    void repairsStructuralErrorsOnlyWithAnIndependentCitedComparison(String scenario) {
        String base = "2222222222222222222222222222222222222222";
        context.setTargetRef(base);
        properties.getReviewContext().setMaxExtraModelCalls(3);
        when(source.paths(HEAD)).thenReturn(Collections.singletonList("A.java"));
        when(source.paths(base)).thenReturn(Collections.singletonList("A.java"));
        when(source.read("A.java", HEAD)).thenReturn("class A {\n Object loadOrder() {\n  return null;\n }\n}");
        when(source.read("A.java", base)).thenReturn("class A {\n Object loadOrder() {\n  return new Object();\n }\n}");
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(
            "@@ -3 +3 @@\n-  return new Object();\n+  return null;\n"));
        String delta = ",\"delta\":{\"kind\":\"REGRESSION\",\"input\":\"read\",\"baseLine\":3,"
            + "\"before\":\"object\",\"after\":\"null\"}";
        AtomicInteger turns = new AtomicInteger();
        ReviewBatchOutput output = service.open(context, true, source).review(prompt, true, turn -> {
            int index = turns.incrementAndGet();
            if (index == 1) return reply("{\"queries\":[]}");
            if (index == 2) return reply(DRAFT.replace("\"line\":1", "\"line\":3"));
            if (index == 3) {
                String first = "SAME".equals(scenario) ? delta.replace("REGRESSION", "SAME")
                    : "SAME_OUTCOME".equals(scenario) ? delta.replace("object", "null") : "";
                return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"first-pass-secret\"" + first + "}]}");
            }
            assertEquals(2048, turn.getOutputTokenLimit());
            assertTrue(turn.getUserPrompt().contains("B3|return new Object();"));
            assertTrue(turn.getUserPrompt().contains("H3|return null;"));
            assertFalse(turn.getUserPrompt().contains("first-pass-secret"));
            String second = "MISSING_DELTA".equals(scenario) ? ""
                : "UNSEEN".equals(scenario) ? delta.replace("Line\":3", "Line\":99") : delta;
            String quote = "WRONG_QUOTE".equals(scenario) ? "return null;" : "return new Object();";
            return reply("{\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\",\"reason\":\"读取后返回空值导致异常\","
                + "\"countercheck\":\"旧实现直接返回非空实例\",\"line\":3,\"quote\":\"" + quote + "\"" + second + "}]}");
        });
        boolean contradictory = scenario.startsWith("SAME");
        assertEquals(contradictory ? 3 : 4, turns.get());
        assertEquals("VALID".equals(scenario) ? "DIFF_ONLY" : "NEEDS_CONFIRMATION",
            output.getSummary().getComments().get(0).getEvidenceType());
        assertFalse(output.getInvestigationTrace().toString().contains("first-pass-secret"));
        assertEquals(!contradictory, output.getInvestigationTrace().contains("BASE_RECHECK C1"));
        assertTrue(output.getInvestigationTrace().contains("VERDICT VERIFY C1 CONFIRM"));
        assertEquals(!contradictory, output.getInvestigationTrace().contains("VERDICT RECHECK C1 CONFIRM"));
        verify(source).read("A.java", base);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 4})
    void recoversOnlyMissingIdsOnceAndKeepsPriorDecisionsOnFailure(int budget) {
        properties.getReviewContext().setMaxExtraModelCalls(budget);
        AtomicInteger calls = new AtomicInteger();
        ReviewBatchOutput result = service.open(context, true, source).review(prompt, true, turn -> {
            switch (calls.incrementAndGet()) {
                case 1: return reply("{\"queries\":[]}");
                case 2:
                    return reply(DRAFT.replace("}]}", "},{\"filePath\":\"A.java\",\"line\":1,"
                        + "\"message\":\"漏答的第二个问题\",\"severity\":\"HIGH\",\"evidenceType\":\"DIFF_ONLY\"}]}"));
                case 3:
                    return reply("{\"suggestedScore\":95,\"verdicts\":[{\"id\":1,\"decision\":\"REFUTE\","
                        + "\"reason\":\"调用方已经检查\"}]}");
                case 4:
                    assertTrue(turn.getUserPrompt().contains("漏答的第二个问题"));
                    assertFalse(turn.getUserPrompt().contains("订单为空时抛异常"));
                    assertFalse(turn.getSystemPrompt().contains("TRACE_CALLERS"));
                    assertEquals(properties.getReviewContext().getOutputLimits().getVerify(), turn.getOutputTokenLimit());
                    if (budget == 4) return reply("invalid-json");
                    return reply("{\"verdicts\":[{\"id\":2,\"decision\":\"CONFIRM\",\"reason\":\"可由调用方触发\"}]}");
                default: throw new AssertionError("unexpected call");
            }
        });
        assertEquals(budget == 2 ? 3 : 4, calls.get());
        assertEquals((calls.get() - 1) * 10, result.getAdditionalInputTokens());
        assertTrue(result.getInvestigationTrace().contains("C1 REFUTE"));
        assertEquals(budget == 4, result.getInvestigationTrace().contains("RECOVER_UNAVAILABLE"));
        assertEquals(budget == 3, result.getInvestigationTrace().contains("RECOVER_ADDED C2"));
        assertEquals(1, result.getSummary().getComments().size());
        assertEquals(budget != 3, "NEEDS_CONFIRMATION".equals(result.getSummary().getComments().get(0).getEvidenceType()));
    }

    @Test
    void reservesDeletionHintsAndBinaryCompatibilityQuestionsForTheIndependentPass() {
        properties.getReviewContext().setMaxExtraModelCalls(2);
        properties.getReviewContext().setOmissionReviewEnabled(true);
        String patch = "@@ -1 +1 @@\n-public static Object find() {\n+public static String find() {\n";
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(patch));
        AtomicInteger calls = new AtomicInteger();
        service.open(context, true, source).review(prompt, true, turn -> {
            int index = calls.incrementAndGet();
            assertEquals(index == 2, turn.getFiles().get(0).getDiffChunks().get(0).contains("-1|"));
            assertEquals(index == 2, turn.getSystemPrompt().contains("comments[].oldLine"));
            assertEquals(index == 2, turn.getUserPrompt().contains("JVM 描述符"));
            return reply(index == 1 ? DRAFT : index == 2 ? "{\"comments\":[]}"
                : "{\"verdicts\":[{\"id\":1,\"decision\":\"REFUTE\",\"reason\":\"代码路径不通\"}]}");
        });
        assertEquals(3, calls.get());
        assertEquals(patch, prompt.getFiles().get(0).getDiffChunks().get(0));
    }

    private ChatCompletionResponse reply(String json) {
        ChatCompletionResponse response = new ChatCompletionResponse();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent(json);
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        choice.setFinishReason("stop");
        response.setChoices(Arrays.asList(choice));
        ChatCompletionResponse.Usage usage = new ChatCompletionResponse.Usage();
        usage.setPromptTokens(10);
        usage.setCompletionTokens(5);
        response.setUsage(usage);
        return response;
    }
}
