package com.vemo.codereview.review.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.llm.service.LlmConfigResolverService;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.notify.model.ReviewNotificationMetadata;
import com.vemo.codereview.notify.service.WeComNotificationService;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabCommentPublisher;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.project.service.ProjectConfigService;
import com.vemo.codereview.project.service.ProjectBranchReviewPolicy;
import com.vemo.codereview.projecttemplate.service.ProjectTemplateResolverService;
import com.vemo.codereview.review.entity.CodeReviewCommentEntity;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewResultEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.mapper.ReviewCommentStoreMapper;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.mapper.ReviewTaskStoreMapper;
import com.vemo.codereview.review.mapper.ReviewResultStoreMapper;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewFixStatus;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.MrReviewCompletion;
import com.vemo.codereview.review.model.ReviewTaskLifecycle;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.Objects;
import java.util.List;
import java.util.Collections;
import java.util.TimeZone;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;

@Service
@RequiredArgsConstructor
public class ReviewTaskWorker {

    private static final Logger log = LoggerFactory.getLogger(ReviewTaskWorker.class);

    private final ReviewTaskStoreMapper codeReviewTaskMapper;
    @Autowired
    private ReviewResultStoreMapper codeReviewResultMapper;
    private final ReviewEventStoreMapper reviewEventStoreMapper;
    private final GitLabReviewTargetService gitLabReviewTargetService;
    private final PromptBuilderService promptBuilderService;
    private final LlmGatewayService llmGatewayService;
    private final ReviewResponseParser reviewResultParser;
    private final ReviewScoreService reviewScoreService;
    private final ReviewResultPersistenceService reviewResultPersistenceService;
    private final GitLabCommentPublisher gitLabCommentPublisher;
    private final ReviewRetryService reviewRetryService;
    private final ReviewCommentStoreMapper codeReviewCommentMapper;
    private final WeComNotificationService weComNotificationService;
    private final ReviewStateService reviewStateService;
    private final ProjectConfigService projectConfigService;
    private final ProjectBranchReviewPolicy branchPolicy;
    private final ProjectTemplateResolverService projectTemplateResolverService;
    private final ReviewRuleService reviewRuleService;
    private final ReviewContextEnrichmentService reviewContextEnrichmentService;
    private final ObjectMapper objectMapper;
    private final LlmConfigResolverService llmConfigResolverService;
    private final ReviewSemanticUnitPlanner reviewSemanticUnitPlanner;
    private final ReviewBatchPlanner reviewBatchPlanner;
    private final ReviewBatchExecutor reviewBatchExecutor;
    private final ReviewBatchAggregator reviewBatchAggregator;
    private final ReviewRelatedSourceService relatedSources;
    private final ReviewInvestigationService investigations;

    public ReviewExecutionContext process(Long taskId) {
        return process(taskId, true, UUID.randomUUID().toString());
    }

    public ReviewExecutionContext processClaimed(Long taskId) {
        return process(taskId, false, null);
    }

    public ReviewExecutionContext processClaimed(Long taskId, String executionToken) {
        return process(taskId, false, executionToken);
    }

