package com.vemo.codereview.review.engine.v1.io;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabComparePayload;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.vemo.codereview.review.engine.ReviewChangeSource;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** Preserve V1 diff boundaries, including GitLab's default commit page and per-commit root patches. */
@Service
@RequiredArgsConstructor
public class V1GitLabReviewTargetService implements ReviewChangeSource {

    private final GitLabApiClient gitLabApiClient;
    private final GitLabProjectResolver gitLabProjectResolver;

    @Override
    public GitLabChangesPayload getMergeRequestChanges(String gitlabProjectUrl, Long projectId,
                                                       String mergeRequestIid, String token) {
        GitLabChangesPayload payload = gitLabApiClient.fetchMergeRequestChanges(
            resolveBaseUrl(gitlabProjectUrl), projectId, mergeRequestIid, token);
        // The original V1 payload initialized a missing file list to empty.
        if (payload != null && payload.getChanges() == null) {
            payload.setChanges(Collections.emptyList());
        }
        return payload;
    }

    @Override
    public GitLabChangesPayload getCommitChanges(String gitlabProjectUrl, Long projectId,
                                                 String commitSha, String title, String token) {
        GitLabChangesPayload response = new GitLabChangesPayload();
        response.setTitle(title);
        response.setChanges(gitLabApiClient.getCommitDiffFirstPage(
            resolveBaseUrl(gitlabProjectUrl), projectId, commitSha, token));
        return response;
    }

    public String getRepositoryFileRaw(String gitlabProjectUrl, Long projectId,
                                       String filePath, String ref, String token) {
        return gitLabApiClient.getRepositoryFileRaw(resolveBaseUrl(gitlabProjectUrl), projectId, filePath, ref, token);
    }

    @Override
    public GitLabChangesPayload getPushChanges(String gitlabProjectUrl, Long projectId,
                                               String before, String after, String branch,
                                               GitLabWebhookPayload push, String token) {
        String baseUrl = resolveBaseUrl(gitlabProjectUrl);
        if (isZeroSha(before)) {
            return getNewBranchPushChanges(baseUrl, projectId, after, branch, push, token);
        }
        return compare(baseUrl, projectId, branch, before, after, token);
    }

    private GitLabChangesPayload getNewBranchPushChanges(String baseUrl, Long projectId, String after,
                                                         String branch, GitLabWebhookPayload push, String token) {
        List<GitLabWebhookPayload.Commit> webhookCommits = push == null || push.getCommits() == null
            ? Collections.<GitLabWebhookPayload.Commit>emptyList() : push.getCommits();
        int total = push != null && push.getTotalCommitsCount() != null
            ? push.getTotalCommitsCount() : webhookCommits.size();
        if (webhookCommits.isEmpty() || total <= 0) {
            throw new DomainException("PUSH_BASE_UNRESOLVED", "New branch push has no commit ancestry");
        }
        if (total == webhookCommits.size()) {
            String earliest = webhookCommits.get(0).getId();
            GitLabCommitPayload commit = gitLabApiClient.getCommit(baseUrl, projectId, earliest, token);
            if (commit != null && commit.getParentIds() != null && !commit.getParentIds().isEmpty()) {
                return compare(baseUrl, projectId, branch, commit.getParentIds().get(0), after, token);
            }
            return buildRootPushChanges(baseUrl, projectId, branch, after, webhookCommits, token);
        }
        List<GitLabCommitPayload> reachable = gitLabApiClient.listReachableCommits(
            baseUrl, projectId, after, total + 1, token);
        if (reachable.size() < total + 1 || !matchesWebhookTail(reachable, webhookCommits)) {
            throw new DomainException("PUSH_BASE_UNRESOLVED", "Unable to resolve complete new branch ancestry");
        }
        String resolvedBase = reachable.get(total).getId();
        return compare(baseUrl, projectId, branch, resolvedBase, after, token);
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

    private GitLabChangesPayload buildRootPushChanges(String baseUrl, Long projectId, String branch, String after,
                                                      List<GitLabWebhookPayload.Commit> commits, String token) {
        Map<String, GitLabChangesPayload.Change> combined =
            new LinkedHashMap<String, GitLabChangesPayload.Change>();
        for (GitLabWebhookPayload.Commit commit : commits) {
            List<GitLabChangesPayload.Change> fragments = gitLabApiClient.getCommitDiffFirstPage(
                baseUrl, projectId, commit.getId(), token);
            for (GitLabChangesPayload.Change fragment : fragments) {
                String path = StringUtils.hasText(fragment.getNewPath()) ? fragment.getNewPath() : fragment.getOldPath();
                GitLabChangesPayload.Change target = combined.get(path);
                if (target == null) {
                    target = new GitLabChangesPayload.Change();
                    target.setOldPath(fragment.getOldPath());
                    target.setNewPath(fragment.getNewPath());
                    target.setNewFile(fragment.getNewFile());
                    target.setDeletedFile(fragment.getDeletedFile());
                    target.setRenamedFile(fragment.getRenamedFile());
                    target.setDiff("");
                    combined.put(path, target);
                }
                target.setDiff(target.getDiff() + "# commit " + commit.getId() + "\n"
                    + (fragment.getDiff() == null ? "" : fragment.getDiff()) + "\n");
            }
        }
        return toChanges(branch, null, after, new ArrayList<GitLabChangesPayload.Change>(combined.values()));
    }

    private GitLabChangesPayload toChanges(String branch, String before, String after,
                                           List<GitLabChangesPayload.Change> diffs) {
        GitLabChangesPayload response = new GitLabChangesPayload();
        response.setTitle(branch + " " + before + ".." + after);
        response.setChanges(diffs);
        return response;
    }

    private boolean isZeroSha(String sha) {
        return StringUtils.hasText(sha) && sha.trim().matches("0+");
    }

    private GitLabChangesPayload compare(String baseUrl, Long projectId, String branch,
                                         String before, String after, String token) {
        GitLabComparePayload payload = gitLabApiClient.fetchCompare(baseUrl, projectId, before, after, token);
        if (payload == null || Boolean.TRUE.equals(payload.getCompareTimeout()) || payload.getDiffs() == null) {
            throw new DomainException("GITLAB_COMPARE_INCOMPLETE", "GitLab compare response is incomplete");
        }
        if (!Boolean.TRUE.equals(payload.getCompareSameRef()) && payload.getDiffs().isEmpty()) {
            throw new DomainException("GITLAB_COMPARE_INCOMPLETE", "GitLab compare returned an unexpected empty diff");
        }
        for (GitLabChangesPayload.Change diff : payload.getDiffs()) {
            if (diff == null || diff.hasSuppressedDiff()) {
                throw new DomainException("GITLAB_COMPARE_INCOMPLETE", "GitLab compare contains an incomplete diff");
            }
        }
        return toChanges(branch, before, after, payload.getDiffs());
    }

    private String resolveBaseUrl(String gitlabProjectUrl) {
        if (!StringUtils.hasText(gitlabProjectUrl)) {
            return null;
        }
        return gitLabProjectResolver.extractGitLabBaseUrl(gitlabProjectUrl);
    }
}
