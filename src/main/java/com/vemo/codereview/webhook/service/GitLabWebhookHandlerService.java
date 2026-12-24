package com.vemo.codereview.webhook.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.common.service.IdempotencyService;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.platform.gitlab.service.GitLabCommentPublisher;
import com.vemo.codereview.project.service.GitLabRepositoryService;
import com.vemo.codereview.project.service.ProjectBranchReviewPolicy;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewResultEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.mapper.ReviewResultStoreMapper;
import com.vemo.codereview.review.mapper.ReviewTaskStoreMapper;
import com.vemo.codereview.review.service.ReviewOutputPolicy;
import com.vemo.codereview.review.service.ReviewStateService;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import com.vemo.codereview.webhook.model.MergePushCorrelationResult;
import com.vemo.codereview.webhook.model.MergePushDecision;
import com.vemo.codereview.webhook.model.StandardReviewEvent;
import com.vemo.codereview.webhook.support.GitLabWebhookEventNormalizer;
import java.util.Date;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor
public class GitLabWebhookHandlerService {

    private final GitLabWebhookEventNormalizer gitLabWebhookEventNormalizer;
    private final IdempotencyService idempotency;
    private final ReviewTaskStoreMapper codeReviewTaskMapper;
    private final ReviewResultStoreMapper codeReviewResultMapper;
    private final ReviewStateService reviewStateService;
    private final GitLabRepositoryService repositories;
    private final MergeRequestEventService mergeRequestEventService;
    private final MergePushCorrelationService mergePushCorrelationService;
    private final GitLabCommentPublisher gitLabCommentPublisher;
    private final ProjectBranchReviewPolicy projectBranchReviewPolicy;

    public void handleWebhook(String token, GitLabWebhookPayload payload) {
        if (payload == null || payload.getProject() == null) {
            throw new DomainException("INVALID_TOKEN", "Invalid GitLab webhook token");
        }
        Long id = payload.getProject().getId();
        String url = payload.getProject().getWebUrl();
        List<ProjectProfileEntity> verified = repositories.authenticate(id, url, token);
        String origin = GitLabRepositoryService.origin(verified.get(0));
        repositories.prepare(origin, id);
        Runnable publish = repositories.write(() -> route(payload,
            repositories.authenticateLocked(origin, id, token, !StringUtils.hasText(url))));
        if (publish != null) {
            try {
                publish.run();
            } catch (RuntimeException failure) {
                log.warn("Merge note failed after commit. gitlabProjectId={}, errorType={}", id,
                    failure.getClass().getSimpleName());
            }
        }
    }

    private Runnable route(GitLabWebhookPayload payload, List<ProjectProfileEntity> candidates) {
        boolean mr = "merge_request".equals(payload.getObjectKind());
        StandardReviewEvent event;
        if (mr && payload.getObjectAttributes() != null && payload.getObjectAttributes().getId() != null
            && payload.getObjectAttributes().getIid() != null && StringUtils.hasText(payload.getObjectAttributes().getTargetBranch())) {
            event = gitLabWebhookEventNormalizer.normalizeMergeRequest(payload);
        } else if ("push".equals(payload.getObjectKind())) {
            event = gitLabWebhookEventNormalizer.normalizePush(payload);
        } else {
            throw new DomainException("UNSUPPORTED_EVENT", "Invalid GitLab event");
        }
        ProjectProfileEntity project = null;
        for (ProjectProfileEntity candidate : candidates) {
            if (projectBranchReviewPolicy.isAllowed(candidate, event.getSubmitBranch())) {
                if (project != null) {
                    log.error("Ambiguous GitLab branch ownership. projectIds={},{}", project.getId(), candidate.getId());
                    throw new DomainException("AMBIGUOUS_BRANCH", "Ambiguous branch ownership");
                }
                project = candidate;
            }
        }
        if (mr) {
            mergeRequestEventService.handle(candidates, project, event);
            return null;
        }
        if (project == null) {
            log.info("No branch owner. gitlabProjectId={}, type={}", payload.getProject().getId(), event.getEventType());
            return null;
        }
        return routePush(payload, project, event);
    }

