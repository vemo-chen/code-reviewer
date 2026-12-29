package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.model.ReviewSummary;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewDeletionMappingTest {
    private static final String PATCH = "@@ -10,3 +12,3 @@\n int size() {\n-  return n;\n+  return meter.size();\n }\n"
        + "@@ -23,3 +25,2 @@\n void clear() {\n-  n = 0;\n }\n";
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReviewCommentLocator locator = new ReviewCommentLocator(new DiffHunkParser());

    @Test
    void numbersBothSidesWithoutChangingThePatchOrExposingOldDataInTheResult() {
        ReviewPromptPayload prompt = prompt(PATCH);
        List<PromptFilePayload> view = locator.numberedFiles(prompt.getFiles());
        String rendered = view.get(0).getDiffChunks().get(0);
        assertTrue(rendered.contains("-11|  return n;\n+13|  return meter.size();\n"));
        assertTrue(rendered.contains("-24|  n = 0;"));
        assertTrue(ReviewCommentLocator.deletionInstructions(view).contains("oldLine"));
        List<PromptFilePayload> plan = locator.numberedFiles(prompt.getFiles(), false);
        assertTrue(ReviewCommentLocator.deletionInstructions(plan).isEmpty());
        assertTrue(plan.get(0).getDiffChunks().get(0).contains("-  n = 0;"));
        assertEquals(PATCH, prompt.getFiles().get(0).getDiffChunks().get(0));
        ReviewSummary result = parse("13", "24");
        locator.validate(result, prompt, true);
        ReviewCommentDraft draft = result.getComments().get(0);
        assertEquals(24, draft.getOldLine());
        assertEquals(13, draft.getLine());
        assertEquals("LINKED", draft.getMappingStatus());
        assertNull(draft.getVerifiedCurrentCode());
        assertFalse(mapper.valueToTree(draft).has("oldLine"));
        assertFalse(mapper.valueToTree(draft).has("mappingStatus"));
        String hash = draft.getCommentHash();
        locator.validate(result, prompt, true);
        assertEquals(hash, draft.getCommentHash());
        assertEquals("LINKED", draft.getMappingStatus());
    }

    @Test
    void crossMethodConfirmationMustCiteTheRemovedWriteInTheMatchingBase() {
        ReviewPromptPayload payload = prompt("@@ -4 +4 @@\n-  return n;\n+  return meter.size();\n"
            + "@@ -8 +7,0 @@\n-  n = 0;\n");
        String before = "class A {\n int n;\n int size() {\n  return n;\n }\n void clear() {\n  reset();\n  n = 0;\n }\n}";
        String after = before.replace("return n;", "return meter.size();").replace("  n = 0;\n", "");
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef("1111111111111111111111111111111111111111");
        context.setTargetRef("2222222222222222222222222222222222222222");
        context.setSupportedFileExtensions("java");
        payload.getFiles().get(0).setOldRef(context.getTargetRef());
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) { return Collections.singletonList("A.java"); }
            public String read(String path, String ref) { return context.getSourceRef().equals(ref) ? after : before; }
        };
        ReviewSummary result = parse("4", "8");
        locator.validate(result, payload, true);
        ReviewBaselineEvidence baseline = new ReviewBaselineEvidence();
        baseline.collect(new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 8192, 8),
            payload.getFiles(), result.getComments());
        assertTrue(baseline.instructions().contains("B8|n = 0;"));
        assertEquals("DIFF_ONLY", result.getComments().get(0).getEvidenceType());
        ObjectNode answer = mapper.createObjectNode();
        ObjectNode claim = answer.putArray("verdicts").addObject().put("id", 1).put("decision", "CONFIRM");
        ObjectNode delta = claim.putObject("delta").put("kind", "REGRESSION").put("baseLine", 4)
            .put("input", "clear after increment").put("before", "zero").put("after", "nonzero");
        List<String> trace = new ArrayList<>();
        baseline.check(answer, trace);
        assertEquals("UNCERTAIN", claim.get("decision").asText());
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM MISSING_DELETED_LINE"));
        claim.put("decision", "CONFIRM");
        delta.putArray("baseLines").add(8);
        baseline.check(answer, trace);
        assertEquals("CONFIRM", claim.get("decision").asText());
        assertTrue(trace.contains("BASE_LINKED C1"));
    }

    @Test
    void locatesUnambiguousReplacementWithoutPromotingUncertainEvidence() {
        ReviewSummary result = parse("null", "11");
        ReviewCommentDraft draft = result.getComments().get(0);
        locator.validate(result, prompt(PATCH), true);
        assertEquals("REPLACED", draft.getMappingStatus());
        assertEquals(13, draft.getLine());
        assertEquals("NEEDS_CONFIRMATION", draft.getEvidenceType());
        locator.validate(result, prompt(PATCH), true);
        assertEquals(13, draft.getLine());
        assertEquals("NEEDS_CONFIRMATION", draft.getEvidenceType());
    }

    @Test
    void neverUsesAnAdjacentContextLineOrChoosesAmongMultipleAdditions() {
        assertRejected(parse("null", "24"), prompt(PATCH), "NO_ANCHOR");
        assertRejected(parse("25", "24"), prompt(PATCH), "INVALID_ANCHOR");
        assertRejected(parse("null", "7"), prompt("@@ -7 +9,2 @@\n-x();\n+y();\n+z();"), "AMBIGUOUS");
        assertRejected(parse("null", "1"), prompt("@@ -1 +0,0 @@\n-old();"), "NO_ANCHOR");
        assertRejected(parse("null", "4"), prompt("@@ -4 +3,0 @@\n-old();"), "NO_ANCHOR");
    }

    @Test
    void multiLineReplacementsRequireBaselineEvidenceForTheRequestedLine() {
        ReviewSummary result = parse("9", "7");
        locator.validate(result, prompt("@@ -7 +9,2 @@\n-x();\n+y();\n+z();"), true);
        assertEquals("LINKED", result.getComments().get(0).getMappingStatus());
    }

    @Test
    void aSupplementCannotOverrideBadNewSideEvidence() {
        ReviewSummary result = parse("13", "11");
        result.getComments().get(0).setExistingCode("  return n;");
        assertRejected(result, prompt(PATCH), "INVALID_ANCHOR");
        assertRejected(parse("99", "11"), prompt(PATCH), "INVALID_ANCHOR");
        assertRejected(parse("\"13\"", "11"), prompt(PATCH), "INVALID_ANCHOR");
    }

    @Test
    void noCrossHunkLocationWithoutAnAuthorizedInvestigation() {
        ReviewSummary result = parse("13", "24");
        locator.validate(result, prompt(PATCH));
        assertNull(result.getComments().get(0).getLine());
        assertEquals("NEEDS_CONFIRMATION", result.getComments().get(0).getEvidenceType());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"11\"", "11.0", "0", "-11", "false", "23", "22", "2147483648"})
    void rejectsNonDeletedOrInvalidOldCoordinatesEvenWithAValidAddition(String old) {
        assertRejected(parse("13", old), prompt(PATCH), "INVALID_OLD");
    }

    @Test
    void rejectsAmbiguousRevisionPairsAndIncompletePatches() {
        assertRejected(parse("13", "11"), prompt(PATCH, PATCH), "INVALID_OLD");
        assertRejected(parse("13", "11"), prompt("# commit abc\n" + PATCH), "INVALID_OLD");
        assertRejected(parse("13", "11"), prompt(PATCH, "@@ -40,2 +45 @@\n-end();\n+last();"), "INVALID_OLD");
    }

    @Test
    void ordinaryNewSideCasesDoNotAcquireAnOldSideRequirement() {
        ReviewSummary result = parse("13", "null");
        locator.validate(result, prompt(PATCH), true);
        assertEquals("DIFF_ONLY", result.getComments().get(0).getEvidenceType());
        assertNull(result.getComments().get(0).getMappingStatus());
        ReviewPromptPayload nonJava = prompt(PATCH);
        nonJava.getFiles().get(0).setFilePath("A.vue");
        assertTrue(ReviewCommentLocator.deletionInstructions(locator.numberedFiles(nonJava.getFiles())).isEmpty());
        assertTrue(ReviewCommentLocator.deletionInstructions(
            locator.numberedFiles(prompt("@@ -0,0 +1 @@\n+added();").getFiles())).isEmpty());
    }

    private void assertRejected(ReviewSummary result, ReviewPromptPayload prompt, String status) {
        ReviewCommentDraft draft = result.getComments().get(0);
        for (int i = 0; i < 2; i++) {
            locator.validate(result, prompt, true);
            assertEquals(status, draft.getMappingStatus());
            assertNull(draft.getLine());
            assertNull(draft.getVerifiedCurrentCode());
            assertEquals("NEEDS_CONFIRMATION", draft.getEvidenceType());
        }
    }

    private ReviewSummary parse(String line, String old) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent("{\"comments\":[{\"filePath\":\"A.java\",\"message\":\"state mismatch\","
            + "\"line\":" + line + ",\"oldLine\":" + old + ",\"evidenceType\":\"DIFF_ONLY\"}]}");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setChoices(Collections.singletonList(choice));
        return new ReviewResponseParser(mapper).parse(response);
    }

    private ReviewPromptPayload prompt(String... chunks) {
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath("A.java");
        file.setDiffChunks(Arrays.asList(chunks));
        ReviewPromptPayload prompt = new ReviewPromptPayload();
        prompt.setFiles(Collections.singletonList(file));
        return prompt;
    }
}
