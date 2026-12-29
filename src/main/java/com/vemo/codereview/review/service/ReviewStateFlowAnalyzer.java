package com.vemo.codereview.review.service;

import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload.Change;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;

/** Lexical leads across incomplete Java patches. No repository reads or control-flow claims. */
public final class ReviewStateFlowAnalyzer {
    private static final int MAX_CHARS = 4500;
    private static final int MAX_FACTS_PER_FILE = 48;
    private static final int MAX_FILES = 128;
    private static final int MAX_PATCH_CHARS = 256 * 1024;
    private static final String NOTICE = "跨文件候选证据（仅新增行，引号内容已遮蔽）。共享符号可能同名，邻近行仅供参考，"
        + "调用关系和可达性未证实，不能按文件顺序推断执行时序。请结合原始 diff 核实，未列出不代表不存在。";
    private static final Pattern JAVA = Pattern.compile(
        "(?:[\\p{L}\\d_@-][\\p{L}\\d_@. -]*/)*[\\p{L}\\d_@-][\\p{L}\\d_@. -]*\\.java");
    private static final Pattern PRIVATE_PATH = Pattern.compile(
        "(?i)(?:^|/)(?:configs?|configuration|vendor|env|environment)(?:/|$)|\\.config\\.|\\.env\\.|config(?:uration)?\\.java$");
    private static final Pattern PRIVATE_DATA = Pattern.compile(
        "(?i)password|passwd|token|api[_-]?key|private[_-]?key|access[_-]?key|secret|credential|authorization|bearer"
        + "|[a-f\\d]{24}|\\d{9}|[a-z\\d_]{65}|\\p{Cf}|\\p{Zl}|\\p{Zp}|[\\p{Cc}&&[^\\t]]");
    private static final Pattern DECLARATION = Pattern.compile(
        "^(?:(?:public|protected|private|static|final|synchronized)\\s+)+[\\w.<>?, ]+\\s+\\w+\\s*\\(");
    private static final Pattern WRITE = Pattern.compile(
        "\\b(?:set|mark|update|transition|change|persist|save|insert|delete|remove|compareAndSet)(?:[A-Z]\\w*)?\\s*\\("
        + "|(?:^|\\.)[a-zA-Z_]\\w*\\s*=(?!=)|\\b(?:state|status|phase|stage)\\s*=(?!=)");
    private static final Pattern GUARD = Pattern.compile("\\b(?:if|switch)\\s*\\(");
    private static final Pattern EXIT = Pattern.compile("\\b(?:return|break|continue|throw)\\b");
    private static final Pattern EFFECT = Pattern.compile(
        "\\b(?:send|publish|dispatch|emit|enqueue|post|submit|execute|notify|invoke|upload|schedule|call|request)"
        + "(?:[A-Z]\\w*)?\\s*\\(|\\b\\w*(?:Client|Gateway|Producer|Publisher)\\.\\w+\\s*\\(");
    private static final Pattern FAILURE = Pattern.compile("\\b(?:catch|finally|throw)\\b");
    private static final Pattern RECOVERY = Pattern.compile(
        "\\b(?:retry|rollback|rollBack|recover|fail|compensate|cancel|onError|onFailure|reset)(?:[A-Z]\\w*)?\\s*\\(");
    private static final Pattern SYMBOL = Pattern.compile("\\b[A-Za-z_]\\w*(?:\\.[A-Z][A-Z0-9_]+\\b)?");
    private static final Pattern ACCESSOR = Pattern.compile("^(?:get|set|is)([A-Z])(\\w*)$");
    private static final Pattern GENERIC = Pattern.compile(
        "if|else|switch|return|break|continue|finally|catch|throw|throws|new|this|super|true|false|null|void|boolean|int|long"
        + "|String|Integer|Boolean|Long|Objects|Object|Exception|RuntimeException|equals|equalsIgnoreCase|valueOf|name|toString"
        + "|get|set|put|add|contains|isEmpty|empty|size|length|value|data|result|item|entity|record|state|status|phase|stage"
        + "|send|publish|dispatch|submit|save|update|insert|persist|remove|delete|execute|notify|retry|reset|cancel|rollback"
        + "|enqueue|emit|invoke|post|schedule|mark|transition|call|change|upload|compareAndSet|recover|fail|onError|onFailure"
        + "|client|service|mapper|repository|repo|event|message|request|response|error|exception|log|logger");
    private final ChangeReviewFilter filter = new ChangeReviewFilter();
    private final DiffHunkParser parser = new DiffHunkParser();

