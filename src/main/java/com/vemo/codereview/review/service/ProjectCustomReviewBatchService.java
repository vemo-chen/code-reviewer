package com.vemo.codereview.review.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.vemo.codereview.auth.service.CurrentUserService;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.platform.gitlab.model.GitLabBranchPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.project.model.ProjectCustomReviewBatchRequest;
import com.vemo.codereview.project.model.ProjectCustomReviewBatchResponse;
import com.vemo.codereview.project.service.ProjectBranchReviewPolicy;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.vemo.codereview.project.service.GitLabRepositoryService;
import com.vemo.codereview.review.entity.CodeReviewBatchEntity;
import com.vemo.codereview.review.entity.CodeReviewBatchTaskRelEntity;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.mapper.ReviewBatchStoreMapper;
import com.vemo.codereview.review.mapper.ReviewBatchTaskRelStoreMapper;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.mapper.ReviewTaskStoreMapper;
import com.vemo.codereview.review.model.ReviewTaskLifecycle;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class ProjectCustomReviewBatchService {

    private static final String TASK_TYPE_PUSH_REVIEW = "PUSH_REVIEW";
    private static final String MODE_SKIP_REVIEWED = "SKIP_REVIEWED";
    private static final String MODE_FORCE_REREVIEW = "FORCE_REREVIEW";

    private final GitLabReviewTargetService gitLabReviewTargetService;
    private final GitLabRepositoryService repositories;
    private final GitLabProjectResolver gitLabProjectResolver;
    private final ReviewTaskStoreMapper codeReviewTaskMapper;
    private final ReviewEventStoreMapper codeReviewEventMapper;
    private final ReviewBatchStoreMapper codeReviewBatchMapper;
    private final ReviewBatchTaskRelStoreMapper codeReviewBatchTaskRelMapper;
    private final ReviewTaskManualRetryService reviewTaskManualRetryService;
    private final ReviewStateService reviewStateService;
    private final ManualReviewEventFactory manualReviewEventFactory;
    private final CurrentUserService currentUserService;
    private final ProjectBranchReviewPolicy projectBranchReviewPolicy;

    public ProjectCustomReviewBatchResponse createBatch(
        ProjectProfileEntity project,
        ProjectCustomReviewBatchRequest request) {
        if (project == null || project.getId() == null) {
            throw new DomainException("PROJECT_NOT_FOUND", "Project not found");
        }
        requireManager(project);
        validateProject(project);

        ParsedRequest parsedRequest = parseRequest(request);
        List<String> branches = resolveBranches(project, parsedRequest);
        LinkedHashMap<String, CommitCandidate> commitCandidates = loadCommitCandidates(project, branches, parsedRequest);

        repositories.prepareExisting(project);
        return repositories.write(() -> {
            ProjectProfileEntity current = repositories.lockCurrentProject(project, null);
            requireManager(current);
            repositories.validate(current, null, false);
            return persistBatch(current, parsedRequest, branches, commitCandidates);
        });
    }

    private void requireManager(ProjectProfileEntity project) {
        if (!currentUserService.isAdmin() && !currentUserService.requireCurrentUserId().equals(project.getOwnerUserId())) {
            throw new DomainException("AUTH_FORBIDDEN", "Only admin or project owner can create a batch");
        }
    }

    private ProjectCustomReviewBatchResponse persistBatch(ProjectProfileEntity project, ParsedRequest parsedRequest,
            List<String> branches, LinkedHashMap<String, CommitCandidate> commitCandidates) {
        Date now = new Date();
        Long currentUserId = currentUserService.requireCurrentUserId();
        String currentUserName = currentUserService.requireCurrentUserDisplayName();

        CodeReviewBatchEntity batch = new CodeReviewBatchEntity();
        batch.setProjectId(project.getId());
        batch.setTriggerType("CUSTOM_REVIEW");
        batch.setReviewMode(parsedRequest.reviewMode);
        batch.setStartTime(parsedRequest.startTime);
        batch.setEndTime(parsedRequest.endTime);
        batch.setBranchScope(branches.isEmpty() ? null : String.join(",", branches));
        batch.setStatus("RUNNING");
        batch.setCreatedBy(currentUserId);
        batch.setCreatedByName(currentUserName);
        batch.setTotalCommitCount(commitCandidates.size());
        batch.setCreatedTaskCount(0);
        batch.setRetriedTaskCount(0);
        batch.setSkippedReviewedCount(0);
        batch.setSkippedRunningCount(0);
        batch.setSkippedFailedCount(0);
        batch.setFailedCount(0);
        batch.setCreatedAt(now);
        batch.setUpdatedAt(now);
        codeReviewBatchMapper.insert(batch);

        int createdTaskCount = 0;
        int retriedTaskCount = 0;
        int skippedReviewedCount = 0;
        int skippedRunningCount = 0;
        int skippedFailedCount = 0;
        int failedCount = 0;

        for (CommitCandidate candidate : commitCandidates.values()) {
            try {
                CodeReviewTaskEntity existingTask = findExistingCommitTask(project, candidate.commitSha);
                if (existingTask == null) {
                    CodeReviewTaskEntity createdTask = createTaskForCommit(project, candidate, currentUserId, currentUserName, now);
                    insertBatchTaskRel(batch.getId(), createdTask.getId(), candidate, "CREATED", "Task created from custom review batch", now);
                    createdTaskCount++;
                    continue;
                }

                String status = normalize(existingTask.getStatus());
                if (ReviewTaskLifecycle.PENDING.name().equals(status) || ReviewTaskLifecycle.RUNNING.name().equals(status)) {
                    insertBatchTaskRel(batch.getId(), existingTask.getId(), candidate, "SKIPPED_RUNNING",
                        "Task is already pending or running", now);
                    skippedRunningCount++;
                    continue;
                }

                boolean reviewed = ReviewTaskLifecycle.SUCCESS.name().equals(status);
                boolean failed = ReviewTaskLifecycle.FAILED.name().equals(status)
                    || ReviewTaskLifecycle.CANCELED.name().equals(status);
                if (!reviewed && !failed) {
                    insertBatchTaskRel(batch.getId(), existingTask.getId(), candidate, "SKIPPED_RUNNING",
                        "Task status is not eligible for custom review", now);
                    skippedRunningCount++;
                } else if (MODE_FORCE_REREVIEW.equals(parsedRequest.reviewMode)) {
                    reviewTaskManualRetryService.resetAndDispatch(existingTask);
                    insertBatchTaskRel(batch.getId(), existingTask.getId(), candidate, "RETRIED",
                        reviewed ? "Existing reviewed task was resubmitted" : "Existing failed or canceled task was resubmitted", now);
                    retriedTaskCount++;
                } else if (reviewed) {
                    insertBatchTaskRel(batch.getId(), existingTask.getId(), candidate, "SKIPPED_REVIEWED",
                        "Existing reviewed task was skipped", now);
                    skippedReviewedCount++;
                } else {
                    insertBatchTaskRel(batch.getId(), existingTask.getId(), candidate, "SKIPPED_FAILED",
                        "Existing failed or canceled task was skipped", now);
                    skippedFailedCount++;
                }
            } catch (RuntimeException ex) {
                failedCount++;
            }
        }

        batch.setCreatedTaskCount(createdTaskCount);
        batch.setRetriedTaskCount(retriedTaskCount);
        batch.setSkippedReviewedCount(skippedReviewedCount);
        batch.setSkippedRunningCount(skippedRunningCount);
        batch.setSkippedFailedCount(skippedFailedCount);
        batch.setFailedCount(failedCount);
        batch.setStatus(failedCount > 0 && failedCount == commitCandidates.size() ? "FAILED" : "FINISHED");
        batch.setUpdatedAt(new Date());
        batch.setFinishedAt(new Date());
        codeReviewBatchMapper.updateById(batch);

        ProjectCustomReviewBatchResponse response = new ProjectCustomReviewBatchResponse();
        response.setBatchId(batch.getId());
        response.setTotalCommitCount(commitCandidates.size());
        response.setCreatedTaskCount(createdTaskCount);
        response.setRetriedTaskCount(retriedTaskCount);
        response.setSkippedReviewedCount(skippedReviewedCount);
        response.setSkippedRunningCount(skippedRunningCount);
        response.setSkippedFailedCount(skippedFailedCount);
        response.setFailedCount(failedCount);
        return response;
    }

    private void validateProject(ProjectProfileEntity project) {
        if (Boolean.FALSE.equals(project.getActive())) {
            throw new DomainException("PROJECT_DISABLED", "项目已停用。");
        }
        if (project.getGitlabProjectId() == null) {
            throw new DomainException("PROJECT_GITLAB_ID_REQUIRED", "GitLab project id is required");
        }
        if (!StringUtils.hasText(project.getGitlabProjectUrl())) {
            throw new DomainException("PROJECT_URL_REQUIRED", "GitLab project URL is required");
        }
        if (!StringUtils.hasText(project.getGitlabWebhookToken())) {
            throw new DomainException("GITLAB_TOKEN_REQUIRED", "GitLab token is required");
        }
    }

    private ParsedRequest parseRequest(ProjectCustomReviewBatchRequest request) {
        if (request == null) {
            throw new DomainException("CUSTOM_REVIEW_REQUEST_REQUIRED", "Custom review request is required");
        }
        if (!StringUtils.hasText(request.getStartTime()) || !StringUtils.hasText(request.getEndTime())) {
            throw new DomainException("CUSTOM_REVIEW_TIME_RANGE_REQUIRED", "Custom review time range is required");
        }
        Date startTime = parseUserDateTime(request.getStartTime().trim(), "CUSTOM_REVIEW_TIME_RANGE_INVALID");
        Date endTime = parseUserDateTime(request.getEndTime().trim(), "CUSTOM_REVIEW_TIME_RANGE_INVALID");
        if (endTime.before(startTime)) {
            throw new DomainException("CUSTOM_REVIEW_TIME_RANGE_INVALID", "Custom review time range is invalid");
        }

        String reviewMode = StringUtils.hasText(request.getReviewMode())
            ? request.getReviewMode().trim() : MODE_SKIP_REVIEWED;
        if (!MODE_SKIP_REVIEWED.equals(reviewMode) && !MODE_FORCE_REREVIEW.equals(reviewMode)) {
            throw new DomainException("CUSTOM_REVIEW_MODE_INVALID", "Custom review mode is invalid");
        }

        ParsedRequest parsed = new ParsedRequest();
        parsed.startTime = startTime;
        parsed.endTime = endTime;
        parsed.reviewMode = reviewMode;
        parsed.gitLabSince = formatGitLabDateTime(startTime);
        parsed.gitLabUntil = formatGitLabDateTime(endTime);
        parsed.requestedBranches = request.getReviewBranches() == null
            ? Collections.emptyList() : request.getReviewBranches();
        return parsed;
    }

    private List<String> resolveBranches(ProjectProfileEntity project, ParsedRequest parsedRequest) {
        List<String> availableBranches = Collections.emptyList();
        if (parsedRequest.requestedBranches.isEmpty()
            && projectBranchReviewPolicy.parseBranches(project.getReviewBranches()).isEmpty()) {
            List<GitLabBranchPayload> branches = gitLabProjectResolver.listBranches(
                project.getGitlabProjectUrl(),
                project.getGitlabWebhookToken()
            );
            if (branches != null && !branches.isEmpty()) {
                availableBranches = new ArrayList<String>();
                for (GitLabBranchPayload branch : branches) {
                    if (branch != null && StringUtils.hasText(branch.getName())) {
                        availableBranches.add(branch.getName().trim());
                    }
                }
            }
        }
        return projectBranchReviewPolicy.resolveBranches(
            project, parsedRequest.requestedBranches, availableBranches);
    }

    private LinkedHashMap<String, CommitCandidate> loadCommitCandidates(
        ProjectProfileEntity project,
        List<String> branches,
        ParsedRequest parsedRequest) {
        LinkedHashMap<String, CommitCandidate> result = new LinkedHashMap<String, CommitCandidate>();
        for (String branch : branches) {
            if (!StringUtils.hasText(branch)) {
                continue;
            }
            List<GitLabCommitPayload> commits = gitLabReviewTargetService.listBranchCommits(
                project.getGitlabProjectUrl(),
                project.getGitlabProjectId(),
                branch,
                parsedRequest.gitLabSince,
                parsedRequest.gitLabUntil,
                project.getGitlabWebhookToken()
            );
            if (commits == null) {
                continue;
            }
            for (GitLabCommitPayload commit : commits) {
                if (commit == null || !StringUtils.hasText(commit.getId())) {
                    continue;
                }
                String commitSha = commit.getId().trim();
                if (!result.containsKey(commitSha)) {
                    CommitCandidate candidate = new CommitCandidate();
                    candidate.commitSha = commitSha;
                    candidate.branch = branch.trim();
                    candidate.commit = commit;
                    result.put(commitSha, candidate);
                }
            }
        }
        return result;
    }

    private CodeReviewTaskEntity findExistingCommitTask(ProjectProfileEntity project, String commitSha) {
        QueryWrapper<CodeReviewTaskEntity> wrapper = new QueryWrapper<CodeReviewTaskEntity>();
        wrapper.eq("project_id", project.getId())
            .eq("task_type", TASK_TYPE_PUSH_REVIEW)
            .eq("target_id", commitSha)
            .orderByDesc("id");
        List<CodeReviewTaskEntity> tasks = codeReviewTaskMapper.selectList(wrapper);
        if (tasks == null) return null;
        for (CodeReviewTaskEntity task : tasks) {
            CodeReviewEventEntity event = task.getEventId() == null ? null : codeReviewEventMapper.selectById(task.getEventId());
            if (event != null && "commit".equalsIgnoreCase(event.getObjectType())
                && projectBranchReviewPolicy.ownsEvent(project, event)) {
                return task;
            }
        }
        return null;
    }

    private CodeReviewTaskEntity createTaskForCommit(
        ProjectProfileEntity project,
        CommitCandidate candidate,
        Long currentUserId,
        String currentUserName,
        Date now) {
        CodeReviewEventEntity event = manualReviewEventFactory.buildCommitEvent(
            project,
            candidate.commit,
            candidate.branch,
            currentUserId,
            currentUserName,
            now
        );
        codeReviewEventMapper.insert(event);

        return reviewStateService.createPendingTask(event, TASK_TYPE_PUSH_REVIEW,
            candidate.commitSha, resolveTaskTitle(candidate.commit), now);
    }

    private void insertBatchTaskRel(
        Long batchId,
        Long taskId,
        CommitCandidate candidate,
        String actionType,
        String message,
        Date now) {
        CodeReviewBatchTaskRelEntity rel = new CodeReviewBatchTaskRelEntity();
        rel.setBatchId(batchId);
        rel.setTaskId(taskId);
        rel.setTargetId(candidate.commitSha);
        rel.setSubmitBranch(candidate.branch);
        rel.setActionType(actionType);
        rel.setMessage(message);
        rel.setCreatedAt(now);
        rel.setUpdatedAt(now);
        codeReviewBatchTaskRelMapper.insert(rel);
    }

    private Date parseUserDateTime(String raw, String errorCode) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        format.setLenient(false);
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            return format.parse(raw);
        } catch (ParseException ex) {
            throw new DomainException(errorCode, "Custom review time range is invalid");
        }
    }

    private String formatGitLabDateTime(Date date) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX");
        format.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        return format.format(date);
    }

    private String resolveTaskTitle(GitLabCommitPayload commit) {
        if (commit == null) {
            return null;
        }
        if (StringUtils.hasText(commit.getTitle())) {
            return commit.getTitle().trim();
        }
        if (StringUtils.hasText(commit.getMessage())) {
            String message = commit.getMessage().trim();
            int newLine = message.indexOf('\n');
            return newLine > 0 ? message.substring(0, newLine).trim() : message;
        }
        return StringUtils.hasText(commit.getId()) ? commit.getId().trim() : null;
    }

    private String normalize(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim().toUpperCase();
    }

    private static class ParsedRequest {
        private Date startTime;
        private Date endTime;
        private String reviewMode;
        private String gitLabSince;
        private String gitLabUntil;
        private List<String> requestedBranches;
    }

    private static class CommitCandidate {
        private String commitSha;
        private String branch;
        private GitLabCommitPayload commit;
    }
}
