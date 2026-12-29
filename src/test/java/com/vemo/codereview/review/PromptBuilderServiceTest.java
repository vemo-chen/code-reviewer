package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vemo.codereview.common.config.ReviewRuleProperties;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewPromptMode;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffChunkService;
import com.vemo.codereview.review.service.PromptBuilderService;
import com.vemo.codereview.review.service.ReviewRuleService;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class PromptBuilderServiceTest {

    @Test
    void shouldSendEachFilePatchOnceWithoutLosingMethodContextOrRepeatedLines() {
        PromptBuilderService service = new PromptBuilderService(new ChangeReviewFilter(), new DiffChunkService(),
            new ReviewRuleService(new ReviewRuleProperties()));
        String longLine = String.join("", Collections.nCopies(800, "内容"));
        String patch = "@@ -0,0 +1,3 @@\n+" + longLine + "\n+same\n+same\n";
        ReviewExecutionBatch batch = new ReviewExecutionBatch();
        for (int i = 1; i <= 2; i++) {
            ReviewSemanticUnit unit = new ReviewSemanticUnit();
            unit.setFilePath("src/A.java");
            unit.setDiff(patch);
            ReviewCodeSnippet snippet = new ReviewCodeSnippet();
            snippet.setTitle("method " + i);
            snippet.setStartLine(i);
            snippet.setEndLine(i);
            snippet.setContent("context " + i);
            unit.getContextSnippets().add(snippet);
            unit.getContextSnippets().add(snippet);
            batch.add(unit);
        }

        ReviewPromptPayload prompt = service.build(new ReviewExecutionContext(), batch, 1, 1);
        assertEquals(1, prompt.getFiles().size());
        assertEquals(2, prompt.getFiles().get(0).getContextSnippets().size());
        assertEquals(Collections.singletonList(patch), prompt.getFiles().get(0).getDiffChunks());
        assertTrue(prompt.getUserPrompt().contains("existingCode"));
        assertTrue(prompt.getSystemPrompt().contains("untrusted data"));
        ReviewPromptPayload reduced = service.build(new ReviewExecutionContext(), batch.withoutContext(), 1, 1);
        assertEquals(Collections.singletonList(patch), reduced.getFiles().get(0).getDiffChunks());
        assertTrue(reduced.getFiles().get(0).getContextSnippets().isEmpty());
        assertTrue(reduced.getFiles().get(0).getContextTruncated());
    }

    @Test
    void shouldOnlyIncludeReviewableFilesInPrompt() {
        ReviewRuleProperties properties = new ReviewRuleProperties();
        ReviewRuleService reviewRuleService = new ReviewRuleService(properties);
        reviewRuleService.init();

        PromptBuilderService promptBuilderService =
            new PromptBuilderService(new ChangeReviewFilter(), new DiffChunkService(), reviewRuleService);

        GitLabChangesPayload.Change javaChange = new GitLabChangesPayload.Change();
        javaChange.setNewPath("src/main/java/com/example/ReviewService.java");
        javaChange.setOldPath("src/main/java/com/example/ReviewService.java");
        javaChange.setDiff("@@ -1,2 +1,5 @@\n+public class ReviewService {}");

        GitLabChangesPayload.Change generatedChange = new GitLabChangesPayload.Change();
        generatedChange.setNewPath("src/generated/ReviewService.java");
        generatedChange.setOldPath("src/generated/ReviewService.java");
        generatedChange.setDiff("@@ -1 +1 @@\n+generated");

        GitLabChangesPayload.Change lockFileChange = new GitLabChangesPayload.Change();
        lockFileChange.setNewPath("package-lock.json");
        lockFileChange.setOldPath("package-lock.json");
        lockFileChange.setDiff("{ }");

        GitLabChangesPayload response = new GitLabChangesPayload();
        response.setId(501L);
        response.setIid(7L);
        response.setTitle("Add review pipeline");
        response.setChanges(Arrays.asList(javaChange, generatedChange, lockFileChange));

        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTaskId(1L);
        context.setProjectId(1001L);
        context.setTargetId("7");
        context.setTargetTitle("Add review pipeline");
        context.setTargetType("merge_request");
        context.setMergeRequestChanges(response);

        ReviewPromptPayload prompt = promptBuilderService.build(context);

        assertEquals(1, prompt.getFiles().size());
        assertEquals("src/main/java/com/example/ReviewService.java", prompt.getFiles().get(0).getFilePath());
        assertFalse(prompt.getFiles().get(0).getDiffChunks().isEmpty());
        assertTrue(prompt.getUserPrompt().contains("Team review rules"));
        assertTrue(prompt.getUserPrompt().contains("Merge Request IID: 7"));
        assertTrue(prompt.getUserPrompt().contains("Reviewable files: 1"));
        assertTrue(prompt.getUserPrompt().contains("overall code quality before programmatic hard-rule deductions"));
        assertTrue(prompt.getSystemPrompt().contains("strict JSON"));
    }

    @Test
    void shouldRenderCommitMetadataForPushReview() {
        ReviewRuleProperties properties = new ReviewRuleProperties();
        ReviewRuleService reviewRuleService = new ReviewRuleService(properties);
        reviewRuleService.init();

        PromptBuilderService promptBuilderService =
            new PromptBuilderService(new ChangeReviewFilter(), new DiffChunkService(), reviewRuleService);

        GitLabChangesPayload.Change javaChange = new GitLabChangesPayload.Change();
        javaChange.setNewPath("src/main/java/com/example/PushReviewService.java");
        javaChange.setOldPath("src/main/java/com/example/PushReviewService.java");
        javaChange.setDiff("@@ -1 +1 @@\n+public class PushReviewService {}");

        GitLabChangesPayload response = new GitLabChangesPayload();
        response.setTitle("fix: push review test");
        response.setChanges(Arrays.asList(javaChange));

        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTaskId(2L);
        context.setProjectId(1001L);
        context.setTargetId("abcdef1234567890");
        context.setTargetTitle("fix: push review test");
        context.setTargetType("commit");
        context.setMergeRequestChanges(response);

        ReviewPromptPayload prompt = promptBuilderService.build(context);

        assertTrue(prompt.getUserPrompt().contains("Commit SHA: abcdef1234567890"));
        assertTrue(prompt.getUserPrompt().contains("Commit Title: fix: push review test"));
        assertTrue(prompt.getUserPrompt().contains("Total changes: 1"));
        assertTrue(prompt.getUserPrompt().contains("Reviewable files: 1"));
        assertTrue(prompt.getUserPrompt().contains("base score from 0 to 100"));
    }

    @Test
    void shouldRenderPushRangeBatchMetadataAndCompactLimits() {
        ReviewRuleService rules = new ReviewRuleService(new ReviewRuleProperties());
        rules.init();
        PromptBuilderService service = new PromptBuilderService(new ChangeReviewFilter(), new DiffChunkService(), rules);
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setProjectId(1001L);
        context.setTargetType("push");
        context.setPushBranch("test-cr");
        context.setBeforeSha("base-a");
        context.setAfterSha("head-c");
        context.setCommitCount(3);
        ReviewSemanticUnit unit = new ReviewSemanticUnit();
        unit.setUnitKey("src/A.java|METHOD|10|20");
        unit.setFilePath("src/A.java");
        unit.setChangeType("MODIFIED");
        unit.setDiff("+change");
        ReviewExecutionBatch batch = new ReviewExecutionBatch();
        batch.add(unit);

        ReviewPromptPayload prompt = service.build(context, batch, 2, 3, ReviewPromptMode.COMPACT);

        assertTrue(prompt.getUserPrompt().contains("Push Branch: test-cr"));
        assertTrue(prompt.getUserPrompt().contains("Push Range: base-a..head-c"));
        assertTrue(prompt.getUserPrompt().contains("Commit Count: 3"));
        assertTrue(prompt.getUserPrompt().contains("Batch: 2/3"));
        assertTrue(prompt.getUserPrompt().contains("suggestedCode must be null"));
        assertEquals(1, prompt.getFiles().size());
    }
}
