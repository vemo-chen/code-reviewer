package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ReviewCounterEvidenceTest {
    private static final String BASE = "1111111111111111111111111111111111111111";
    private static final String HEAD = "2222222222222222222222222222222222222222";
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> trace = new ArrayList<>();
    private final ReviewCommentDraft draft = new ReviewCommentDraft();
    private final ObjectNode result = mapper.createObjectNode();
    private final ObjectNode row = result.putArray("verdicts").addObject().put("id", 1)
        .put("decision", "CONFIRM").put("counter", "NEW").put("reason", "private reason");
    private final ObjectNode delta = row.putObject("delta").put("kind", "REGRESSION").put("baseLine", 3)
        .put("input", "null").put("before", "false").put("after", "NPE").put("nullReceiver", "key");

    private ReviewBaselineEvidence collect(String before, String after, String patch, int line) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(HEAD);
        context.setTargetRef(BASE);
        context.setSupportedFileExtensions("java");
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath("Data.java");
        file.setOldRef(BASE);
        file.setDiffChunks(Collections.singletonList(patch));
        draft.setFilePath(file.getFilePath());
        draft.setLine(line);
        draft.setEvidenceType("DIFF_ONLY");
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return Collections.singletonList(file.getFilePath());
            }
            public String read(String path, String ref) {
                return HEAD.equals(ref) ? after : before;
            }
        };
        ReviewRepositoryQueries repo = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 8192, 8);
        ReviewBaselineEvidence evidence = new ReviewBaselineEvidence();
        evidence.collect(repo, Collections.singletonList(file), Collections.singletonList(draft));
        return evidence;
    }

    private ReviewBaselineEvidence paired(String statement) {
        String base = "class Data {\n boolean check(String key) {\n  return false;\n }\n}";
        return collect(base, base.replace("return false;", statement),
            "@@ -3 +3 @@\n-  return false;\n+  " + statement, 3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"return key != null && key.isEmpty();", "return null == key || key.isEmpty();",
        "if (key == null) return false; return key.isEmpty();", "return key == null ? false : key.isEmpty();",
        "if (key == null) { throw new IllegalArgumentException(); } return key.isEmpty();",
        "if (key != null) return key.isEmpty(); return false;", "if (key == null) return true; else return key.isEmpty();"})
    void blocksExplicitNullDereferenceBehindAGuard(String statement) {
        ReviewBaselineEvidence evidence = paired(statement);
        evidence.check(result, trace);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(evidence.blocked(1));
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM NULL_GUARD"));
        assertFalse(trace.toString().contains("key"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"return key == null && key.isEmpty();", "return key != null || key.isEmpty();",
        "if (key == null) { doSomething(); } return key.isEmpty();", "return key != null ? false : key.isEmpty();",
        "return key != null & key.isEmpty();", "return key.isEmpty() && key != null;",
        "if (key != null) { key = null; return key.isEmpty(); } return false;",
        "return (key != null && key.isEmpty()) || key.isEmpty();"})
    void doesNotTransferProtectionToOtherPaths(String statement) {
        ReviewBaselineEvidence evidence = paired(statement);
        assertEquals(1, evidence.size());
        evidence.check(result, trace);
        assertEquals("CONFIRM", row.path("decision").asText());
    }

    @Test
    void requiresAnExplicitlyIdentifiedReceiver() {
        ReviewBaselineEvidence evidence = paired("return key != null && key.isEmpty();");
        delta.put("nullReceiver", "other");
        evidence.check(result, trace);
        assertEquals("CONFIRM", row.path("decision").asText());
    }

    @Test
    void rejectsConflictingChecksWithoutLeakingFreeTextOrAutomaticallyRefuting() {
        for (String code : new String[]{"GUARD", "INPUT", "SAME", "OPEN", "private detail"}) {
            row.put("decision", "CONFIRM").put("counter", code);
            ReviewBaselineEvidence evidence = new ReviewBaselineEvidence();
            evidence.check(result, trace);
            assertEquals("UNCERTAIN", row.path("decision").asText());
            assertTrue(evidence.blocked(1));
        }
        row.put("decision", "REFUTE").put("counter", "NEW");
        new ReviewBaselineEvidence().check(result, trace);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(trace.contains("COUNTER_DETAIL C1 INVALID_COUNTER"));
        assertTrue(trace.contains("COUNTER_DETAIL C1 INPUT"));
        assertFalse(trace.toString().contains("private"));
    }

    @Test
    void usesAnExplicitEnumInTheVerdictSchemaAndChecksConflictingLegacyValues() {
        assertTrue(ReviewCounterEvidence.schemaField().contains("\"counterCode\":\"NEW|SAME|GUARD|INPUT|OTHER|OPEN\""));
        row.remove("counter");
        row.put("counterCode", "NEW");
        assertNull(ReviewCounterEvidence.conflict(row, true, trace));
        row.put("counter", "GUARD");
        assertEquals("COUNTER_CONFLICT", ReviewCounterEvidence.conflict(row, true, trace));
        row.remove("counter");
        row.put("counterCode", "解释文本");
        assertEquals("INVALID_COUNTER", ReviewCounterEvidence.conflict(row, true, trace));
        assertFalse(trace.toString().contains("解释文本"));
        disabled("counterEvidence", () -> assertEquals("", ReviewCounterEvidence.schemaField()));
    }

    @Test
    void missingCounterUsesExistingEvidenceRequirements() {
        row.remove("counter");
        ReviewBaselineEvidence evidence = paired("return key.isEmpty();");
        evidence.check(result, trace);
        assertEquals("CONFIRM", row.path("decision").asText());
        assertTrue(trace.contains("COUNTER_DETAIL C1 OMITTED"));
        row.remove("delta");
        evidence.check(result, trace);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM MISSING_DELTA"));
    }

    @Test
    void preExistingFaultNeedsAnObservedBaseComparison() {
        ReviewBaselineEvidence evidence = paired("return key.isEmpty();");
        row.put("decision", "REFUTE").put("counter", "SAME");
        row.remove("delta");
        evidence.check(result, trace);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(trace.contains("COUNTER_DETAIL C1 MISSING_SAME_EVIDENCE"));
        row.put("decision", "REFUTE").set("delta", delta.put("kind", "SAME").put("after", "false")
            .put("entry", "check").put("headLine", 3));
        evidence.check(result, trace);
        assertEquals("REFUTE", row.path("decision").asText());
        assertTrue(trace.contains("BASE_SAME C1"));
    }

    @Test
    void suppliesNewDelegatesToTheIndependentRecheckWithoutExposingLiteralsOrUnrelatedMethods() {
        String base = "class Data {\n boolean check(String key) {\n  return false;\n }\n}";
        String head = base.replace("return false;", "return accepts(key);").replace("\n}",
            "\n boolean accepts(String key) { return test(key); }"
            + "\n boolean test(String key) { return key != null && key.equals(\"private literal\"); }"
            + "\n boolean test() { return unrelated(); }\n}");
        ReviewBaselineEvidence evidence = collect(base, head,
            "@@ -3 +3 @@\n-  return false;\n+  return accepts(key);", 3);
        assertFalse(evidence.instructions().contains("private literal"));
        assertFalse(evidence.instructions().contains("boolean accepts"));
        String second = evidence.instructions(Collections.singleton(1));
        assertTrue(second.contains("boolean accepts"), second);
        assertTrue(second.contains("key != null && key.equals"), second);
        assertFalse(second.contains("unrelated") || second.contains("private literal"), second);
        delta.put("baseLine", 5);
        evidence.check(result, trace, true);
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM UNSEEN_LINE"));
    }

    private ReviewBaselineEvidence related() {
        String before = "class Data {\n int value;\n void reset() {\n  value = 0;\n }\n int read() {\n  return value;\n }\n}";
        String after = before.replace("  value = 0;", "  value++;").replace("return value;", "return value + 1;");
        return collect(before, after, "@@ -4,4 +4,4 @@\n-  value = 0;\n+  value++;\n  }\n  int read() {\n-  return value;\n+  return value + 1;", 7);
    }

    @Test
    void hiddenLinksCannotBeCitedUntilDisplayedToTheRecheck() {
        disabled("baselineDisplay", () -> {
            ReviewBaselineEvidence evidence = related();
            delta.put("baseLine", 4);
            assertFalse(evidence.instructions().contains("B4|"));
            evidence.check(result, trace);
            assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM UNSEEN_LINE"));
            assertNotNull(evidence.repair(1));
            assertTrue(evidence.instructions(Collections.singleton(1)).contains("B4|"));
            row.put("decision", "CONFIRM");
            evidence.check(result, trace, true);
            assertEquals("CONFIRM", row.path("decision").asText());
        });
    }

    @Test
    void disabledLinkSelectionStillChecksThePrimaryAndDoesNotAuthorizeAnUnseenOldLine() {
        disabled("relatedMethods", () -> {
            draft.setMappingStatus("LINKED");
            draft.setOldLine(4);
            ReviewBaselineEvidence evidence = related();
            assertTrue(evidence.instructions().contains("B7|"));
            assertFalse(evidence.instructions(Collections.singleton(1)).contains("B4|"));
            assertEquals("NEEDS_CONFIRMATION", draft.getEvidenceType());
        });
    }

    @Test
    void disabledRepairDoesNotRouteAnUnsupportedConfirmationToAnOrdinaryAppeal() {
        disabled("baselineRepair", () -> {
            ReviewBaselineEvidence evidence = paired("return key.isEmpty();");
            row.remove("delta");
            evidence.check(result, trace);
            assertTrue(evidence.blocked(1));
            assertNull(evidence.repair(1));
        });
    }

    @Test
    void disabledCountercheckPreservesPriorBehaviorButStillRequiresDeletedCoordinates() {
        disabled("counterEvidence", () -> {
            row.put("counter", "GUARD");
            assertEquals("", ReviewCounterEvidence.instructions());
            paired("return key != null && key.isEmpty();").check(result, trace);
            assertEquals("CONFIRM", row.path("decision").asText());
            draft.setMappingStatus("LINKED");
            draft.setOldLine(4);
            delta.put("baseLine", 7);
            related().check(result, trace);
            assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM MISSING_DELETED_LINE"));
        });
    }

    private void disabled(String option, Runnable check) {
        String key = "review.experiment." + option;
        String previous = System.setProperty(key, "false");
        try {
            check.run();
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }
}
