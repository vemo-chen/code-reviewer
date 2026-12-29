package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewFileContext;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.ReviewSemanticUnitPlanner;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewSemanticUnitPlannerTest {
    private final ReviewSemanticUnitPlanner planner = new ReviewSemanticUnitPlanner(new ChangeReviewFilter(), new DiffHunkParser());

    @Test
    void shouldDistinguishAnIncompletePatchFromExcludedPathsAndMetadataChanges() {
        ChangeReviewFilter filter = new ChangeReviewFilter();
        GitLabChangesPayload.Change missing = change("src/A.java", false);
        missing.setDiff("");
        assertEquals("GITLAB_DIFF_INCOMPLETE", assertThrows(DomainException.class,
            () -> filter.filterReviewableChanges(Arrays.asList(missing), ".java")).getCode());
        missing.setRenamedFile(true);
        GitLabChangesPayload.Change mode = change("src/B.java", false);
        mode.setDiff("");
        mode.setAMode("100644");
        mode.setBMode("100755");
        assertEquals(0, filter.filterReviewableChanges(Arrays.asList(missing, mode,
            change("target/A.java", false), change("app/target/A.java", false)), ".java").size());
        missing.setTooLarge(true);
        assertThrows(DomainException.class, () -> filter.filterReviewableChanges(Arrays.asList(missing), ".java"));
    }

    @Test
    void shouldRejectTruncatedPatchesEvenWhenContextIsOff() {
        ReviewExecutionContext context = new ReviewExecutionContext();
        GitLabChangesPayload changes = new GitLabChangesPayload();
        GitLabChangesPayload.Change incomplete = change("src/A.java", false);
        incomplete.setDiff("@@ -1,2 +1,2 @@\n-old\n+new\n");
        changes.setChanges(Arrays.asList(incomplete));
        context.setMergeRequestChanges(changes);

        assertEquals("GITLAB_DIFF_INCOMPLETE",
            assertThrows(DomainException.class, () -> planner.plan(context, false)).getCode());
    }

    @Test
    void shouldDeduplicateSemanticSnippetsAndKeepDeletedDiff() {
        ReviewExecutionContext context = new ReviewExecutionContext();
        GitLabChangesPayload changes = new GitLabChangesPayload();
        GitLabChangesPayload.Change modified = change("src/A.java", false);
        String first = "--- a/src/A.java\n+++ b/src/A.java\n@@ -10 +10 @@\n-old\n+same\n";
        String second = "@@ -40 +40 @@\n-old\n+same\n";
        modified.setDiff(first + second);
        changes.setChanges(Arrays.asList(modified, change("src/Deleted.java", true)));
        context.setMergeRequestChanges(changes);
        ReviewFileContext file = new ReviewFileContext();
        file.setFilePath("src/A.java");
        file.setChangeType("MODIFIED");
        file.setRef("head");
        file.setSnippets(Arrays.asList(snippet(10, 30), snippet(10, 30), snippet(40, 50)));
        context.setFileContexts(Arrays.asList(file));

        List<ReviewSemanticUnit> units = planner.plan(context, true);

        assertEquals(3, units.size());
        assertEquals(first, units.get(0).getDiff());
        assertEquals(second, units.get(1).getDiff());
        assertEquals(1, units.get(0).getContextSnippets().size());
        assertEquals("method 10", units.get(0).getContextSnippets().get(0).getContent());
        assertEquals("method 40", units.get(1).getContextSnippets().get(0).getContent());
        assertEquals("DELETED", units.get(2).getChangeType());
        assertEquals(0, units.get(2).getContextSnippets().size());
    }

    @Test
    void shouldCreateOneFileDiffUnitWhenContextIsDisabled() {
        ReviewExecutionContext context = new ReviewExecutionContext();
        GitLabChangesPayload changes = new GitLabChangesPayload();
        changes.setChanges(Arrays.asList(change("src/A.java", false)));
        context.setMergeRequestChanges(changes);

        List<ReviewSemanticUnit> units = planner.plan(context, false);

        assertEquals(1, units.size());
        assertEquals(changes.getChanges().get(0).getDiff(), units.get(0).getDiff());
        assertEquals(0, units.get(0).getContextSnippets().size());
    }

    @Test
    void shouldNotResendSourceAlreadyFullyVisibleInPatchOrLoseUnmatchedHunks() {
        ReviewExecutionContext context = new ReviewExecutionContext();
        GitLabChangesPayload changes = new GitLabChangesPayload();
        GitLabChangesPayload.Change modified = change("src/A.java", false);
        modified.setDiff("@@ -1 +1,2 @@\n-old\n+method 1\n+done\n@@ -30 +31 @@\n-old\n+other\n");
        changes.setChanges(Arrays.asList(modified));
        context.setMergeRequestChanges(changes);
        ReviewFileContext file = new ReviewFileContext();
        file.setFilePath("src/A.java");
        file.setSnippets(Arrays.asList(snippet(1, 2), snippet(15, 19)));
        context.setFileContexts(Arrays.asList(file));

        List<ReviewSemanticUnit> units = planner.plan(context, true);
        assertEquals(2, units.size());
        assertEquals(0, units.get(0).getContextSnippets().size());
        assertEquals(0, units.get(1).getContextSnippets().size());
        assertEquals(modified.getDiff(), units.get(0).getDiff() + units.get(1).getDiff());
    }

    @Test
    void shouldIgnoreOmittedPatchesOnlyWhenFileIsOutOfScope() {
        ChangeReviewFilter filter = new ChangeReviewFilter();
        GitLabChangesPayload.Change excluded = change("target/app.java", false);
        excluded.setCollapsed(true);
        GitLabChangesPayload.Change other = change("source.c", false);
        other.setTooLarge(true);
        assertEquals(0, filter.filterReviewableChanges(Arrays.asList(excluded, other), ".java").size());
        assertThrows(DomainException.class, () -> filter.filterReviewableChanges(Arrays.asList(other), ".c"));
    }

    private GitLabChangesPayload.Change change(String path, boolean deleted) {
        GitLabChangesPayload.Change change = new GitLabChangesPayload.Change();
        change.setOldPath(path);
        change.setNewPath(path);
        change.setDeletedFile(deleted);
        change.setDiff(deleted ? "@@ -1 +0,0 @@\n-removed" : "@@ -1 +1 @@\n-old\n+change");
        return change;
    }

    private ReviewCodeSnippet snippet(int start, int end) {
        ReviewCodeSnippet snippet = new ReviewCodeSnippet();
        snippet.setTitle("METHOD");
        snippet.setStartLine(start);
        snippet.setEndLine(end);
        snippet.setContent("method " + start);
        return snippet;
    }
}
