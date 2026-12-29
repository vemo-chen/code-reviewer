package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.service.ReviewControlFlowAnalyzer.Methods;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;

/** Short forward paths from reachable changed methods. No subtyping or runtime dispatch is assumed. */
@RequiredArgsConstructor
final class ReviewCallEvidence {
    private static final int MAX_CHARS = 8000;
    private static final int MAX_FILES = 8;
    private static final Pattern BRANCH = Pattern.compile("\\b(if|catch|while|switch|throw)\\b");
    private static final Pattern CALL = Pattern.compile("\\w+\\.\\w+\\s*\\(");
    private final ReviewRepositoryQueries repository;
    private final DiffHunkParser hunks = new DiffHunkParser();
    private final JavaParser parser = new JavaParser();
    private final Map<String, CompilationUnit> units = new HashMap<>();
    private final Map<TypeDeclaration<?>, Methods> graphs = new IdentityHashMap<>();
    private final Map<String, String[]> lines = new HashMap<>();
    private final Set<String> batch = new HashSet<>();
    private final Set<String> visited = new HashSet<>();
    private final StringBuilder result = new StringBuilder();

    String collect(List<PromptFilePayload> files) {
        if (files == null) return "";
        try {
            return collectPaths(files);
        } catch (StackOverflowError ignored) {
            // A deeply nested dependency cannot supply reliable parser or path evidence.
            return "";
        }
    }

    private String collectPaths(List<PromptFilePayload> files) {
        List<Edge> work = new ArrayList<>();
        List<PromptFilePayload> roots = new ArrayList<>(files);
        for (PromptFilePayload file : files) batch.add(file.getFilePath());
        roots.sort(Comparator.comparingInt(this::rootPriority));
        for (PromptFilePayload file : roots) {
            String path = file.getFilePath();
            if (path == null || !path.endsWith(".java") || file.getDiffChunks() == null) continue;
            TreeSet<Integer> anchors = new TreeSet<>();
            for (String chunk : file.getDiffChunks()) {
                for (DiffHunkParser.Hunk hunk : hunks.parseHunks(chunk)) {
                    if (!hunk.isComplete()) continue;
                    for (DiffHunkParser.Line line : hunk.getLines()) {
                        if (line.getKind() == DiffHunkParser.Kind.ADDED
                                && (BRANCH.matcher(line.getContent()).find() || CALL.matcher(line.getContent()).find())) {
                            anchors.add(line.getNewLine());
                        }
                    }
                }
            }
            if (anchors.isEmpty()) continue;
            CompilationUnit unit = load(path);
            if (unit == null) continue;
            for (TypeDeclaration<?> type : unit.getTypes()) {
                for (MethodDeclaration method : type.getMethods()) {
                    if (!method.getRange().isPresent()) continue;
                    Integer anchor = anchors.ceiling(method.getRange().get().begin.line);
                    if (anchor != null && anchor <= method.getRange().get().end.line) {
                        enqueue(work, graph(type), path, method, anchor, 1);
                    }
                }
            }
            if (units.size() >= 3) break;
        }
        while (!work.isEmpty() && result.length() < MAX_CHARS && visited.size() < 32) {
            work.sort(Comparator.comparingInt(e -> e.priority));
            Edge edge = work.remove(0);
            CompilationUnit unit = load(edge.path);
            if (unit == null) continue;
            TypeDeclaration<?> type = unit.getTypes().stream()
                .filter(t -> t.getNameAsString().equals(edge.receiver)).findFirst().orElse(null);
            if (type == null) continue;
            MethodDeclaration target = Methods.resolve(type, edge.caller, edge.call);
            if (target == null || !target.getBody().isPresent() || !target.getRange().isPresent()
                || (target.isPrivate() && type != edge.caller.getParentNode().orElse(null))) continue;
            if (!visited.add(edge.path + "#" + target.getBegin().get())) continue;
            int start = target.getRange().get().begin.line;
            int end = target.getRange().get().end.line;
            StringBuilder excerpt = new StringBuilder("\n" + edge.from + " -> " + edge.path + ":" + start + "\n");
            String[] rows = lines.get(edge.path);
            for (int i = start; i <= end && i <= rows.length; i++) {
                String row = rows[i - 1];
                int from = i == start ? target.getBegin().get().column - 1 : 0;
                int to = i == end ? target.getEnd().get().column : row.length();
                if (from < 0 || from > to || to > row.length() || excerpt.length() + to - from > 1750) {
                    excerpt.append("...\n");
                    break;
                }
                excerpt.append(i).append(" ").append(row, from, to).append('\n');
            }
            if (result.length() + excerpt.length() > MAX_CHARS - 120) continue;
            result.append(excerpt);
            if (edge.depth < 2) enqueue(work, graph(type), edge.path, target, start, edge.depth + 1);
        }
        return result.length() == 0 ? "" :
            "Possible HEAD callees, untrusted excerpts. Confirm dispatch, guards and side effects before use.\n" + result;
    }

