package com.vemo.codereview.project.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.vemo.codereview.auth.service.CurrentUserService;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.dashboard.mapper.ProjectProfileMapper;
import com.vemo.codereview.llm.model.ProjectLlmModelOptionResponse;
import com.vemo.codereview.llm.service.LlmModelService;
import com.vemo.codereview.platform.gitlab.model.GitLabProjectPayload;
import com.vemo.codereview.project.model.ProjectCustomReviewBatchRequest;
import com.vemo.codereview.project.model.ProjectCustomReviewBatchResponse;
import com.vemo.codereview.project.model.ProjectDetailResponse;
import com.vemo.codereview.project.model.ProjectPageResponse;
import com.vemo.codereview.project.model.ProjectQueryRequest;
import com.vemo.codereview.project.model.ProjectUpsertRequest;
import com.vemo.codereview.project.model.GitLabProjectTestRequest;
import com.vemo.codereview.projecttemplate.entity.ProjectTemplateEntity;
import com.vemo.codereview.projecttemplate.mapper.ProjectTemplateMapper;
import com.vemo.codereview.review.service.ProjectCustomReviewBatchService;
import com.vemo.codereview.user.entity.UserEntity;
import com.vemo.codereview.user.entity.UserProjectRelEntity;
import com.vemo.codereview.user.mapper.UserMapper;
import com.vemo.codereview.user.mapper.UserProjectRelMapper;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class ProjectService {

    private final GitLabRepositoryService repositories;
    private final ProjectBranchReviewPolicy branchPolicy;
    private final ProjectProfileMapper projectProfileMapper;
    private final GitLabProjectResolver gitLabProjectResolver;
    private final CurrentUserService currentUserService;
    private final ProjectPermissionService projectPermissionService;
    private final UserMapper userMapper;
    private final UserProjectRelMapper userProjectRelMapper;
    private final LlmModelService llmModelService;
    private final ProjectTemplateMapper projectTemplateMapper;
    private final ProjectCustomReviewBatchService projectCustomReviewBatchService;

    public ProjectDetailResponse create(ProjectUpsertRequest request) {
        validateRequest(request);
        Long currentUserId = currentUserService.requireCurrentUserId();
        boolean admin = currentUserService.isAdmin();

        Long ownerUserId = admin ? requireOwner(request) : currentUserId;
        List<Long> memberUserIds = normalizeMemberUserIds(request.getMemberUserIds(), ownerUserId, admin ? null : currentUserId);
        validateProjectParticipants(ownerUserId, memberUserIds);

        Date now = new Date();
        ProjectProfileEntity entity = new ProjectProfileEntity();
        entity.setProjectKey(buildProjectKey());
        applyRequest(entity, request, resolveProject(request.getGitlabProjectUrl(), request.getGitlabWebhookToken()));
        entity.setOwnerUserId(ownerUserId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        repositories.prepare(GitLabRepositoryService.origin(entity), entity.getGitlabProjectId());
        return repositories.write(() -> {
            boolean first = repositories.validate(entity);
            projectProfileMapper.insert(entity);
            return finishSave(entity, memberUserIds, first);
        });
    }

    public ProjectDetailResponse update(Long id, ProjectUpsertRequest request) {
        ProjectProfileEntity snapshot = managedProject(id);
        if (request == null) {
            throw new DomainException("PROJECT_REQUIRED", "Project request is required");
        }
        if (!StringUtils.hasText(request.getGitlabWebhookToken())) {
            request.setGitlabWebhookToken(savedToken(snapshot, request.getGitlabProjectUrl()));
        }
        GitLabProjectPayload target = resolveProject(request.getGitlabProjectUrl(), request.getGitlabWebhookToken());
        repositories.prepareExisting(snapshot);
        repositories.prepare(GitLabProjectResolver.origin(target.getWebUrl()), target.getId());
        return repositories.write(() -> updateLocked(snapshot, request, target));
    }

    private ProjectDetailResponse updateLocked(ProjectProfileEntity snapshot, ProjectUpsertRequest request,
                                               GitLabProjectPayload target) {
        Long id = snapshot.getId();
        ProjectProfileEntity entity = lockManagedProject(snapshot, target);
        if (request.getReviewBranches() == null) {
            request.setReviewBranches(entity.getReviewBranches());
        }
        if (request.getExcludedReviewBranches() == null) {
            request.setExcludedReviewBranches(entity.getExcludedReviewBranches());
        }
        if (!StringUtils.hasText(request.getWecomWebhookUrl())) {
            request.setWecomWebhookUrl(entity.getWecomWebhookUrl());
        }
        validateRequest(request);
        Long ownerUserId = requireOwner(request);
        List<Long> memberUserIds = normalizeMemberUserIds(request.getMemberUserIds(), ownerUserId, null);
        validateProjectParticipants(ownerUserId, memberUserIds);
        llmModelService.requireProjectModelUsable(id, request.getLlmModelId());

        applyRequest(entity, request, target);
        boolean moved = !Objects.equals(snapshot.getGitlabProjectId(), entity.getGitlabProjectId())
            || !GitLabRepositoryService.origin(snapshot).equals(GitLabRepositoryService.origin(entity));
        if (moved) {
            repositories.requireNoHistory(id);
        }
        boolean first = repositories.validate(entity);
        entity.setOwnerUserId(ownerUserId);
        entity.setUpdatedAt(new Date());
        // MyBatis skips null properties. Explicit clears must be part of the same UPDATE.
        projectProfileMapper.update(entity, new LambdaUpdateWrapper<ProjectProfileEntity>()
            .eq(ProjectProfileEntity::getId, id)
            .set(entity.getReviewBranches() == null, ProjectProfileEntity::getReviewBranches, null)
            .set(entity.getExcludedReviewBranches() == null, ProjectProfileEntity::getExcludedReviewBranches, null)
            .set(request.getPromptContent() != null && entity.getPromptContent() == null,
                ProjectProfileEntity::getPromptContent, null)
            .set(request.getSupportedFileExtensions() != null && entity.getSupportedFileExtensions() == null,
                ProjectProfileEntity::getSupportedFileExtensions, null));
        if (moved) repositories.releaseIfUnused(snapshot);
        return finishSave(entity, memberUserIds, first);
    }

    private ProjectDetailResponse finishSave(ProjectProfileEntity entity, List<Long> members, boolean first) {
        syncProjectMembers(entity.getId(), members);
        // The caller may have lost access after the membership change.
        llmModelService.requireProjectModelUsable(entity.getId(), entity.getLlmModelId());
        ProjectDetailResponse response = toResponse(entity);
        // Keep the external write last, after all local checks, under the repository lock.
        if (first) repositories.configureFirstWebhook(entity);
        return response;
    }

    public ProjectDetailResponse getById(Long id) {
        ProjectProfileEntity entity = projectProfileMapper.selectById(id);
        if (entity == null) {
            throw new DomainException("PROJECT_NOT_FOUND", "Project not found");
        }
        projectPermissionService.requireProjectAccess(id);
        return toResponse(entity);
    }

    public List<ProjectDetailResponse> list() {
        QueryWrapper<ProjectProfileEntity> wrapper = new QueryWrapper<ProjectProfileEntity>();
        if (!applyProjectScope(wrapper)) {
            return new ArrayList<ProjectDetailResponse>();
        }
        wrapper.orderByDesc("id");
        return projectProfileMapper.selectList(wrapper).stream().map(this::toResponse).collect(Collectors.toList());
    }

    public ProjectPageResponse page(ProjectQueryRequest request) {
        long pageNo = request.getPageNo() <= 0 ? 1 : request.getPageNo();
        long pageSize = request.getPageSize() <= 0 ? 10 : request.getPageSize();

        QueryWrapper<ProjectProfileEntity> wrapper = new QueryWrapper<ProjectProfileEntity>();
        if (!applyProjectScope(wrapper)) {
            return emptyPage(pageNo, pageSize);
        }
        if (StringUtils.hasText(request.getProjectName())) {
            wrapper.like("project_name", request.getProjectName().trim());
        }
        if (StringUtils.hasText(request.getGitlabProjectUrl())) {
            wrapper.like("gitlab_project_url", request.getGitlabProjectUrl().trim());
        }
        if (request.getAiReviewEnabled() != null) {
            wrapper.eq("ai_review_enabled", request.getAiReviewEnabled());
        }
        if (request.getWecomNotifyEnabled() != null) {
            wrapper.eq("wecom_notify_enabled", request.getWecomNotifyEnabled());
        }
        wrapper.orderByDesc("id");
        Page<ProjectProfileEntity> page = projectProfileMapper.selectPage(new Page<ProjectProfileEntity>(pageNo, pageSize), wrapper);

        ProjectPageResponse response = emptyPage(pageNo, pageSize);
        response.setTotal(page.getTotal());
        response.setRecords(page.getRecords().stream().map(this::toResponse).collect(Collectors.toList()));
        return response;
    }

    public void delete(Long id) {
        ProjectProfileEntity snapshot = managedProject(id);
        repositories.prepareExisting(snapshot);
        repositories.write(() -> {
            lockManagedProject(snapshot, null);
            repositories.detachProject(id);
            projectProfileMapper.deleteById(id);
            repositories.releaseIfUnused(snapshot);
            return null;
        });
    }

    public ProjectDetailResponse refresh(Long id) {
        ProjectProfileEntity snapshot = managedProject(id);
        if (snapshot.getGitlabProjectId() == null) {
            throw new DomainException("PROJECT_GITLAB_ID_REQUIRED", "仓库标识缺失，请编辑项目并重新验证仓库。");
        }
        repositories.prepareExisting(snapshot);
        GitLabProjectPayload target = resolveProject(snapshot.getGitlabProjectUrl(), snapshot.getGitlabWebhookToken());
        if (!target.getId().equals(snapshot.getGitlabProjectId())) {
            throw new DomainException("PROJECT_REPOSITORY_CHANGED", "GitLab 仓库标识已变化，请核实地址。");
        }
        return repositories.write(() -> {
            ProjectProfileEntity entity = lockManagedProject(snapshot, null);
            entity.setGitlabProjectUrl(target.getWebUrl());
            repositories.validate(entity);
            entity.setUpdatedAt(new Date());
            projectProfileMapper.updateById(entity);
            return toResponse(entity);
        });
    }

    public List<ProjectLlmModelOptionResponse> listAvailableLlmModels(Long projectId) {
        ProjectProfileEntity entity = projectProfileMapper.selectById(projectId);
        if (entity == null) {
            throw new DomainException("PROJECT_NOT_FOUND", "Project not found");
        }
        return llmModelService.listProjectAvailableModels(projectId);
    }

    public ProjectCustomReviewBatchResponse createCustomReviewBatch(Long id, ProjectCustomReviewBatchRequest request) {
        ProjectProfileEntity snapshot = managedProject(id);
        return projectCustomReviewBatchService.createBatch(snapshot, request);
    }

    public void resolveSavedToken(GitLabProjectTestRequest request) {
        if (request == null || request.getProjectId() == null || StringUtils.hasText(request.getGitlabWebhookToken())) {
            return;
        }
        request.setGitlabWebhookToken(savedToken(managedProject(request.getProjectId()), request.getGitlabProjectUrl()));
    }

    private String savedToken(ProjectProfileEntity project, String url) {
        if (!Objects.equals(project.getGitlabProjectUrl(), url)) {
            throw new DomainException("GITLAB_TOKEN_REQUIRED", "修改仓库地址时请重新输入 GitLab Access Token。");
        }
        return project.getGitlabWebhookToken();
    }

    private ProjectProfileEntity managedProject(Long id) {
        ProjectProfileEntity snapshot = projectProfileMapper.selectById(id);
        if (snapshot == null) {
            throw new DomainException("PROJECT_NOT_FOUND", "Project not found");
        }
        requireProjectManager(snapshot);
        return snapshot;
    }

    private ProjectProfileEntity lockManagedProject(ProjectProfileEntity snapshot, GitLabProjectPayload target) {
        ProjectProfileEntity current = repositories.lockCurrentProject(snapshot, target);
        requireProjectManager(current);
        return current;
    }

    private void validateRequest(ProjectUpsertRequest request) {
        if (request == null || !StringUtils.hasText(request.getProjectName())) {
            throw new DomainException("PROJECT_NAME_REQUIRED", "Project name is required");
        }
        if (!StringUtils.hasText(request.getGitlabProjectUrl())) {
            throw new DomainException("PROJECT_URL_REQUIRED", "GitLab project URL is required");
        }
        if (!StringUtils.hasText(request.getGitlabWebhookToken())) {
            throw new DomainException("GITLAB_TOKEN_REQUIRED", "请填写 GitLab Access Token");
        }
        if (!Boolean.FALSE.equals(request.getAiReviewEnabled()) && request.getLlmModelId() == null) {
            throw new DomainException("PROJECT_LLM_MODEL_REQUIRED", "AI review enabled project must select a model");
        }
        if (Boolean.TRUE.equals(request.getWecomNotifyEnabled()) && !StringUtils.hasText(request.getWecomWebhookUrl())) {
            throw new DomainException("WECOM_WEBHOOK_REQUIRED", "WeCom webhook URL is required when notification is enabled");
        }
        if (request.getTemplateId() != null && projectTemplateMapper.selectById(request.getTemplateId()) == null) {
            throw new DomainException("PROJECT_TEMPLATE_NOT_FOUND", "Project template not found");
        }
    }

    private void applyRequest(ProjectProfileEntity entity, ProjectUpsertRequest request, GitLabProjectPayload target) {
        entity.setProjectName(request.getProjectName().trim());
        entity.setSourcePlatform("gitlab");
        entity.setGitlabProjectUrl(target.getWebUrl());
        entity.setGitlabProjectId(target.getId());
        entity.setGitlabWebhookToken(normalizeText(request.getGitlabWebhookToken()));
        entity.setReviewBranches(branchPolicy.normalize(request.getReviewBranches()));
        entity.setExcludedReviewBranches(branchPolicy.normalize(request.getExcludedReviewBranches()));
        entity.setTemplateId(request.getTemplateId());
        entity.setLlmModelId(request.getLlmModelId());
        entity.setSupportedFileExtensions(normalizeText(request.getSupportedFileExtensions()));
        entity.setAiReviewEnabled(!Boolean.FALSE.equals(request.getAiReviewEnabled()));
        entity.setReviewContextEnabled(request.getReviewContextEnabled() == null ? Boolean.TRUE : request.getReviewContextEnabled());
        entity.setGitlabNoteEnabled(request.getGitlabNoteEnabled() == null ? Boolean.TRUE : request.getGitlabNoteEnabled());
        entity.setWecomNotifyEnabled(request.getWecomNotifyEnabled() == null ? Boolean.FALSE : request.getWecomNotifyEnabled());
        entity.setWecomWebhookUrl(normalizeText(request.getWecomWebhookUrl()));
        entity.setPromptContent(normalizeText(request.getPromptContent()));
        entity.setActive(request.getActive() == null ? Boolean.TRUE : request.getActive());
    }

    private GitLabProjectPayload resolveProject(String gitlabProjectUrl, String token) {
        GitLabProjectPayload payload = gitLabProjectResolver.resolveProject(gitlabProjectUrl, token);
        if (payload == null || payload.getId() == null || payload.getId() <= 0
            || !GitLabProjectResolver.origin(gitlabProjectUrl).equals(GitLabProjectResolver.origin(payload.getWebUrl()))) {
            throw new DomainException("GITLAB_ORIGIN_INVALID", "GitLab 返回的仓库地址或标识无效。");
        }
        return payload;
    }

    private Long requireOwner(ProjectUpsertRequest request) {
        if (request.getOwnerUserId() == null) {
            throw new DomainException("PROJECT_OWNER_REQUIRED", "Project owner is required");
        }
        return request.getOwnerUserId();
    }

    private List<Long> normalizeMemberUserIds(List<Long> requestMemberUserIds, Long ownerUserId, Long requiredMemberUserId) {
        Set<Long> uniqueUserIds = new LinkedHashSet<Long>();
        if (!CollectionUtils.isEmpty(requestMemberUserIds)) {
            for (Long userId : requestMemberUserIds) {
                if (userId != null) {
                    uniqueUserIds.add(userId);
                }
            }
        }
        if (requiredMemberUserId != null) {
            uniqueUserIds.add(requiredMemberUserId);
        }
        if (ownerUserId != null) {
            uniqueUserIds.add(ownerUserId);
        }
        if (uniqueUserIds.isEmpty()) {
            throw new DomainException("PROJECT_MEMBER_REQUIRED", "Project members are required");
        }
        return new ArrayList<Long>(uniqueUserIds);
    }

    private void validateProjectParticipants(Long ownerUserId, List<Long> memberUserIds) {
        if (ownerUserId == null) {
            throw new DomainException("PROJECT_OWNER_REQUIRED", "Project owner is required");
        }
        if (CollectionUtils.isEmpty(memberUserIds)) {
            throw new DomainException("PROJECT_MEMBER_REQUIRED", "Project members are required");
        }
        QueryWrapper<UserEntity> wrapper = new QueryWrapper<UserEntity>();
        wrapper.in("id", memberUserIds);
        List<UserEntity> users = userMapper.selectList(wrapper);
        if (users.size() != memberUserIds.size()) {
            throw new DomainException("PROJECT_MEMBER_NOT_FOUND", "Project members contain invalid user");
        }
        boolean ownerExists = false;
        for (UserEntity user : users) {
            if (!"ENABLE".equals(user.getStatus())) {
                throw new DomainException("PROJECT_MEMBER_DISABLED", "Project members must be enabled users");
            }
            if ("ADMIN".equalsIgnoreCase(user.getRole())) {
                throw new DomainException("PROJECT_MEMBER_ADMIN_UNSUPPORTED", "Admin users cannot be assigned as project members or owner");
            }
            if (ownerUserId.equals(user.getId())) {
                ownerExists = true;
            }
        }
        if (!ownerExists) {
            throw new DomainException("PROJECT_OWNER_NOT_MEMBER", "Project owner must be an assigned project member");
        }
    }

    private void syncProjectMembers(Long projectId, List<Long> memberUserIds) {
        QueryWrapper<UserProjectRelEntity> deleteWrapper = new QueryWrapper<UserProjectRelEntity>();
        deleteWrapper.eq("project_id", projectId);
        userProjectRelMapper.delete(deleteWrapper);

        Date now = new Date();
        for (Long userId : memberUserIds) {
            UserProjectRelEntity relation = new UserProjectRelEntity();
            relation.setUserId(userId);
            relation.setProjectId(projectId);
            relation.setCreatedAt(now);
            userProjectRelMapper.insert(relation);
        }
    }

    private void requireProjectManager(ProjectProfileEntity entity) {
        if (currentUserService.isAdmin()) {
            return;
        }
        if (entity.getOwnerUserId() != null && entity.getOwnerUserId().equals(currentUserService.requireCurrentUserId())) {
            return;
        }
        throw new DomainException("AUTH_FORBIDDEN", "Only admin or project owner can update project owner and members");
    }

    private String buildProjectKey() {
        return "project:" + UUID.randomUUID().toString().replace("-", "");
    }

    private boolean applyProjectScope(QueryWrapper<ProjectProfileEntity> wrapper) {
        if (currentUserService.isAdmin()) {
            return true;
        }
        List<Long> accessibleProjectIds = projectPermissionService.getAccessibleProjectIds();
        if (accessibleProjectIds.isEmpty()) {
            return false;
        }
        wrapper.in("id", accessibleProjectIds);
        return true;
    }

    private ProjectPageResponse emptyPage(long pageNo, long pageSize) {
        ProjectPageResponse response = new ProjectPageResponse();
        response.setPageNo(pageNo);
        response.setPageSize(pageSize);
        response.setTotal(0);
        response.setRecords(new ArrayList<ProjectDetailResponse>());
        return response;
    }

    private ProjectDetailResponse toResponse(ProjectProfileEntity entity) {
        ProjectDetailResponse response = new ProjectDetailResponse();
        response.setId(entity.getId());
        response.setProjectKey(entity.getProjectKey());
        response.setProjectName(entity.getProjectName());
        response.setSourcePlatform(entity.getSourcePlatform());
        response.setGitlabProjectId(entity.getGitlabProjectId());
        response.setGitlabProjectUrl(entity.getGitlabProjectUrl());
        response.setApiTokenConfigured(StringUtils.hasText(entity.getGitlabWebhookToken()));
        response.setReviewBranches(entity.getReviewBranches());
        response.setExcludedReviewBranches(entity.getExcludedReviewBranches());
        response.setOwnerUserId(entity.getOwnerUserId());
        response.setTemplateId(entity.getTemplateId());
        response.setTemplateName(resolveTemplateName(entity.getTemplateId()));
        response.setSupportedFileExtensions(entity.getSupportedFileExtensions());
        response.setLlmModelId(entity.getLlmModelId());
        response.setAiReviewEnabled(entity.getAiReviewEnabled());
        response.setReviewContextEnabled(entity.getReviewContextEnabled());
        response.setGitlabNoteEnabled(entity.getGitlabNoteEnabled());
        response.setWecomNotifyEnabled(entity.getWecomNotifyEnabled());
        response.setWecomWebhookConfigured(StringUtils.hasText(entity.getWecomWebhookUrl()));
        response.setPromptContent(entity.getPromptContent());
        response.setActive(entity.getActive());
        response.setCreatedAt(entity.getCreatedAt());
        response.setUpdatedAt(entity.getUpdatedAt());
        return response;
    }

    private String resolveTemplateName(Long templateId) {
        if (templateId == null) {
            return null;
        }
        ProjectTemplateEntity template = projectTemplateMapper.selectById(templateId);
        return template == null ? null : template.getTemplateName();
    }

    private String normalizeText(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }
}
