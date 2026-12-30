package com.vemo.codereview.shadow.runner;

import static com.vemo.codereview.review.service.ReviewRepositoryQueries.pinned;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.LlmConfigResolverService;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitPayload;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.vemo.codereview.project.service.ProjectBranchReviewPolicy;
import com.vemo.codereview.project.service.ProjectConfigService;
import com.vemo.codereview.projecttemplate.service.ProjectTemplateResolverService;
import com.vemo.codereview.review.engine.ReviewEngineInput;
import com.vemo.codereview.review.engine.ReviewEngineOutput;
import com.vemo.codereview.review.engine.v2.V2ReviewEngine;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.service.ReviewRuleService;
import com.vemo.codereview.shadow.ShadowSnapshot;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** Reads a claimed snapshot and calls the V2 computation directly. No formal worker or publication services. */
@Service
@RequiredArgsConstructor
public class ShadowReviewRunner {
    private final JdbcTemplate db;
    private final ProjectConfigService projects;
    private final ProjectBranchReviewPolicy branches;
    private final ProjectTemplateResolverService templates;
    private final ReviewRuleService rules;
    private final LlmConfigResolverService models;
    private final ObjectMapper mapper;
    private final GitLabApiClient gitLab;
    private final V2ReviewEngine engine;
    private final ShadowCurrentCode currentCode;
    private final ShadowFixSuggestions fixes;

    public ShadowOutcome run(long shadowTaskId, String executionToken) {
        ShadowSource source = ShadowSource.load(db, shadowTaskId, executionToken);
        ProjectProfileEntity project = projects.findById(source.event.getProjectId());
        require(branches.ownsEvent(project, source.event), "项目或分支已不在审查范围");
        require(project.getGitlabProjectId() != null && project.getGitlabProjectId() > 0
            && StringUtils.hasText(project.getGitlabProjectUrl()) && StringUtils.hasText(project.getGitlabWebhookToken()),
            "项目仓库配置不可用");
        require(pinned(source.head), "正式审查缺少不可变的提交版本");
        GitLabWebhookPayload payload = readPayload(source);
        require(payload != null && payload.getProject() != null
            && project.getGitlabProjectId().equals(payload.getProject().getId()), "历史事件与当前仓库不匹配");
        String url = project.getGitlabProjectUrl().trim();
        if (StringUtils.hasText(payload.getProject().getWebUrl())) {
            require(GitLabProjectResolver.origin(url).equals(GitLabProjectResolver.origin(payload.getProject().getWebUrl())),
                "历史事件与当前 GitLab 实例不匹配");
        }
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setTaskId(source.taskId);
        context.setEventId(source.event.getId());
        context.setProjectId(project.getId());
        context.setTargetId(source.targetId);
        context.setTargetTitle(source.title);
        context.setHeadSha(source.head);
        context.setSourceRef(source.head);
        context.setProjectPromptContent(templates.resolveEffectivePrompt(project, rules.getDefaultPromptText()));
        context.setSupportedFileExtensions(templates.resolveEffectiveFileExtensions(project));

        LlmRuntimeConfig model = sameModel(project, source.model);
        ReviewEngineInput input = new ReviewEngineInput(context, project, project.getGitlabProjectId(), url,
            project.getGitlabWebhookToken().trim(), () -> model);
        try {
            loadChanges(source, payload, input);
        } catch (DomainException ex) {
            if ("GITLAB_DIFF_INCOMPLETE".equals(ex.getCode()) || "GITLAB_COMPARE_INCOMPLETE".equals(ex.getCode())
                || "PUSH_BASE_UNRESOLVED".equals(ex.getCode())) {
                throw new ShadowSkippedException("无法确认完整的变更范围或基线版本");
            }
            throw ex;
        }

        source.checkClaim(db);
        ReviewEngineOutput review = engine.execute(input);
        AggregatedReviewOutput result = review.getAggregate();
        source.checkClaim(db);
        require(result != null && result.getSummary() != null && source.model.equals(result.getModelName()),
            "模型响应与正式审查模型不一致");
        ShadowSnapshot.withOptionalCode(mapper, result, () -> {
            currentCode.fill(result.getSummary(), context);
            fixes.complete(result, () -> sameModel(project, source.model), review.getRemainingExtraCalls(),
                () -> source.checkClaim(db));
        });
        return new ShadowOutcome(result.getSummary(), result.getInputTokens(), result.getOutputTokens(),
            result.getLatencyMs(), context.getTargetRef(), source.head);
    }

