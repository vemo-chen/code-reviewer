package com.vemo.codereview.platform.gitlab.service;

import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabComparePayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitNoteRequest;
import com.vemo.codereview.platform.gitlab.model.GitLabNoteRequest;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.vemo.codereview.review.engine.ReviewChangeSource;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Slf4j
@Service
public class GitLabReviewTargetService implements ReviewChangeSource {

    private final GitLabApiClient gitLabApiClient;
    private final GitLabProjectResolver gitLabProjectResolver;
    private final AppProperties.ReviewContext limits;

    public GitLabReviewTargetService(GitLabApiClient gitLabApiClient, GitLabProjectResolver gitLabProjectResolver) {
        this(gitLabApiClient, gitLabProjectResolver, new AppProperties());
    }

    @Autowired
    public GitLabReviewTargetService(GitLabApiClient gitLabApiClient, GitLabProjectResolver gitLabProjectResolver,
                                     AppProperties properties) {
        this.gitLabApiClient = gitLabApiClient;
        this.gitLabProjectResolver = gitLabProjectResolver;
        this.limits = properties.getReviewContext();
    }

    public GitLabChangesPayload getMergeRequestChanges(Long projectId, String mergeRequestIid) {
        return getMergeRequestChanges(projectId, mergeRequestIid, null);
    }

    public GitLabChangesPayload getMergeRequestChanges(Long projectId, String mergeRequestIid, String token) {
        return getMergeRequestChanges(null, projectId, mergeRequestIid, token);
    }

    @Override
    public GitLabChangesPayload getMergeRequestChanges(String gitlabProjectUrl, Long projectId,
                                                       String mergeRequestIid, String token) {
        long startNs = System.nanoTime();
        GitLabChangesPayload payload = gitLabApiClient.getMergeRequestChanges(
            resolveBaseUrl(gitlabProjectUrl),
            projectId,
            mergeRequestIid,
            token
        );
        log.info("gitlab merge request changes fetched. projectId={}, mergeRequestIid={}, changes={}, elapsedMs={}",
            projectId,
            mergeRequestIid,
            payload == null || payload.getChanges() == null ? 0 : payload.getChanges().size(),
            elapsedMs(startNs));
        return payload;
    }

    public GitLabChangesPayload getCommitChanges(Long projectId, String commitSha, String title) {
        return getCommitChanges(projectId, commitSha, title, null);
    }

    public GitLabChangesPayload getCommitChanges(Long projectId, String commitSha, String title, String token) {
        return getCommitChanges(null, projectId, commitSha, title, token);
    }

    @Override
    public GitLabChangesPayload getCommitChanges(String gitlabProjectUrl, Long projectId,
                                                 String commitSha, String title, String token) {
        long startNs = System.nanoTime();
        List<GitLabChangesPayload.Change> changes = gitLabApiClient.getCommitDiff(
            resolveBaseUrl(gitlabProjectUrl),
            projectId,
            commitSha,
            token
        );
        GitLabChangesPayload response = new GitLabChangesPayload();
        response.setTitle(title);
        response.setSha(commitSha);
        response.setChanges(changes);
        log.info("gitlab commit diff fetched. projectId={}, commitSha={}, changes={}, elapsedMs={}",
            projectId, commitSha, changes == null ? 0 : changes.size(), elapsedMs(startNs));
        return response;
    }

    public String findFirstParentSha(String gitlabProjectUrl, Long projectId, String sha, String token) {
        if (!StringUtils.hasText(sha) || isZeroSha(sha)) {
            return null;
        }
        try {
            GitLabCommitPayload commit = gitLabApiClient.getCommit(resolveBaseUrl(gitlabProjectUrl), projectId, sha, token);
            if (commit == null || !sha.equals(commit.getId()) || commit.getParentIds() == null
                || commit.getParentIds().isEmpty()) {
                return null;
            }
            String parent = commit.getParentIds().get(0);
            return StringUtils.hasText(parent) && !isZeroSha(parent) && !sha.equals(parent) ? parent : null;
        } catch (DomainException ex) {
            log.warn("GitLab parent lookup unavailable. projectId={}, code={}", projectId, ex.getCode());
            return null;
        }
    }

