package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ChangeReviewFilter {

    private static final String[] SKIP_PATH_KEYWORDS = {
        "/generated/",
        "/gen/",
        "/target/",
        "/build/",
        "/dist/",
        "/node_modules/"
    };

    private static final String[] SKIP_FILE_SUFFIXES = {
        ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".svg", ".ico",
        ".jar", ".class", ".zip", ".gz", ".tar",
        ".min.js", ".min.css"
    };

    private static final String[] SKIP_FILE_NAMES = {
        "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "Cargo.lock"
    };

    public List<GitLabChangesPayload.Change> filterReviewableChanges(
        List<GitLabChangesPayload.Change> changes,
        String supportedFileExtensions) {
        if (changes == null || changes.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> allowedExtensions = parseSupportedExtensions(supportedFileExtensions);
        List<GitLabChangesPayload.Change> result = new ArrayList<GitLabChangesPayload.Change>();
        for (GitLabChangesPayload.Change change : changes) {
            if (change == null) {
                throw new DomainException("GITLAB_DIFF_INCOMPLETE", "Missing GitLab diff entry");
            }
            String path = StringUtils.hasText(change.getNewPath()) ? change.getNewPath() : change.getOldPath();
            if (!StringUtils.hasText(path)) {
                throw new DomainException("GITLAB_DIFF_INCOMPLETE", "Missing GitLab diff path");
            }
            if (Boolean.TRUE.equals(change.getGeneratedFile()) || shouldSkipByPath(path)
                || !matchesConfiguredExtensions(path, allowedExtensions)) {
                continue;
            }
            if (change.hasSuppressedDiff()) {
                throw new DomainException("GITLAB_DIFF_INCOMPLETE", "GitLab excluded a collapsed or oversized diff");
            }
            if (!StringUtils.hasText(change.getDiff())) {
                boolean emptyFile = "".equals(change.getDiff())
                    && (Boolean.TRUE.equals(change.getNewFile()) || Boolean.TRUE.equals(change.getDeletedFile()));
                if (change.hasRenameOrModeChange() || emptyFile) {
                    continue;
                }
                throw new DomainException("GITLAB_DIFF_INCOMPLETE", "GitLab file has no reviewable patch");
            }
            result.add(change);
        }
        return result;
    }

    public boolean permitsSourcePath(String path, String supportedFileExtensions) {
        return StringUtils.hasText(path) && !shouldSkipByPath(path)
            && matchesConfiguredExtensions(path, parseSupportedExtensions(supportedFileExtensions));
    }

    private boolean shouldSkipByPath(String path) {
        String normalizedPath = "/" + path.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String keyword : SKIP_PATH_KEYWORDS) {
            if (normalizedPath.contains(keyword)) {
                return true;
            }
        }
        for (String fileName : SKIP_FILE_NAMES) {
            if (normalizedPath.endsWith("/" + fileName.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        for (String suffix : SKIP_FILE_SUFFIXES) {
            if (normalizedPath.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesConfiguredExtensions(String path, Set<String> allowedExtensions) {
        if (allowedExtensions.isEmpty()) {
            return true;
        }
        String normalizedPath = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String extension : allowedExtensions) {
            if (normalizedPath.endsWith(extension)) {
                return true;
            }
        }
        return false;
    }

    private Set<String> parseSupportedExtensions(String supportedFileExtensions) {
        if (!StringUtils.hasText(supportedFileExtensions)) {
            return Collections.emptySet();
        }
        String[] items = supportedFileExtensions.split("[,;\\s]+");
        Set<String> result = new LinkedHashSet<String>();
        for (String item : items) {
            if (!StringUtils.hasText(item)) {
                continue;
            }
            String normalized = item.trim().toLowerCase(Locale.ROOT);
            if (!normalized.startsWith(".")) {
                normalized = "." + normalized;
            }
            result.add(normalized);
        }
        return result;
    }
}