    private LlmRuntimeConfig sameModel(ProjectProfileEntity project, String expected) {
        LlmRuntimeConfig config;
        try {
            config = models.resolve(project.getId());
        } catch (DomainException ex) {
            throw new ShadowSkippedException("正式审查模型已不可用或项目无权使用");
        }
        require(config != null && !config.isFallbackConfig() && project.getLlmModelId() != null
            && project.getLlmModelId().equals(config.getModelConfigId())
            && StringUtils.hasText(expected) && expected.equals(config.getModelName()), "项目当前模型与正式审查模型不一致");
        return config;
    }

    private GitLabWebhookPayload readPayload(ShadowSource source) {
        try {
            return mapper.readerFor(GitLabWebhookPayload.class)
                .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(source.event.getPayloadJson());
        } catch (IOException | IllegalArgumentException ex) {
            throw new ShadowSkippedException("原始事件快照缺失或无法解析");
        }
    }

    private void loadChanges(ShadowSource source, GitLabWebhookPayload payload, ReviewEngineInput input) {
        ReviewExecutionContext context = input.getContext();
        String type = source.event.getObjectType();
        context.setTargetType(type);
        GitLabChangesPayload changes;
        if ("MR_REVIEW".equals(source.taskType) && "merge_request".equals(type)) {
            changes = mergeRequest(source, payload, input);
        } else if ("PUSH_REVIEW".equals(source.taskType) && ("commit".equals(type) || "push".equals(type))) {
            require(source.head.equals(source.targetId) && source.head.equals(source.event.getObjectId())
                && source.head.equals(payload.getAfter())
                && source.event.getSubmitBranch().equals(GitLabWebhookPayload.branchName(payload.getRef())),
                "原始事件的提交或分支与正式审查不一致");
            changes = "push".equals(type) ? push(source, payload, input) : commit(source, input);
        } else {
            throw new ShadowSkippedException("不支持该审查事件类型");
        }
        require(changes != null && changes.getChanges() != null, "缺少变更文件列表");
        context.setMergeRequestChanges(changes);
    }

    private GitLabChangesPayload mergeRequest(ShadowSource source, GitLabWebhookPayload payload, ReviewEngineInput input) {
        GitLabWebhookPayload.MergeRequestAttributes mr = payload.getObjectAttributes();
        require(mr != null && mr.getId() != null && mr.getIid() != null && mr.getIid() > 0
            && source.targetId.equals(mr.getIid().toString()) && source.event.getObjectId().equals(mr.getId().toString())
            && source.event.getSubmitBranch().equals(mr.getTargetBranch()) && source.head.equals(source.event.getMrHeadSha())
            && mr.getLastCommit() != null && source.head.equals(mr.getLastCommit().getId()), "合并请求事件与正式审查不一致");
        GitLabChangesPayload changes = engine.changes().getMergeRequestChanges(input.getGitLabProjectUrl(),
            input.getGitLabProjectId(), source.targetId, input.getGitLabApiToken());
        require(changes != null && mr.getId().equals(changes.getId()) && mr.getIid().equals(changes.getIid())
            && mr.getTargetBranch().equals(changes.getTargetBranch()) && changes.getDiffRefs() != null
            && source.head.equals(changes.getDiffRefs().getHeadSha())
            && (!StringUtils.hasText(changes.getSha()) || source.head.equals(changes.getSha())),
            "合并请求的目标分支或提交版本已变化");
        String base = changes.getDiffRefs().getBaseSha();
        require(pinned(base) && (source.base != null ? source.base.equals(base)
            : verifiedHistory(source, input, mr, base)), "无法唯一确认合并请求的历史基线");
        input.getContext().setTargetRef(base);
        return changes;
    }

