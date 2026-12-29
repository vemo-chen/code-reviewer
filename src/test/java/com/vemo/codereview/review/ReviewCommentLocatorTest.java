package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.entity.CodeReviewCommentCodeSnapshotEntity;
import com.vemo.codereview.review.mapper.ReviewCommentCodeSnapshotMapper;
import com.vemo.codereview.review.mapper.ReviewCommentStoreMapper;
import com.vemo.codereview.review.mapper.ReviewResultStoreMapper;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewFileContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffChunkService;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.PromptBuilderService;
import com.vemo.codereview.review.service.ReviewCommentLocator;
import com.vemo.codereview.review.service.ReviewResponseParser;
import com.vemo.codereview.review.service.ReviewResultPersistenceService;
import com.vemo.codereview.review.service.ReviewRuleService;
import com.vemo.codereview.review.service.ReviewScoreService;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class ReviewCommentLocatorTest {
    private static final String PATCH = "@@ -5,3 +10,4 @@\n before();\n-old();\n+  call();\n+++count;\n after();\n";
    private final ReviewCommentLocator locator = new ReviewCommentLocator(new DiffHunkParser());

    @Test
    void shouldCorrectPositionAndHashUsingUniqueConsecutiveNewSideLines() {
        ReviewSummary summary = parse("99", "\"before();\\r\\n  call();\\r\\n++count;\"");
        ReviewCommentDraft comment = summary.getComments().get(0);
        String staleHash = comment.getCommentHash();

        locator.validate(summary, prompt(PATCH));

        assertEquals(Integer.valueOf(11), comment.getLine());
        assertEquals(Integer.valueOf(10), comment.getCodeStartLine());
        assertEquals(Integer.valueOf(12), comment.getCodeEndLine());
        assertEquals("DIFF_ONLY", comment.getEvidenceType());
        assertNotEquals(staleHash, comment.getCommentHash());
        assertEquals(parse("11", "null").getComments().get(0).getCommentHash(), comment.getCommentHash());
    }

    @Test
    void shouldPreserveIndentationAndAnAddedLineInsideTheQuote() {
        ReviewSummary summary = parse("12", "\"  call();\\n++count;\"");
        locator.validate(summary, prompt(PATCH));
        ReviewCommentDraft comment = summary.getComments().get(0);

        assertEquals("  call();\n++count;", comment.getExistingCode());
        assertEquals(Integer.valueOf(12), comment.getLine());
        assertEquals(Integer.valueOf(11), comment.getCodeStartLine());
        assertEquals(Integer.valueOf(12), comment.getCodeEndLine());
    }

    @Test
    void shouldLocateAnExactQuoteWithoutPromotingUncertainEvidence() {
        ReviewSummary summary = parse("null", "\"  call();\\n\"");
        locator.validate(summary, prompt(PATCH));
        ReviewCommentDraft comment = summary.getComments().get(0);

        assertEquals(Integer.valueOf(11), comment.getLine());
        assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
        new ReviewScoreService().applyScores(summary);
        assertEquals(Integer.valueOf(0), summary.getDeductionScore());
    }

    @Test
    void shouldKeepLegacyAddedLineOnlyAndDiscardUnverifiedRange() {
        ReviewSummary summary = parse("11", null);
        locator.validate(summary, prompt(PATCH));
        ReviewCommentDraft comment = summary.getComments().get(0);

        assertEquals(Integer.valueOf(11), comment.getLine());
        assertNull(comment.getCodeStartLine());
        assertNull(comment.getCodeEndLine());
        assertEquals("DIFF_ONLY", comment.getEvidenceType());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"old();\"", "\"before();\"", "\"invented();\"", "\"count;\"", "\"call();\"",
        "\"  call();\\nafter();\"", "\"  call();\\n\\n\"", "\"  \"", "{}", "12"})
    void shouldNotFallBackToAPlausibleLineWhenProvidedEvidenceIsInvalid(String quote) {
        assertUnconfirmed(parse("11", quote), prompt(PATCH));
    }

    @Test
    void shouldRejectAmbiguousExcerptsEvenWithAModelLineHint() {
        assertUnconfirmed(parse("11", "\"  call();\""), prompt(PATCH, "@@ -40 +40 @@\n-old();\n+  call();"));
    }

    @Test
    void shouldNeverJoinSeparateHunksIntoAnExcerpt() {
        assertUnconfirmed(parse("11", "\"one();\\ntwo();\""),
            prompt("@@ -10 +11 @@\n-a\n+one();\n@@ -57 +58 @@\n-b\n+two();"));
    }

    @Test
    void shouldNotAttachOldContextOrIncompleteHunksToTheNewVersion() {
        assertUnconfirmed(parse("10", null), prompt(PATCH));
        assertUnconfirmed(parse("13", "null"), prompt(PATCH));
        assertUnconfirmed(parse("99", null), prompt(PATCH));
        assertUnconfirmed(parse("11", null), prompt("@@ -11 +11,0 @@\n-remove();"));
        assertUnconfirmed(parse("11", null), prompt("@@ -11 +11,2 @@\n-remove();\n+partial();"));
        assertUnconfirmed(parse("11", null), prompt("# commit abc\n" + PATCH + "# commit def\n@@ -11 +11 @@\n-a\n+b"));
    }

    @Test
    void shouldRejectCommentsOutsideThisBatchInsteadOfSearchingOtherFiles() {
        ReviewSummary summary = parse("11", "\"  call();\"");
        summary.getComments().get(0).setFilePath("Other.java");
        DomainException failure = assertThrows(DomainException.class, () -> locator.validate(summary, prompt(PATCH)));
        assertEquals("REVIEW_RESULT_PARSE_ERROR", failure.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "11"})
    void shouldNotPersistAnUnrelatedFirstSnippet(String line) {
        ReviewSummary summary = parse(line, null);
        locator.validate(summary, prompt(PATCH));
        assertNull(snapshot(summary, context(snippet(1, 4, "wrong method"))).getCurrentCode());
    }

    @Test
    void shouldDowngradeAContextClaimAndNeverRestoreHiddenCodeAfterDiffOnlyRetry() {
        ReviewCodeSnippet hidden = snippet(10, 12, "before();\n  call();\n++count;");
        ReviewExecutionContext context = context(hidden);
        ReviewSemanticUnit unit = new ReviewSemanticUnit();
        unit.setFilePath("A.java");
        unit.setDiff(PATCH);
        unit.getContextSnippets().add(hidden);
        ReviewExecutionBatch batch = new ReviewExecutionBatch();
        batch.add(unit);
        PromptBuilderService builder = new PromptBuilderService(
            new ChangeReviewFilter(), new DiffChunkService(), mock(ReviewRuleService.class));
        ReviewPromptPayload retry = builder.build(context, batch.withoutContext(), 1, 1);
        ReviewSummary summary = parse("11", null, "DIFF_WITH_CONTEXT");

        locator.validate(summary, retry);
        new ReviewScoreService().applyScores(summary);

        assertEquals(Integer.valueOf(0), summary.getDeductionScore());
        CodeReviewCommentCodeSnapshotEntity saved = snapshot(summary, context);
        assertEquals("NEEDS_CONFIRMATION", saved.getEvidenceType());
        assertNull(saved.getCurrentCode());
        assertNull(saved.getStartLine());
        assertNull(saved.getEndLine());
    }

    @Test
    void shouldUseVerifiedQuoteAndMatchingRangeInsteadOfAFullMethod() {
        ReviewSummary summary = parse("99", "\"  call();\\r\\n++count;\\r\\n\"", "DIFF_WITH_CONTEXT");
        ReviewCodeSnippet method = snippet(10, 13, "before();\n  call();\n++count;\nafter();");
        ReviewPromptPayload payload = prompt(PATCH);
        payload.getFiles().get(0).setContextSnippets(Collections.singletonList(method));
        locator.validate(summary, payload);

        CodeReviewCommentCodeSnapshotEntity saved = snapshot(summary, context(method));
        assertEquals("DIFF_WITH_CONTEXT", saved.getEvidenceType());
        assertEquals("  call();\n++count;", saved.getCurrentCode());
        assertEquals(Integer.valueOf(11), saved.getStartLine());
        assertEquals(Integer.valueOf(12), saved.getEndLine());
    }

    @Test
    void shouldUseOnlyTheVisibleNewSideSnippetForALegacyLineOnlyComment() {
        ReviewSummary summary = parse("11", null, "DIFF_WITH_CONTEXT");
        ReviewPromptPayload payload = prompt(PATCH);
        ReviewCodeSnippet visible = snippet(10, 11, "before();\n  call();");
        payload.getFiles().get(0).setContextSnippets(Collections.singletonList(visible));
        locator.validate(summary, payload);

        CodeReviewCommentCodeSnapshotEntity saved = snapshot(summary, context(snippet(1, 80, "other method")));
        assertEquals("DIFF_WITH_CONTEXT", saved.getEvidenceType());
        assertEquals(visible.getContent(), saved.getCurrentCode());
        assertEquals(Integer.valueOf(10), saved.getStartLine());
        assertEquals(Integer.valueOf(11), saved.getEndLine());
    }

    @ParameterizedTest
    @ValueSource(strings = {"old", "related"})
    void shouldAcceptAdditionalEvidenceWithoutStoringItAsNewSideCode(String kind) {
        ReviewSummary summary = parse("11", null, "DIFF_WITH_CONTEXT");
        ReviewPromptPayload payload = prompt(PATCH);
        ReviewPromptPayload.PromptFilePayload file = payload.getFiles().get(0);
        ReviewCodeSnippet additional = snippet(11, 11, "other();");
        if ("old".equals(kind)) {
            file.setOldContentStatus("FETCHED");
            file.setOldSnippets(Collections.singletonList(additional));
        } else {
            file.setRelatedSnippets(Collections.singletonList(additional));
        }

        locator.validate(summary, payload);

        CodeReviewCommentCodeSnapshotEntity saved = snapshot(summary, context(additional));
        assertEquals("DIFF_WITH_CONTEXT", saved.getEvidenceType());
        assertNull(saved.getCurrentCode());
    }

    @Test
    void shouldNotAcceptAnotherFilesContextOrAnEmptySnippetAsEvidence() {
        ReviewSummary summary = parse("11", "\"  call();\"", "DIFF_WITH_CONTEXT");
        ReviewPromptPayload payload = prompt(PATCH);
        ReviewPromptPayload.PromptFilePayload file = payload.getFiles().get(0);
        file.setContextStatus("FETCHED");
        file.setContextSnippets(Collections.singletonList(snippet(11, 11, "  ")));
        // A missing oldContentStatus keeps the base text out of the gateway request.
        file.setOldSnippets(Collections.singletonList(snippet(11, 11, "hiddenBase();")));
        ReviewPromptPayload.PromptFilePayload other = new ReviewPromptPayload.PromptFilePayload();
        other.setFilePath("Other.java");
        other.setContextSnippets(Collections.singletonList(snippet(11, 11, "other();")));
        payload.setFiles(Arrays.asList(file, other));

        locator.validate(summary, payload);

        CodeReviewCommentCodeSnapshotEntity saved = snapshot(summary, null);
        assertEquals("NEEDS_CONFIRMATION", saved.getEvidenceType());
        assertEquals("  call();", saved.getCurrentCode());
        assertEquals(Integer.valueOf(11), saved.getStartLine());
        assertEquals(Integer.valueOf(11), saved.getEndLine());
    }

    private ReviewCodeSnippet snippet(int start, int end, String content) {
        ReviewCodeSnippet snippet = new ReviewCodeSnippet();
        snippet.setStartLine(start);
        snippet.setEndLine(end);
        snippet.setContent(content);
        return snippet;
    }

    private ReviewExecutionContext context(ReviewCodeSnippet snippet) {
        ReviewFileContext file = new ReviewFileContext();
        file.setFilePath("A.java");
        file.setSnippets(Collections.singletonList(snippet));
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setFileContexts(Collections.singletonList(file));
        return context;
    }

    private CodeReviewCommentCodeSnapshotEntity snapshot(ReviewSummary summary, ReviewExecutionContext context) {
        ReviewCommentCodeSnapshotMapper snapshots = mock(ReviewCommentCodeSnapshotMapper.class);
        ReviewResultPersistenceService service = new ReviewResultPersistenceService(
            mock(ReviewResultStoreMapper.class), mock(ReviewCommentStoreMapper.class), snapshots, null, null, null, null, null);
        service.persist(1L, "provider", "model", summary, null, context);

        ArgumentCaptor<CodeReviewCommentCodeSnapshotEntity> saved =
            ArgumentCaptor.forClass(CodeReviewCommentCodeSnapshotEntity.class);
        verify(snapshots).insert(saved.capture());
        return saved.getValue();
    }

    private void assertUnconfirmed(ReviewSummary summary, ReviewPromptPayload prompt) {
        locator.validate(summary, prompt);
        ReviewCommentDraft comment = summary.getComments().get(0);
        assertNull(comment.getLine());
        assertNull(comment.getCodeStartLine());
        assertNull(comment.getCodeEndLine());
        assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
        assertEquals(parse("null", null).getComments().get(0).getCommentHash(), comment.getCommentHash());
        new ReviewScoreService().applyScores(summary);
        assertEquals(Integer.valueOf(0), summary.getDeductionScore());
    }

    private ReviewSummary parse(String line, String quote) {
        return parse(line, quote, "DIFF_ONLY");
    }

    private ReviewSummary parse(String line, String quote, String evidence) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent("{\"comments\":[{\"filePath\":\"A.java\",\"message\":\"违反项目规则\",\"category\":\"项目硬性规范\","
            + "\"evidenceType\":\"" + evidence + "\","
            + "\"codeStartLine\":2,\"codeEndLine\":900,\"line\":" + line
            + (quote == null ? "" : ",\"existingCode\":" + quote) + "}]}");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setChoices(Collections.singletonList(choice));
        return new ReviewResponseParser(new ObjectMapper()).parse(response);
    }

    private ReviewPromptPayload prompt(String... chunks) {
        ReviewPromptPayload.PromptFilePayload file = new ReviewPromptPayload.PromptFilePayload();
        file.setFilePath("A.java");
        file.setDiffChunks(Arrays.asList(chunks));
        ReviewPromptPayload prompt = new ReviewPromptPayload();
        prompt.setFiles(Collections.singletonList(file));
        return prompt;
    }
}
