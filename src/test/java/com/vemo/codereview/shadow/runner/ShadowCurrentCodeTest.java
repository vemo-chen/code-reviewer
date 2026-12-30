package com.vemo.codereview.shadow.runner;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload.Change;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.ReviewCommentLocator;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import com.vemo.codereview.shadow.ShadowSnapshot;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ShadowCurrentCodeTest {
    private static final String PATH = "src/Demo.java";
    private static final String PATCH = "@@ -10,4 +10,3 @@\r\n before();\r\n-old();\r\n-legacy();\r\n"
        + "+  run();\r\n after();\r\n@@ -20 +19 @@\n-old();\n+other();\n\\ No newline at end of file\n";

    private final AppProperties properties = new AppProperties();
    private final DiffHunkParser parser = new DiffHunkParser();
    private final ShadowCurrentCode currentCode = new ShadowCurrentCode(parser, new ReviewContextBudgetService(properties));

    @Test
    void fillsLineOnlyFindingsFromTheirVisibleHunksWithoutChangingTheVerdict() throws Exception {
        ReviewCommentDraft first = issue(11);
        ReviewCommentDraft second = issue(19);
        ReviewSummary summary = summary(first, second);
        summary.setFinalScore(78);
        first.setSuggestion("先校验输入");
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath(PATH);
        file.setDiffChunks(Collections.singletonList(PATCH));
        ReviewPromptPayload prompt = new ReviewPromptPayload();
        prompt.setFiles(Collections.singletonList(file));
        new ReviewCommentLocator(parser).validate(summary, prompt);
        assertThat(first.getVerifiedCurrentCode()).isNull();
        String hash = first.getCommentHash();

        currentCode.fill(summary, context(change(PATCH)));

        assertThat(first.getVerifiedCurrentCode()).isEqualTo("before();\n  run();\nafter();");
        assertThat(first.getCodeStartLine()).isEqualTo(10);
        assertThat(first.getCodeEndLine()).isEqualTo(12);
        assertThat(first.getLine()).isEqualTo(11);
        assertThat(first.getEvidenceType()).isEqualTo("DIFF_ONLY");
        assertThat(first.getSuggestion()).isEqualTo("先校验输入");
        assertThat(first.getCommentHash()).isEqualTo(hash);
        assertThat(summary.getFinalScore()).isEqualTo(78);
        assertThat(second.getVerifiedCurrentCode()).isEqualTo("other();");
        assertThat(second.getCodeStartLine()).isEqualTo(19);
        assertThat(second.getCodeEndLine()).isEqualTo(19);
        ObjectMapper mapper = new ObjectMapper();
        ReviewSummary saved = mapper.readValue(ShadowSnapshot.encode(mapper, summary), ReviewSummary.class);
        assertThat(saved.getComments().get(0).getVerifiedCurrentCode()).isEqualTo(first.getVerifiedCurrentCode());
    }

    @Test
    void preservesVerifiedExcerptsAndSkipsPendingOrUnsupportedLocations() {
        ReviewCommentDraft verified = issue(11);
        verified.setVerifiedCurrentCode("  run();");
        verified.setCodeStartLine(11);
        verified.setCodeEndLine(11);
        ReviewCommentDraft pending = issue(11);
        pending.setEvidenceType("NEEDS_CONFIRMATION");
        ReviewCommentDraft other = issue(11);
        other.setFilePath("elsewhere/Demo.java");
        ReviewSummary summary = summary(verified, pending, other, issue(null), issue(10), issue(13));

        currentCode.fill(summary, context(change(PATCH)));

        assertThat(verified.getVerifiedCurrentCode()).isEqualTo("  run();");
        assertThat(verified.getCodeStartLine()).isEqualTo(11);
        assertThat(verified.getCodeEndLine()).isEqualTo(11);
        assertThat(summary.getComments().subList(1, summary.getComments().size()))
            .allSatisfy(ShadowCurrentCodeTest::assertAbsent);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "@@ -11 +11 @@\n-old();\n+run();\n@@ -20 +20,2 @@\n-context();\n+partial();",
        "@@ -11 +11 @@\n-old();\n+run();\n@@ -11 +11 @@\n-old();\n+other();",
        "# commit abc\n@@ -11 +11 @@\n-old();\n+run();",
        "@@ -11 +11,0 @@\n-deleted();"
    })
    void rejectsIncompleteOverlappingMixedRevisionAndDeletedPatches(String patch) {
        ReviewCommentDraft comment = issue(11);
        currentCode.fill(summary(comment), context(change(patch)));
        assertAbsent(comment);
    }

    @Test
    void rejectsAmbiguousSuppressedAndOversizedFiles() {
        ReviewCommentDraft comment = issue(11);
        ReviewSummary summary = summary(comment);
        currentCode.fill(summary, context(change(PATCH), change(PATCH)));
        assertAbsent(comment);
        Change suppressed = change(PATCH);
        suppressed.setCollapsed(true);
        currentCode.fill(summary, context(suppressed));
        assertAbsent(comment);
        String multiByte = "@@ -11 +11 @@\n-old();\n+验证();";
        properties.getReviewContext().setMaxFileBytes(multiByte.length());
        currentCode.fill(summary, context(change(multiByte)));
        assertAbsent(comment);
    }

    @Test
    void limitsNewFileExcerptsToNearbyNewSideLinesAndOmitsOversizedRows() {
        ReviewCommentDraft comment = issue(5);
        comment.setEvidenceType("DIFF_WITH_CONTEXT");
        Change added = change("@@ -0,0 +1,9 @@\n+1\n+2\n+3\n+4\n+5\n+6\n+7\n+8\n+9\n");
        added.setNewFile(true);
        currentCode.fill(summary(comment), context(added));
        assertThat(comment.getVerifiedCurrentCode()).isEqualTo("2\n3\n4\n5\n6\n7\n8");
        assertThat(comment.getCodeStartLine()).isEqualTo(2);
        assertThat(comment.getCodeEndLine()).isEqualTo(8);

        ReviewCommentDraft small = issue(1);
        ReviewCommentDraft huge = issue(2);
        String patch = "@@ -0,0 +1,2 @@\n+keep();\n+" + String.join("", Collections.nCopies(4097, "x"));
        currentCode.fill(summary(small, huge), context(change(patch)));
        assertThat(small.getVerifiedCurrentCode()).isEqualTo("keep();");
        assertThat(small.getCodeStartLine()).isEqualTo(1);
        assertThat(small.getCodeEndLine()).isEqualTo(1);
        assertAbsent(huge);
    }

    private static void assertAbsent(ReviewCommentDraft comment) {
        assertThat(comment.getVerifiedCurrentCode()).isNull();
        assertThat(comment.getCodeStartLine()).isNull();
        assertThat(comment.getCodeEndLine()).isNull();
    }

    private static ReviewExecutionContext context(Change... changes) {
        GitLabChangesPayload payload = new GitLabChangesPayload();
        payload.setChanges(Arrays.asList(changes));
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setMergeRequestChanges(payload);
        return context;
    }

    private static Change change(String patch) {
        Change change = new Change();
        change.setNewPath(PATH);
        change.setDiff(patch);
        return change;
    }

    private static ReviewSummary summary(ReviewCommentDraft... comments) {
        ReviewSummary summary = new ReviewSummary();
        summary.setComments(Arrays.asList(comments));
        return summary;
    }

    private static ReviewCommentDraft issue(Integer line) {
        ReviewCommentDraft comment = new ReviewCommentDraft();
        comment.setFilePath(PATH);
        comment.setLine(line);
        comment.setEvidenceType("DIFF_ONLY");
        return comment;
    }
}