    // A retargeted MR can have several diffs for the same head. Never infer the old base from a live branch.
    private boolean verifiedHistory(ShadowSource source, ReviewEngineInput input,
                                    GitLabWebhookPayload.MergeRequestAttributes mr, String base) {
        List<JsonNode> versions = gitLab.getCompleteMergeRequestVersions(GitLabProjectResolver.origin(input.getGitLabProjectUrl()),
            input.getGitLabProjectId(), mr.getIid(), input.getGitLabApiToken());
        boolean existed = false;
        for (JsonNode version : versions) {
            if (version == null || mr.getId() != version.path("merge_request_id").asLong(-1)
                || !pinned(version.path("head_commit_sha").asText())) {
                return false;
            }
            if (!source.head.equals(version.path("head_commit_sha").asText())) {
                continue;
            }
            if (!base.equals(version.path("base_commit_sha").asText())) {
                return false;
            }
            try {
                long created = OffsetDateTime.parse(version.path("created_at").asText("")).toEpochSecond();
                existed |= created <= source.resultTime.getEpochSecond();
            } catch (DateTimeParseException ex) {
                return false;
            }
        }
        return existed;
    }

    private GitLabChangesPayload push(ShadowSource source, GitLabWebhookPayload payload, ReviewEngineInput input) {
        String before = payload.getBefore();
        boolean newBranch = before != null && before.matches("0{40}|0{64}");
        require((pinned(before) || newBranch) && before.equals(source.base), "推送基线缺失或已变化");
        int available = payload.getCommits() == null ? 0 : payload.getCommits().size();
        int total = payload.getTotalCommitsCount() == null ? available : payload.getTotalCommitsCount();
        // V1 and V2 derive different boundaries for truncated new-branch histories.
        if (newBranch) {
            require(available > 0 && total == available
                && payload.getCommits().stream().allMatch(commit -> commit != null && pinned(commit.getId())),
                "新分支推送缺少完整提交历史");
        }
        ReviewExecutionContext context = input.getContext();
        context.setPushBranch(source.event.getSubmitBranch());
        context.setBeforeSha(before);
        context.setAfterSha(source.head);
        context.setCommitCount(total);
        GitLabChangesPayload changes = engine.changes().getPushChanges(input.getGitLabProjectUrl(),
            input.getGitLabProjectId(), before, source.head, context.getPushBranch(), payload, input.getGitLabApiToken());
        require(changes != null && source.head.equals(changes.getSha()) && changes.getDiffRefs() != null
            && source.head.equals(changes.getDiffRefs().getHeadSha()), "推送提交版本与正式审查不一致");
        String base = changes.getDiffRefs().getBaseSha();
        require(newBranch ? base == null || pinned(base) : before.equals(base), "推送基线与正式审查不一致");
        context.setTargetRef(base);
        return changes;
    }

    private GitLabChangesPayload commit(ShadowSource source, ReviewEngineInput input) {
        GitLabCommitPayload commit = gitLab.getCommit(GitLabProjectResolver.origin(input.getGitLabProjectUrl()),
            input.getGitLabProjectId(), source.head, input.getGitLabApiToken());
        require(commit != null && source.head.equals(commit.getId()) && commit.getParentIds() != null,
            "无法确认提交版本及父提交");
        String base = commit.getParentIds().isEmpty() ? null : commit.getParentIds().get(0);
        require((commit.getParentIds().isEmpty() || pinned(base)) && !source.head.equals(base)
            && (source.base == null || Objects.equals(source.base, base)), "父提交与正式审查基线不一致");
        input.getContext().setTargetRef(base);
        GitLabChangesPayload changes = engine.changes().getCommitChanges(input.getGitLabProjectUrl(),
            input.getGitLabProjectId(), source.head, source.title, input.getGitLabApiToken());
        require(changes != null && source.head.equals(changes.getSha()), "提交版本与正式审查不一致");
        return changes;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new ShadowSkippedException(reason);
        }
    }
}
