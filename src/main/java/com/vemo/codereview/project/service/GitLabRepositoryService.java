package com.vemo.codereview.project.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.dashboard.mapper.ProjectProfileMapper;
import com.vemo.codereview.user.entity.UserEntity;
import com.vemo.codereview.platform.gitlab.client.GitLabWebhookClient;
import com.vemo.codereview.platform.gitlab.model.GitLabProjectPayload;
import com.vemo.codereview.user.mapper.UserMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Slf4j
@Service
@RequiredArgsConstructor
public class GitLabRepositoryService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final GitLabProperties properties;
    private final GitLabWebhookClient webhooks;
    private final JdbcTemplate db;
    private final ProjectProfileMapper projects;
    private final ProjectBranchReviewPolicy policy;
    private final UserMapper users;
    private final PlatformTransactionManager manager;

    public <T> T write(Supplier<T> operation) {
        TransactionTemplate transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction.execute(status -> operation.get());
    }

    // Autocommit a credential-free row before the business transaction. Rolling back a contested
    // first INSERT can deadlock queued MySQL upserts. Never borrow a second connection here.
    public void prepare(String origin, Long id) {
        if (id == null || id <= 0) {
            throw new DomainException("PROJECT_GITLAB_ID_REQUIRED", "仓库标识缺失，请编辑项目并重新验证仓库。");
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Prepare repository before transaction");
        }
        if (db.queryForObject("SELECT COUNT(*) FROM gitlab_repository WHERE origin=? AND gitlab_project_id=?",
            Integer.class, origin, id) == 0) {
            db.update("INSERT INTO gitlab_repository (origin, gitlab_project_id) VALUES (?, ?) "
                + "ON DUPLICATE KEY UPDATE gitlab_project_id = gitlab_project_id", origin, id);
        }
    }

    public ProjectProfileEntity currentProject(Long id) {
        return projects.selectById(id);
    }

    public void prepareExisting(ProjectProfileEntity project) {
        if (project.getGitlabProjectId() != null) {
            prepare(origin(project), project.getGitlabProjectId());
        }
    }

    @Value
    private static class WebhookKeys {
        String current;
        String legacy;
    }

    private WebhookKeys readKeys(String origin, Long id, boolean lock) {
        if (lock && !TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Repository lock requires a transaction");
        }
        List<WebhookKeys> rows = db.query("SELECT webhook_hash, legacy_webhook_hash FROM gitlab_repository "
            + "WHERE origin=? AND gitlab_project_id=?" + (lock ? " FOR UPDATE" : ""),
            (rs, row) -> new WebhookKeys(rs.getString(1), rs.getString(2)), origin, id);
        if (lock && rows.isEmpty()) {
            throw new IllegalStateException("Missing repository lock row");
        }
        return rows.isEmpty() ? new WebhookKeys(null, null) : rows.get(0);
    }

    public void releaseIfUnused(ProjectProfileEntity old) {
        if (old.getGitlabProjectId() == null) return;
        String origin = origin(old);
        if (matching(old.getGitlabProjectId(), origin).isEmpty()) {
            db.update("UPDATE gitlab_repository SET webhook_hash=NULL, legacy_webhook_hash=NULL "
                + "WHERE origin=? AND gitlab_project_id=?", origin, old.getGitlabProjectId());
        }
    }

    public void detachProject(Long projectId) {
        requireNoHistory(projectId);
        db.update("DELETE FROM sys_user_project_rel WHERE project_id=?", projectId);
        db.update("DELETE FROM llm_model_project_rel WHERE project_id=?", projectId);
    }

    public ProjectProfileEntity lockCurrentProject(ProjectProfileEntity snapshot, GitLabProjectPayload target) {
        lockExisting(snapshot, target);
        ProjectProfileEntity current = projects.selectOne(new QueryWrapper<ProjectProfileEntity>()
            .eq("id", snapshot.getId()).last("FOR UPDATE"));
        if (!snapshot.equals(current)) {
            throw new DomainException("PROJECT_CHANGED", "项目已变更，请刷新后重试。");
        }
        return current;
    }

    public void lockExisting(ProjectProfileEntity project, GitLabProjectPayload target) {
        if (project.getGitlabProjectId() == null) return;
        String origin = origin(project);
        // Always acquire the smaller repository key first, including opposite concurrent moves.
        if (target != null) {
            String destination = GitLabProjectResolver.origin(target.getWebUrl());
            int order = destination.compareTo(origin);
            if (order < 0 || (order == 0 && target.getId() < project.getGitlabProjectId())) {
                readKeys(destination, target.getId(), true);
            }
        }
        WebhookKeys keys = readKeys(origin, project.getGitlabProjectId(), true);
        if (keys.current == null && keys.legacy == null) {
            // Pin a pre-migration single project's original token before an edit can replace it.
            preserveLegacyKey(origin, project.getGitlabProjectId(), matching(project.getGitlabProjectId(), origin));
        }
    }

    private boolean preserveLegacyKey(String origin, Long id, List<ProjectProfileEntity> existing) {
        if (existing.size() != 1) return false;
        String legacy = digest(existing.get(0).getGitlabWebhookToken());
        if (legacy == null) return false;
        return db.update("UPDATE gitlab_repository SET legacy_webhook_hash=? WHERE origin=? AND gitlab_project_id=? "
            + "AND webhook_hash IS NULL AND legacy_webhook_hash IS NULL", legacy, origin, id) == 1;
    }

    /** Returns true only for the first project, while holding the repository lock. */
    public boolean validate(ProjectProfileEntity project) {
        String origin = origin(project);
        Long id = project.getGitlabProjectId();
        properties.requireTrustedOrigin(origin);
        WebhookKeys keys = readKeys(origin, id, true);
        List<ProjectProfileEntity> siblings = matching(id, origin);
        boolean existing = siblings.removeIf(p -> p.getId().equals(project.getId()));
        List<String> errors = new ArrayList<>();
        for (ProjectProfileEntity sibling : siblings) {
            String scope = policy.conflictingScope(project, sibling);
            if (scope != null) {
                errors.add(conflict(sibling, scope));
            }
        }
        if (!errors.isEmpty()) {
            throw new DomainException("PROJECT_BRANCH_CONFLICT", String.join("\n", errors));
        }

        if (keys.current != null && keys.current.equals(digest(project.getGitlabWebhookToken()))) {
            throw new DomainException("WEBHOOK_SECRET_REUSED", "请使用独立的 GitLab Access Token。");
        }
        if (existing) return false;
        if (siblings.isEmpty()) return true;
        if (keys.current == null && keys.legacy == null && !preserveLegacyKey(origin, id, siblings)) {
            throw new DomainException("GITLAB_WEBHOOK_KEY_MISSING", "已有项目缺少可复用的仓库回调配置，请联系管理员核查。");
        }
        return false;
    }

    void configureFirstWebhook(ProjectProfileEntity project) {
        String origin = origin(project);
        Long id = project.getGitlabProjectId();
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        db.update("UPDATE gitlab_repository SET webhook_hash=?, legacy_webhook_hash=NULL "
            + "WHERE origin=? AND gitlab_project_id=?", digest(secret), origin, id);
        webhooks.configure(origin, id, project.getGitlabWebhookToken(), secret);
    }

    public void requireNoHistory(Long projectId) {
        if (db.queryForObject("SELECT COUNT(*) FROM llm_model_config WHERE maintainer_project_id=?", Long.class, projectId) > 0) {
            throw new DomainException("PROJECT_MAINTAINS_MODEL", "请先移交项目维护的模型。");
        }
        if (Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM daily_report_record WHERE project_id=?)"
            + " OR EXISTS (SELECT 1 FROM code_review_event WHERE project_id=?)"
            + " OR EXISTS (SELECT 1 FROM code_review_batch WHERE project_id=?)"
            + " OR EXISTS (SELECT 1 FROM code_review_task WHERE project_id=?)",
            Boolean.class, projectId, projectId, projectId, projectId))) {
            throw new DomainException("PROJECT_REPOSITORY_CHANGED", "已有审查记录，请停用原项目，换仓请新建项目。");
        }
    }

    public List<ProjectProfileEntity> authenticate(Long id, String webUrl, String token) {
        if (id == null || !StringUtils.hasText(token)) {
            throw invalidToken();
        }
        boolean legacyPayload = !StringUtils.hasText(webUrl);
        String origin;
        List<ProjectProfileEntity> candidates;
        if (legacyPayload) {
            candidates = matching(id, null);
            if (candidates.size() != 1) throw invalidToken();
            origin = origin(candidates.get(0));
            properties.requireTrustedOrigin(origin);
        } else {
            origin = GitLabProjectResolver.origin(webUrl);
            properties.requireTrustedOrigin(origin);
            candidates = matching(id, origin);
        }
        return verify(candidates, readKeys(origin, id, false), token, legacyPayload);
    }

    public List<ProjectProfileEntity> authenticateLocked(String origin, Long id, String token, boolean legacyPayload) {
        WebhookKeys keys = readKeys(origin, id, true);
        // A payload without web_url must still resolve to the same globally unique repository under lock.
        List<ProjectProfileEntity> candidates = matching(id, legacyPayload ? null : origin);
        if (legacyPayload && (candidates.size() != 1 || !origin.equals(origin(candidates.get(0))))) {
            throw invalidToken();
        }
        return verify(candidates, keys, token, legacyPayload);
    }

    private List<ProjectProfileEntity> verify(List<ProjectProfileEntity> candidates, WebhookKeys keys,
                                               String token, boolean legacyPayload) {
        String supplied = digest(token);
        if (candidates.isEmpty() || supplied == null || (legacyPayload && keys.current != null)) {
            throw invalidToken();
        }
        // Both stored digests belong to the repository. Never infer a shared key from a member's API token.
        String expected = keys.current != null ? keys.current : keys.legacy;
        if (expected == null && candidates.size() == 1) {
            expected = digest(candidates.get(0).getGitlabWebhookToken());
        }
        if (expected == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
            supplied.getBytes(StandardCharsets.UTF_8))) {
            throw invalidToken();
        }
        return candidates;
    }

    private List<ProjectProfileEntity> matching(Long id, String origin) {
        List<ProjectProfileEntity> rows = projects.selectList(new QueryWrapper<ProjectProfileEntity>()
            .eq("source_platform", "gitlab").eq("gitlab_project_id", id).orderByAsc("id"));
        if (origin != null) {
            rows.removeIf(row -> {
                try {
                    return !origin.equals(origin(row));
                } catch (DomainException invalid) {
                    log.warn("Skipping invalid GitLab origin. projectId={}", row.getId());
                    return true;
                }
            });
        }
        return rows;
    }

    private String conflict(ProjectProfileEntity sibling, String scope) {
        UserEntity owner = sibling.getOwnerUserId() == null ? null : users.selectById(sibling.getOwnerUserId());
        String contact = owner != null && StringUtils.hasText(owner.getDisplayName()) && "ENABLE".equals(owner.getStatus())
            ? "（Owner：" + owner.getDisplayName() + "）占用，请联系项目负责人处理。"
            : "占用，负责人不可用，请联系管理员处理。";
        return scope + " 已被项目「" + sibling.getProjectName() + "」" + contact;
    }

    private static DomainException invalidToken() {
        return new DomainException("INVALID_TOKEN", "Invalid GitLab webhook token");
    }

    public static String origin(ProjectProfileEntity project) {
        return GitLabProjectResolver.origin(project.getGitlabProjectUrl());
    }

    private static String digest(String token) {
        if (token == null) return null;
        String normalized = token.replaceAll("(?U)^\\s+|\\s+$", "");
        if (!StringUtils.hasText(normalized)) return null;
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte value : bytes) {
                hex.append(String.format("%02x", value));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
