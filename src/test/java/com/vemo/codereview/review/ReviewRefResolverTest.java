package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.service.ReviewRefResolver;
import org.junit.jupiter.api.Test;

class ReviewRefResolverTest {

    private final ReviewEventStoreMapper events = mock(ReviewEventStoreMapper.class);
    private final ReviewRefResolver resolver = new ReviewRefResolver(events, new ObjectMapper());

    @Test
    void shouldPreferDiffHeadToCurrentMrOrMutableEvent() {
        ReviewExecutionContext context = mr();
        GitLabChangesPayload changes = context.getMergeRequestChanges();
        changes.setSha("newer-head");
        changes.setTargetBranch("main");
        GitLabChangesPayload.DiffRefs refs = new GitLabChangesPayload.DiffRefs();
        refs.setHeadSha("patch-head");
        changes.setDiffRefs(refs);
        resolver.resolve(context);
        assertEquals("patch-head", context.getSourceRef());
        assertEquals("patch-head", context.getHeadSha());
        assertEquals("main", context.getTargetRef());
        verifyNoInteractions(events);
    }

    @Test
    void shouldFallBackToMrShaOrWebhookCommit() {
        ReviewExecutionContext context = mr();
        context.getMergeRequestChanges().setSha("mr-head");
        resolver.resolve(context);
        assertEquals("mr-head", context.getSourceRef());
        verifyNoInteractions(events);

        CodeReviewEventEntity event = new CodeReviewEventEntity();
        event.setPayloadJson("{\"object_attributes\":{\"last_commit\":{\"id\":\"webhook-head\"},\"target_branch\":\"stable\"}}");
        when(events.selectById(42L)).thenReturn(event);
        context = mr();
        resolver.resolve(context);
        assertEquals("webhook-head", context.getSourceRef());
        assertEquals("stable", context.getTargetRef());
    }

    @Test
    void shouldNotReadAMovingBranchOrTreatAnIidAsACommit() {
        ReviewExecutionContext context = mr();
        resolver.resolve(context);
        assertNull(context.getSourceRef());
        CodeReviewEventEntity event = new CodeReviewEventEntity();
        event.setPayloadJson("{\"object_attributes\":{\"source_branch\":\"moving\"}}");
        when(events.selectById(42L)).thenReturn(event);
        resolver.resolve(context);
        assertNull(context.getSourceRef());
    }

    @Test
    void shouldUseActualComparisonBaseForMrAndNewBranchPush() {
        ReviewExecutionContext context = mr();
        GitLabChangesPayload.DiffRefs refs = new GitLabChangesPayload.DiffRefs();
        refs.setBaseSha("comparison-base");
        refs.setStartSha("branch-tip");
        refs.setHeadSha("head");
        context.getMergeRequestChanges().setTargetBranch("main");
        context.getMergeRequestChanges().setDiffRefs(refs);
        resolver.resolve(context);
        assertEquals("comparison-base", context.getTargetRef());
        context.setTargetType("push");
        context.setBeforeSha("000000");
        context.setAfterSha("head");
        resolver.resolve(context);
        assertEquals("comparison-base", context.getTargetRef());
        assertEquals("head", context.getSourceRef());
        verifyNoInteractions(events);
    }

    @Test
    void shouldKeepPushAndCommitEndpoints() {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTargetType("push");
        context.setBeforeSha("before");
        context.setAfterSha("after");
        resolver.resolve(context);
        assertEquals("before", context.getTargetRef());
        assertEquals("after", context.getSourceRef());
        assertEquals("after", context.getHeadSha());

        context = new ReviewExecutionContext();
        context.setTargetType("commit");
        context.setTargetId("commit-id");
        resolver.resolve(context);
        assertEquals("commit-id", context.getSourceRef());
        assertEquals("commit-id", context.getHeadSha());
        verifyNoInteractions(events);
    }

    private ReviewExecutionContext mr() {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setEventId(42L);
        context.setTargetType("merge_request");
        context.setTargetId("77");
        context.setMergeRequestChanges(new GitLabChangesPayload());
        return context;
    }
}
