package com.vemo.codereview.review.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Task-local read-only view. Paths and revision IDs are resolved by the service, never by a shell. */
public final class ReviewRepositoryQueries {
    public interface Source {
        default String firstParent(String head) { return null; }
        List<String> paths(String ref);
        String read(String path, String ref);
    }

    private static final Pattern SOURCE = Pattern.compile(
        "(?:[\\p{L}\\d_@-][\\p{L}\\d_@. -]*/)*[\\p{L}\\d_@-][\\p{L}\\d_@. -]*\\.(?:java|kt|go|ts|tsx|js|jsx|vue|py|c|cpp|h|hpp|rs|cs)");
    private static final Pattern PRIVATE_PATH = Pattern.compile(
        "(?i)(?:^|/)(?:configs?|configuration|vendor|env|environment|secrets?)(?:/|$)"
        + "|(?:credentials?|private[_-]?key|passwords?|secrets?|\\.config\\.|\\.env\\.)");
    private static final Pattern SECRET = Pattern.compile(
        "(?i)(?:password|passwd|api[_-]?key|private[_-]?key|access[_-]?token|secret|authorization)\\s*['\"]?\\s*[:=]|bearer\\s+\\S+|BEGIN .*PRIVATE KEY");
    private static final int MAX_HITS = 4;
    private static final int MAX_EVIDENCE_CHARS = 12000;
    private final Source source;
    private final ChangeReviewFilter filter;
    private final String extensions;
    private final String head;
    private final List<GitLabChangesPayload.Change> changes;
    private String base;
    private boolean resolveParent;
    private final int maxFileBytes;
    private final int maxReads;
    private int reserved;
    private final Map<String, List<String>> trees = new HashMap<>();
    private final Map<String, String> cache = new HashMap<>();
    private final Set<String> unavailableTrees = new LinkedHashSet<>();

    public ReviewRepositoryQueries(ReviewExecutionContext context, ChangeReviewFilter filter, Source source,
                                   int maxFileBytes, int maxReads) {
        this.source = source;
        this.filter = filter;
        this.extensions = context.getSupportedFileExtensions();
        this.head = context.getSourceRef();
        this.maxFileBytes = maxFileBytes;
        this.maxReads = Math.min(64, Math.max(0, maxReads));
        GitLabChangesPayload changes = context.getMergeRequestChanges();
        this.changes = changes == null || changes.getChanges() == null ? Collections.emptyList() : changes.getChanges();
        // MR targetRef can be a moving branch. Only diff_refs identifies the immutable base.
        this.base = "merge_request".equals(context.getTargetType())
            ? changes == null || changes.getDiffRefs() == null ? null : changes.getDiffRefs().getBaseSha()
            : context.getTargetRef();
        resolveParent = "commit".equals(context.getTargetType()) && !pinned(base) && pinned(head);
    }

    public static boolean pinned(String ref) {
        return ref != null && ref.matches("(?i)(?:[0-9a-f]{40}|[0-9a-f]{64})") && !ref.matches("0+");
    }

    // A session can span many batches. Consumed slots are never replenished.
    synchronized void reserveForVerification() {
        if (cache.isEmpty() && maxReads >= 8) reserved = Math.min(6, maxReads / 4);
    }

