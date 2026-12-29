package com.vemo.codereview.review.service;

import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Optional JavaBean-to-client contract check. No paths, queries or URLs are supplied by the model. */
@Service
@RequiredArgsConstructor
public class ReviewRelatedSourceService {
    private static final int MAX_READS = 4;
    private static final int MAX_FIELDS = 24;
    private static final int MAX_CHARS = 6000;
    private static final Pattern BEAN = Pattern.compile("\\b(?:get|set|is)([A-Z]\\w{2,63})\\s*\\(");
    private static final Pattern FIELD = Pattern.compile("\\b(\\w{3,64})\\s*:\\s*(\\w{1,64})\\s*\\(");
    private static final Pattern HELPER = Pattern.compile("^\\s*(?:export\\s+)?(?:const|function)\\s+(\\w+)\\b");
    private static final Pattern CLIENT = Pattern.compile("(?:[\\w-]+/)*[\\w-][\\w.-]*\\.(?:ts|tsx|js|jsx|vue)");
    private final AppProperties properties;
    private final ChangeReviewFilter filter;
    private final GitLabReviewTargetService repository;
    private final DiffHunkParser parser;

    public void attach(ReviewExecutionContext context, List<ReviewSemanticUnit> units,
                       Long projectId, String url, String token) {
        List<String> paths = properties.getReviewContext().getRelatedSourcePaths().get(context.getProjectId());
        String ref = context.getSourceRef();
        if (paths == null || paths.isEmpty() || ref == null || !ref.matches("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")
            || ref.matches("0+")) return;
        Map<String, ReviewSemanticUnit> owners = fields(units);
        if (owners.isEmpty()) return;
        Set<String> excluded = new HashSet<>();
        if (context.getMergeRequestChanges() != null && context.getMergeRequestChanges().getChanges() != null) {
            for (GitLabChangesPayload.Change change : context.getMergeRequestChanges().getChanges()) {
                excluded.add(change.getNewPath());
                excluded.add(change.getOldPath());
            }
        }
        int reads = 0;
        int remaining = MAX_CHARS;
        for (String path : paths) {
            if (reads >= MAX_READS || remaining <= 0) break;
            if (path == null || path.length() > 256 || !CLIENT.matcher(path).matches()
                || !filter.permitsSourcePath(path, context.getSupportedFileExtensions()) || !excluded.add(path)) continue;
            reads++;
            String content;
            try {
                content = repository.getRepositoryFileRaw(url, projectId, path, ref, token);
            } catch (RuntimeException unavailable) {
                continue; // An unavailable optional source cannot establish that a client is absent.
            }
            if (content == null || content.getBytes(StandardCharsets.UTF_8).length
                    > properties.getReviewContext().getMaxFileBytes()) continue;
            remaining = attachMatches(path + "@" + ref, content, owners, remaining);
        }
    }

    private Map<String, ReviewSemanticUnit> fields(List<ReviewSemanticUnit> units) {
        Map<String, ReviewSemanticUnit> owners = new LinkedHashMap<>();
        for (ReviewSemanticUnit unit : units) {
            if (!unit.getFilePath().endsWith(".java")) continue;
            for (DiffHunkParser.Hunk hunk : parser.parseHunks(unit.getDiff())) {
                for (DiffHunkParser.Line line : hunk.getLines()) {
                    if (line.getKind() != DiffHunkParser.Kind.ADDED) continue;
                    Matcher matcher = BEAN.matcher(line.getContent());
                    while (matcher.find()) {
                        String name = matcher.group(1);
                        owners.putIfAbsent(Character.toLowerCase(name.charAt(0)) + name.substring(1), unit);
                        if (owners.size() >= MAX_FIELDS) return owners;
                    }
                }
            }
        }
        return owners;
    }

    private int attachMatches(String source, String content, Map<String, ReviewSemanticUnit> owners, int remaining) {
        String[] lines = content.split("\\r?\\n");
        Map<String, Integer> helpers = new LinkedHashMap<>();
        for (int i = 0; i < lines.length; i++) {
            Matcher declaration = HELPER.matcher(lines[i]);
            if (declaration.find()) helpers.putIfAbsent(declaration.group(1), i);
        }
        Set<Integer> used = new HashSet<>();
        for (int i = 0; i < lines.length && remaining > 0; i++) {
            Matcher field = FIELD.matcher(lines[i]);
            while (field.find()) {
                ReviewSemanticUnit owner = owners.get(field.group(1));
                if (owner == null) continue;
                remaining = attachLine(source, owner, lines, i, used, remaining);
                Integer helper = helpers.get(field.group(2));
                if (helper != null) remaining = attachLine(source, owner, lines, helper, used, remaining);
            }
        }
        return remaining;
    }

    private int attachLine(String source, ReviewSemanticUnit owner, String[] lines, int line,
                           Set<Integer> used, int remaining) {
        String text = lines[line];
        if (text.length() > remaining || !used.add(line)) return remaining;
        ReviewCodeSnippet snippet = new ReviewCodeSnippet();
        snippet.setTitle(source);
        snippet.setStartLine(line + 1);
        snippet.setEndLine(line + 1);
        snippet.setContent(text);
        owner.getRelatedSnippets().add(snippet);
        return remaining - text.length();
    }
}
