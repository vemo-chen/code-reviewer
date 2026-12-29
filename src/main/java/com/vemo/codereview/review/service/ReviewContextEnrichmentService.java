package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewContextRisk;
import com.vemo.codereview.review.model.ReviewContextStats;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewFileContext;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

@Service
public class ReviewContextEnrichmentService {

    private static final Pattern COMMIT_SHA = Pattern.compile("(?i)(?!0+$)(?:[0-9a-f]{40}|[0-9a-f]{64})");

    private final ChangeReviewFilter changeReviewFilter;
    private final GitLabReviewTargetService gitLabReviewTargetService;
    private final ReviewRefResolver reviewRefResolver;
    private final DiffHunkParser diffHunkParser;
    private final ReviewContextRiskAnalyzer riskAnalyzer;
    private final ReviewContextBudgetService budgetService;
    private final FallbackLineWindowExpansionStrategy fallbackStrategy;
    private final List<ContextExpansionStrategy> strategies;

    public ReviewContextEnrichmentService(
        ChangeReviewFilter changeReviewFilter,
        GitLabReviewTargetService gitLabReviewTargetService,
        ReviewRefResolver reviewRefResolver,
        DiffHunkParser diffHunkParser,
        ReviewContextRiskAnalyzer riskAnalyzer,
        ReviewContextBudgetService budgetService,
        FallbackLineWindowExpansionStrategy fallbackStrategy,
        List<ContextExpansionStrategy> strategies) {
        this.changeReviewFilter = changeReviewFilter;
        this.gitLabReviewTargetService = gitLabReviewTargetService;
        this.reviewRefResolver = reviewRefResolver;
        this.diffHunkParser = diffHunkParser;
        this.riskAnalyzer = riskAnalyzer;
        this.budgetService = budgetService;
        this.fallbackStrategy = fallbackStrategy;
        this.strategies = strategies;
    }

