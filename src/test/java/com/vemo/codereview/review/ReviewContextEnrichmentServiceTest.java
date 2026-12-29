package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewFileContext;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.FallbackLineWindowExpansionStrategy;
import com.vemo.codereview.review.service.JavaSemanticContextExpansionStrategy;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import com.vemo.codereview.review.service.ReviewContextEnrichmentService;
import com.vemo.codereview.review.service.ReviewContextRiskAnalyzer;
import com.vemo.codereview.review.service.ReviewRefResolver;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ReviewContextEnrichmentServiceTest {

    private static final String BASE = "abcdef0123456789abcdef0123456789abcdef01";
    private static final String HEAD = "0123456789abcdef0123456789abcdef01234567";
    private final GitLabReviewTargetService target = mock(GitLabReviewTargetService.class);
    private final AppProperties properties = new AppProperties();

    @Test
    void shouldKeepRemovedMethodContextOnTheOriginalSideOfARename() {
        GitLabChangesPayload.Change renamed = change("src/New.txt", "@@ -3 +2,0 @@\n-    check();\n");
        renamed.setOldPath("src/Old.java");
        renamed.setRenamedFile(true);
        properties.getReviewContext().setDefaultContextLines(0);
        when(target.getRepositoryFileRaw(null, 2L, "src/New.txt", "head", null)).thenReturn("a\nb\nc\n");
        String method = "  void save() {\n    check();\n    persist();\n  }";
        when(target.getRepositoryFileRaw(null, 2L, "src/Old.java", BASE, null))
            .thenReturn("class Old {\n" + method + "\n}");
        ReviewExecutionContext context = enrichAt(BASE, "main", "java,txt", renamed);
        ReviewFileContext file = context.getFileContexts().get(0);
        assertEquals("FETCHED", file.getContentStatus());
        assertEquals("b", file.getSnippets().get(0).getContent());
        assertEquals("head", file.getRef());
        assertEquals("src/New.txt", file.getFilePath());
        assertEquals("FETCHED", file.getOldContentStatus());
        assertEquals(BASE, file.getOldRef());
        assertEquals("src/Old.java", file.getOldPath());
        assertEquals("method save", file.getOldSnippets().get(0).getTitle());
        assertEquals(method, file.getOldSnippets().get(0).getContent());
        assertEquals(method.length() + 1, context.getContextStats().getTotalContextChars());
        assertEquals(1, context.getContextStats().getEnrichedFileCount());
    }

    @Test
    void shouldReadEntirelyDeletedFileOnlyAtItsBase() {
        String base = BASE + "abcdef0123456789abcdef01";
        GitLabChangesPayload.Change deleted = change("removed.txt", "@@ -1,2 +0,0 @@\n-first\n-last\n");
        deleted.setDeletedFile(true);
        when(target.getRepositoryFileRaw(null, 2L, "removed.txt", base, null)).thenReturn("first\nlast\n");
        ReviewExecutionContext context = enrichAt(base, "main", null, deleted);
        ReviewFileContext file = context.getFileContexts().get(0);
        assertEquals("SKIPPED", file.getContentStatus());
        assertNull(file.getSnippets());
        assertEquals("FETCHED", file.getOldContentStatus());
        assertEquals("first\nlast", file.getOldSnippets().get(0).getContent());
        assertEquals(1, context.getContextStats().getEnrichedFileCount());
        verify(target).getRepositoryFileRaw(null, 2L, "removed.txt", base, null);
        verifyNoMoreInteractions(target);
    }

    @Test
    void shouldExpandOnlyDeletedLinesInHunksWithoutAdditions() {
        properties.getReviewContext().setDefaultContextLines(0);
        when(target.getRepositoryFileRaw(null, 2L, "rows.txt", BASE, null)).thenReturn("old\nb\nc\nd\ne\nf\ng");
        when(target.getRepositoryFileRaw(null, 2L, "rows.txt", "head", null)).thenReturn("new\nb\nd\ne\ng");
        String diff = "@@ -1 +1 @@\n-old\n+new\n@@ -3 +2,0 @@\n-c\n@@ -6 +4,0 @@\n-f\n";
        ReviewFileContext file = enrichAt(BASE, "main", null, change("rows.txt", diff)).getFileContexts().get(0);
        assertEquals(Arrays.asList(3, 6), file.getOldSnippets().stream()
            .map(ReviewCodeSnippet::getStartLine).collect(Collectors.toList()));
        assertEquals(Arrays.asList("c", "f"), file.getOldSnippets().stream()
            .map(ReviewCodeSnippet::getContent).collect(Collectors.toList()));
        assertFalse(file.getSnippets().stream().anyMatch(s -> "c".equals(s.getContent())));
        verify(target).getRepositoryFileRaw(null, 2L, "rows.txt", BASE, null);
    }

    @Test
    void shouldIsolateOldSideFailuresAndUtf8LimitFromCurrentContext() {
        properties.getReviewContext().setMaxFileBytes(4);
        String diff = "@@ -2 +1,0 @@\n-中文\n";
        when(target.getRepositoryFileRaw(null, 2L, "a.txt", "head", null)).thenReturn("a");
        when(target.getRepositoryFileRaw(null, 2L, "b.txt", "head", null)).thenReturn("b");
        when(target.getRepositoryFileRaw(null, 2L, "a.txt", BASE, null))
            .thenThrow(new IllegalStateException("private response details"));
        when(target.getRepositoryFileRaw(null, 2L, "b.txt", BASE, null)).thenReturn("b\n中文");
        List<ReviewFileContext> files = enrichAt(BASE, null, null, change("a.txt", diff), change("b.txt", diff))
            .getFileContexts();
        assertEquals("ERROR", files.get(0).getOldContentStatus());
        assertEquals("TOO_LARGE", files.get(1).getOldContentStatus());
        for (ReviewFileContext file : files) {
            assertEquals("FETCHED", file.getContentStatus());
            assertNull(file.getSkipReason());
            assertNull(file.getOldSnippets());
        }
    }

    @Test
    void shouldRejectUnpinnedBasesAndAHexBranchName() {
        GitLabChangesPayload.Change deleted = change("removed.txt", "@@ -1 +0,0 @@\n-removed");
        deleted.setDeletedFile(true);
        for (String base : Arrays.asList(null, "main", "88", "abc123", BASE + "0", BASE.replace('a', 'x'),
            "0000000000000000000000000000000000000000")) {
            ReviewFileContext file = enrichAt(base, BASE, null, deleted).getFileContexts().get(0);
            assertEquals("SKIPPED", file.getOldContentStatus());
            assertNull(file.getOldRef());
        }
        verifyNoInteractions(target);
    }

    @Test
    void shouldFilterOldPathsAndSkipReplacementsWithoutAdditionalRequests() {
        for (String oldPath : Arrays.asList("generated/A.txt", "src/data.xml", null)) {
            GitLabChangesPayload.Change renamed = change("src/A.txt", "@@ -2 +1,0 @@\n-deleted\n");
            renamed.setRenamedFile(true);
            renamed.setOldPath(oldPath);
            ReviewFileContext file = enrichAt(BASE, null, "txt", renamed).getFileContexts().get(0);
            assertEquals("SKIPPED", file.getOldContentStatus());
            assertNull(file.getOldRef());
        }
        ReviewFileContext file = enrichAt(BASE, null, null, change("src/B.txt", "@@ -1 +1 @@\n-old\n+new"))
            .getFileContexts().get(0);
        assertEquals("SKIPPED", file.getOldContentStatus());
        verify(target, times(3)).getRepositoryFileRaw(null, 2L, "src/A.txt", "head", null);
        verify(target).getRepositoryFileRaw(null, 2L, "src/B.txt", "head", null);
        verifyNoMoreInteractions(target);
    }

    @Test
    void shouldResolveFirstParentOnceForAllDeletionSites() {
        GitLabChangesPayload.Change removed = change("removed.txt", "@@ -1 +0,0 @@\n-removed");
        removed.setDeletedFile(true);
        GitLabChangesPayload.Change edited = change("kept.txt", "@@ -2 +1,0 @@\n-lost");
        when(target.findFirstParentSha(null, 2L, HEAD, null)).thenReturn(BASE);
        when(target.getRepositoryFileRaw(null, 2L, "removed.txt", BASE, null)).thenReturn("removed");
        when(target.getRepositoryFileRaw(null, 2L, "kept.txt", BASE, null)).thenReturn("kept\nlost");
        when(target.getRepositoryFileRaw(null, 2L, "kept.txt", HEAD, null)).thenReturn("kept");
        ReviewExecutionContext context = commit(HEAD, null, removed, edited);
        assertEquals(BASE, context.getTargetRef());
        assertEquals(BASE, context.getFileContexts().get(0).getOldRef());
        assertEquals(BASE, context.getFileContexts().get(1).getOldRef());
        verify(target).findFirstParentSha(null, 2L, HEAD, null);
        verify(target).getRepositoryFileRaw(null, 2L, "removed.txt", BASE, null);
        verify(target).getRepositoryFileRaw(null, 2L, "kept.txt", BASE, null);
        verify(target).getRepositoryFileRaw(null, 2L, "kept.txt", HEAD, null);
        verifyNoMoreInteractions(target);
    }

    @Test
    void shouldNotRetryParentLookupOrLoseCurrentContextWhenGitLabFails() {
        when(target.findFirstParentSha(null, 2L, HEAD, null)).thenThrow(new IllegalStateException("unavailable"));
        when(target.getRepositoryFileRaw(null, 2L, "kept.txt", HEAD, null)).thenReturn("kept");
        GitLabChangesPayload.Change removed = change("removed.txt", "@@ -1 +0,0 @@\n-removed");
        removed.setDeletedFile(true);
        ReviewExecutionContext context = commit(HEAD, null, removed, change("kept.txt", "@@ -2 +1,0 @@\n-lost"));
        assertNull(context.getTargetRef());
        assertEquals("SKIPPED", context.getFileContexts().get(0).getOldContentStatus());
        assertEquals("FETCHED", context.getFileContexts().get(1).getContentStatus());
        verify(target).findFirstParentSha(null, 2L, HEAD, null);
        verify(target).getRepositoryFileRaw(null, 2L, "kept.txt", HEAD, null);
        verifyNoMoreInteractions(target);
    }

    @Test
    void shouldSkipUnnecessaryOrUnpinnedParentLookups() {
        GitLabChangesPayload.Change removed = change("removed.txt", "@@ -1 +0,0 @@\n-removed");
        removed.setDeletedFile(true);
        commit("main", null, removed);
        commit("0000000000000000000000000000000000000000", null, removed);
        commit(HEAD, null, change("kept.txt", "@@ -1 +1 @@\n-old\n+new"));
        commit(HEAD, BASE, removed);
        verify(target).getRepositoryFileRaw(null, 2L, "kept.txt", HEAD, null);
        verify(target).getRepositoryFileRaw(null, 2L, "removed.txt", BASE, null);
        verifyNoMoreInteractions(target);
    }

    @Test
    void shouldReadOnceAtThePinnedHeadAndCenterTheWindowOnDeletion() {
        String content = IntStream.rangeClosed(1, 100).mapToObj(n -> "row " + n).collect(Collectors.joining("\n")) + "\n";
        properties.getReviewContext().setDefaultContextLines(1);
        when(target.getRepositoryFileRaw(null, 2L, "rows.txt", "head", null)).thenReturn(content);
        GitLabChangesPayload.Change deleted = change("removed.txt", "@@ -1 +0,0 @@\n-removed");
        deleted.setDeletedFile(true);
        ReviewExecutionContext context = enrich(change("rows.txt", "@@ -95 +94,0 @@\n-deleted\n"), deleted);
        ReviewCodeSnippet window = context.getFileContexts().get(0).getSnippets().get(0);
        assertEquals(93, window.getStartLine());
        assertEquals(95, window.getEndLine());
        assertEquals("row 93\nrow 94\nrow 95", window.getContent());
        assertEquals("SKIPPED", context.getFileContexts().get(1).getContentStatus());
        verify(target).getRepositoryFileRaw(null, 2L, "rows.txt", "head", null);
        verifyNoMoreInteractions(target);
    }

    @Test
    void shouldExpandMethodAtSurvivingLineAfterRemovalAndCoverOtherChanges() {
        String content = "import java.util.Map;\nclass A {\n  int count() {\n    return 1;\n  }\n}\n";
        properties.getReviewContext().setDefaultContextLines(0);
        when(target.getRepositoryFileRaw(null, 2L, "A.java", "head", null)).thenReturn(content);
        ReviewExecutionContext context = enrich(change("A.java", "@@ -1 +1 @@\n-import java.util.List;\n"
            + "+import java.util.Map;\n@@ -3,3 +3,2 @@\n   int count() {\n-    int ignored = 0;\n     return 1;\n"));
        List<ReviewCodeSnippet> snippets = context.getFileContexts().get(0).getSnippets();
        assertTrue(snippets.stream().anyMatch(s -> "method count".equals(s.getTitle())));
        assertTrue(snippets.stream().anyMatch(s -> s.getStartLine() == 1 && s.getEndLine() == 1));
    }

    @Test
    void shouldKeepNewFileContextAndApplyTheByteLimitToUtf8() {
        properties.getReviewContext().setMaxFileBytes(6);
        when(target.getRepositoryFileRaw(null, 2L, "small.txt", "head", null)).thenReturn("你好");
        when(target.getRepositoryFileRaw(null, 2L, "large.txt", "head", null)).thenReturn("你好!");
        GitLabChangesPayload.Change added = change("small.txt", "@@ -0,0 +1 @@\n+你好");
        added.setNewFile(true);
        ReviewExecutionContext context = enrich(added, change("large.txt", "@@ -1 +1 @@\n-你好\n+你好!"));
        assertEquals("FETCHED", context.getFileContexts().get(0).getContentStatus());
        assertEquals("你好", context.getFileContexts().get(0).getSnippets().get(0).getContent());
        assertEquals("TOO_LARGE", context.getFileContexts().get(1).getContentStatus());
    }

    @Test
    void shouldPreserveSizeStatusWhenTheClientStopsReadingEarly() {
        when(target.getRepositoryFileRaw(null, 2L, "rows.txt", "head", null))
            .thenThrow(new DomainException("GITLAB_FILE_TOO_LARGE", "private response details"));
        ReviewExecutionContext context = enrich(change("rows.txt", "@@ -0,0 +1 @@\n+new"));
        assertEquals("TOO_LARGE", context.getFileContexts().get(0).getContentStatus());
        assertEquals("file is too large", context.getFileContexts().get(0).getSkipReason());
    }

    @Test
    void shouldKeepTransportDetailsOutOfReviewContext() {
        when(target.getRepositoryFileRaw(null, 2L, "rows.txt", "head", null))
            .thenThrow(new IllegalStateException("private response details"));
        ReviewExecutionContext context = enrich(change("rows.txt", "@@ -0,0 +1 @@\n+new"));
        assertEquals("ERROR", context.getFileContexts().get(0).getContentStatus());
        assertEquals("context unavailable", context.getFileContexts().get(0).getSkipReason());
    }

    @Test
    void shouldNotInventFileHeadContextOrAnExtraLineAfterTheFinalNewline() {
        FallbackLineWindowExpansionStrategy fallback = new FallbackLineWindowExpansionStrategy();
        assertTrue(fallback.expand(null, "one\ntwo\n", Collections.emptyList(), null).isEmpty());
        assertTrue(fallback.expand(null, "one\ntwo\n", Arrays.asList(-1, 3, Integer.MAX_VALUE), null).isEmpty());
        assertEquals(2, fallback.expand(null, "one\ntwo\n", Arrays.asList(2), null).get(0).getEndLine());
    }

    private ReviewExecutionContext enrich(GitLabChangesPayload.Change... changes) {
        return enrichAt(null, null, null, changes);
    }

    private ReviewExecutionContext commit(String head, String parent, GitLabChangesPayload.Change... changes) {
        GitLabChangesPayload payload = new GitLabChangesPayload();
        payload.setChanges(Arrays.asList(changes));
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTargetType("commit");
        context.setTargetId(head);
        context.setTargetRef(parent);
        context.setMergeRequestChanges(payload);
        return run(context);
    }

    private ReviewExecutionContext enrichAt(String base, String branch, String extensions,
                                             GitLabChangesPayload.Change... changes) {
        GitLabChangesPayload payload = new GitLabChangesPayload();
        payload.setSha("head");
        GitLabChangesPayload.DiffRefs refs = new GitLabChangesPayload.DiffRefs();
        refs.setBaseSha(base);
        payload.setDiffRefs(refs);
        payload.setTargetBranch(branch);
        payload.setChanges(Arrays.asList(changes));
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTargetType("merge_request");
        context.setSupportedFileExtensions(extensions);
        context.setMergeRequestChanges(payload);
        return run(context);
    }

    private ReviewExecutionContext run(ReviewExecutionContext context) {
        ProjectProfileEntity project = new ProjectProfileEntity();
        project.setReviewContextEnabled(true);
        ReviewContextEnrichmentService service = new ReviewContextEnrichmentService(
            new ChangeReviewFilter(), target, new ReviewRefResolver(mock(ReviewEventStoreMapper.class), new ObjectMapper()),
            new DiffHunkParser(), new ReviewContextRiskAnalyzer(properties), new ReviewContextBudgetService(properties),
            new FallbackLineWindowExpansionStrategy(), Collections.singletonList(new JavaSemanticContextExpansionStrategy()));
        service.enrich(context, project, 2L, null, null);
        return context;
    }

    private GitLabChangesPayload.Change change(String path, String diff) {
        GitLabChangesPayload.Change change = new GitLabChangesPayload.Change();
        change.setNewPath(path);
        change.setOldPath(path);
        change.setDiff(diff);
        return change;
    }
}
