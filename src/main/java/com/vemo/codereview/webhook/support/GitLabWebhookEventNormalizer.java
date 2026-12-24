package com.vemo.codereview.webhook.support;

import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.model.ReviewEventLifecycle;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import com.vemo.codereview.webhook.model.StandardReviewEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class GitLabWebhookEventNormalizer {

    private static final DateTimeFormatter GITLAB_TEXT_TIMESTAMP_FORMATTER =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z", Locale.ENGLISH);

    private final ObjectMapper objectMapper;
    private final IdempotencyKeyBuilder idempotencyKeyBuilder;

    public GitLabWebhookEventNormalizer(ObjectMapper objectMapper, IdempotencyKeyBuilder idempotencyKeyBuilder) {
        this.objectMapper = objectMapper;
        this.idempotencyKeyBuilder = idempotencyKeyBuilder;
    }

    public CodeReviewEventEntity newEvent(StandardReviewEvent event, ProjectProfileEntity project, Date now) {
        CodeReviewEventEntity eventEntity = new CodeReviewEventEntity();
        eventEntity.setSourcePlatform(event.getSourcePlatform());
        eventEntity.setEventType(event.getEventType());
        eventEntity.setProjectId(project.getId());
        eventEntity.setProjectName(StringUtils.hasText(project.getProjectName()) ? project.getProjectName() : event.getProjectName());
        eventEntity.setObjectId(event.getObjectId());
        eventEntity.setObjectType(event.getObjectType());
        eventEntity.setOperatorId(event.getOperatorId());
        eventEntity.setOperatorName(event.getOperatorName());
        eventEntity.setSubmitBranch(event.getSubmitBranch());
        eventEntity.setSubmitTime(event.getSubmitTime());
        eventEntity.setMrState(event.getMrState());
        eventEntity.setMrHeadSha(event.getMrHeadSha());
        eventEntity.setMergedSha(event.getMergedSha());
        eventEntity.setIdempotentKey("p" + project.getId() + "-" + event.getIdempotentKey());
        eventEntity.setPayloadJson(event.getPayloadJson());
        eventEntity.setStatus(ReviewEventLifecycle.RECEIVED.name());
        eventEntity.setCreatedAt(now);
        eventEntity.setUpdatedAt(now);
        return eventEntity;
    }

    public StandardReviewEvent normalizeMergeRequest(GitLabWebhookPayload payload) {
        StandardReviewEvent event = new StandardReviewEvent();
        event.setSourcePlatform("gitlab");
        event.setEventType(payload.getObjectKind());
        event.setProjectId(payload.getProject().getId());
        event.setProjectName(payload.getProject().getName());
        event.setObjectId(String.valueOf(payload.getObjectAttributes().getId()));
        event.setObjectType("merge_request");
        if ("open".equalsIgnoreCase(payload.getObjectAttributes().getAction()) && payload.getUser() != null) {
            event.setOperatorId(payload.getUser().getUsername());
            event.setOperatorName(payload.getUser().getName());
        }
        event.setSubmitBranch(payload.getObjectAttributes() == null ? null : payload.getObjectAttributes().getTargetBranch());
        event.setSubmitTime(resolveMergeRequestSubmitTime(payload));
        event.setMrState(resolveMrState(payload));
        event.setMrHeadSha(payload.getObjectAttributes().getLastCommit() == null
            ? null : payload.getObjectAttributes().getLastCommit().getId());
        event.setMergedSha(resolveMergedSha(payload));
        event.setTargetId(String.valueOf(payload.getObjectAttributes().getIid()));
        event.setTargetTitle(payload.getObjectAttributes().getTitle());
        event.setIdempotentKey(idempotencyKeyBuilder.buildForMergeRequest(payload));
        event.setPayloadJson(writePayload(payload));
        return event;
    }

    public StandardReviewEvent normalizePush(GitLabWebhookPayload payload) {
        StandardReviewEvent event = new StandardReviewEvent();
        event.setSourcePlatform("gitlab");
        event.setEventType(payload.getObjectKind());
        event.setProjectId(payload.getProject().getId());
        event.setProjectName(payload.getProject().getName());
        event.setObjectId(isZeroSha(payload.getAfter()) ? payload.getBefore() : payload.getAfter());
        event.setObjectType("push");
        event.setOperatorId(payload.getUserUsername());
        event.setOperatorName(payload.getUserName());
        event.setSubmitBranch(resolvePushBranch(payload.getRef()));
        event.setSubmitTime(resolveCommitSubmitTime(payload, payload.getAfter()));
        event.setTargetId(payload.getAfter());
        event.setTargetTitle(resolvePushTitle(payload));
        event.setIdempotentKey(idempotencyKeyBuilder.buildForPush(payload));
        event.setPayloadJson(writePayload(payload));
        return event;
    }

    private String resolvePushTitle(GitLabWebhookPayload payload) {
        List<GitLabWebhookPayload.Commit> commits = payload.getCommits();
        if (commits != null && !commits.isEmpty()) {
            GitLabWebhookPayload.Commit latestCommit = commits.get(commits.size() - 1);
            if (latestCommit != null) {
                if (latestCommit.getTitle() != null && !latestCommit.getTitle().trim().isEmpty()) {
                    return latestCommit.getTitle().trim();
                }
                if (latestCommit.getMessage() != null && !latestCommit.getMessage().trim().isEmpty()) {
                    String message = latestCommit.getMessage().trim();
                    int newLine = message.indexOf('\n');
                    return newLine > 0 ? message.substring(0, newLine).trim() : message;
                }
            }
        }
        return payload.getRef() == null ? "Push Review" : payload.getRef();
    }

    private String resolvePushBranch(String ref) {
        if (ref == null || ref.trim().isEmpty()) {
            return null;
        }
        return GitLabWebhookPayload.branchName(ref.trim());
    }

    private Date resolveMergeRequestSubmitTime(GitLabWebhookPayload payload) {
        if (payload == null || payload.getObjectAttributes() == null) {
            return null;
        }
        Date submitTime = parseTimestamp(payload.getObjectAttributes().getCreatedAt());
        if (submitTime != null) {
            return submitTime;
        }
        submitTime = parseTimestamp(payload.getObjectAttributes().getUpdatedAt());
        if (submitTime != null) {
            return submitTime;
        }
        return payload.getObjectAttributes().getLastCommit() == null
            ? null : parseTimestamp(payload.getObjectAttributes().getLastCommit().getTimestamp());
    }

    private String resolveMrState(GitLabWebhookPayload payload) {
        String state = payload.getObjectAttributes().getState();
        if ("merge".equalsIgnoreCase(payload.getObjectAttributes().getAction())) {
            return "MERGED";
        }
        if (!StringUtils.hasText(state)) {
            return null;
        }
        String normalized = state.trim().toUpperCase();
        return "OPENED".equals(normalized) || "REOPENED".equals(normalized) ? "OPEN" : normalized;
    }

    private String resolveMergedSha(GitLabWebhookPayload payload) {
        GitLabWebhookPayload.MergeRequestAttributes attributes = payload.getObjectAttributes();
        if (StringUtils.hasText(attributes.getSquashCommitSha())) {
            return attributes.getSquashCommitSha().trim();
        }
        if (StringUtils.hasText(attributes.getMergeCommitSha())) {
            return attributes.getMergeCommitSha().trim();
        }
        return "MERGED".equals(resolveMrState(payload)) && attributes.getLastCommit() != null
            ? attributes.getLastCommit().getId() : null;
    }

    private Date resolveCommitSubmitTime(GitLabWebhookPayload payload, String commitSha) {
        if (payload == null || payload.getCommits() == null || payload.getCommits().isEmpty()) {
            return null;
        }
        for (GitLabWebhookPayload.Commit commit : payload.getCommits()) {
            if (commit == null || !StringUtils.hasText(commit.getId())) {
                continue;
            }
            if (StringUtils.hasText(commitSha) && commitSha.trim().equals(commit.getId().trim())) {
                Date submitTime = parseTimestamp(commit.getTimestamp());
                if (submitTime != null) {
                    return submitTime;
                }
            }
        }
        for (GitLabWebhookPayload.Commit commit : payload.getCommits()) {
            if (commit == null) {
                continue;
            }
            Date submitTime = parseTimestamp(commit.getTimestamp());
            if (submitTime != null) {
                return submitTime;
            }
        }
        return null;
    }

    private Date parseTimestamp(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        try {
            return Date.from(OffsetDateTime.parse(value).toInstant());
        } catch (Exception ignored) {
        }
        try {
            return Date.from(Instant.parse(value));
        } catch (Exception ignored) {
        }
        try {
            return Date.from(ZonedDateTime.parse(value, GITLAB_TEXT_TIMESTAMP_FORMATTER).toInstant());
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean isZeroSha(String sha) {
        return StringUtils.hasText(sha) && sha.trim().matches("0+");
    }

    public Date updatedAt(String json) {
        if (json == null) return null;
        try {
            return parseTimestamp(objectMapper.readTree(json).path("object_attributes").path("updated_at").asText());
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    private String writePayload(GitLabWebhookPayload payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Failed to serialize webhook payload", ex);
        }
    }
}
