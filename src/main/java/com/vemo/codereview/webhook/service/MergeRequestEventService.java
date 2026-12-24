package com.vemo.codereview.webhook.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.mapper.ReviewTaskStoreMapper;
import com.vemo.codereview.review.model.ReviewEventLifecycle;
import com.vemo.codereview.review.model.ReviewTaskLifecycle;
import com.vemo.codereview.review.service.ReviewResultPersistenceService;
import com.vemo.codereview.review.service.ReviewStateService;
import com.vemo.codereview.webhook.model.StandardReviewEvent;
import com.vemo.codereview.webhook.support.GitLabWebhookEventNormalizer;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor
public class MergeRequestEventService {

    private final GitLabWebhookEventNormalizer normalizer;
    private final ReviewEventStoreMapper eventMapper;
    private final ReviewTaskStoreMapper taskMapper;
    private final ReviewResultPersistenceService resultPersistenceService;
    private final ReviewStateService reviewStateService;

    // The caller holds the repository lock and passes only projects from that GitLab instance and repository.
    @Transactional(rollbackFor = Exception.class)
    public void handle(List<ProjectProfileEntity> candidates, ProjectProfileEntity project, StandardReviewEvent incoming) {
        List<Long> ids = candidates.stream().map(ProjectProfileEntity::getId).collect(Collectors.toList());
        List<CodeReviewEventEntity> history = eventMapper.selectList(new QueryWrapper<CodeReviewEventEntity>()
            .in("project_id", ids).eq("object_type", "merge_request").eq("object_id", incoming.getObjectId())
            .orderByDesc("id").last("FOR UPDATE"));
        CodeReviewEventEntity current = project == null ? null : history.stream()
            .filter(event -> !"SUPERSEDED".equals(event.getMrState()))
            .filter(event -> project.getId().equals(event.getProjectId()))
            .filter(event -> Objects.equals(event.getSubmitBranch(), incoming.getSubmitBranch()))
            .findFirst().orElse(null);
        Long switchTime = acceptedTime(history, current, incoming, project == null);
        if (switchTime == null) {
            log.info("MR ignored as stale. gitlabProjectId={}, mrId={}",
                candidates.get(0).getGitlabProjectId(), incoming.getObjectId());
            return;
        }

        boolean enabled = project != null && Boolean.TRUE.equals(project.getActive())
            && Boolean.TRUE.equals(project.getAiReviewEnabled());
        // Never attach an ignored commit to the task and result of a previously reviewed head.
        if (!enabled && current != null && !ReviewEventLifecycle.IGNORED.name().equals(current.getStatus())
            && !Objects.equals(current.getMrHeadSha(), incoming.getMrHeadSha())) {
            current = null;
        }
        boolean archived = false;
        for (CodeReviewEventEntity event : history) {
            if (event != current && !"SUPERSEDED".equals(event.getMrState())) {
                supersede(event, switchTime);
                archived = true;
            }
        }
        if (project == null) {
            // Further unmanaged deliveries advance the last switch without inventing a project.
            if (!archived && !history.isEmpty()) {
                eventMapper.update(null, new UpdateWrapper<CodeReviewEventEntity>().eq("id", history.get(0).getId())
                    .set("mr_superseded_at_ms", switchTime));
            }
            return;
        }
        if (current == null) {
            create(incoming, project, enabled);
        } else {
            updateReview(current, incoming, project, enabled);
        }
    }

    // Use GitLab's timestamp. The local updated_at also changes when a worker finishes a task.
    private Long acceptedTime(List<CodeReviewEventEntity> history, CodeReviewEventEntity current,
                              StandardReviewEvent incoming, boolean unmanaged) {
        Date timestamp = normalizer.updatedAt(incoming.getPayloadJson());
        // A delayed update for this MR must never reopen a completed merge, even without a timestamp.
        if (current != null && "MERGED".equals(current.getMrState()) && !"MERGED".equals(incoming.getMrState())) {
            return null;
        }
        Date latest = null;
        Date currentTime = null;
        for (CodeReviewEventEntity event : history) {
            boolean archived = "SUPERSEDED".equals(event.getMrState());
            if (archived && timestamp == null && !unmanaged) {
                return null;
            }
            Date prior = archived && event.getMrSupersededAtMs() != null
                ? new Date(event.getMrSupersededAtMs()) : normalizer.updatedAt(event.getPayloadJson());
            if (prior != null && (latest == null || prior.after(latest))) {
                latest = prior;
            }
            if (event == current) {
                currentTime = prior;
            }
        }
        if (timestamp == null) {
            if (latest == null) {
                return System.currentTimeMillis();
            }
            return unmanaged ? Math.max(System.currentTimeMillis(), latest.getTime()) : null;
        }
        if (latest == null || timestamp.after(latest)) {
            return timestamp.getTime();
        }
        // A switch and the new active event share a timestamp. Only that version may replay it.
        if (current != null && timestamp.equals(latest) && timestamp.equals(currentTime)
            && Objects.equals(current.getMrHeadSha(), incoming.getMrHeadSha())) {
            if ("CLOSED".equals(current.getMrState()) && !"CLOSED".equals(incoming.getMrState())
                && !"MERGED".equals(incoming.getMrState())) {
                return null;
            }
            return timestamp.getTime();
        }
        return null;
    }

