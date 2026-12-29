package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vemo.codereview.review.model.ReviewCommentDraft;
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

class ReviewAnchorPrecisionTest {
    private static final String SOURCE = "    public static <T> Queue<T> copy(final List<? extends T> items) {";
    private static final String QUOTE = "Queue<T> copy(...)";
    private static final String PATCH = "@@ -10,2 +12,2 @@\n @Safe\n-"
        + SOURCE.replace("Queue", "Collection") + "\n+" + SOURCE;
    private final ReviewCommentLocator locator = new ReviewCommentLocator(new DiffHunkParser());
    private final ReviewCommentDraft comment = new ReviewCommentDraft();
    private final ReviewSummary summary = new ReviewSummary();
    private final PromptFilePayload file = new PromptFilePayload();
    private final ReviewPromptPayload prompt = new ReviewPromptPayload();
    private final List<String> log = new ArrayList<>();

    ReviewAnchorPrecisionTest() {
        file.setFilePath("PrivateFile.java");
        file.setChangeType("MODIFIED");
        file.setDiffChunks(Collections.singletonList(PATCH));
        prompt.setFiles(Collections.singletonList(file));
        comment.setFilePath(file.getFilePath());
        comment.setLine(13);
        comment.setExistingCode(QUOTE);
        comment.setEvidenceType("DIFF_ONLY");
        summary.setComments(Collections.singletonList(comment));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "public static <T> Queue<T> copy(final List<? extends T> items) {",
        "+13|public static <T> Queue <T> copy ( final List <? extends T> items ) {\r\n",
        "Queue<T> copy(final List<? extends T> items)",
        "public static <T> Queue<T> copy(…) {",
        "Queue<T> copy(...)"
    })
    void verifiesOnlyTheReportedAdditionAndStoresItsOriginalText(String quote) {
        comment.setExistingCode(quote);
        validate();
        assertEquals(13, comment.getLine());
        assertEquals(13, comment.getCodeStartLine());
        assertEquals(13, comment.getCodeEndLine());
        assertEquals(SOURCE, comment.getVerifiedCurrentCode());
        assertEquals(quote, comment.getExistingCode());
        assertEquals("DIFF_ONLY", comment.getEvidenceType());
        assertTrue(log.contains("SOURCE REVIEW 1 C1 OLD 0 RAW 13 NEW 13 LOCATED READY FILE 1"));
        assertTrue(log.contains("ANCHOR REVIEW 1 C1 QUOTE_MISMATCH JAVA_DECLARATION"));
        assertFalse(log.toString().contains("Queue"));
        assertFalse(log.toString().contains("PrivateFile"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Collection<T> copy(...)", "Queue<R> copy(...)", "Queue<T> copyOf(...)", "Queue<T> copy()",
        "Queue<T> copy(final Set<? extends T> items)", "private static <T> Queue<T> copy(...) {",
        "copy(...)", "Queue<T>", "Queue<T> copy(...)\n}", "+14|Queue<T> copy(...)",
        "-11|Queue<T> copy(...)", "Queue<T> copy(...) { /* private */", "Queue<T> copy(...) { return null; }"
    })
    void rejectsConflictingIncompleteAndUntrustedExcerpts(String quote) {
        comment.setExistingCode(quote);
        assertRejected("QUOTE_MISMATCH");
        assertFalse(log.toString().contains("private"));
    }

    @Test
    void aReviewWithoutInvestigationDoesNotAcceptAbbreviations() {
        locator.validate(summary, prompt);
        assertNull(comment.getLine());
        assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
    }

    @Test
    void rejectsAnAmbiguousAbbreviationEvenWithAValidHint() {
        file.setDiffChunks(Arrays.asList(PATCH, "@@ -30 +30 @@\n-void update() {\n+"
            + SOURCE.replace("List", "Set")));
        assertRejected("AMBIGUOUS_QUOTE");
    }

    @Test
    void neverRelocatesAnExactQuoteAwayFromAnotherValidAdditionEvenOnRetry() {
        file.setDiffChunks(Arrays.asList(PATCH, "@@ -30 +30 @@\n-void update() {\n+void change() {"));
        comment.setExistingCode("void change() {");
        assertRejected("QUOTE_CONFLICT");
        locator.validate(summary, prompt);
        assertNull(comment.getLine());
    }

    @Test
    void doesNotRepairAnUntrustedFileOrCoordinates() {
        file.setDiffChunks(Arrays.asList(PATCH, "@@ -11 +13 @@\n-old();\n+other();"));
        assertRejected("UNTRUSTED_DIFF");
        file.setDiffChunks(Collections.singletonList("# commit abc\n" + PATCH));
        assertRejected("UNTRUSTED_DIFF");
        file.setDiffChunks(Collections.singletonList(PATCH.replace("+12,2", "+12,3")));
        assertRejected("UNTRUSTED_DIFF");
        file.setDiffChunks(Collections.singletonList(PATCH));
        prompt.setFiles(Arrays.asList(file, file));
        assertRejected("UNTRUSTED_DIFF");
    }

    @Test
    void leavesInvalidHintsNonJavaAndDeletionCandidatesUnrepaired() {
        assertRejectedAt(12, "INVALID_HINT");
        assertRejectedAt(null, "INVALID_HINT");
        file.setFilePath("PrivateFile.txt");
        comment.setFilePath(file.getFilePath());
        assertRejected("QUOTE_MISMATCH");
        file.setFilePath("PrivateFile.java");
        comment.setFilePath(file.getFilePath());
        comment.setOldLine(11);
        assertRejected("QUOTE_MISMATCH");
        assertEquals("INVALID_ANCHOR", comment.getMappingStatus());
    }

    @Test
    void recoveringTheCoordinateDoesNotConfirmUncertainEvidence() {
        comment.setEvidenceType("NEEDS_CONFIRMATION");
        validate();
        assertEquals(13, comment.getLine());
        assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
    }

    @Test
    void disablingTheExperimentRequiresAnExactQuoteAgain() {
        String flag = "review.experiment.anchorPrecision";
        String previous = System.setProperty(flag, "false");
        try {
            validate();
            assertNull(comment.getLine());
            assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
            assertTrue(log.contains("SOURCE REVIEW 1 C1 OLD 0 RAW 13 NEW 0 REJECTED LOCATION_PENDING FILE 1"));
        } finally {
            if (previous == null) System.clearProperty(flag);
            else System.setProperty(flag, previous);
        }
    }

    private void assertRejected(String reason) {
        assertRejectedAt(13, reason);
    }

    private void assertRejectedAt(Integer line, String reason) {
        comment.setLine(line);
        comment.setEvidenceType("DIFF_ONLY");
        validate();
        assertNull(comment.getLine());
        assertNull(comment.getVerifiedCurrentCode());
        assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
        assertTrue(log.contains("ANCHOR REVIEW 1 C1 " + reason + " REJECTED"), log.toString());
    }

    private void validate() {
        log.clear();
        ReviewCandidateTrace trace = new ReviewCandidateTrace(summary, prompt);
        locator.validate(summary, prompt, true, trace);
        trace.record(log, "REVIEW", summary, summary, 0);
    }
}