    @Override
    public GitLabChangesPayload getPushChanges(String gitlabProjectUrl, Long projectId,
                                               String before, String after, String branch,
                                               GitLabWebhookPayload push, String token) {
        if (!StringUtils.hasText(before) || !StringUtils.hasText(after) || isZeroSha(after)) {
            throw new DomainException("PUSH_BASE_UNRESOLVED", "Push is missing a valid commit range");
        }
        String baseUrl = resolveBaseUrl(gitlabProjectUrl);
        if (isZeroSha(before)) {
            return getNewBranchPushChanges(baseUrl, projectId, after, branch, push, token);
        }
        GitLabComparePayload compare = gitLabApiClient.compare(
            baseUrl, projectId, before, after, token);
        return toChanges(branch, before, after, compare.getDiffs());
    }

    private GitLabChangesPayload getNewBranchPushChanges(String baseUrl, Long projectId, String after,
                                                         String branch, GitLabWebhookPayload push, String token) {
        List<GitLabWebhookPayload.Commit> webhookCommits = push == null || push.getCommits() == null
            ? Collections.<GitLabWebhookPayload.Commit>emptyList() : push.getCommits();
        int total = push != null && push.getTotalCommitsCount() != null
            ? push.getTotalCommitsCount() : webhookCommits.size();
        if (webhookCommits.isEmpty() || total < webhookCommits.size()
            || webhookCommits.stream().anyMatch(commit -> commit == null || !StringUtils.hasText(commit.getId()))
            || !after.equals(webhookCommits.get(webhookCommits.size() - 1).getId())) {
            throw new DomainException("PUSH_BASE_UNRESOLVED", "New branch push has inconsistent commit ancestry");
        }
        GitLabCommitPayload first;
        if (total == webhookCommits.size()) {
            String earliest = webhookCommits.get(0).getId();
            first = gitLabApiClient.getCommit(baseUrl, projectId, earliest, token);
            if (first == null || !earliest.equals(first.getId())) {
                throw new DomainException("PUSH_BASE_UNRESOLVED", "GitLab returned a different first commit");
            }
        } else {
            List<GitLabCommitPayload> reachable = gitLabApiClient.listReachableCommits(
                baseUrl, projectId, after, total, token);
            if (reachable.size() < total || !matchesWebhookTail(reachable, webhookCommits)) {
                throw new DomainException("PUSH_BASE_UNRESOLVED", "Unable to resolve complete new branch ancestry");
            }
            first = reachable.get(total - 1);
        }
        if (first == null || !StringUtils.hasText(first.getId()) || first.getParentIds() == null) {
            throw new DomainException("PUSH_BASE_UNRESOLVED", "GitLab did not report the first commit's parents");
        }
        if (first.getParentIds().isEmpty()) {
            return buildRootPushChanges(baseUrl, projectId, branch, first.getId(), after, token);
        }
        String resolvedBase = first.getParentIds().get(0);
        if (!StringUtils.hasText(resolvedBase) || isZeroSha(resolvedBase)) {
            throw new DomainException("PUSH_BASE_UNRESOLVED", "GitLab returned an invalid parent");
        }
        GitLabComparePayload compare = gitLabApiClient.compare(baseUrl, projectId, resolvedBase, after, token);
        return toChanges(branch, resolvedBase, after, compare.getDiffs());
    }

    private boolean matchesWebhookTail(List<GitLabCommitPayload> reachable,
                                       List<GitLabWebhookPayload.Commit> webhookCommits) {
        if (reachable.size() < webhookCommits.size()) {
            return false;
        }
        for (int index = 0; index < webhookCommits.size(); index++) {
            String expected = webhookCommits.get(webhookCommits.size() - 1 - index).getId();
            if (reachable.get(index) == null || !expected.equals(reachable.get(index).getId())) {
                return false;
            }
        }
        return true;
    }