    private int rootPriority(PromptFilePayload file) {
        int priority = 3;
        if (file.getDiffChunks() == null) return priority;
        for (String patch : file.getDiffChunks()) {
            if (patch == null) continue;
            for (String row : patch.split("\n")) {
                if (!row.startsWith("+")) continue;
                String statement = row.substring(1).trim();
                if (statement.startsWith("||") || statement.startsWith("&&") || statement.startsWith("if (!")) return 0;
                if (BRANCH.matcher(row).find()) priority = 1;
                if (CALL.matcher(row).find()) priority = Math.min(priority, 2);
            }
        }
        return priority;
    }

    private CompilationUnit load(String path) {
        if (units.containsKey(path)) return units.get(path);
        if (units.size() >= MAX_FILES) return null;
        String source = repository.readHeadSource(path);
        CompilationUnit unit = null;
        if (source != null && source.length() <= 256 * 1024) {
            try {
                ParseResult<CompilationUnit> parsed = parser.parse(source);
                if (parsed.isSuccessful()) unit = parsed.getResult().orElse(null);
                if (unit != null) lines.put(path, source.split("\\r?\\n", -1));
            } catch (RuntimeException ignored) {
                // An unparseable dependency supplies no evidence.
            }
        }
        units.put(path, unit);
        return unit;
    }

    private Methods graph(TypeDeclaration<?> type) {
        return graphs.computeIfAbsent(type, Methods::new);
    }

    private void enqueue(List<Edge> work, Methods methods, String path, MethodDeclaration caller,
                         int anchor, int depth) {
        if (!methods.reachable.contains(caller)) return;
        for (MethodCallExpr call : methods.calls.get(caller)) {
            if (work.size() >= 96 || !call.getBegin().isPresent()) break;
            boolean local = !call.getScope().isPresent() || call.getScope().get().isThisExpr();
            if (local && !methods.local.containsKey(call)) continue;
            String type = local ? methods.owner.getNameAsString() : Methods.typeOf(caller, call.getScope().get());
            if (type == null) continue;
            String destination = local ? path : sourcePath(type);
            if (destination == null) continue;
            int line = call.getBegin().get().line;
            int priority = Math.min(80, Math.abs(anchor - line)) + (depth - 1) * 5;
            if (batch.contains(destination)) priority += local ? 9 : 20;
            if (call.getNameAsString().matches("(?i).*(?:key|identity|dedup|correlat).*")
                    || (type != null && type.matches(".*(?:Key|Identity|Dedup).*"))) priority -= 30;
            work.add(new Edge(path + ":" + line + " " + caller.getNameAsString(), destination,
                type, caller, call, depth, priority));
        }
    }

    private String sourcePath(String type) {
        String match = null;
        String name = type + ".java";
        for (String path : repository.headPaths()) {
            if (!path.equals(name) && !path.endsWith("/" + name)) continue;
            if (match != null) return null;
            match = path;
        }
        return match;
    }

    @RequiredArgsConstructor
    private static final class Edge {
        private final String from;
        private final String path;
        private final String receiver;
        private final MethodDeclaration caller;
        private final MethodCallExpr call;
        private final int depth;
        private final int priority;
    }
}
