package com.vemo.codereview.review.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ReviewRefResolver {

    private final ReviewEventStoreMapper reviewEventStoreMapper;
    private final ObjectMapper objectMapper;

    public ReviewRefResolver(ReviewEventStoreMapper reviewEventStoreMapper, ObjectMapper objectMapper) {
        this.reviewEventStoreMapper = reviewEventStoreMapper;
        this.objectMapper = objectMapper;
    }

    public void resolve(ReviewExecutionContext context) {
        if (context == null) {
            return;
        }
        if ("commit".equals(context.getTargetType())) {
            context.setSourceRef(context.getTargetId());
            context.setHeadSha(context.getTargetId());
            return;
        }
        GitLabChangesPayload changes = context.getMergeRequestChanges();
        GitLabChangesPayload.DiffRefs refs = changes == null ? null : changes.getDiffRefs();
        String base = refs == null ? null : refs.getBaseSha();
        if ("push".equals(context.getTargetType())) {
            context.setSourceRef(context.getAfterSha());
            context.setHeadSha(context.getAfterSha());
            context.setTargetRef(StringUtils.hasText(base) ? base : context.getBeforeSha());
            return;
        }
        String head = context.getHeadSha();
        if (changes != null) {
            String diffHead = refs == null ? null : refs.getHeadSha();
            if (StringUtils.hasText(diffHead)) {
                head = diffHead;
            } else if (StringUtils.hasText(changes.getSha())) {
                head = changes.getSha();
            }
            context.setTargetRef(StringUtils.hasText(base) ? base : changes.getTargetBranch());
        }
        if (!StringUtils.hasText(head)) {
            GitLabWebhookPayload payload = readPayload(context.getEventId());
            if (payload != null && payload.getObjectAttributes() != null) {
                GitLabWebhookPayload.MergeRequestAttributes attributes = payload.getObjectAttributes();
                if (attributes.getLastCommit() != null) {
                    head = attributes.getLastCommit().getId();
                }
                if (!StringUtils.hasText(context.getTargetRef())) {
                    context.setTargetRef(attributes.getTargetBranch());
                }
            }
        }
        // Without a pinned head, stay diff-only. An MR iid or moving branch can select unrelated code.
        context.setHeadSha(head);
        context.setSourceRef(head);
    }

    private GitLabWebhookPayload readPayload(Long eventId) {
        if (eventId == null) {
            return null;
        }
        CodeReviewEventEntity event = reviewEventStoreMapper.selectById(eventId);
        if (event == null || !StringUtils.hasText(event.getPayloadJson())) {
            return null;
        }
        try {
            return objectMapper.readValue(event.getPayloadJson(), GitLabWebhookPayload.class);
        } catch (Exception ex) {
            return null;
        }
    }
}