    private GitLabChangesPayload buildRootPushChanges(String baseUrl, Long projectId, String branch,
                                                      String root, String after, String token) {
        List<GitLabChangesPayload.Change> additions = gitLabApiClient.getCommitDiff(baseUrl, projectId, root, token);
        if (root.equals(after)) {
            return toChanges(branch, null, after, additions);
        }
        // Per-commit hunks use different line numbers. Reconstruct only the paths changed since the root.
        Map<String, GitLabChangesPayload.Change> original = new LinkedHashMap<>();
        for (GitLabChangesPayload.Change addition : additions) {
            original.put(addition.getNewPath(), addition);
        }
        Map<String, GitLabChangesPayload.Change> files = new LinkedHashMap<>(original);
        List<GitLabChangesPayload.Change> delta = gitLabApiClient.compare(baseUrl, projectId, root, after, token).getDiffs();
        for (GitLabChangesPayload.Change change : delta) {
            if (Boolean.TRUE.equals(change.getDeletedFile()) || Boolean.TRUE.equals(change.getRenamedFile())) {
                files.remove(change.getOldPath());
            }
        }
        int fetched = 0;
        for (GitLabChangesPayload.Change change : delta) {
            if (Boolean.TRUE.equals(change.getDeletedFile())) {
                continue;
            }
            String path = change.getNewPath();
            if (change.hasSuppressedDiff() || Boolean.TRUE.equals(change.getGeneratedFile())
                || (!StringUtils.hasText(change.getDiff()) && !change.hasRenameOrModeChange())) {
                // The project filter decides whether a missing patch matters for this final path.
                files.put(path, change);
                continue;
            }
            GitLabChangesPayload.Change source = original.get(change.getOldPath() == null ? path : change.getOldPath());
            GitLabChangesPayload.Change addition = new GitLabChangesPayload.Change();
            String diff;
            if (Boolean.TRUE.equals(change.getNewFile())) {
                diff = change.getDiff();
            } else if (source != null && change.hasRenameOrModeChange() && !StringUtils.hasText(change.getDiff())) {
                diff = source.getDiff();
                addition.setCollapsed(source.getCollapsed());
                addition.setTooLarge(source.getTooLarge());
            } else {
                if (++fetched > limits.getMaxFiles()) {
                    throw new DomainException("GITLAB_DIFF_INCOMPLETE", "Root push exceeds the snapshot file limit");
                }
                diff = loadAddedFileDiff(baseUrl, projectId, path, after, token);
            }
            addition.setNewPath(path);
            addition.setOldPath(path);
            addition.setBMode(change.getBMode());
            addition.setNewFile(true);
            addition.setDiff(diff);
            files.put(path, addition);
        }
        return toChanges(branch, null, after, new ArrayList<>(files.values()));
    }

    private String loadAddedFileDiff(String baseUrl, Long projectId, String path, String after, String token) {
        String text;
        try {
            text = gitLabApiClient.getRepositoryFileRaw(baseUrl, projectId, path, after, token, limits.getMaxFileBytes());
        } catch (DomainException ex) {
            if (!"GITLAB_FILE_TOO_LARGE".equals(ex.getCode())) {
                throw ex;
            }
            throw new DomainException("GITLAB_DIFF_INCOMPLETE", "Root push exceeds the snapshot byte limit");
        }
        if (text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);
        boolean terminated = text.endsWith("\n");
        int count = terminated ? lines.length - 1 : lines.length;
        StringBuilder result = new StringBuilder("@@ -0,0 +1,").append(count).append(" @@\n");
        for (int i = 0; i < count; i++) {
            result.append('+').append(lines[i]).append('\n');
        }
        if (!terminated) {
            result.append("\\ No newline at end of file\n");
        }
        return result.toString();
    }

