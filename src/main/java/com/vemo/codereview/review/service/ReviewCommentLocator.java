package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.body.MethodDeclaration;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

@Service
public class ReviewCommentLocator {
    private static final Pattern OLD_MARKER = Pattern.compile("^-\\d+\\|", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern OMITTED_PARAMETERS = Pattern.compile("\\(\\h*(?:\\.\\.\\.|…)\\h*\\)(?=\\h*\\{?$)");
    private final DiffHunkParser parser;

    public ReviewCommentLocator(DiffHunkParser parser) {
        this.parser = parser;
    }

    // Render a separate view. The exact diff is still needed for quote validation and retries.
    List<PromptFilePayload> numberedFiles(List<PromptFilePayload> files) {
        return numberedFiles(files, true);
    }

    List<PromptFilePayload> numberedFiles(List<PromptFilePayload> files, boolean allowDeletions) {
        if (CollectionUtils.isEmpty(files)) return files;
        List<PromptFilePayload> view = new ArrayList<>();
        for (PromptFilePayload file : files) {
            if (CollectionUtils.isEmpty(file.getDiffChunks())) {
                view.add(file);
                continue;
            }
            Set<Integer> deletions = allowDeletions ? deletionRows(file).keySet() : Collections.emptySet();
            List<String> chunks = new ArrayList<>();
            for (String chunk : file.getDiffChunks()) {
                chunks.add(numberChanges(chunk, deletions));
            }
            view.add(file.withDiffChunks(chunks));
        }
        return view;
    }

    static String deletionInstructions(List<PromptFilePayload> view) {
        if (!ReviewExperiment.deletionMapping() || view == null) return "";
        for (PromptFilePayload file : view) {
            if (file.getFilePath() == null || !file.getFilePath().endsWith(".java") || file.getDiffChunks() == null) continue;
            for (String chunk : file.getDiffChunks()) {
                if (chunk != null && OLD_MARKER.matcher(chunk).find()) {
                    return "\nOnly for a failure caused by -N|source, add comments[].oldLine=N (integer). "
                        + "Use line for the actual +row replacing it. If removed without replacement, trace the "
                        + "lost guard/write to a changed reader, delegate or caller of that same state in this file. "
                        + "Use its +row for line and explain the link. Never use a neighbor or old number as line. "
                        + "Without a supported +row, keep oldLine and use line=null, NEEDS_CONFIRMATION.";
                }
            }
        }
        return "";
    }

    private Map<Integer, List<Integer>> deletionRows(PromptFilePayload file) {
        if (!ReviewExperiment.deletionMapping() || file.getFilePath() == null || !file.getFilePath().endsWith(".java")
                || "ADDED".equals(file.getChangeType()) || "DELETED".equals(file.getChangeType())) return Collections.emptyMap();
        return parser.replacements(file.getDiffChunks(), row -> {
            String code = row.trim();
            return !code.startsWith("//") && !code.startsWith("/*") && !code.startsWith("*")
                && !code.startsWith("@") && !code.endsWith("{}") && code.chars().anyMatch(Character::isJavaIdentifierStart);
        });
    }

    private String numberChanges(String chunk, Set<Integer> deletions) {
        if (chunk == null || chunk.contains("\n# commit ")) return chunk;
        List<Hunk> hunks = parser.parseHunks(chunk);
        if (hunks.isEmpty() || hunks.stream().anyMatch(h -> !h.isComplete())) return chunk;
        StringBuilder rendered = new StringBuilder(chunk.substring(0, chunk.indexOf(hunks.get(0).getDiff())));
        for (Hunk hunk : hunks) {
            int index = 0;
            for (String row : hunk.getDiff().split("(?<=\\n)")) {
                if (row.startsWith("+") || row.startsWith("-") || row.startsWith(" ")) {
                    Line line = hunk.getLines().get(index++);
                    if (line.getKind() == Kind.DELETED && deletions.contains(line.getOldLine())) {
                        rendered.append('-').append(line.getOldLine()).append('|').append(row.substring(1));
                        continue;
                    }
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
        validate(summary, prompt, false);
    }

    void validate(ReviewSummary summary, ReviewPromptPayload prompt, boolean allowLinked) {
        validate(summary, prompt, allowLinked, null);
    }

    void validate(ReviewSummary summary, ReviewPromptPayload prompt, boolean allowLinked, ReviewCandidateTrace trace) {
        validate(summary, prompt, allowLinked, trace, Collections.emptyList());
    }

    void validate(ReviewSummary summary, ReviewPromptPayload prompt, boolean allowLinked, ReviewCandidateTrace trace,
                  List<ReviewValueAnchor> valueAnchors) {
        if (summary == null || CollectionUtils.isEmpty(summary.getComments())) {
            return;
        }
        Map<String, PromptFilePayload> files = new HashMap<>();
        Set<String> duplicatePaths = new HashSet<>();
        if (prompt != null && prompt.getFiles() != null) {
            for (PromptFilePayload file : prompt.getFiles()) {
                if (files.put(file.getFilePath(), file) != null) duplicatePaths.add(file.getFilePath());
            }
        }
        Map<String, List<List<Line>>> patches = new HashMap<>();
        Map<String, Map<Integer, String>> additions = new HashMap<>();
        Map<String, Map<Integer, List<Integer>>> deletions = new HashMap<>();
        for (ReviewCommentDraft comment : summary.getComments()) {
            PromptFilePayload file = files.get(comment.getFilePath());
            if (file == null || !StringUtils.hasText(comment.getFilePath())) {
                throw new DomainException("REVIEW_RESULT_PARSE_ERROR", "Review comment targets a file outside this batch");
            }
            List<List<Line>> hunks = patches.computeIfAbsent(file.getFilePath(), key -> newSideHunks(file));
            ReviewValueAnchor value = allowLinked && ReviewExperiment.evidenceAnchor() && valueAnchors.size() == 1
                && !duplicatePaths.contains(file.getFilePath()) && valueAnchors.get(0).matches(file) ? valueAnchors.get(0) : null;
            Location location;
            if (value != null && value.evidenceLine(comment.getLine())) {
                location = valueDeclaration(comment, trace, value);
            } else {
                location = locate(comment, hunks, trace, allowLinked && ReviewExperiment.anchorPrecision(),
                    () -> additions.computeIfAbsent(file.getFilePath(),
                        key -> duplicatePaths.contains(key) ? Collections.emptyMap() : parser.evidenceAdditions(file.getDiffChunks())));
            }
            if (comment.getOldLine() != null || comment.getMappingStatus() != null) {
                Map<Integer, List<Integer>> removed = deletions.computeIfAbsent(file.getFilePath(),
                    key -> duplicatePaths.contains(key) ? Collections.emptyMap() : deletionRows(file));
                location = mapDeletion(comment, removed.get(comment.getOldLine()), location, allowLinked);
            }
            if (location != null && location.code == null) {
                location = withVisibleSnippet(location, file.getContextSnippets());
            }
            comment.setLine(location == null ? null : location.line);
            comment.setCodeStartLine(location == null ? null : location.start);
            comment.setCodeEndLine(location == null ? null : location.end);
            comment.setVerifiedCurrentCode(location == null ? null : location.code);
            boolean valueContext = value != null && location != null && location.line == value.line && value.supports(comment);
            if (location == null || ("DIFF_WITH_CONTEXT".equalsIgnoreCase(comment.getEvidenceType())
                && !hasVisibleContext(file) && !valueContext)) {
                comment.setEvidenceType("NEEDS_CONFIRMATION");
            }
            comment.setCommentHash(ReviewResponseParser.buildCommentHash(comment));
        }
    }

    private Location valueDeclaration(ReviewCommentDraft comment, ReviewCandidateTrace trace, ReviewValueAnchor value) {
        // Never choose between two anchors or reinterpret a quote as a different piece of code.
        if (comment.getExistingCode() != null || comment.getCodeStartLine() != null || comment.getCodeEndLine() != null) {
            if (comment.getOldLine() == null && comment.getMappingStatus() == null) comment.setMappingStatus("REJECTED");
            return reject(comment, trace, "VALUE_CONFLICT");
        }
        if (!value.supports(comment)) return reject(comment, trace, "VALUE_UNVERIFIED");
        if (trace != null) trace.anchor(comment, "VALUE_EVIDENCE", "FIELD_DECLARATION");
        return new Location(value.line, value.line, value.line, value.declaration);
    }

    private Location mapDeletion(ReviewCommentDraft comment, List<Integer> replacements,
                                 Location location, boolean allowLinked) {
        // A previous rejection cleared line. Never reinterpret it as a missing hint on a second validation.
        String previous = comment.getMappingStatus();
        if (previous != null && !"LINKED".equals(previous) && !"REPLACED".equals(previous)) return null;
        if (replacements == null) {
            comment.setMappingStatus("INVALID_OLD");
            return null;
        }
        if (location == null) {
            if (comment.isMalformedLine() || comment.getLine() != null || comment.getExistingCode() != null) {
                comment.setMappingStatus("INVALID_ANCHOR");
                return null;
            }
            if (replacements.size() != 1) {
                comment.setMappingStatus(replacements.isEmpty() ? "NO_ANCHOR" : "AMBIGUOUS");
                return null;
            }
            // A unique replacement can locate a pending comment, but cannot establish its truth.
            comment.setEvidenceType("NEEDS_CONFIRMATION");
            location = new Location(replacements.get(0), null, null, null);
        }
        if (replacements.size() == 1 && replacements.contains(location.line)) {
            comment.setMappingStatus("REPLACED");
        } else if (allowLinked) {
            // Cross-block and multi-line edits both require a verified relation to the exact deletion.
            comment.setMappingStatus("LINKED");
        } else {
            comment.setMappingStatus("INVALID_ANCHOR");
            return null;
        }
        return location;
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

    private Location locate(ReviewCommentDraft comment, List<List<Line>> hunks, ReviewCandidateTrace trace,
                            boolean precise, Supplier<Map<Integer, String>> additions) {
        String code = comment.getExistingCode();
        // An omitted coordinate is handled by SOURCE and, if requested, the deletion mapper.
        if (code == null && comment.getLine() == null) return null;
        if (code != null && !StringUtils.hasText(code)) {
            return reject(comment, trace, "EMPTY_QUOTE");
        }
        if (code != null && code.endsWith("\n")) {
            code = code.substring(0, code.length() - (code.endsWith("\r\n") ? 2 : 1));
        }
        String[] quote = code == null ? null : code.split("\\r?\\n", -1);
        int width = quote == null ? 1 : quote.length;
        Location result = null;
        boolean added = false;
        for (List<Line> lines : hunks) {
            if (quote != null && !added && comment.getLine() != null) {
                added = lines.stream().anyMatch(l -> l.getKind() == Kind.ADDED && l.getNewLine().equals(comment.getLine()));
            }
            for (int i = 0; i <= lines.size() - width; i++) {
                Location candidate = match(lines, i, comment.getLine(), quote);
                if (candidate != null) {
                    if (result != null) {
                        return reject(comment, trace, quote == null ? "UNTRUSTED_DIFF" : "AMBIGUOUS_QUOTE");
                    }
                    result = candidate;
                }
            }
        }
        if (result != null) {
            // A stale hint may be corrected by a unique verbatim quote. Two valid additions disagreeing may not.
            if (precise && added && !result.line.equals(comment.getLine())) {
                if (comment.getOldLine() == null && comment.getMappingStatus() == null) {
                    // Keep a retry from treating the cleared coordinate as an absent hint.
                    comment.setMappingStatus("REJECTED");
                }
                return reject(comment, trace, "QUOTE_CONFLICT");
            }
            return result;
        }
        if (hunks.isEmpty()) return reject(comment, trace, "UNTRUSTED_DIFF");
        if (!added || comment.isMalformedLine()) return reject(comment, trace, "INVALID_HINT");
        if (precise && quote != null && width == 1 && comment.getOldLine() == null
                && comment.getMappingStatus() == null && comment.getFilePath().endsWith(".java")) {
            return declaration(comment, trace, code, additions.get());
        }
        return reject(comment, trace, "QUOTE_MISMATCH");
    }

    private Location reject(ReviewCommentDraft comment, ReviewCandidateTrace trace, String reason) {
        if (trace != null) trace.anchor(comment, reason, "REJECTED");
        return null;
    }

    private Location declaration(ReviewCommentDraft comment, ReviewCandidateTrace trace, String code,
                                 Map<Integer, String> additions) {
        Integer hint = comment.getLine();
        String source = additions.get(hint);
        if (source == null) return reject(comment, trace, "UNTRUSTED_DIFF");
        if (code.length() > 1024 || code.indexOf('\r') >= 0) return reject(comment, trace, "QUOTE_MISMATCH");
        String quote = code.trim();
        String marker = "+" + hint + "|";
        if (quote.startsWith(marker)) quote = quote.substring(marker.length()).trim();
        Matcher abbreviation = OMITTED_PARAMETERS.matcher(quote);
        boolean omitted = abbreviation.find();
        if (omitted) quote = abbreviation.replaceFirst("()");
        try {
            JavaParser java = new JavaParser();
            MethodDeclaration expected = signature(java, quote);
            if (expected == null || !matchesDeclaration(java, expected, omitted, quote, source)) {
                return reject(comment, trace, "QUOTE_MISMATCH");
            }
            // An abbreviated overload must still identify exactly one declaration. Bound parser work per quote.
            int checks = 0;
            for (Map.Entry<Integer, String> entry : additions.entrySet()) {
                String other = entry.getValue();
                if (entry.getKey().equals(hint) || !other.contains(expected.getNameAsString()) || !other.contains("(")) continue;
                if (++checks > 16 || matchesDeclaration(java, expected, omitted, quote, other)) {
                    return reject(comment, trace, "AMBIGUOUS_QUOTE");
                }
            }
        } catch (RuntimeException | StackOverflowError unsupported) {
            return reject(comment, trace, "QUOTE_MISMATCH");
        }
        if (trace != null) trace.anchor(comment, "QUOTE_MISMATCH", "JAVA_DECLARATION");
        return new Location(hint, hint, hint, source);
    }

    private MethodDeclaration signature(JavaParser java, String row) {
        if (row.length() > 1024 || row.contains("//") || row.contains("/*")) return null;
        String text = row.trim();
        if (text.endsWith("{")) text += "}";
        else if (text.endsWith(")")) text += ";";
        else if (!text.endsWith(";")) return null;
        ParseResult<MethodDeclaration> parsed = java.parseMethodDeclaration(text);
        return parsed.isSuccessful() ? parsed.getResult().orElse(null) : null;
    }

    private boolean matchesDeclaration(JavaParser java, MethodDeclaration expected, boolean omitted,
                                       String quote, String source) {
        MethodDeclaration actual = signature(java, source);
        if (actual == null) return false;
        // Only omit whole components. In particular, the complete return type and method name must agree.
        if (expected.getModifiers().isEmpty()) actual.getModifiers().clear();
        if (expected.getTypeParameters().isEmpty()) actual.getTypeParameters().clear();
        if (omitted) actual.getParameters().clear();
        if (quote.endsWith(")")) actual.removeBody();
        return actual.equals(expected);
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
