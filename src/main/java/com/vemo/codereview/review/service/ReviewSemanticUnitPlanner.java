package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewFileContext;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.NavigableSet;
import java.util.TreeSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ReviewSemanticUnitPlanner {
    private final ChangeReviewFilter changeReviewFilter;
    private final DiffHunkParser diffHunkParser;

    public ReviewSemanticUnitPlanner(ChangeReviewFilter changeReviewFilter, DiffHunkParser diffHunkParser) {
        this.changeReviewFilter = changeReviewFilter;
        this.diffHunkParser = diffHunkParser;
    }

    public List<ReviewSemanticUnit> plan(ReviewExecutionContext context, boolean contextEnabled) {
        List<GitLabChangesPayload.Change> changes = context.getMergeRequestChanges() == null
            ? Collections.<GitLabChangesPayload.Change>emptyList() : context.getMergeRequestChanges().getChanges();
        changes = changeReviewFilter.filterReviewableChanges(changes, context.getSupportedFileExtensions());
        Map<String, ReviewFileContext> files = byPath(context.getFileContexts());
        List<ReviewSemanticUnit> units = new ArrayList<>();
        for (GitLabChangesPayload.Change change : changes) {
            List<DiffHunkParser.Hunk> hunks = diffHunkParser.parseHunks(change.getDiff());
            if (hunks.isEmpty() || hunks.stream().anyMatch(hunk -> !hunk.isComplete())) {
                throw new DomainException("GITLAB_DIFF_INCOMPLETE", "Invalid or truncated unified diff");
            }
            String path = path(change);
            ReviewFileContext file = contextEnabled ? files.get(path) : null;
            // A hunk owns its patch even when no strategy found a declaration around it.
            String preamble = change.getDiff().substring(0, change.getDiff().indexOf(hunks.get(0).getDiff()));
            for (int index = 0; index < hunks.size(); index++) {
                DiffHunkParser.Hunk hunk = hunks.get(index);
                ReviewSemanticUnit unit = new ReviewSemanticUnit();
                unit.setUnitKey(path + "|HUNK|" + index);
                unit.setFilePath(path);
                unit.setChangeType(resolveChangeType(change));
                unit.setDiff(index == 0 ? preamble + hunk.getDiff() : hunk.getDiff());
                if (file != null) {
                    unit.setRiskHints(file.getRiskHints());
                    if (!Boolean.TRUE.equals(change.getDeletedFile())) {
                        attachContext(unit.getContextSnippets(), file.getSnippets(), hunk.getContextLines(),
                            hunk.getNewStart(), hunk.getNewCount());
                    }
                    if (file.getOldSnippets() != null && hunk.getLines().stream()
                        .noneMatch(line -> line.getKind() == DiffHunkParser.Kind.ADDED)) {
                        List<Integer> deleted = new ArrayList<>();
                        for (DiffHunkParser.Line line : hunk.getLines()) {
                            if (line.getKind() == DiffHunkParser.Kind.DELETED) deleted.add(line.getOldLine());
                        }
                        attachContext(unit.getOldSnippets(), file.getOldSnippets(), deleted,
                            hunk.getOldStart(), hunk.getOldCount());
                    }
                }
                units.add(unit);
            }
        }
        return units;
    }

    private void attachContext(List<ReviewCodeSnippet> output, List<ReviewCodeSnippet> snippets,
                               List<Integer> anchors, int hunkStart, int hunkCount) {
        if (snippets == null || snippets.isEmpty()) return;
        // A nearby import window or enclosing class can overlap methods from another hunk.
        // Give each changed line to the narrowest enclosing snippet, even if already in the patch.
        NavigableSet<Integer> uncovered = new TreeSet<>(anchors);
        List<ReviewCodeSnippet> candidates = new ArrayList<>(snippets);
        candidates.removeIf(snippet -> snippet == null || !StringUtils.hasText(snippet.getContent())
            || snippet.getStartLine() == null || snippet.getEndLine() == null
            || snippet.getStartLine() > snippet.getEndLine());
        candidates.sort(Comparator.comparingInt(s -> s.getEndLine() - s.getStartLine()));
        for (ReviewCodeSnippet snippet : candidates) {
            if (uncovered.isEmpty()) break;
            int start = snippet.getStartLine();
            int end = snippet.getEndLine();
            NavigableSet<Integer> covered = uncovered.subSet(start, true, end, true);
            if (covered.isEmpty()) continue;
            covered.clear();
            if (start >= hunkStart && end < (long) hunkStart + hunkCount) continue;
            output.add(snippet);
        }
        output.sort(Comparator.comparing(ReviewCodeSnippet::getStartLine));
    }

    private Map<String, ReviewFileContext> byPath(List<ReviewFileContext> contexts) {
        Map<String, ReviewFileContext> result = new HashMap<String, ReviewFileContext>();
        if (contexts != null) for (ReviewFileContext context : contexts) result.put(context.getFilePath(), context);
        return result;
    }
    private String path(GitLabChangesPayload.Change change) { return change.getNewPath() != null ? change.getNewPath() : change.getOldPath(); }
    private String resolveChangeType(GitLabChangesPayload.Change change) {
        if (Boolean.TRUE.equals(change.getNewFile())) return "ADDED";
        if (Boolean.TRUE.equals(change.getDeletedFile())) return "DELETED";
        if (Boolean.TRUE.equals(change.getRenamedFile())) return "RENAMED";
        return "MODIFIED";
    }
}