    public void enrich(
        ReviewExecutionContext context,
        ProjectProfileEntity projectConfig,
        Long gitLabProjectId,
        String gitLabProjectUrl,
        String gitLabApiToken) {
        if (context == null || projectConfig == null || Boolean.FALSE.equals(projectConfig.getReviewContextEnabled())) {
            return;
        }
        reviewRefResolver.resolve(context);
        String base = verifiedBase(context);
        if (!StringUtils.hasText(context.getSourceRef()) && base == null) {
            return;
        }

        List<GitLabChangesPayload.Change> changes = context.getMergeRequestChanges() == null
            || context.getMergeRequestChanges().getChanges() == null
            ? Collections.<GitLabChangesPayload.Change>emptyList()
            : context.getMergeRequestChanges().getChanges();
        List<GitLabChangesPayload.Change> reviewableChanges = changeReviewFilter.filterReviewableChanges(
            changes,
            context.getSupportedFileExtensions()
        );

        boolean needParent = "commit".equals(context.getTargetType())
            && !StringUtils.hasText(context.getTargetRef()) && isCommitSha(context.getSourceRef());
        List<ReviewFileContext> fileContexts = new ArrayList<ReviewFileContext>();
        for (GitLabChangesPayload.Change change : reviewableChanges) {
            List<DiffHunkParser.Hunk> hunks = diffHunkParser.parseHunks(change.getDiff());
            ReviewFileContext file = enrichFile(change, context.getSourceRef(), hunks, false,
                gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
            file.setOldContentStatus("SKIPPED");
            fileContexts.add(file);
            if (base == null && !needParent) {
                continue;
            }
            List<DiffHunkParser.Hunk> deletions = hunks.stream()
                .filter(DiffHunkParser.Hunk::isComplete)
                .filter(hunk -> hunk.getLines().stream().noneMatch(line -> line.getKind() == DiffHunkParser.Kind.ADDED))
                .collect(Collectors.toList());
            if (deletions.isEmpty()) {
                continue;
            }
            GitLabChangesPayload.Change original = oldSide(change, context.getSupportedFileExtensions());
            if (original == null) {
                continue;
            }
            if (needParent) {
                needParent = false;
                base = firstParent(gitLabProjectUrl, gitLabProjectId, context.getSourceRef(), gitLabApiToken);
                context.setTargetRef(base);
            }
            if (base != null) {
                ReviewFileContext old = enrichFile(original, base, deletions, true,
                    gitLabProjectId, gitLabProjectUrl, gitLabApiToken);
                file.setOldPath(old.getFilePath());
                file.setOldRef(old.getRef());
                file.setOldContentStatus(old.getContentStatus());
                file.setOldSnippets(old.getSnippets());
            }
        }
        context.setFileContexts(fileContexts);
        context.setContextStats(stats(changes.size(), fileContexts));
    }

    private String verifiedBase(ReviewExecutionContext context) {
        String ref = context.getTargetRef();
        if (!isCommitSha(ref)) {
            return null;
        }
        if ("merge_request".equals(context.getTargetType())) {
            // A branch name, even a hexadecimal one, does not identify the old side of this MR.
            GitLabChangesPayload changes = context.getMergeRequestChanges();
            GitLabChangesPayload.DiffRefs refs = changes == null ? null : changes.getDiffRefs();
            return refs != null && ref.equals(refs.getBaseSha()) ? ref : null;
        }
        return "commit".equals(context.getTargetType()) || "push".equals(context.getTargetType()) ? ref : null;
    }

    private boolean isCommitSha(String ref) {
        return ref != null && COMMIT_SHA.matcher(ref).matches();
    }

    private String firstParent(String url, Long projectId, String head, String token) {
        try {
            String parent = gitLabReviewTargetService.findFirstParentSha(url, projectId, head, token);
            return isCommitSha(parent) ? parent : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private GitLabChangesPayload.Change oldSide(GitLabChangesPayload.Change change, String extensions) {
        if (!StringUtils.hasText(change.getOldPath()) || Boolean.TRUE.equals(change.getNewFile())) {
            return null;
        }
        // Reapply path policy and select the language of the original file, including across renames.
        GitLabChangesPayload.Change original = new GitLabChangesPayload.Change();
        original.setOldPath(change.getOldPath());
        original.setNewPath(change.getOldPath());
        original.setDiff(change.getDiff());
        return changeReviewFilter.filterReviewableChanges(Collections.singletonList(original), extensions).isEmpty()
            ? null : original;
    }

    private ReviewFileContext enrichFile(
        GitLabChangesPayload.Change change,
        String ref,
        List<DiffHunkParser.Hunk> hunks,
        boolean oldSide,
        Long gitLabProjectId,
        String gitLabProjectUrl,
        String gitLabApiToken) {
        ReviewFileContext fileContext = new ReviewFileContext();
        String filePath = change.getNewPath() != null ? change.getNewPath() : change.getOldPath();
        fileContext.setFilePath(filePath);
        fileContext.setRef(ref);
        fileContext.setChangeType(resolveChangeType(change));
        fileContext.setLanguage(resolveLanguage(filePath));

        if (Boolean.TRUE.equals(change.getDeletedFile())) {
            fileContext.setContentStatus("SKIPPED");
            fileContext.setSkipReason("deleted file");
            return fileContext;
        }
        if (!StringUtils.hasText(ref) || hunks.isEmpty() || hunks.stream().anyMatch(hunk -> !hunk.isComplete())) {
            fileContext.setContentStatus("SKIPPED");
            return fileContext;
        }

        ReviewContextRisk risk = riskAnalyzer.analyze(filePath, change.getDiff());
        fileContext.setRiskHints(risk.getHints());
        try {
            String content = gitLabReviewTargetService.getRepositoryFileRaw(gitLabProjectUrl, gitLabProjectId, filePath, ref, gitLabApiToken);
            int maxBytes = budgetService.maxFileBytes();
            if (content != null && (content.length() > maxBytes || content.getBytes(StandardCharsets.UTF_8).length > maxBytes)) {
                return tooLarge(fileContext);
            }
            NavigableSet<Integer> anchors = contextLines(hunks, oldSide);
            List<ReviewCodeSnippet> snippets = new ArrayList<ReviewCodeSnippet>(
                expand(change, content, new ArrayList<Integer>(anchors), risk));
            // A semantic strategy may cover a method but miss imports or a separate deletion.
            for (ReviewCodeSnippet snippet : snippets) {
                anchors.subSet(snippet.getStartLine(), true, snippet.getEndLine(), true).clear();
            }
            if (!anchors.isEmpty()) {
                ReviewContextRisk window = risk;
                if ("java".equals(fileContext.getLanguage()) && !snippets.isEmpty()) {
                    // The declarations are already present. Imports and gaps only need their neighbors.
                    window = new ReviewContextRisk();
                    window.setContextLines(Math.min(12, risk.getContextLines()));
                }
                snippets.addAll(fallbackStrategy.expand(change, content, new ArrayList<Integer>(anchors), window));
                snippets.sort(Comparator.comparing(ReviewCodeSnippet::getStartLine));
            }
            fileContext.setSnippets(snippets);
            fileContext.setContentStatus(CollectionUtils.isEmpty(snippets) ? "SKIPPED" : "FETCHED");
            return fileContext;
        } catch (RuntimeException ex) {
            if (ex instanceof DomainException && "GITLAB_FILE_TOO_LARGE".equals(((DomainException) ex).getCode())) {
                return tooLarge(fileContext);
            }
            fileContext.setContentStatus("ERROR");
            fileContext.setSkipReason("context unavailable");
            return fileContext;
        }
    }

    private NavigableSet<Integer> contextLines(List<DiffHunkParser.Hunk> hunks, boolean oldSide) {
        NavigableSet<Integer> anchors = new TreeSet<Integer>();
        for (DiffHunkParser.Hunk hunk : hunks) {
            if (!oldSide) {
                anchors.addAll(hunk.getContextLines());
                continue;
            }
            for (DiffHunkParser.Line line : hunk.getLines()) {
                if (line.getKind() == DiffHunkParser.Kind.DELETED) {
                    anchors.add(line.getOldLine());
                }
            }
        }
        return anchors;
    }

    private ReviewFileContext tooLarge(ReviewFileContext fileContext) {
        fileContext.setContentStatus("TOO_LARGE");
        fileContext.setSkipReason("file is too large");
        return fileContext;
    }

    private List<ReviewCodeSnippet> expand(
        GitLabChangesPayload.Change change,
        String content,
        List<Integer> changedLines,
        ReviewContextRisk risk) {
        String filePath = change.getNewPath() != null ? change.getNewPath() : change.getOldPath();
        for (ContextExpansionStrategy strategy : strategies) {
            if (strategy == fallbackStrategy) {
                continue;
            }
            if (strategy.supports(filePath)) {
                List<ReviewCodeSnippet> snippets = strategy.expand(change, content, changedLines, risk);
                if (!CollectionUtils.isEmpty(snippets)) {
                    return snippets;
                }
            }
        }
        return Collections.emptyList();
    }

    private ReviewContextStats stats(int changedFileCount, List<ReviewFileContext> fileContexts) {
        ReviewContextStats stats = new ReviewContextStats();
        stats.setChangedFileCount(changedFileCount);
        stats.setEnrichedFileCount(0);
        stats.setSkippedFileCount(0);
        int chars = 0;
        for (ReviewFileContext fileContext : fileContexts) {
            if ("FETCHED".equals(fileContext.getContentStatus()) || "FETCHED".equals(fileContext.getOldContentStatus())) {
                stats.setEnrichedFileCount(stats.getEnrichedFileCount() + 1);
                chars += budgetService.chars(fileContext);
                if (fileContext.getOldSnippets() != null) {
                    for (ReviewCodeSnippet snippet : fileContext.getOldSnippets()) {
                        chars += snippet.getContent() == null ? 0 : snippet.getContent().length();
                    }
                }
            } else {
                stats.setSkippedFileCount(stats.getSkippedFileCount() + 1);
            }
        }
        stats.setTotalContextChars(chars);
        return stats;
    }

    private String resolveChangeType(GitLabChangesPayload.Change change) {
        if (Boolean.TRUE.equals(change.getNewFile())) {
            return "ADDED";
        }
        if (Boolean.TRUE.equals(change.getDeletedFile())) {
            return "DELETED";
        }
        if (Boolean.TRUE.equals(change.getRenamedFile())) {
            return "RENAMED";
        }
        return "MODIFIED";
    }

    private String resolveLanguage(String filePath) {
        if (filePath == null) {
            return "unknown";
        }
        String lower = filePath.toLowerCase();
        if (lower.endsWith(".java")) return "java";
        if (lower.endsWith(".py")) return "python";
        if (lower.endsWith(".vue") || lower.endsWith(".ts") || lower.endsWith(".tsx")
            || lower.endsWith(".js") || lower.endsWith(".jsx")) return "frontend";
        if (lower.endsWith(".cpp") || lower.endsWith(".cc") || lower.endsWith(".cxx") || lower.endsWith(".c")
            || lower.endsWith(".hpp") || lower.endsWith(".hh") || lower.endsWith(".hxx") || lower.endsWith(".h")) return "cpp";
        return "text";
    }
}