    private ReviewExecutionContext process(Long taskId, boolean claimBeforeStart, String executionToken) {
        long workerStartNs = System.nanoTime();
        CodeReviewTaskEntity task = codeReviewTaskMapper.selectById(taskId);
        if (task == null) {
            throw new DomainException("TASK_NOT_FOUND", "Review task not found");
        }
        log.info("review task loaded. taskId={}, taskType={}, status={}, elapsedMs={}",
            task.getId(), task.getTaskType(), task.getStatus(), elapsedMs(workerStartNs));
        if (claimBeforeStart) {
            if (!canStart(task.getStatus())) {
                log.info("review task skipped because it is no longer runnable. taskId={}, status={}",
                    task.getId(), task.getStatus());
                return null;
            }

            if (!reviewStateService.claimTaskRunning(task.getId(), executionToken)) {
                log.info("review task claim skipped because another worker owns it. taskId={}, status={}",
                    task.getId(), task.getStatus());
                return null;
            }
            task.setStatus(ReviewTaskLifecycle.RUNNING.name());
            task.setStartedAt(new Date());
            task.setExecutionToken(executionToken);
            log.info("review task marked running. taskId={}, elapsedMs={}", task.getId(), elapsedMs(workerStartNs));
        } else if (!ReviewTaskLifecycle.RUNNING.name().equals(task.getStatus())) {
            log.info("review task skipped because claimed task is no longer running. taskId={}, status={}",
                task.getId(), task.getStatus());
            return null;
        } else if (executionToken != null && !executionToken.equals(task.getExecutionToken())) {
            log.info("review task skipped because execution token changed. taskId={}", task.getId());
            return null;
        }

        if (executionToken == null) {
            executionToken = task.getExecutionToken();
        }
        CodeReviewEventEntity startingEvent = task.getEventId() == null ? null
            : reviewEventStoreMapper.selectById(task.getEventId());
        String expectedMrHeadSha = startingEvent == null ? null : startingEvent.getMrHeadSha();
        boolean completedAtomically = false;
        boolean markEventProcessedAfterCompletion = false;
        ReviewExecutionContext context = null;
        ProjectProfileEntity projectConfig = null;
        try {
            projectConfig = projectConfigService.findById(task.getProjectId());
            log.info("review project config loaded. taskId={}, projectId={}, elapsedMs={}",
                task.getId(), task.getProjectId(), elapsedMs(workerStartNs));
            if (!branchPolicy.ownsEvent(projectConfig, startingEvent)) {
                reviewStateService.cancelStale(task.getId(), executionToken);
                return null;
            }
            Long gitLabProjectId = resolveGitLabProjectId(task, projectConfig);
            String gitLabProjectUrl = resolveGitLabProjectUrl(task, projectConfig);
            String gitLabApiToken = resolveGitLabApiToken(projectConfig);
            long contextStartNs = System.nanoTime();
            context = buildReviewContext(task, projectConfig, gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
            if ("MR_REVIEW".equals(task.getTaskType()) && !matchesMr(startingEvent, context.getMergeRequestChanges())) {
                log.info("Canceling MR review with mismatched or unverified target/head. taskId={}", task.getId());
                reviewStateService.cancelStale(task.getId(), executionToken);
                return null;
            }
            reviewContextEnrichmentService.enrich(context, projectConfig, gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
            log.info("review context built. taskId={}, targetType={}, gitlabFetchAndContextMs={}, elapsedMs={}",
                task.getId(), context.getTargetType(), elapsedMs(contextStartNs), elapsedMs(workerStartNs));
            LlmRuntimeConfig runtimeConfig = llmConfigResolverService.resolve(task.getProjectId());
            CodeReviewResultEntity persistedResult;
            ReviewSummary completedSummary;
            if (runtimeConfig == null) {
                ReviewPromptPayload reviewPrompt = promptBuilderService.build(context);
                ChatCompletionResponse llmResponse = llmGatewayService.review(task.getProjectId(), reviewPrompt);
                ReviewSummary reviewSummary = reviewResultParser.parse(llmResponse);
                reviewScoreService.applyScores(reviewSummary);
                completedSummary = reviewSummary;
                if ("MR_REVIEW".equals(task.getTaskType())) {
                    MrReviewCompletion completion = reviewResultPersistenceService.completeMrReview(
                        task.getId(), expectedMrHeadSha, executionToken, "openai-compatible",
                        llmResponse.getModel(), reviewSummary, llmResponse, context);
                    if (!completion.isCompleted()) {
                        log.info("review task result stale. taskId={}, expectedHead={}", task.getId(), expectedMrHeadSha);
                        return context;
                    }
                    completedAtomically = true;
                    persistedResult = completion.getResult();
                } else {
                    persistedResult = reviewResultPersistenceService.completeReview(task.getId(), executionToken, "openai-compatible",
                        llmResponse.getModel(), reviewSummary, llmResponse, context);
                    if (persistedResult == null) {
                        log.info("review task result ignored because execution token is no longer current. taskId={}",
                            task.getId());
                        return context;
                    }
                    completedAtomically = true;
                    markEventProcessedAfterCompletion = true;
                }
            } else {
                boolean contextEnabled = projectConfig != null && !Boolean.FALSE.equals(projectConfig.getReviewContextEnabled());
                List<ReviewSemanticUnit> units = reviewSemanticUnitPlanner.plan(context, contextEnabled);
                if (contextEnabled) {
                    relatedSources.attach(context, units, gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
                }
                ReviewInvestigationService.Session session = investigations.open(context, contextEnabled,
                    gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
                Integer outputLimit = runtimeConfig.getMaxTokens();
                List<ReviewExecutionBatch> batches = reviewBatchPlanner.plan(units,
                    session == null ? outputLimit : session.reviewOutputLimit(outputLimit));
                AggregatedReviewOutput aggregate;
                if (batches.isEmpty()) {
                    aggregate = emptyAggregate(runtimeConfig);
                } else {
                    List<ReviewBatchOutput> outputs = reviewBatchExecutor.execute(
                        task.getId(), task.getProjectId(), context, batches, runtimeConfig, session);
                    aggregate = reviewBatchAggregator.aggregate(outputs);
                }
                completedSummary = aggregate.getSummary();
                if ("MR_REVIEW".equals(task.getTaskType())) {
                    MrReviewCompletion completion = reviewResultPersistenceService.completeMrReview(
                        task.getId(), expectedMrHeadSha, executionToken, aggregate, context);
                    if (!completion.isCompleted()) {
                        log.info("review task result stale. taskId={}, expectedHead={}", task.getId(), expectedMrHeadSha);
                        return context;
                    }
                    completedAtomically = true;
                    persistedResult = completion.getResult();
                } else {
                    persistedResult = reviewResultPersistenceService.completeAggregatedReview(
                        task.getId(), executionToken, aggregate, context);
                    if (persistedResult == null) {
                        log.info("review task result ignored because execution token is no longer current. taskId={}",
                            task.getId());
                        return context;
                    }
                    completedAtomically = true;
                    markEventProcessedAfterCompletion = true;
                }
            }
            log.info("review result persisted. taskId={}, resultId={}, elapsedMs={}",
                task.getId(), persistedResult.getId(), elapsedMs(workerStartNs));
            if (Boolean.TRUE.equals(projectConfig.getGitlabNoteEnabled())
                && ReviewOutputPolicy.canPublishGitLab(projectConfig, currentOwner(task, startingEvent))) {
                long publishStartNs = System.nanoTime();
                try {
                    publishReviewResult(task, persistedResult, context, gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
                    log.info("review gitlab note published. taskId={}, publishMs={}, elapsedMs={}",
                        task.getId(), elapsedMs(publishStartNs), elapsedMs(workerStartNs));
                } catch (RuntimeException ex) {
                    log.warn("GitLab note publishing failed without changing review task status. taskId={}, resultId={}, publishMs={}, message={}",
                        task.getId(), persistedResult.getId(), elapsedMs(publishStartNs), ex.getMessage());
                }
            }

            QueryWrapper<CodeReviewCommentEntity> commentWrapper = new QueryWrapper<CodeReviewCommentEntity>();
            commentWrapper.eq("result_id", persistedResult.getId());
            List<CodeReviewCommentEntity> comments = codeReviewCommentMapper.selectList(commentWrapper);
            if (shouldNotifyWeCom(projectConfig, task, startingEvent)) {
                markWeComPending(persistedResult);
                try {
                    weComNotificationService.notifyReviewResult(
                        task.getProjectId(), buildNotificationMetadata(task, context, projectConfig), persistedResult,
                        confirmedComments(completedSummary, comments),
                        projectConfig.getWecomWebhookUrl());
                    markWeComSuccess(persistedResult);
                } catch (RuntimeException ex) {
                    markWeComFailure(persistedResult, ex);
                    log.warn("WeCom notification failed without changing review task status. taskId={}, resultId={}, message={}",
                        task.getId(), persistedResult.getId(), ex.getMessage());
                }
            }
        } catch (RuntimeException ex) {
            log.warn("review task failed. taskId={}, elapsedMs={}, message={}",
                task.getId(), elapsedMs(workerStartNs), ex.getMessage());
            boolean terminalFailure = reviewRetryService.handleFailure(task, executionToken, ex);
            if (terminalFailure && shouldNotifyWeCom(projectConfig, task, startingEvent)) {
                try {
                    weComNotificationService.notifyReviewFailure(
                        task.getProjectId(),
                        buildNotificationMetadata(task, context, projectConfig),
                        task,
                        projectConfig.getWecomWebhookUrl());
                } catch (RuntimeException notifyEx) {
                    log.warn("WeCom failure notification failed without changing review task status. taskId={}, message={}",
                        task.getId(), notifyEx.getMessage());
                }
            }
            throw ex;
        }

        if (completedAtomically) {
            if (markEventProcessedAfterCompletion) {
                markEventProcessedSafely(task.getEventId());
            }
            log.info("review task finished. taskId={}, totalMs={}", task.getId(), elapsedMs(workerStartNs));
            return context;
        }
        task.setFixStatus(ReviewFixStatus.TO_BE_FIXED.name());
        task.setFixSubmittedBy(null);
        task.setFixSubmittedAt(null);
        task.setFixReviewedBy(null);
        task.setFixReviewedAt(null);
        task.setFixReviewComment(null);
        reviewStateService.markTaskSuccess(task);
        markEventProcessedSafely(task.getEventId());
        log.info("review task finished. taskId={}, totalMs={}", task.getId(), elapsedMs(workerStartNs));
        return context;
    }

    private AggregatedReviewOutput emptyAggregate(LlmRuntimeConfig runtimeConfig) {
        ReviewSummary summary = new ReviewSummary();
        summary.setRiskLevel("LOW");
        summary.setSummary("本次变更未包含符合审查范围的代码文件");
        summary.setBriefSummary("本次变更未包含符合审查范围的代码文件");
        summary.setComments(Collections.<com.vemo.codereview.review.model.ReviewCommentDraft>emptyList());
        AggregatedReviewOutput output = new AggregatedReviewOutput();
        output.setSummary(summary);
        output.setProviderName("openai-compatible");
        output.setModelName(runtimeConfig.getModelName());
        output.setInputTokens(0);
        output.setOutputTokens(0);
        output.setLatencyMs(0L);
        output.setRawResponse("[]");
        return output;
    }

    private void markEventProcessedSafely(Long eventId) {
        if (eventId == null) {
            return;
        }
        try {
            reviewStateService.markEventProcessed(eventId);
        } catch (RuntimeException ex) {
            log.warn("Failed to mark review event as processed, eventId={}, message={}", eventId, ex.getMessage());
        }
    }

    private boolean canStart(String status) {
        return ReviewTaskLifecycle.PENDING.name().equals(status)
            || ReviewTaskLifecycle.FAILED.name().equals(status);
    }

    private boolean matchesMr(CodeReviewEventEntity event, GitLabChangesPayload changes) {
        if (changes == null || !Objects.equals(event.getSubmitBranch(), changes.getTargetBranch())
            || !StringUtils.hasText(event.getMrHeadSha())) {
            return false;
        }
        // GitLab can expose the new MR sha before its diff refs finish updating.
        String sha = changes.getSha();
        String diffHead = changes.getDiffRefs() == null ? null : changes.getDiffRefs().getHeadSha();
        return (StringUtils.hasText(sha) || StringUtils.hasText(diffHead))
            && (!StringUtils.hasText(sha) || event.getMrHeadSha().equals(sha))
            && (!StringUtils.hasText(diffHead) || event.getMrHeadSha().equals(diffHead));
    }

    private ReviewExecutionContext buildReviewContext(
        CodeReviewTaskEntity task,
        ProjectProfileEntity projectConfig,
        Long gitLabProjectId,
        String gitLabProjectUrl,
        String gitLabApiToken) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTaskId(task.getId());
        context.setEventId(task.getEventId());
        context.setProjectId(task.getProjectId());
        context.setProjectPromptContent(
            projectTemplateResolverService.resolveEffectivePrompt(projectConfig, reviewRuleService.getDefaultPromptText())
        );
        context.setSupportedFileExtensions(
            projectTemplateResolverService.resolveEffectiveFileExtensions(projectConfig)
        );
        context.setTargetId(task.getTargetId());
        context.setTargetTitle(task.getTargetTitle());

        GitLabChangesPayload changes;
        if ("MR_REVIEW".equals(task.getTaskType())) {
            context.setTargetType("merge_request");
            changes = gitLabReviewTargetService.getMergeRequestChanges(
                gitLabProjectUrl,
                gitLabProjectId,
                task.getTargetId(),
                gitLabApiToken
            );
        } else if ("PUSH_REVIEW".equals(task.getTaskType())) {
            CodeReviewEventEntity event = task.getEventId() == null ? null
                : reviewEventStoreMapper.selectById(task.getEventId());
            if (event != null && "push".equalsIgnoreCase(event.getObjectType())) {
                GitLabWebhookPayload push = readPushPayload(event);
                context.setTargetType("push");
                context.setPushBranch(event.getSubmitBranch());
                context.setBeforeSha(push.getBefore());
                context.setAfterSha(push.getAfter());
                context.setCommitCount(push.getTotalCommitsCount() == null
                    ? (push.getCommits() == null ? 0 : push.getCommits().size()) : push.getTotalCommitsCount());
                context.setSourceRef(push.getAfter());
                context.setTargetRef(push.getBefore());
                changes = gitLabReviewTargetService.getPushChanges(
                    gitLabProjectUrl, gitLabProjectId, push.getBefore(), push.getAfter(), event.getSubmitBranch(),
                    push, gitLabApiToken);
            } else {
                context.setTargetType("commit");
                changes = gitLabReviewTargetService.getCommitChanges(
                    gitLabProjectUrl, gitLabProjectId, task.getTargetId(), task.getTargetTitle(), gitLabApiToken);
            }
        } else {
            throw new DomainException("TASK_TYPE_UNSUPPORTED", "Unsupported review task type: " + task.getTaskType());
        }
        context.setMergeRequestChanges(changes);
        return context;
    }

    private GitLabWebhookPayload readPushPayload(CodeReviewEventEntity event) {
        try {
            return objectMapper.readValue(event.getPayloadJson(), GitLabWebhookPayload.class);
        } catch (Exception ex) {
            throw new DomainException("PUSH_PAYLOAD_INVALID", "Failed to parse push webhook payload");
        }
    }

    private ReviewNotificationMetadata buildNotificationMetadata(CodeReviewTaskEntity task,
                                                                 ReviewExecutionContext context,
                                                                 ProjectProfileEntity projectConfig) {
        ReviewNotificationMetadata metadata = new ReviewNotificationMetadata();
        metadata.setReviewTargetType(task.getTaskType());
        metadata.setTargetId(task.getTargetId());
        metadata.setSubmitMessage(task.getTargetTitle());
        if (projectConfig != null) {
            metadata.setGitlabUrl(buildGitLabTargetUrl(projectConfig.getGitlabProjectUrl(), task, context));
        }
        if (context != null && "push".equals(context.getTargetType())) {
            metadata.setPushBranch(context.getPushBranch());
            metadata.setBeforeSha(context.getBeforeSha());
            metadata.setAfterSha(context.getAfterSha());
            metadata.setCommitCount(context.getCommitCount());
        }

        if (task.getEventId() == null) {
            return metadata;
        }
        CodeReviewEventEntity event = reviewEventStoreMapper.selectById(task.getEventId());
        if (event == null) {
            return metadata;
        }
        metadata.setSubmitter(event.getOperatorName());
        metadata.setSubmitBranch(event.getSubmitBranch());
        metadata.setSubmitTime(resolveSubmitTime(null, task, event));
        if (!StringUtils.hasText(event.getPayloadJson())) {
            return metadata;
        }
        try {
            GitLabWebhookPayload payload = objectMapper.readValue(event.getPayloadJson(), GitLabWebhookPayload.class);
            metadata.setSubmitter(resolveSubmitter(payload, event));
            if (!StringUtils.hasText(metadata.getSubmitBranch())) {
                metadata.setSubmitBranch(resolveBranch(payload));
            }
            metadata.setSubmitTime(resolveSubmitTime(payload, task, event));
            String submitMessage = resolveSubmitMessage(payload, task);
            if (StringUtils.hasText(submitMessage)) {
                metadata.setSubmitMessage(submitMessage);
            }
        } catch (Exception ignored) {
            metadata.setSubmitter(event.getOperatorName());
        }
        return metadata;
    }

    private String buildGitLabTargetUrl(String projectUrl, CodeReviewTaskEntity task,
                                        ReviewExecutionContext context) {
        if (!StringUtils.hasText(projectUrl) || task == null) return null;
        String base = projectUrl.trim().replaceAll("/+$", "");
        if ("MR_REVIEW".equalsIgnoreCase(task.getTaskType())) {
            return base + "/merge_requests/" + task.getTargetId();
        }
        String sha = context != null && StringUtils.hasText(context.getAfterSha())
            ? context.getAfterSha() : task.getTargetId();
        return StringUtils.hasText(sha) ? base + "/commit/" + sha : null;
    }

    private String resolveSubmitter(GitLabWebhookPayload payload, CodeReviewEventEntity event) {
        if (payload == null) {
            return event == null ? null : event.getOperatorName();
        }
        if (payload.getUser() != null && StringUtils.hasText(payload.getUser().getName())) {
            return payload.getUser().getName();
        }
        if (StringUtils.hasText(payload.getUserName())) {
            return payload.getUserName();
        }
        return event == null ? null : event.getOperatorName();
    }

    private String resolveBranch(GitLabWebhookPayload payload) {
        if (payload == null) {
            return null;
        }
        if (payload.getObjectAttributes() != null && StringUtils.hasText(payload.getObjectAttributes().getTargetBranch())) {
            return payload.getObjectAttributes().getTargetBranch();
        }
        return StringUtils.hasText(payload.getRef()) ? GitLabWebhookPayload.branchName(payload.getRef()) : null;
    }

    private String resolveSubmitTime(GitLabWebhookPayload payload, CodeReviewTaskEntity task, CodeReviewEventEntity event) {
        String raw = null;
        if (payload != null && payload.getCommits() != null && !payload.getCommits().isEmpty()) {
            GitLabWebhookPayload.Commit latest = payload.getCommits().get(payload.getCommits().size() - 1);
            raw = latest == null ? null : latest.getTimestamp();
        }
        if (!StringUtils.hasText(raw) && event != null && event.getSubmitTime() != null) {
            SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            formatter.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
            return formatter.format(event.getSubmitTime());
        }
        if (!StringUtils.hasText(raw) && task != null && task.getCreatedAt() != null) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(task.getCreatedAt());
        }
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX");
            Date parsed = parser.parse(raw);
            SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            formatter.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
            return formatter.format(parsed);
        } catch (ParseException ex) {
            return raw;
        }
    }

    private String resolveSubmitMessage(GitLabWebhookPayload payload, CodeReviewTaskEntity task) {
        if (payload != null && payload.getCommits() != null && !payload.getCommits().isEmpty()) {
            GitLabWebhookPayload.Commit latest = payload.getCommits().get(payload.getCommits().size() - 1);
            if (latest != null) {
                if (StringUtils.hasText(latest.getTitle())) {
                    return latest.getTitle().trim();
                }
                if (StringUtils.hasText(latest.getMessage())) {
                    return latest.getMessage().trim();
                }
            }
        }
        return task == null ? null : task.getTargetTitle();
    }

    private void publishReviewResult(
        CodeReviewTaskEntity task,
        CodeReviewResultEntity persistedResult,
        ReviewExecutionContext context,
        Long gitLabProjectId,
        String gitLabProjectUrl,
        String gitLabApiToken) {
        if ("MR_REVIEW".equals(task.getTaskType())) {
            gitLabCommentPublisher.publishMergeRequest(
                gitLabProjectUrl,
                gitLabProjectId,
                task.getTargetId(),
                persistedResult,
                gitLabApiToken
            );
            return;
        }
        if ("PUSH_REVIEW".equals(task.getTaskType())) {
            if (context != null && "push".equals(context.getTargetType())) {
                gitLabCommentPublisher.publishPushRange(
                    gitLabProjectUrl, gitLabProjectId, context, persistedResult, gitLabApiToken);
                return;
            }
            gitLabCommentPublisher.publishCommit(
                gitLabProjectUrl,
                gitLabProjectId,
                task.getTargetId(),
                persistedResult,
                gitLabApiToken
            );
            return;
        }
        throw new DomainException("TASK_TYPE_UNSUPPORTED", "Unsupported review task type: " + task.getTaskType());
    }

    private String resolveGitLabApiToken(ProjectProfileEntity projectConfig) {
        if (projectConfig == null || !StringUtils.hasText(projectConfig.getGitlabWebhookToken())) {
            throw new DomainException("GITLAB_TOKEN_REQUIRED", "GitLab token is required for project review");
        }
        return projectConfig.getGitlabWebhookToken().trim();
    }

    private Long resolveGitLabProjectId(CodeReviewTaskEntity task, ProjectProfileEntity projectConfig) {
        if (projectConfig == null || projectConfig.getGitlabProjectId() == null) {
            throw new DomainException("PROJECT_NOT_FOUND", "Project configuration not found for task: " + task.getId());
        }
        return projectConfig.getGitlabProjectId();
    }

    private String resolveGitLabProjectUrl(CodeReviewTaskEntity task, ProjectProfileEntity projectConfig) {
        if (projectConfig == null || !StringUtils.hasText(projectConfig.getGitlabProjectUrl())) {
            throw new DomainException("PROJECT_URL_REQUIRED", "GitLab project URL is required for task: " + task.getId());
        }
        return projectConfig.getGitlabProjectUrl().trim();
    }

    private ProjectProfileEntity currentOwner(CodeReviewTaskEntity task, CodeReviewEventEntity original) {
        if (original == null) {
            return null;
        }
        CodeReviewEventEntity latest = reviewEventStoreMapper.selectById(task.getEventId());
        ProjectProfileEntity current = projectConfigService.findById(task.getProjectId());
        return branchPolicy.ownsEvent(current, latest)
            && Objects.equals(original.getMrHeadSha(), latest.getMrHeadSha())
            && Objects.equals(original.getSubmitBranch(), latest.getSubmitBranch()) ? current : null;
    }

    private boolean shouldNotifyWeCom(ProjectProfileEntity snapshot, CodeReviewTaskEntity task,
                                      CodeReviewEventEntity startingEvent) {
        return snapshot != null && Boolean.TRUE.equals(snapshot.getWecomNotifyEnabled())
            && ReviewOutputPolicy.canNotifyWeCom(snapshot, currentOwner(task, startingEvent));
    }

    private List<CodeReviewCommentEntity> confirmedComments(ReviewSummary summary, List<CodeReviewCommentEntity> comments) {
        if (summary == null || summary.getComments() == null || comments == null) return comments;
        Set<String> pending = new HashSet<>();
        for (ReviewCommentDraft draft : summary.getComments()) {
            if ("NEEDS_CONFIRMATION".equalsIgnoreCase(draft.getEvidenceType())) pending.add(draft.getCommentHash());
        }
        if (pending.isEmpty()) return comments;
        return comments.stream().filter(comment -> !pending.contains(comment.getCommentHash())).collect(Collectors.toList());
    }

    private void markWeComPending(CodeReviewResultEntity result) {
        if (codeReviewResultMapper == null) return;
        try {
            result.setWecomNotifyStatus("PENDING");
            result.setWecomNotifyAttempts((result.getWecomNotifyAttempts() == null ? 0 : result.getWecomNotifyAttempts()) + 1);
            result.setWecomNotifyErrorCode(null);
            result.setWecomNotifyErrorMessage(null);
            codeReviewResultMapper.updateById(result);
        } catch (RuntimeException ex) {
            log.warn("Failed to persist WeCom pending status. resultId={}, message={}", result.getId(), ex.getMessage());
        }
    }

    private void markWeComSuccess(CodeReviewResultEntity result) {
        if (codeReviewResultMapper == null) return;
        try {
            result.setWecomNotifyStatus("SUCCESS");
            result.setWecomNotifiedAt(new Date());
            codeReviewResultMapper.updateById(result);
        } catch (RuntimeException ex) {
            log.warn("Failed to persist WeCom success status. resultId={}, message={}", result.getId(), ex.getMessage());
        }
    }

    private void markWeComFailure(CodeReviewResultEntity result, RuntimeException ex) {
        if (codeReviewResultMapper == null) return;
        try {
            result.setWecomNotifyStatus("FAILED");
            result.setWecomNotifyErrorCode(ex instanceof DomainException
                ? ((DomainException) ex).getCode() : "WECOM_PUSH_ERROR");
            result.setWecomNotifyErrorMessage(ex.getMessage());
            codeReviewResultMapper.updateById(result);
        } catch (RuntimeException statusEx) {
            log.warn("Failed to persist WeCom failure status. resultId={}, message={}",
                result.getId(), statusEx.getMessage());
        }
    }

    private long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