    public String analyze(ReviewExecutionContext context) {
        GitLabChangesPayload payload = context == null ? null : context.getMergeRequestChanges();
        if (payload == null || payload.getChanges() == null || payload.getChanges().size() < 2) return "";
        TreeMap<String, String> patches = new TreeMap<>();
        for (Change change : payload.getChanges()) {
            if (allowed(change, context.getSupportedFileExtensions())) {
                patches.putIfAbsent(change.getNewPath(), change.getDiff());
                if (patches.size() > MAX_FILES) patches.pollLastEntry();
            }
        }
        if (patches.size() < 2) return "";
        Map<String, Group> groups = new LinkedHashMap<>();
        Map<String, List<Fact>> files = new LinkedHashMap<>();
        int remaining = 4 * MAX_PATCH_CHARS;
        for (Map.Entry<String, String> patch : patches.entrySet()) {
            if (patch.getValue().length() > remaining) continue;
            remaining -= patch.getValue().length();
            List<Fact> facts = collect(patch.getKey(), patch.getValue());
            files.put(patch.getKey(), facts);
            for (Fact fact : facts) {
                for (String key : symbols(fact.code)) groups.computeIfAbsent(key, Group::new).add(fact);
            }
        }
        return render(groups, files);
    }

    private boolean allowed(Change change, String extensions) {
        if (change == null || change.getDiff() == null || change.getDiff().length() > MAX_PATCH_CHARS
            || change.hasSuppressedDiff() || Boolean.TRUE.equals(change.getGeneratedFile())
            || Boolean.TRUE.equals(change.getRenamedFile()) || Boolean.TRUE.equals(change.getDeletedFile())) return false;
        String path = change.getNewPath();
        return path != null && path.length() <= 320 && !path.contains("..") && JAVA.matcher(path).matches()
            && (change.getOldPath() == null || path.equals(change.getOldPath())
                || (Boolean.TRUE.equals(change.getNewFile()) && "/dev/null".equals(change.getOldPath())))
            && !PRIVATE_PATH.matcher(path).find() && !PRIVATE_DATA.matcher(path).find() && filter.permitsSourcePath(path, extensions);
    }

    private List<Fact> collect(String path, String diff) {
        List<DiffHunkParser.Hunk> hunks = parser.parseHunks(diff);
        if (hunks.stream().anyMatch(h -> !h.isComplete())) return Collections.emptyList();
        List<Fact> facts = new ArrayList<>();
        for (DiffHunkParser.Hunk hunk : hunks) {
            CodeMask mask = new CodeMask();
            Fact guard = null;
            for (DiffHunkParser.Line line : hunk.getLines()) {
                if (line.getKind() == DiffHunkParser.Kind.DELETED) continue;
                String code = mask.apply(line.getContent());
                if (line.getKind() != DiffHunkParser.Kind.ADDED || code.isEmpty() || DECLARATION.matcher(code).find()) {
                    guard = null;
                    continue;
                }
                if (guard != null && EXIT.matcher(code).lookingAt()) {
                    guard.role = Role.EARLY;
                    guard.exit = "\n" + path + ":" + line.getNewLine() + " [退出语句] " + code;
                    guard = null;
                    continue;
                }
                guard = null;
                Role role;
                if (GUARD.matcher(code).find()) role = EXIT.matcher(code).find() ? Role.EARLY : Role.GUARD;
                else if (FAILURE.matcher(code).find()) role = Role.FAILURE;
                else if (RECOVERY.matcher(code).find()) role = Role.RECOVERY;
                else if (WRITE.matcher(code).find()) role = Role.WRITE;
                else if (EFFECT.matcher(code).find()) role = Role.EFFECT;
                else continue;
                Fact fact = new Fact(path, hunk.getNewStart(), line.getNewLine(), code, role);
                if (role == Role.GUARD && (code.endsWith("{") || code.endsWith(")"))) guard = fact;
                facts.add(fact);
                if (facts.size() >= MAX_FACTS_PER_FILE) return facts;
            }
        }
        return facts;
    }

    private Set<String> symbols(String code) {
        Set<String> keys = new LinkedHashSet<>();
        Matcher symbols = SYMBOL.matcher(code);
        while (symbols.find() && keys.size() < 10) {
            String key = symbols.group();
            Matcher accessor = ACCESSOR.matcher(key);
            if (accessor.matches()) key = Character.toLowerCase(accessor.group(1).charAt(0)) + accessor.group(2);
            if (key.length() > 2 && !GENERIC.matcher(key).matches()) keys.add(key);
            // Distinct values of one enum can describe the write and the recovery path.
            int dot = key.indexOf('.');
            if (dot > 2 && Character.isUpperCase(key.charAt(0)) && keys.size() < 10) keys.add(key.substring(0, dot));
        }
        return keys;
    }

