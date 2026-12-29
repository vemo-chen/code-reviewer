package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.DiffHunkParser.Hunk;
import com.vemo.codereview.review.service.DiffHunkParser.Kind;
import com.vemo.codereview.review.service.DiffHunkParser.Line;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

@Service
public class ReviewCommentLocator {
    private final DiffHunkParser parser;

    public ReviewCommentLocator(DiffHunkParser parser) {
        this.parser = parser;
    }

    // Render a separate view. The exact diff is still needed for quote validation and retries.
    List<PromptFilePayload> numberedFiles(List<PromptFilePayload> files) {
        if (CollectionUtils.isEmpty(files)) return files;
        List<PromptFilePayload> view = new ArrayList<>();
        for (PromptFilePayload file : files) {
            if (CollectionUtils.isEmpty(file.getDiffChunks())) {
                view.add(file);
                continue;
            }
            List<String> chunks = new ArrayList<>();
            for (String chunk : file.getDiffChunks()) {
                chunks.add(numberAdditions(chunk));
            }
            view.add(file.withDiffChunks(chunks));
        }
        return view;
    }

    private String numberAdditions(String chunk) {
        if (chunk == null || chunk.contains("\n# commit ")) return chunk;
        List<Hunk> hunks = parser.parseHunks(chunk);
        if (hunks.isEmpty() || hunks.stream().anyMatch(h -> !h.isComplete())) return chunk;
        StringBuilder rendered = new StringBuilder(chunk.substring(0, chunk.indexOf(hunks.get(0).getDiff())));
        for (Hunk hunk : hunks) {
            int index = 0;
            for (String row : hunk.getDiff().split("(?<=\\n)")) {
                if (row.startsWith("+") || row.startsWith("-") || row.startsWith(" ")) {
                    Line line = hunk.getLines().get(index++);
                    if (line.getKind() == Kind.ADDED) {
                        rendered.append('+').append(line.getNewLine()).append('|').append(row.substring(1));
                        continue;
                    }
                }
                rendered.append(row);
            }
        }
        return rendered.toString();
    }

    public void validate(ReviewSummary summary, ReviewPromptPayload prompt) {
        if (summary == null || CollectionUtils.isEmpty(summary.getComments())) {
            return;
        }
        Map<String, PromptFilePayload> files = new HashMap<>();
        if (prompt != null && prompt.getFiles() != null) {
            for (PromptFilePayload file : prompt.getFiles()) {
                files.put(file.getFilePath(), file);
            }
        }
        Map<String, List<List<Line>>> patches = new HashMap<>();
        for (ReviewCommentDraft comment : summary.getComments()) {
            PromptFilePayload file = files.get(comment.getFilePath());
            if (file == null || !StringUtils.hasText(comment.getFilePath())) {
                throw new DomainException("REVIEW_RESULT_PARSE_ERROR", "Review comment targets a file outside this batch");
            }
            List<List<Line>> hunks = patches.computeIfAbsent(file.getFilePath(), key -> newSideHunks(file));
            Location location = locate(comment, hunks);
            if (location != null && location.code == null) {
                location = withVisibleSnippet(location, file.getContextSnippets());
            }
            comment.setLine(location == null ? null : location.line);
            comment.setCodeStartLine(location == null ? null : location.start);
            comment.setCodeEndLine(location == null ? null : location.end);
            comment.setVerifiedCurrentCode(location == null ? null : location.code);
            if (location == null || ("DIFF_WITH_CONTEXT".equalsIgnoreCase(comment.getEvidenceType())
                && !hasVisibleContext(file))) {
                comment.setEvidenceType("NEEDS_CONFIRMATION");
            }
            comment.setCommentHash(ReviewResponseParser.buildCommentHash(comment));
        }
    }

