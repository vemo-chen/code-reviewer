package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.ReviewRelatedSourceService;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReviewRelatedSourceServiceTest {
    private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    private final AppProperties properties = new AppProperties();
    private final GitLabReviewTargetService repository = mock(GitLabReviewTargetService.class);
    private final ReviewRelatedSourceService service = new ReviewRelatedSourceService(
        properties, new ChangeReviewFilter(), repository, new DiffHunkParser());
    private final ReviewExecutionContext context = new ReviewExecutionContext();
    private final ReviewSemanticUnit unit = new ReviewSemanticUnit();

    @BeforeEach
    void setup() {
        context.setProjectId(1L);
        context.setSourceRef(SHA);
        unit.setFilePath("src/User.java");
        unit.setDiff("@@ -0,0 +1 @@\n+return request.getDisplayName();\n");
    }

    @Test
    void shouldRequireProjectOptInPinnedRefAndAllowedExtension() {
        attach();
        properties.getReviewContext().getRelatedSourcePaths().put(2L, Collections.singletonList("ui/User.vue"));
        attach();
        properties.getReviewContext().getRelatedSourcePaths().put(1L, Collections.singletonList("ui/User.vue"));
        context.setSourceRef("main");
        attach();
        context.setSourceRef(SHA);
        context.setSupportedFileExtensions(".java");
        attach();
        verifyNoInteractions(repository);
    }

    @Test
    void shouldOnlyReadAllowedUnchangedClientOnceAndAttachTheMatchingSerializerAndHelper() {
        properties.getReviewContext().getRelatedSourcePaths().put(1L, Arrays.asList(
            "ui/../User.vue", "/ui/User.vue", "dist/User.vue", "ui/.env", "ui/Changed.ts",
            "ui/User.vue", "ui/User.vue"));
        GitLabChangesPayload changes = new GitLabChangesPayload();
        GitLabChangesPayload.Change changed = new GitLabChangesPayload.Change();
        changed.setNewPath("ui/Changed.ts");
        changes.setChanges(Collections.singletonList(changed));
        context.setMergeRequestChanges(changes);
        when(repository.getRepositoryFileRaw(null, 10L, "ui/User.vue", SHA, null))
            .thenReturn("const trim = v => v.trim();\nconst unrelated = 1;\ndisplayName: trim(form.name)");
        attach();
        verify(repository).getRepositoryFileRaw(null, 10L, "ui/User.vue", SHA, null);
        verifyNoMoreInteractions(repository);
        assertEquals(2, unit.getRelatedSnippets().size());
        assertEquals("ui/User.vue@" + SHA, unit.getRelatedSnippets().get(0).getTitle());
        assertEquals(3, unit.getRelatedSnippets().get(0).getStartLine());
        assertEquals(1, unit.getRelatedSnippets().get(1).getStartLine());
    }

    @Test
    void shouldBoundReadsAndIgnoreOversizedUnavailableAndUnmatchedEvidence() {
        properties.getReviewContext().setMaxFileBytes(40);
        properties.getReviewContext().getRelatedSourcePaths().put(1L, Arrays.asList(
            "A.ts", "B.ts", "C.ts", "D.ts", "E.ts"));
        when(repository.getRepositoryFileRaw(null, 10L, "A.ts", SHA, null)).thenThrow(new IllegalStateException());
        when(repository.getRepositoryFileRaw(null, 10L, "B.ts", SHA, null)).thenReturn(
            "displayName: trim(form.name)\n无法放入预算");
        when(repository.getRepositoryFileRaw(null, 10L, "C.ts", SHA, null)).thenReturn("otherName: trim(form.name)");
        attach();
        for (String path : Arrays.asList("A.ts", "B.ts", "C.ts", "D.ts")) {
            verify(repository).getRepositoryFileRaw(null, 10L, path, SHA, null);
        }
        verifyNoMoreInteractions(repository);
        assertEquals(0, unit.getRelatedSnippets().size());
    }

    private void attach() {
        service.attach(context, Collections.singletonList(unit), 10L, null, null);
    }
}
