package com.vemo.codereview.review.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;

/** Target one declaration, never an unbounded name search across the repository. */
@RequiredArgsConstructor
final class ReviewVerificationEvidence {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z_$][a-zA-Z0-9_$]{0,99}");
    private final ReviewRepositoryQueries repository;
    private final JavaParser parser = new JavaParser(new ParserConfiguration().setAttributeComments(false));
    private final Map<String, Source> sources = new HashMap<>();
    private final DiffHunkParser diffs = new DiffHunkParser();

    Packet collect(List<PromptFilePayload> files, ReviewCommentDraft claim, JsonNode gap) {
        String path = claim.getFilePath();
        if (!path.endsWith(".java") || claim.getMessage().length() > 1400) return null;
        PromptFilePayload file = files.stream().filter(f -> path.equals(f.getFilePath())).findFirst().orElse(null);
        if (file == null || file.getDiffChunks() == null || "DELETED".equals(file.getChangeType())) return null;
        boolean fallback = gap.isMissingNode();
        String kind = fallback ? "BASE" : gap.path("kind").asText("");
        if (!Arrays.asList("BASE", "CALLER", "GUARD", "WRITE").contains(kind)) return null;
        boolean previous = "BASE".equals(kind);
        if (previous && "ADDED".equals(file.getChangeType())) return null;
        String owner = gap.path("owner").asText("");
        String method = gap.path("method").asText("");
        JsonNode arity = gap.path("arity");
        if (!fallback && (!NAME.matcher(owner).matches() || !NAME.matcher(method).matches()
                || (gap.has("arity") && (!arity.isInt() || arity.intValue() < 0)))) return null;

        int anchor = claim.getLine();
        Source head = source(path, false);
        if (head == null || anchor > head.lines.length) return null;
        String delta = patch(file, anchor, head.lines[anchor - 1]);
        if (delta == null) return null;
        MethodDeclaration changed = head.enclosing(anchor);
        String target;
        int count;
        if (fallback) {
            if (changed == null) return null;
            target = file.getOldPath() == null ? path : file.getOldPath();
            owner = simpleName(target);
            method = changed.getNameAsString();
            count = changed.getParameters().size();
        } else {
            if (previous && file.getOldPath() != null && owner.equals(simpleName(file.getOldPath()))) {
                target = file.getOldPath();
            } else {
                target = owner.equals(simpleName(path)) ? path : uniquePath(owner);
            }
            count = arity.asInt(-1);
        }
        if (target == null) return null;
        Source other = source(target, previous);
        if (other == null) return null;
        MethodDeclaration declaration = other.declaration(owner, method, count);
        if (declaration == null || declaration == changed || !declaration.getBody().isPresent()) return null;
        int start = declaration.getRange().get().begin.line;
        int end = declaration.getRange().get().end.line;
        boolean caller = "CALLER".equals(kind);
        int call = caller ? directCaller(head, changed, other, declaration) : -1;
        if (caller && call < 1) return null;
        int first = Math.max(1, anchor - 12);
        int last = Math.min(head.lines.length, anchor + 12);
        if (changed != null) {
            first = Math.max(first, changed.getRange().get().begin.line);
            last = Math.min(last, changed.getRange().get().end.line);
        }
        String site = numbered(head.lines, first, last);
        String supplement = end - start < 80 ? numbered(other.lines, start, end) : null;
        if (supplement == null) {
            int focus = caller ? call : focusLine(declaration, gap.path("focus").asText(""));
            if (focus < 1) return null;
            start = Math.max(start, focus - 14);
            end = Math.min(end, focus + 14);
            String excerpt = numbered(other.lines, start, end);
            if (excerpt == null) return null;
            supplement = "Partial method " + owner + "." + method + ", other guards unknown\n" + excerpt;
        }
        if (site == null || supplement == null || (!previous && other == head && first <= start && last >= end)) {
            return null;
        }
        if (!previous && !caller && changed != null) {
            // The missing guard may be reached through a helper outside the changed line window.
            for (MethodCallExpr link : head.unit.findAll(MethodCallExpr.class)) {
                if (!link.getNameAsString().equals(method) || !link.getName().getBegin().isPresent()
                        || link.getArguments().size() != declaration.getParameters().size()) continue;
                int line = link.getName().getBegin().get().line;
                if (line >= first && line <= last) break;
                String bridge = numbered(head.lines, Math.max(1, line - 6), Math.min(head.lines.length, line + 3));
                if (bridge != null && bridge.length() < 1200) {
                    site += "Possible call in the changed file (check receiver and guards):\n" + bridge;
                }
                break;
            }
        }
        return new Packet(delta, site, kind, target, supplement, other.lines, start, end);
    }

    // A new callee has no baseline of its own. Only borrow a changed, uniquely resolved
    // call site from this batch. The new callee remains the location of the claim.
    Entry changedCaller(List<PromptFilePayload> files, ReviewCommentDraft claim) {
        String path = claim.getFilePath();
        String owner = simpleName(path);
        List<PromptFilePayload> candidates = new ArrayList<>();
        for (PromptFilePayload file : files) {
            if (file == null || file.getFilePath() == null || file.getDiffChunks() == null
                    || path.equals(file.getFilePath()) || !file.getFilePath().endsWith(".java")) continue;
            if (diffs.evidenceAdditions(file.getDiffChunks()).values().stream()
                    .anyMatch(s -> s.contains(owner + "."))) candidates.add(file);
        }
        if (candidates.isEmpty() || candidates.size() > 3) return null;
        Source head = source(path, false);
        if (head == null) return null;
        MethodDeclaration target = head.enclosing(claim.getLine());
        if (target == null || !target.isStatic() || !target.getBody().isPresent()
                || head.declaration(owner, target.getNameAsString(), -1) != target) return null;
        String selector = owner + "." + target.getNameAsString() + "(";
        Entry match = null;
        for (PromptFilePayload file : candidates) {
            Map<Integer, String> additions = diffs.evidenceAdditions(file.getDiffChunks());
            for (Map.Entry<Integer, String> row : additions.entrySet()) {
                if (!row.getValue().contains(selector)) continue;
                if (match != null) return null;
                Source other = source(file.getFilePath(), false);
                if (other == null || !importsOwner(head, other, owner)) return null;
                int line = row.getKey();
                MethodDeclaration method = other.enclosing(line);
                if (method == null || directCaller(head, target, other, method) != line) return null;
                match = new Entry(file, line, target);
            }
        }
        return match;
    }

    private boolean importsOwner(Source head, Source caller, String owner) {
        String pkg = head.unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        String other = caller.unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
        return pkg.equals(other) || caller.unit.getImports().stream().anyMatch(i -> !i.isAsterisk()
            && !i.isStatic() && i.getNameAsString().equals(pkg + "." + owner));
    }

    @RequiredArgsConstructor
    static final class Entry {
        final PromptFilePayload file;
        final int line;
        final MethodDeclaration target;
    }

    MethodDeclaration changedMethod(PromptFilePayload file, int line) {
        Source head = source(file.getFilePath(), false);
        if (head == null || line < 1 || line > head.lines.length || patch(file, line, head.lines[line - 1]) == null)
            return null;
        return head.enclosing(line);
    }

    private int focusLine(MethodDeclaration declaration, String focus) {
        if (!NAME.matcher(focus).matches()) return -1;
        int found = -1;
        for (SimpleName name : declaration.findAll(SimpleName.class)) {
            if (!name.asString().equals(focus) || !name.getBegin().isPresent()) continue;
            int line = name.getBegin().get().line;
            if (found > 0 && line != found) return -1;
            found = line;
        }
        return found;
    }

    private int directCaller(Source head, MethodDeclaration changed, Source caller, MethodDeclaration entry) {
        if (changed == null || head.declaration(simpleName(head.path), changed.getNameAsString(),
                changed.getParameters().size()) != changed) return -1;
        if (!(entry.getParentNode().orElse(null) instanceof TypeDeclaration)) return -1;
        TypeDeclaration<?> type = (TypeDeclaration<?>) entry.getParentNode().get();
        // A known public entry may occur after the class-wide traversal budget.
        ReviewControlFlowAnalyzer.Methods methods = ReviewExperiment.baselineChain() && entry.isPublic()
            ? ReviewControlFlowAnalyzer.Methods.forEntry(type, entry) : new ReviewControlFlowAnalyzer.Methods(type);
        List<MethodCallExpr> calls = methods.calls.get(entry);
        if (calls == null || calls.isEmpty()) return -1;
        Map<String, String> scope = new LinkedHashMap<>();
        scope.put(head.path, head.text);
        scope.put(caller.path, caller.text);
        return new ReviewJavaCallerTrace(scope).find(head.path, changed.getNameAsString(), false, 32).stream()
            .filter(hit -> hit.rank == 0 && hit.path.equals(caller.path)
                && entry.findAll(MethodCallExpr.class, c -> c.getNameAsString().equals(changed.getNameAsString())
                    && c.getName().getBegin().map(p -> p.line == hit.line).orElse(false)).size() == 1
                && calls.stream().anyMatch(c -> c.getNameAsString().equals(changed.getNameAsString())
                    && c.getName().getBegin().map(p -> p.line == hit.line).orElse(false)
                    && c.getArguments().size() == changed.getParameters().size()))
            .mapToInt(hit -> hit.line).findFirst().orElse(-1);
    }

    private String simpleName(String path) {
        return path.substring(path.lastIndexOf('/') + 1).replaceFirst("\\.java$", "");
    }

    private String uniquePath(String owner) {
        String found = null;
        for (String path : repository.headPaths()) {
            if (!path.endsWith(".java") || !owner.equals(simpleName(path))) continue;
            if (found != null) return null;
            found = path;
        }
        return found;
    }

    private Source source(String path, boolean previous) {
        String key = (previous ? "BASE:" : "HEAD:") + path;
        if (sources.containsKey(key)) return sources.get(key);
        String text = repository.verificationSource(path, previous);
        Source result = null;
        if (text != null) {
            try {
                com.github.javaparser.ParseResult<CompilationUnit> parsed = parser.parse(text);
                if (parsed.isSuccessful() && parsed.getResult().isPresent()) {
                    result = new Source(path, text, text.split("\n", -1), parsed.getResult().get());
                }
            } catch (RuntimeException ignored) {
                // Unparseable or redacted declarations do not justify a change in verdict.
            }
        }
        sources.put(key, result);
        return result;
    }

    private String patch(PromptFilePayload file, int anchor, String actual) {
        String selected = null;
        for (String chunk : file.getDiffChunks()) {
            if (chunk == null || chunk.contains("\n# commit ")) return null;
            List<DiffHunkParser.Hunk> hunks = diffs.parseHunks(chunk);
            if (hunks.isEmpty()) return null;
            for (DiffHunkParser.Hunk hunk : hunks) {
                if (!hunk.isComplete()) return null;
                List<DiffHunkParser.Line> lines = hunk.getLines();
                for (int i = 0; i < lines.size(); i++) {
                    DiffHunkParser.Line line = lines.get(i);
                    if (line.getKind() != DiffHunkParser.Kind.ADDED || line.getNewLine() != anchor) continue;
                    if (selected != null || !line.getContent().equals(actual) || actual.trim().isEmpty()) return null;
                    StringBuilder nearby = new StringBuilder();
                    for (int j = Math.max(0, i - 6); j <= Math.min(i + 4, lines.size() - 1); j++) {
                        DiffHunkParser.Line row = lines.get(j);
                        String content = ReviewRepositoryQueries.sanitizeLine(row.getContent());
                        if (content.length() > 350) return null;
                        if (row.getKind() == DiffHunkParser.Kind.DELETED) nearby.append('-').append(row.getOldLine());
                        else nearby.append(row.getKind() == DiffHunkParser.Kind.ADDED ? '+' : ' ').append(row.getNewLine());
                        nearby.append('|').append(content).append('\n');
                    }
                    selected = nearby.toString();
                }
            }
        }
        return selected;
    }

    private String numbered(String[] lines, int first, int last) {
        StringBuilder out = new StringBuilder();
        for (int i = first; i <= last; i++) {
            out.append(i).append('|').append(lines[i - 1]).append('\n');
            if (out.length() > 3600) return null;
        }
        return out.toString();
    }

    @RequiredArgsConstructor
    private static final class Source {
        final String path;
        final String text;
        final String[] lines;
        final CompilationUnit unit;

        MethodDeclaration enclosing(int line) {
            return unit.findAll(MethodDeclaration.class).stream().filter(method -> method.getRange().isPresent()
                && method.getRange().get().begin.line <= line && method.getRange().get().end.line >= line)
                .min(java.util.Comparator.comparingInt(m -> m.getRange().get().end.line - m.getRange().get().begin.line))
                .orElse(null);
        }

        MethodDeclaration declaration(String owner, String name, int arity) {
            TypeDeclaration<?> type = unit.getTypes().stream().filter(t -> t.getNameAsString().equals(owner))
                .findFirst().orElse(null);
            if (type == null) return null;
            MethodDeclaration result = null;
            for (MethodDeclaration method : type.getMethodsByName(name)) {
                if (arity >= 0 && method.getParameters().size() != arity) continue;
                if (result != null || !method.getRange().isPresent()) return null;
                result = method;
            }
            return result;
        }
    }

    @RequiredArgsConstructor
    static final class Packet implements ReviewVerifier.Supplement {
        private final String delta;
        private final String site;
        private final String kind;
        private final String target;
        private final String supplement;
        private final String[] lines;
        private final int first;
        private final int last;

        @Override
        public void describe(ObjectNode out, ReviewCommentDraft claim) {
            out.put("file", claim.getFilePath()).put("line", claim.getLine()).put("claim", claim.getMessage())
                .put("patch", delta).put("headExcerpt", site).put("kind", kind)
                .put("supplementFile", target).put("side", "BASE".equals(kind) ? "BASE" : "HEAD")
                .put("supplement", supplement);
            if ("LINKED".equals(claim.getMappingStatus())) out.put("oldLine", claim.getOldLine());
        }

        @Override
        public boolean supports(JsonNode verdict) {
            if (!verdict.path("line").isInt() || !verdict.path("quote").isTextual()) return false;
            int line = verdict.get("line").intValue();
            if (line < first || line > last) return false;
            String code = lines[line - 1].trim();
            return code.length() >= 5 && !code.startsWith("//") && !code.startsWith("/*") && !code.startsWith("*")
                && code.equals(verdict.get("quote").textValue().trim());
        }
    }
}