    public synchronized String execute(JsonNode query, List<PromptFilePayload> targets, String id) {
        String op = query.path("op").asText("");
        String side = query.path("side").asText("HEAD");
        String term = query.path("term").asText("");
        String path = query.path("path").asText("");
        PromptFilePayload target = resolveTarget(query, targets);
        boolean read = "READ_FILE".equals(op);
        boolean trace = "TRACE_CALLERS".equals(op);
        boolean callers = trace || "FIND_CALLERS".equals(op);
        boolean list = "LIST_FILES".equals(op);
        if (target == null || (!read && !list && !callers && !"SEARCH".equals(op))
            || term.length() > 120 || term.matches("(?s).*\\p{Cntrl}.*") || (callers && !term.matches("[\\w$]{1,100}"))
            || (!read && !list && term.trim().isEmpty()) || (read && path.isEmpty())
            || (!path.isEmpty() && !allowed(path))) return id + " DENIED";

        int start = query.path("start").asInt(1);
        int end = query.path("end").asInt(start + 39);
        if (read && (start < 1 || end < start || end - start >= 80)) return id + " DENIED";
        if ("BASE".equals(side) && !resolveBase()) return id + " BASE_UNAVAILABLE";
        String ref = "HEAD".equals(side) ? head : "BASE".equals(side) ? base : null;
        if (!pinned(ref)) return id + " DENIED";
        List<String> paths = indexedPaths(ref);
        if (paths == null) return id + " TREE_UNAVAILABLE";
        if (!path.isEmpty() && !paths.contains(path)) return id + " DENIED_OR_OUTSIDE_INDEX";
        if (list) {
            StringBuilder names = new StringBuilder();
            for (String candidate : paths) {
                if (!candidate.contains(term)) continue;
                if (names.length() + candidate.length() > 1000) return id + " LIST_LIMIT " + names;
                names.append(candidate).append('\n');
            }
            return id + " LIST_WITHIN_INDEX " + names;
        }

        List<String> selected = path.isEmpty() ? new ArrayList<>(paths) : Collections.singletonList(path);
        String owner = target.getFilePath();
        String folder = owner.substring(0, owner.lastIndexOf('/') + 1);
        if (path.isEmpty()) {
            // The diff is only a ranking signal. A hit must still come from the pinned, permitted tree.
            Set<String> references = new LinkedHashSet<>();
            for (GitLabChangesPayload.Change change : changes) {
                if (change != null && change.getDiff() != null && change.getDiff().contains(term)) {
                    references.add(change.getNewPath());
                    references.add(change.getOldPath());
                }
            }
            String ownerStem = callers ? ReviewJavaCallerTrace.ownerStem(owner) : "";
            selected.sort(Comparator.comparingInt((String p) -> references.contains(p) && !owner.equals(p) ? 0 : 1)
                .thenComparingInt(p -> callers ? ReviewJavaCallerTrace.priority(p, owner, ownerStem) : 0)
                .thenComparingInt(p -> priority(p, owner, folder, term)));
        }
        Evidence evidence = new Evidence(target, id, ref);
        Map<String, String> scanned = new LinkedHashMap<>();
        boolean incomplete = false;
        int before = cache.size();
        for (String candidate : selected) {
            String key = ref + "/" + candidate;
            if (!cache.containsKey(key) && cache.size() - before >= 12) {
                incomplete = true;
                continue;
            }
            String content = cached(candidate, ref);
            if (content == null) {
                incomplete = true;
                continue;
            }
            if (callers) {
                if (trace || content.contains(term)) scanned.put(candidate, content);
                continue;
            }
            if (!read && !content.contains(term)) continue;
            String[] lines = content.split("\\r?\\n", -1);
            if (read) {
                if (start > lines.length) return id + " OUT_OF_RANGE";
                evidence.add(candidate, lines, start, end, "READ_FILE");
            } else {
                for (int i = 0; i < lines.length && !evidence.full(); i++) {
                    if (lines[i].contains(term)) evidence.add(candidate, lines, i - 3, i + 5, "literal");
                }
            }
            if (evidence.full()) {
                incomplete = true;
                break;
            }
        }
        if (callers && !evidence.full()) {
            ReviewJavaCallerTrace callersInScope = new ReviewJavaCallerTrace(scanned);
            List<String> headDiff = "HEAD".equals(side) ? target.getDiffChunks() : null;
            for (ReviewJavaCallerTrace.Hit hit : callersInScope.find(owner, term, trace, MAX_HITS, headDiff)) {
                String[] lines = scanned.get(hit.path).split("\\r?\\n", -1);
                if (!evidence.addCaller(hit, lines)) break;
                if (evidence.full()) {
                    incomplete = true;
                    break;
                }
            }
        }
        return id + " " + op + " " + (evidence.count > 0 ? "MATCH " + evidence.count : "NO_MATCH_IN_SCANNED_FILES")
            + (incomplete || evidence.limited ? " LIMIT_OR_UNAVAILABLE" : " WITHIN_INDEX");
    }

    private PromptFilePayload resolveTarget(JsonNode query, List<PromptFilePayload> targets) {
        if (query.has("targetId")) {
            JsonNode id = query.get("targetId");
            if (query.has("target") || !id.isInt() || id.intValue() < 1 || id.intValue() > targets.size()) {
                return null;
            }
            return targets.get(id.intValue() - 1);
        }
        String owner = query.path("target").asText("");
        return targets.stream().filter(f -> owner.equals(f.getFilePath())).findFirst().orElse(null);
    }

    synchronized List<String> headPaths() {
        List<String> paths = pinned(head) ? indexedPaths(head) : null;
        return paths == null ? Collections.emptyList() : paths;
    }

    synchronized List<String> basePaths() {
        if (!pinned(head) || !resolveBase() || !pinned(base) || head.equalsIgnoreCase(base)) return Collections.emptyList();
        List<String> paths = indexedPaths(base);
        return paths == null ? Collections.emptyList() : paths;
    }

    synchronized String readHeadSource(String path) {
        return sourceText(path, head, false);
    }

    synchronized String readBaseSource(String path, String expectedRef) {
        if (!allowed(path) || !pinned(head) || !resolveBase() || head.equalsIgnoreCase(base)
                || (expectedRef != null && !expectedRef.equalsIgnoreCase(base))) return null;
        // A paired verdict may use the verification reserve, leaving a slot for a missing caller.
        return sourceText(path, base, reserved > 1 && cache.size() >= maxReads - reserved);
    }

    static String sanitizeLine(String row) {
        return SECRET.matcher(row).find() ? "// [redacted]" : row;
    }