    private GitLabChangesPayload toChanges(String branch, String before, String after,
                                           List<GitLabChangesPayload.Change> diffs) {
        GitLabChangesPayload response = new GitLabChangesPayload();
        response.setTitle(branch + " " + before + ".." + after);
        response.setSha(after);
        GitLabChangesPayload.DiffRefs refs = new GitLabChangesPayload.DiffRefs();
        refs.setBaseSha(before);
        refs.setHeadSha(after);
        response.setDiffRefs(refs);
        response.setChanges(diffs);
        return response;
    }

    private boolean isZeroSha(String sha) {
        return StringUtils.hasText(sha) && sha.trim().matches("0+");
    }

    public List<GitLabCommitPayload> listBranchCommits(
        String gitlabProjectUrl,
        Long projectId,
        String branch,
        String since,
        String until,
        String token) {
        long startNs = System.nanoTime();
        List<GitLabCommitPayload> commits = gitLabApiClient.listRepositoryCommits(
            resolveBaseUrl(gitlabProjectUrl),
            projectId,
            branch,
            since,
            until,
            token
        );
        log.info("gitlab repository commits fetched. projectId={}, branch={}, commits={}, elapsedMs={}",
            projectId, branch, commits == null ? 0 : commits.size(), elapsedMs(startNs));
        return commits;
    }

    public List<String> listSourcePaths(String gitlabProjectUrl, Long projectId, String ref, String directory,
                                        int maxPages, String token) {
        return gitLabApiClient.listSourcePaths(resolveBaseUrl(gitlabProjectUrl), projectId, ref, directory, maxPages, token);
    }

    public String getRepositoryFileRaw(String gitlabProjectUrl, Long projectId,
                                       String filePath, String ref, String token) {
        long startNs = System.nanoTime();
        String content = gitLabApiClient.getRepositoryFileRaw(
            resolveBaseUrl(gitlabProjectUrl),
            projectId,
            filePath,
            ref,
            token,
            limits.getMaxFileBytes()
        );
        log.info("gitlab repository file raw fetched. projectId={}, filePath={}, ref={}, bytes={}, elapsedMs={}",
            projectId, filePath, ref, content == null ? 0 : content.getBytes(StandardCharsets.UTF_8).length,
            elapsedMs(startNs));
        return content;
    }

    public void publishMergeRequestNote(Long projectId, String mergeRequestIid, String body) {
        publishMergeRequestNote(projectId, mergeRequestIid, body, null);
    }

    public void publishMergeRequestNote(Long projectId, String mergeRequestIid, String body, String token) {
        publishMergeRequestNote(null, projectId, mergeRequestIid, body, token);
    }

    public void publishMergeRequestNote(String gitlabProjectUrl, Long projectId,
                                        String mergeRequestIid, String body, String token) {
        gitLabApiClient.createMergeRequestNote(
            resolveBaseUrl(gitlabProjectUrl),
            projectId,
            mergeRequestIid,
            new GitLabNoteRequest(body),
            token
        );
    }

    public void publishCommitNote(Long projectId, String commitSha, String body) {
        publishCommitNote(projectId, commitSha, body, null);
    }

    public void publishCommitNote(Long projectId, String commitSha, String body, String token) {
        publishCommitNote(null, projectId, commitSha, body, token);
    }

    public void publishCommitNote(String gitlabProjectUrl, Long projectId, String commitSha, String body, String token) {
        gitLabApiClient.createCommitNote(
            resolveBaseUrl(gitlabProjectUrl),
            projectId,
            commitSha,
            new GitLabCommitNoteRequest(body),
            token
        );
    }

    private String resolveBaseUrl(String gitlabProjectUrl) {
        if (!StringUtils.hasText(gitlabProjectUrl)) {
            return null;
        }
        return gitLabProjectResolver.extractGitLabBaseUrl(gitlabProjectUrl);
    }

    private long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }
}
