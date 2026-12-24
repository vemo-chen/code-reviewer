package com.vemo.codereview.project.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.model.ReviewTaskLifecycle;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ProjectBranchReviewPolicy {

    private static final Pattern UNSUPPORTED_NAME = Pattern.compile("(?U)[,，;；\\s?*\\[]");

    public String normalize(String raw) {
        Set<String> values = parseBranches(raw);
        for (String value : values) {
            if (UNSUPPORTED_NAME.matcher(value).find()) {
                throw new DomainException("INVALID_BRANCH", "请填写精确的分支名称，不支持通配符或分隔符。");
            }
        }
        return values.isEmpty() ? null : String.join(",", values);
    }

    public String conflictingScope(ProjectProfileEntity candidate, ProjectProfileEntity other) {
        Set<String> branches = parseBranches(candidate.getReviewBranches());
        if (branches.isEmpty()) {
            branches = parseBranches(other.getReviewBranches());
            if (branches.isEmpty()) {
                return "全部分支范围与现有项目重叠，部分分支";
            }
        } else {
            Set<String> otherBranches = parseBranches(other.getReviewBranches());
            if (!otherBranches.isEmpty()) {
                branches.retainAll(otherBranches);
            }
        }
        branches.removeAll(parseBranches(candidate.getExcludedReviewBranches()));
        branches.removeAll(parseBranches(other.getExcludedReviewBranches()));
        return branches.isEmpty() ? null : "分支 " + String.join("、", branches);
    }

    public boolean ownsEvent(ProjectProfileEntity project, CodeReviewEventEntity event) {
        return project != null && event != null && Boolean.TRUE.equals(project.getActive())
            && (Boolean.TRUE.equals(project.getAiReviewEnabled()) || "manual_commit_review".equals(event.getEventType()))
            && !"SUPERSEDED".equals(event.getMrState())
            && project.getId().equals(event.getProjectId())
            && isAllowed(project, event.getSubmitBranch());
    }

    public boolean canManualRetry(ProjectProfileEntity project, CodeReviewEventEntity event, CodeReviewTaskEntity task) {
        if (!ownsEvent(project, event) || !project.getId().equals(task.getProjectId())) {
            return false;
        }
        return ReviewTaskLifecycle.SUCCESS.name().equals(task.getStatus())
            || ReviewTaskLifecycle.FAILED.name().equals(task.getStatus())
            || (ReviewTaskLifecycle.CANCELED.name().equals(task.getStatus())
                && "MR_REVIEW".equals(task.getTaskType()) && StringUtils.hasText(event.getMrHeadSha()));
    }

    public boolean isAllowed(ProjectProfileEntity project, String branch) {
        if (project == null || !StringUtils.hasText(branch)) {
            return false;
        }
        return allowed(branch.trim(), parseBranches(project.getReviewBranches()),
            parseBranches(project.getExcludedReviewBranches()));
    }

    private boolean allowed(String branch, Set<String> included, Set<String> excluded) {
        return !excluded.contains(branch) && (included.isEmpty() || included.contains(branch));
    }

    public List<String> resolveBranches(ProjectProfileEntity project, List<String> requestedBranches,
                                        List<String> availableBranches) {
        Set<String> included = parseBranches(project == null ? null : project.getReviewBranches());
        Set<String> excluded = parseBranches(project == null ? null : project.getExcludedReviewBranches());
        if (requestedBranches != null && !requestedBranches.isEmpty()) {
            Set<String> requested = new LinkedHashSet<String>();
            for (String branch : requestedBranches) {
                if (project == null || !StringUtils.hasText(branch) || UNSUPPORTED_NAME.matcher(branch).find()
                    || !allowed(branch, included, excluded)) {
                    throw new DomainException("CUSTOM_REVIEW_BRANCH_SCOPE_INVALID",
                        "Custom review branch scope is invalid");
                }
                requested.add(branch);
            }
            return new ArrayList<String>(requested);
        }

        Set<String> candidates = included.isEmpty() ? normalizeBranches(availableBranches) : included;
        List<String> result = new ArrayList<String>();
        for (String branch : candidates) {
            if (project != null && !UNSUPPORTED_NAME.matcher(branch).find() && allowed(branch, included, excluded)) {
                result.add(branch);
            }
        }
        return result;
    }

    public LinkedHashSet<String> parseBranches(String rawBranches) {
        LinkedHashSet<String> branches = new LinkedHashSet<String>();
        if (!StringUtils.hasText(rawBranches)) {
            return branches;
        }
        String[] tokens = rawBranches.split("[,，;；\\s]+");
        for (String token : tokens) {
            if (StringUtils.hasText(token)) {
                branches.add(token.trim());
            }
        }
        return branches;
    }

    private LinkedHashSet<String> normalizeBranches(List<String> rawBranches) {
        LinkedHashSet<String> branches = new LinkedHashSet<String>();
        if (rawBranches == null) {
            return branches;
        }
        for (String branch : rawBranches) {
            if (StringUtils.hasText(branch)) {
                branches.add(branch.trim());
            }
        }
        return branches;
    }
}