    private boolean hasVisibleContext(PromptFilePayload file) {
        // The gateway renders base snippets only when it can report the base context status.
        return hasContent(file.getContextSnippets()) || hasContent(file.getRelatedSnippets())
            || (file.getOldContentStatus() != null && hasContent(file.getOldSnippets()));
    }

    private boolean hasContent(List<ReviewCodeSnippet> snippets) {
        return snippets != null && snippets.stream()
            .anyMatch(snippet -> snippet != null && StringUtils.hasText(snippet.getContent()));
    }

    private Location withVisibleSnippet(Location location, List<ReviewCodeSnippet> snippets) {
        if (snippets == null) return location;
        for (ReviewCodeSnippet snippet : snippets) {
            if (snippet != null && snippet.getStartLine() != null && snippet.getEndLine() != null
                && snippet.getStartLine() > 0 && snippet.getStartLine() <= location.line
                && location.line <= snippet.getEndLine() && StringUtils.hasText(snippet.getContent())) {
                return new Location(location.line, snippet.getStartLine(), snippet.getEndLine(), snippet.getContent());
            }
        }
        return location;
    }

    private List<List<Line>> newSideHunks(PromptFilePayload file) {
        if ("DELETED".equals(file.getChangeType()) || CollectionUtils.isEmpty(file.getDiffChunks())) {
            return Collections.emptyList();
        }
        List<List<Line>> result = new ArrayList<>();
        for (String chunk : file.getDiffChunks()) {
            // Legacy root pushes concatenated patches from different revisions of the same file.
            if (chunk == null || chunk.contains("\n# commit ")) {
                return Collections.emptyList();
            }
            List<Hunk> hunks = parser.parseHunks(chunk);
            if (hunks.isEmpty()) {
                return Collections.emptyList();
            }
            for (Hunk hunk : hunks) {
                if (!hunk.isComplete()) {
                    return Collections.emptyList();
                }
                List<Line> lines = new ArrayList<>();
                for (Line line : hunk.getLines()) {
                    if (line.getKind() != Kind.DELETED) {
                        lines.add(line);
                    }
                }
                result.add(lines);
            }
        }
        return result;
    }

    private Location locate(ReviewCommentDraft comment, List<List<Line>> hunks) {
        String code = comment.getExistingCode();
        if (code != null && !StringUtils.hasText(code)) {
            return null;
        }
        if (code != null && code.endsWith("\n")) {
            code = code.substring(0, code.length() - (code.endsWith("\r\n") ? 2 : 1));
        }
        String[] quote = code == null ? null : code.split("\\r?\\n", -1);
        int width = quote == null ? 1 : quote.length;
        Location result = null;
        for (List<Line> lines : hunks) {
            for (int i = 0; i <= lines.size() - width; i++) {
                Location candidate = match(lines, i, comment.getLine(), quote);
                if (candidate != null) {
                    if (result != null) {
                        return null;
                    }
                    result = candidate;
                }
            }
        }
        return result;
    }

    private Location match(List<Line> lines, int offset, Integer hint, String[] quote) {
        Line first = lines.get(offset);
        if (quote == null) {
            return first.getKind() == Kind.ADDED && first.getNewLine().equals(hint)
                ? new Location(hint, null, null, null) : null;
        }
        Integer anchor = null;
        for (int i = 0; i < quote.length; i++) {
            Line line = lines.get(offset + i);
            if (!line.getContent().equals(quote[i])) {
                return null;
            }
            if (line.getKind() == Kind.ADDED && (anchor == null || line.getNewLine().equals(hint))) {
                anchor = line.getNewLine();
            }
        }
        return anchor == null ? null
            : new Location(anchor, first.getNewLine(), lines.get(offset + quote.length - 1).getNewLine(),
                String.join("\n", quote));
    }

    private static final class Location {
        final Integer line;
        final Integer start;
        final Integer end;
        final String code;

        Location(Integer line, Integer start, Integer end, String code) {
            this.line = line;
            this.start = start;
            this.end = end;
            this.code = code;
        }
    }
}
