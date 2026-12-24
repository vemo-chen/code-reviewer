package com.vemo.codereview.review.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.dashboard.mapper.ProjectProfileMapper;
import com.vemo.codereview.dashboard.model.BatchRetryResponse;
import com.vemo.codereview.project.service.GitLabRepositoryService;
import com.vemo.codereview.project.service.ProjectBranchReviewPolicy;
import com.vemo.codereview.project.service.ProjectPermissionService;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.mapper.ReviewTaskStoreMapper;
import com.vemo.codereview.review.model.ReviewTaskLifecycle;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

@Service
@RequiredArgsConstructor
public class ReviewTaskManualRetryService {

    private final GitLabRepositoryService repositories;
    private final ProjectProfileMapper projects;
    private final ProjectBranchReviewPolicy branchPolicy;
    private final ReviewEventStoreMapper events;
    private final ReviewTaskStoreMapper codeReviewTaskMapper;
    private final ProjectPermissionService projectPermissionService;
    private final ReviewStateService reviewStateService;

    public void retry(Long taskId) {
        // Keep each batch item transactional too. Use the completion path's project -> event -> task lock order.
        repositories.write(() -> {
            CodeReviewTaskEntity task = codeReviewTaskMapper.selectById(taskId);
            if (task == null) {
                throw new DomainException("TASK_NOT_FOUND", "Review task not found");
            }
            ProjectProfileEntity project = projects.selectOne(new QueryWrapper<ProjectProfileEntity>()
                .eq("id", task.getProjectId()).last("FOR UPDATE"));
            projectPermissionService.requireProjectAccess(task.getProjectId());
            CodeReviewEventEntity event = events.selectOne(new QueryWrapper<CodeReviewEventEntity>()
                .eq("id", task.getEventId()).last("FOR UPDATE"));
            if (!branchPolicy.canManualRetry(project, event, task)) {
                throw new DomainException("TASK_RETRY_INVALID", "当前任务状态、项目配置或分支归属不允许重试原任务。");
            }
            resetAndDispatch(task);
            return null;
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public void interrupt(Long taskId) {
        CodeReviewTaskEntity task = codeReviewTaskMapper.selectById(taskId);
        if (task == null) {
            throw new DomainException("TASK_NOT_FOUND", "Review task not found");
        }
        projectPermissionService.requireProjectAccess(task.getProjectId());
        if (!ReviewTaskLifecycle.RUNNING.name().equals(task.getStatus())) {
            throw new DomainException("TASK_INTERRUPT_INVALID", "Only running review tasks can be stopped");
        }
        if (!reviewStateService.interruptRunningTask(taskId)) {
            throw new DomainException("TASK_INTERRUPT_INVALID", "Review task is no longer running");
        }
    }

    public void resetAndDispatch(CodeReviewTaskEntity task) {
        if (task == null || task.getId() == null) {
            throw new DomainException("TASK_NOT_FOUND", "Review task not found");
        }
        UpdateWrapper<CodeReviewTaskEntity> updateWrapper = ReviewStateService.pendingUpdate(task.getId())
            .eq("status", task.getStatus()).eq("project_id", task.getProjectId()).eq("event_id", task.getEventId());
        if (codeReviewTaskMapper.update(null, updateWrapper) != 1) {
            throw new DomainException("TASK_RETRY_INVALID", "任务状态已变更，请刷新后重试。");
        }
    }

    public BatchRetryResponse batchRetry(List<Long> taskIds) {
        if (CollectionUtils.isEmpty(taskIds)) {
            throw new DomainException("TASK_IDS_REQUIRED", "Task ids are required");
        }

        Set<Long> uniqueTaskIds = new LinkedHashSet<Long>(taskIds);
        List<BatchRetryResponse.Item> results = new ArrayList<BatchRetryResponse.Item>();
        int successCount = 0;
        for (Long taskId : uniqueTaskIds) {
            BatchRetryResponse.Item item = new BatchRetryResponse.Item();
            item.setTaskId(taskId);
            try {
                retry(taskId);
                item.setSuccess(Boolean.TRUE);
                item.setMessage("Review task resubmitted");
                successCount++;
            } catch (RuntimeException ex) {
                item.setSuccess(Boolean.FALSE);
                item.setMessage(ex.getMessage());
            }
            results.add(item);
        }

        BatchRetryResponse response = new BatchRetryResponse();
        response.setTotal(results.size());
        response.setSuccessCount(successCount);
        response.setFailedCount(results.size() - successCount);
        response.setResults(results);
        return response;
    }
}
