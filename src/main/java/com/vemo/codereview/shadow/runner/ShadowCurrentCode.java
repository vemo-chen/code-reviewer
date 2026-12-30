package com.vemo.codereview.shadow.runner;

import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload.Change;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.DiffHunkParser;
import com.vemo.codereview.review.service.DiffHunkParser.Hunk;
import com.vemo.codereview.review.service.DiffHunkParser.Kind;
import com.vemo.codereview.review.service.DiffHunkParser.Line;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

/** Complete confirmed shadow findings only from the patch visible to the reviewer. */
@Component
@RequiredArgsConstructor
final class ShadowCurrentCode {
    private static final int CONTEXT_LINES = 3;
    private static final int MAX_SNIPPET_BYTES = 4096;

    private final DiffHunkParser parser;
    private final ReviewContextBudgetService budget;

    void fill(ReviewSummary summary, ReviewExecutionContext context) {
        GitLabChangesPayload source = context.getMergeRequestChanges();
        if (source == null || CollectionUtils.isEmpty(source.getChanges()) || CollectionUtils.isEmpty(summary.getComments())) {
            return;
        }
        Map<String, List<ReviewCommentDraft>> missing = summary.getComments().stream()
            .filter(this::needsCode).collect(Collectors.groupingBy(ReviewCommentDraft::getFilePath));
        if (missing.isEmpty()) return;

        Map<String, List<Change>> patches = source.getChanges().stream()
            .filter(change -> change != null && missing.containsKey(change.getNewPath()))
            .collect(Collectors.groupingBy(Change::getNewPath));
        patches.forEach((path, changes) -> {
            if (changes.size() == 1) fillFromPatch(changes.get(0), missing.get(path));
        });
    }

    private boolean needsCode(ReviewCommentDraft comment) {
        return comment != null && StringUtils.hasText(comment.getFilePath())
            && comment.getLine() != null && comment.getLine() > 0
            && !StringUtils.hasText(comment.getVerifiedCurrentCode())
            && ("DIFF_ONLY".equals(comment.getEvidenceType()) || "DIFF_WITH_CONTEXT".equals(comment.getEvidenceType()));
    }

    private void fillFromPatch(Change change, List<ReviewCommentDraft> comments) {
        String diff = change.getDiff();
        int limit = budget.maxFileBytes();
        if (change.hasSuppressedDiff() || Boolean.TRUE.equals(change.getDeletedFile())
                || Boolean.TRUE.equals(change.getGeneratedFile()) || diff == null || diff.length() > limit
                || diff.getBytes(StandardCharsets.UTF_8).length > limit
                || diff.startsWith("# commit ") || diff.contains("\n# commit ")) return;
        // The parser rejects overlapping ranges. Reject incomplete siblings before using any hunk.
        List<Hunk> hunks = parser.parseHunks(diff);
        if (hunks.stream().anyMatch(hunk -> !hunk.isComplete())) return;
        for (Hunk hunk : hunks) {
            List<Line> rows = hunk.getLines().stream()
                .filter(row -> row.getKind() != Kind.DELETED).collect(Collectors.toList());
            for (ReviewCommentDraft comment : comments) {
                int index = comment.getLine() - hunk.getNewStart();
                if (index < 0 || index >= rows.size() || rows.get(index).getKind() != Kind.ADDED) continue;
                fillWindow(comment, rows, index);
            }
        }
    }

    private void fillWindow(ReviewCommentDraft comment, List<Line> rows, int index) {
        int start = Math.max(0, index - CONTEXT_LINES);
        int end = Math.min(rows.size() - 1, index + CONTEXT_LINES);
        String code = rows.subList(start, end + 1).stream().map(Line::getContent).collect(Collectors.joining("\n"));
        if (code.getBytes(StandardCharsets.UTF_8).length > MAX_SNIPPET_BYTES) {
            start = end = index;
            code = rows.get(index).getContent();
        }
        if (!StringUtils.hasText(code) || code.getBytes(StandardCharsets.UTF_8).length > MAX_SNIPPET_BYTES) return;
        comment.setVerifiedCurrentCode(code);
        comment.setCodeStartLine(rows.get(start).getNewLine());
        comment.setCodeEndLine(rows.get(end).getNewLine());
    }
}