    // Only single, pinned and indexed source files can spend the verification reserve.
    synchronized String verificationSource(String path, boolean previous) {
        if (!allowed(path) || !pinned(head) || (previous && !resolveBase())) return null;
        return sourceText(path, previous ? base : head, true);
    }

    private boolean resolveBase() {
        if (!resolveParent) return true;
        resolveParent = false;
        try {
            base = source.firstParent(head);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private String sourceText(String path, String ref, boolean verification) {
        if (!allowed(path) || !pinned(ref)) return null;
        List<String> paths = indexedPaths(ref);
        if (paths == null || !paths.contains(path)) return null;
        String content = cached(path, ref, verification);
        if (content == null) return null;
        String[] lines = content.split("\\r?\\n", -1);
        for (int i = 0; i < lines.length; i++) {
            lines[i] = sanitizeLine(lines[i]);
        }
        return String.join("\n", lines);
    }

    private List<String> indexedPaths(String ref) {
        if (unavailableTrees.contains(ref)) return null;
        try {
            return trees.computeIfAbsent(ref, this::loadPaths);
        } catch (RuntimeException unavailable) {
            unavailableTrees.add(ref);
            return null;
        }
    }

    private String cached(String path, String ref) {
        return cached(path, ref, false);
    }

    private String cached(String path, String ref, boolean verification) {
        String key = ref + "/" + path;
        if (!cache.containsKey(key) && cache.size() < maxReads - (verification ? 0 : reserved)) {
            if (verification && reserved > 0) reserved--;
            cache.put(key, readFile(path, ref));
        }
        return cache.get(key);
    }

    private List<String> loadPaths(String ref) {
        Set<String> paths = new LinkedHashSet<>();
        for (String path : source.paths(ref)) if (allowed(path)) paths.add(path);
        return Collections.unmodifiableList(new ArrayList<>(paths));
    }

    private boolean allowed(String path) {
        return path != null && path.length() <= 320 && !path.contains("..") && SOURCE.matcher(path).matches()
            && !PRIVATE_PATH.matcher(path).find() && filter.permitsSourcePath(path, extensions);
    }

    private int priority(String path, String owner, String folder, String term) {
        if (path.contains(term) || path.equals(owner)) return 0;
        boolean entryPoint = path.endsWith("Controller.java") || path.endsWith("Service.java") || path.endsWith("Worker.java");
        if (path.startsWith(folder)) return entryPoint ? 1 : 2;
        return entryPoint ? 3 : 4;
    }

    private String readFile(String path, String ref) {
        try {
            String value = source.read(path, ref);
            if (value == null || value.indexOf('\0') >= 0 || value.length() > maxFileBytes
                    || value.getBytes(StandardCharsets.UTF_8).length > maxFileBytes) return null;
            return value;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static final class Evidence {
        private final PromptFilePayload target;
        private final String id;
        private final String ref;
        private int count;
        private int chars;
        private boolean limited;

        private Evidence(PromptFilePayload target, String id, String ref) {
            this.target = target;
            this.id = id;
            this.ref = ref;
            if (target.getRelatedSnippets() == null) target.setRelatedSnippets(new ArrayList<>());
            for (ReviewCodeSnippet snippet : target.getRelatedSnippets()) chars += snippet.getContent().length();
        }

        private boolean full() { return count >= MAX_HITS || chars >= MAX_EVIDENCE_CHARS; }

        private boolean addCaller(ReviewJavaCallerTrace.Hit hit, String[] lines) {
            // Context must never displace the actual call site from a bounded excerpt.
            int start = hit.line;
            int available = Math.min(3500, MAX_EVIDENCE_CHARS - chars);
            if (start < 1 || start > lines.length || SECRET.matcher(lines[start - 1]).find()
                || lines[start - 1].length() + 1 > available) {
                limited = true;
                return false;
            }
            available -= lines[start - 1].length() + 1;
            while (start > Math.max(1, hit.start)) {
                available -= lines[start - 2].length() + 1;
                if (available < 0) {
                    limited = true;
                    break;
                }
                start--;
            }
            add(hit.path, lines, start, hit.end, hit.hint);
            return true;
        }

        private void add(String path, String[] lines, int first, int last, String hint) {
            int start = Math.max(1, first);
            int end = Math.min(lines.length, last);
            StringBuilder text = new StringBuilder();
            int line = start;
            for (; line <= end; line++) {
                String row = lines[line - 1];
                if (SECRET.matcher(row).find()) row = "[redacted]";
                if (text.length() + row.length() + 1 > Math.min(3500, MAX_EVIDENCE_CHARS - chars)) {
                    limited = true;
                    break;
                }
                if (line > start) text.append('\n');
                text.append(row);
            }
            if (line == start) return;
            ReviewCodeSnippet snippet = new ReviewCodeSnippet();
            snippet.setTitle(id + " " + path + "@" + ref + " " + hint);
            snippet.setStartLine(start);
            snippet.setEndLine(line - 1);
            snippet.setContent(text.toString());
            target.getRelatedSnippets().add(snippet);
            chars += text.length();
            count++;
        }
    }
}