    private Runnable routePush(GitLabWebhookPayload payload, ProjectProfileEntity project, StandardReviewEvent event) {
        Date now = new Date();
        CodeReviewEventEntity stored = gitLabWebhookEventNormalizer.newEvent(event, project, now);
        if (!idempotency.insertPushIfAbsent(stored, event.getIdempotentKey())) {
            log.info("Duplicate push. projectId={}", project.getId());
            return null;
        }
        if (!Boolean.TRUE.equals(project.getActive()) || !Boolean.TRUE.equals(project.getAiReviewEnabled())
            || isDeletedBranch(payload) || isEmptyNewBranch(payload)) {
            reviewStateService.markEventIgnored(stored);
            return null;
        }

        MergePushCorrelationResult correlation = mergePushCorrelationService.correlate(payload, project);
        if (correlation.getDecision() == MergePushDecision.CREATE_PUSH_REVIEW) {
            reviewStateService.createPendingTask(stored, "PUSH_REVIEW", event.getTargetId(), event.getTargetTitle(), now);
            return null;
        }
        reviewStateService.markEventIgnored(stored);
        if (correlation.getDecision() == MergePushDecision.SKIP_ALREADY_REVIEWED
            && Boolean.TRUE.equals(project.getGitlabNoteEnabled())) {
            return () -> publishMergedMrCommit(project, event, payload, correlation.getReviewedMrTaskId());
        }
        return null;
    }

    private void publishMergedMrCommit(ProjectProfileEntity project, StandardReviewEvent event,
                                       GitLabWebhookPayload payload, Long reviewedMrTaskId) {
        ProjectProfileEntity current = repositories.currentProject(project.getId());
        if (reviewedMrTaskId == null || !ReviewOutputPolicy.canPublishGitLab(project, current)
            || !Boolean.TRUE.equals(current.getAiReviewEnabled())
            || !projectBranchReviewPolicy.isAllowed(current, event.getSubmitBranch())
            || !reviewedMrTaskId.equals(mergePushCorrelationService.correlate(payload, current).getReviewedMrTaskId())) {
            log.info("Merge note skipped after routing changed. projectId={}", project.getId());
            return;
        }
        CodeReviewTaskEntity task = codeReviewTaskMapper.selectById(reviewedMrTaskId);
        if (task == null || !"SUCCESS".equals(task.getStatus()) || !project.getId().equals(task.getProjectId())) {
            log.warn("merge commit note skipped because MR task is missing. taskId={}, mergeSha={}",
                reviewedMrTaskId, payload == null ? null : payload.getAfter());
            return;
        }
        CodeReviewResultEntity result = codeReviewResultMapper.selectOne(new QueryWrapper<CodeReviewResultEntity>()
            .eq("task_id", reviewedMrTaskId)
            .orderByDesc("id")
            .last("limit 1"));
        if (result == null) {
            log.warn("merge commit note skipped because MR result is missing. taskId={}, mergeSha={}",
                reviewedMrTaskId, payload == null ? null : payload.getAfter());
            return;
        }
        gitLabCommentPublisher.publishMergedMrCommit(
            project.getGitlabProjectUrl(),
            project.getGitlabProjectId(),
            payload == null ? null : payload.getAfter(),
            task.getTargetTitle(),
            event == null ? null : event.getSubmitBranch(),
            result,
            project.getGitlabWebhookToken());
    }

    private boolean isDeletedBranch(GitLabWebhookPayload payload) {
        return isZeroSha(payload.getAfter());
    }

    private boolean isEmptyNewBranch(GitLabWebhookPayload payload) {
        return isZeroSha(payload.getBefore()) && (payload.getCommits() == null || payload.getCommits().isEmpty());
    }

    private boolean isZeroSha(String sha) {
        return StringUtils.hasText(sha) && sha.trim().matches("0+");
    }

}