    private String render(Map<String, Group> groups, Map<String, List<Fact>> files) {
        List<Group> ranked = new ArrayList<>();
        for (Group group : groups.values()) {
            if (group.anchors.size() > 1 && (group.write || group.guard)) ranked.add(group);
        }
        ranked.sort(Comparator.comparingInt(Group::score).reversed());
        StringBuilder out = new StringBuilder();
        Set<Fact> shown = new HashSet<>();
        for (Group group : ranked) {
            List<Fact> anchors = new ArrayList<>();
            Fact reference = null;
            for (Fact anchor : group.anchors.values()) {
                if (shown.contains(anchor)) {
                    if (reference == null || anchor.role.priority > reference.role.priority) reference = anchor;
                } else {
                    anchors.add(anchor);
                }
                if (anchors.size() >= 4) break;
            }
            if (anchors.isEmpty()) continue;
            StringBuilder block = new StringBuilder("\n共享符号 ").append(group.key);
            // A previously displayed write can connect a guard and a sender through different symbols.
            if (reference != null) block.append("（另见 ").append(reference.path).append(':').append(reference.line).append('）');
            for (Fact anchor : anchors) block.append(anchor.render());
            if (out.length() + block.length() + (out.length() == 0 ? NOTICE.length() : 0) > MAX_CHARS) continue;
            if (out.length() == 0) out.append(NOTICE);
            out.append(block);
            shown.addAll(anchors);
            for (Fact anchor : anchors) {
                Set<Role> roles = EnumSet.of(anchor.role);
                int writes = anchor.role == Role.WRITE ? 1 : 0;
                for (Fact near : files.get(anchor.path)) {
                    if (near.hunk != anchor.hunk || Math.abs(near.line - anchor.line) > 10 || shown.contains(near)) continue;
                    // Keep more than one write so a compensating transition isn't hidden by its predecessor.
                    if (near.role == Role.WRITE) {
                        if (++writes > 3) continue;
                    } else if (!roles.add(near.role)) continue;
                    String row = near.render();
                    if (out.length() + row.length() > MAX_CHARS) break;
                    out.append(row);
                    shown.add(near);
                }
            }
        }
        return out.toString();
    }

    @RequiredArgsConstructor
    private static final class Group {
        private final String key;
        private final Map<String, Fact> anchors = new LinkedHashMap<>();
        private boolean write;
        private boolean guard;
        private boolean exit;

        void add(Fact fact) {
            write |= fact.role == Role.WRITE;
            guard |= fact.role == Role.GUARD || fact.role == Role.EARLY;
            exit |= fact.role == Role.EARLY;
            Fact previous = anchors.get(fact.path);
            if (previous == null || fact.role.priority > previous.role.priority) anchors.put(fact.path, fact);
        }

        int score() {
            return (write ? 8 : 0) + (guard ? 8 : 0) + (exit ? 4 : 0) + (key.contains(".") ? 2 : 0);
        }
    }

    @RequiredArgsConstructor
    private enum Role {
        EARLY("条件守卫/提前退出", 3), WRITE("状态写入", 2), GUARD("条件守卫", 1),
        FAILURE("异常/恢复", 0), RECOVERY("失败处理", 0), EFFECT("外部副作用", 0);

        private final String label;
        private final int priority;
    }

    private static final class Fact {
        private final String path;
        private final int hunk;
        private final int line;
        private final String code;
        private Role role;
        private String exit = "";

        Fact(String path, int hunk, int line, String code, Role role) {
            this.path = path;
            this.hunk = hunk;
            this.line = line;
            this.code = code;
            this.role = role;
        }

        String render() {
            return "\n" + path + ":" + line + " [" + role.label + "] " + code + exit;
        }
    }

    /** Remove all quoted values and comments before classifying or matching identifiers. */
    private static final class CodeMask {
        private boolean comment;
        private boolean textBlock;

        String apply(String line) {
            StringBuilder clean = new StringBuilder();
            char quote = 0;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (comment) {
                    if (line.startsWith("*/", i)) {
                        comment = false;
                        i++;
                    }
                } else if (quote != 0) {
                    if (c == '\\') i++;
                    else if (c == quote) quote = 0;
                } else if (line.startsWith("\"\"\"", i)) {
                    textBlock = !textBlock;
                    i += 2;
                } else if (!textBlock) {
                    if (line.startsWith("//", i)) break;
                    if (line.startsWith("/*", i)) {
                        comment = true;
                        i++;
                        clean.append(' ');
                    } else if (c == '"' || c == '\'') {
                        quote = c;
                        clean.append('…');
                    } else {
                        clean.append(c);
                    }
                }
            }
            if (clean.length() > 512 || quote != 0 || PRIVATE_DATA.matcher(clean).find()) return "";
            String code = clean.toString().trim().replaceAll("\\s+", " ");
            return code.length() > 200 || code.startsWith("*") || code.contains("\\") ? "" : code;
        }
    }
}