    private void supersede(CodeReviewEventEntity previous, long switchTime) {
        eventMapper.update(null, new UpdateWrapper<CodeReviewEventEntity>().eq("id", previous.getId())
            .set("mr_superseded_at_ms", switchTime)
            .set("mr_state", "SUPERSEDED").set("idempotent_key", "archived-mr-" + previous.getId()));
        taskMapper.update(null, new UpdateWrapper<CodeReviewTaskEntity>().eq("event_id", previous.getId())
            .and(tasks -> tasks.in("status", "PENDING", "RUNNING")
                .or(retry -> retry.eq("status", "FAILED").isNotNull("next_retry_at")))
            .set("status", "CANCELED").set("execution_token", null).set("next_retry_at", null)
            .set("finished_at", new Date()).set("updated_at", new Date()));
    }

    private void updateReview(CodeReviewEventEntity existing, StandardReviewEvent incoming,
                              ProjectProfileEntity project, boolean enabled) {
        boolean headChanged = StringUtils.hasText(incoming.getMrHeadSha())
            && !incoming.getMrHeadSha().equals(existing.getMrHeadSha());
        updateEvent(existing, incoming, project);
        eventMapper.updateById(existing);
        if (!enabled) {
            return;
        }
        CodeReviewTaskEntity task = taskMapper.selectOne(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("event_id", existing.getId()).last("FOR UPDATE"));
        if (task == null) {
            if (headChanged || ReviewEventLifecycle.IGNORED.name().equals(existing.getStatus())) {
                existing.setStatus(ReviewEventLifecycle.RECEIVED.name());
                reviewStateService.createPendingTask(existing, "MR_REVIEW", incoming.getTargetId(), incoming.getTargetTitle(), new Date());
            }
            return;
        }
        boolean resume = ReviewTaskLifecycle.CANCELED.name().equals(task.getStatus())
            && StringUtils.hasText(incoming.getMrHeadSha());
        if (!headChanged && !resume) {
            log.info("MR delivery with unchanged head. projectId={}, taskId={}", project.getId(), task.getId());
            syncTaskDisplayFields(task, incoming);
            return;
        }
        if (headChanged) {
            resultPersistenceService.deleteByTaskId(task.getId());
        }
        taskMapper.update(null, ReviewStateService.pendingUpdate(task.getId())
            .set("target_id", incoming.getTargetId())
            .set("target_title", incoming.getTargetTitle())
            .set("fix_status", null)
            .set("fix_submitted_by", null)
            .set("fix_submitted_at", null)
            .set("fix_reviewed_by", null)
            .set("fix_reviewed_at", null)
            .set("fix_review_comment", null));
        if (!ReviewEventLifecycle.TASK_CREATED.name().equals(existing.getStatus())) {
            eventMapper.update(null, new UpdateWrapper<CodeReviewEventEntity>().eq("id", existing.getId())
                .set("status", ReviewEventLifecycle.TASK_CREATED.name()));
        }
    }

    private void create(StandardReviewEvent incoming, ProjectProfileEntity project, boolean enabled) {
        CodeReviewEventEntity event = normalizer.newEvent(incoming, project, new Date());
        eventMapper.insert(event);
        if (!enabled) {
            reviewStateService.markEventIgnored(event);
            return;
        }
        if (!StringUtils.hasText(event.getOperatorId())) {
            log.warn("MR_CREATOR_MISSING idempotentKey={}", event.getIdempotentKey());
        }
        reviewStateService.createPendingTask(event, "MR_REVIEW", incoming.getTargetId(), incoming.getTargetTitle(), new Date());
    }

    private void updateEvent(CodeReviewEventEntity existing, StandardReviewEvent incoming, ProjectProfileEntity project) {
        existing.setEventType(incoming.getEventType());
        existing.setProjectName(StringUtils.hasText(project.getProjectName()) ? project.getProjectName() : incoming.getProjectName());
        existing.setSubmitBranch(incoming.getSubmitBranch());
        existing.setMrState(incoming.getMrState());
        existing.setMrHeadSha(incoming.getMrHeadSha());
        existing.setMergedSha(incoming.getMergedSha());
        existing.setPayloadJson(incoming.getPayloadJson());
        existing.setUpdatedAt(new Date());
        if (!StringUtils.hasText(existing.getOperatorId()) && StringUtils.hasText(incoming.getOperatorId())) {
            existing.setOperatorId(incoming.getOperatorId());
            existing.setOperatorName(incoming.getOperatorName());
        }
    }

    private void syncTaskDisplayFields(CodeReviewTaskEntity task, StandardReviewEvent incoming) {
        boolean changed = !Objects.equals(task.getTargetId(), incoming.getTargetId())
            || !Objects.equals(task.getTargetTitle(), incoming.getTargetTitle());
        if (!changed) {
            return;
        }
        Date now = new Date();
        UpdateWrapper<CodeReviewTaskEntity> wrapper = new UpdateWrapper<CodeReviewTaskEntity>();
        wrapper.eq("id", task.getId())
            .set("target_id", incoming.getTargetId())
            .set("target_title", incoming.getTargetTitle())
            .set("updated_at", now);
        taskMapper.update(null, wrapper);
    }
}
