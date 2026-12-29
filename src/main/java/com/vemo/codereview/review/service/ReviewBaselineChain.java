package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.JavaToken;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.vemo.codereview.review.service.ReviewControlFlowAnalyzer.Methods;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Static witnesses for an already paired anchor. Neither a dispatch proof nor a new comment location. */
final class ReviewBaselineChain {
    private static final Pattern EFFECT = Pattern.compile(
        "(?:publish|send|emit|notify|post|dispatch|write|save|insert|update|delete|commit|create|claim|mark)(?:[A-Z_].*)?");
    private static final Pattern UNSAFE = Pattern.compile("(?i)[a-f0-9]{24}|[\\p{C}\\p{Zl}\\p{Zp}]");
    private final ReviewRepositoryQueries repository;

    ReviewBaselineChain(ReviewRepositoryQueries repository) {
        this.repository = repository;
    }

    static final class Packet {
        final String text;
        final Map<Integer, String> lines;
        final Map<String, String> external;
        final boolean complete;

        private Packet(Walk walk) {
            text = walk.text.toString();
            lines = walk.lines;
            external = walk.external;
            complete = !text.isEmpty() && walk.complete;
        }
    }

    Packet collect(String oldPath, CallableDeclaration<?> site, int anchor, int budget) {
        return new Walk(oldPath, "B", budget).collect(site, anchor);
    }

    Packet collectHead(String path, CallableDeclaration<?> site, int anchor, int budget) {
        return new Walk(path, "H", budget).collect(site, anchor);
    }

    private final class Walk {
        private final String root;
        private final String side;
        private final int budget;
        private final StringBuilder text = new StringBuilder();
        private final Map<Integer, String> lines = new LinkedHashMap<>();
        private final Map<String, String> external = new LinkedHashMap<>();
        private final Map<String, CompilationUnit> units = new HashMap<>();
        private final Map<CompilationUnit, String> labels = new IdentityHashMap<>();
        private final Set<MethodDeclaration> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        private int remaining = 40;
        private boolean complete = true;

        Walk(String root, String side, int budget) {
            this.root = root;
            this.side = side;
            this.budget = Math.min(3200, budget);
        }

        Packet collect(CallableDeclaration<?> site, int anchor) {
            try {
                if (budget < 64 || root == null || !root.endsWith(".java") || site == null || !site.isMethodDeclaration()
                        || !(site.getParentNode().orElse(null) instanceof TypeDeclaration)
                        || anchor < line(site) || anchor > site.getEnd().get().line) return new Packet(this);
                MethodDeclaration method = site.asMethodDeclaration();
                labels.put(site.findCompilationUnit().get(), side);
                seen.add(method);
                caller(method, 0);
                descend(method, anchor, 0);
            } catch (RuntimeException | StackOverflowError unsupported) {
                complete = false;
            }
            return new Packet(this);
        }

        // A sibling arm can produce an externally visible effect and return before reaching the changed guard.
        private void caller(MethodDeclaration target, int depth) {
            if (depth >= 2) {
                complete = false;
                return;
            }
            TypeDeclaration<?> type = (TypeDeclaration<?>) target.getParentNode().get();
            List<MethodDeclaration> methods = new ArrayList<>(type.getMethods());
            if (methods.size() > 512) {
                complete = false;
                return;
            }
            methods.sort(Comparator.comparing(MethodDeclaration::isPrivate));
            for (MethodDeclaration entry : methods) {
                if (seen.contains(entry)) continue;
                for (MethodCallExpr call : entry.findAll(MethodCallExpr.class)) {
                    if (!call.getNameAsString().equals(target.getNameAsString()) || !direct(entry, call)
                            || !self(call) || Methods.resolve(type, entry, call) != target) continue;
                    int at = line(call.getName());
                    if (!append(entry, side + at + " -> " + side + line(target.getName()), at)) continue;
                    seen.add(entry);
                    if (entry.isPrivate()) caller(entry, depth + 1);
                    List<MethodCallExpr> effects = entry.findAll(MethodCallExpr.class);
                    effects.sort(Comparator.comparingInt(c -> c.getNameAsString().startsWith("create") ? 1 : 0));
                    for (MethodCallExpr effect : effects) {
                        int row = line(effect.getName());
                        if (row < at && lines.containsKey(row) && EFFECT.matcher(effect.getNameAsString()).matches()
                                && direct(entry, effect) && self(effect)) {
                            follow(entry, effect, 1);
                        }
                    }
                    return;
                }
            }
            if (target.isPrivate()) complete = false;
        }

        private void descend(MethodDeclaration method, int anchor, int depth) {
            List<MethodCallExpr> calls = method.findAll(MethodCallExpr.class);
            if (calls.size() > 128) {
                complete = false;
                return;
            }
            calls.sort(Comparator.comparingInt((MethodCallExpr c) -> self(c) ? 0 : 1)
                .thenComparingInt(c -> anchor > 0 ? Math.abs(line(c.getName()) - anchor)
                    : EFFECT.matcher(c.getNameAsString()).matches() || c.getNameAsString().equals(method.getNameAsString()) ? 0 : 1));
            for (MethodCallExpr call : calls) {
                if (!direct(method, call)) continue;
                if (anchor > 0 && Math.abs(line(call.getName()) - anchor) > 6) {
                    complete = false;
                    continue;
                }
                follow(method, call, depth);
            }
        }

        private void follow(MethodDeclaration method, MethodCallExpr call, int depth) {
            if (depth >= 5 || seen.size() >= 8 || --remaining < 0 || text.length() + 64 > budget) {
                complete = false;
                return;
            }
            TypeDeclaration<?> type = (TypeDeclaration<?>) method.getParentNode().get();
            boolean qualified = !self(call);
            boolean className = false;
            if (qualified) {
                Expression scope = call.getScope().get();
                if (!scope.isNameExpr()) {
                    complete = false;
                    return;
                }
                String name = Methods.typeOf(method, scope);
                className = name == null;
                if (className) name = scope.asNameExpr().getNameAsString();
                if (!type.getNameAsString().equals(name)) type = lookup(method.findCompilationUnit().get(), name);
            }
            MethodDeclaration target = type == null ? null : resolve(type, method, call);
            if (target == null || !target.getBody().isPresent() || (className && !target.isStatic())
                    || (target.isPrivate() && type != method.getParentNode().get()) || !seen.add(target)) {
                complete = false;
                return;
            }
            String from = labels.get(method.findCompilationUnit().get()) + line(call.getName());
            String to = labels.get(target.findCompilationUnit().get()) + line(target.getName());
            if (append(target, from + " -> " + to, 0)) descend(target, 0, depth + 1);
        }

        private TypeDeclaration<?> lookup(CompilationUnit from, String name) {
            if (repository == null || !name.matches("[A-Z][A-Za-z0-9_$]{0,99}")) return null;
            String qualified = null;
            for (ImportDeclaration imported : from.getImports()) {
                if (imported.isAsterisk() || !imported.getNameAsString().endsWith("." + name)) continue;
                if (qualified != null || imported.isStatic()) return null;
                qualified = imported.getNameAsString();
            }
            if (qualified == null) qualified = from.getPackageDeclaration()
                .map(p -> p.getNameAsString() + ".").orElse("") + name;
            if (qualified.startsWith("java.") || qualified.startsWith("javax.")) return null;
            String suffix = qualified.replace('.', '/') + ".java";
            String path = null;
            for (String candidate : "B".equals(side) ? repository.basePaths() : repository.headPaths()) {
                if (!candidate.equals(suffix) && !candidate.endsWith("/" + suffix)) continue;
                if (path != null) return null;
                path = candidate;
            }
            if (path == null || path.equals(root) || UNSAFE.matcher(path).find()) return null;
            if (!units.containsKey(path)) {
                if (units.size() == 2) return null;
                units.put(path, null);
                String source = "B".equals(side) ? repository.readBaseSource(path, null) : repository.readHeadSource(path);
                if (source == null || source.length() > 300000) return null;
                ParseResult<CompilationUnit> parsed = new JavaParser(new ParserConfiguration()
                    .setAttributeComments(false).setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE)).parse(source);
                if (!parsed.isSuccessful() || !parsed.getResult().isPresent()) return null;
                CompilationUnit unit = parsed.getResult().get();
                units.put(path, unit);
                labels.put(unit, ("B".equals(side) ? "X" : "XH") + units.size() + ":");
            }
            CompilationUnit unit = units.get(path);
            if (unit == null) return null;
            TypeDeclaration<?> match = null;
            for (TypeDeclaration<?> type : unit.getTypes()) {
                if (!qualified.equals(type.getFullyQualifiedName().orElse(null))) continue;
                if (match != null) return null;
                match = type;
            }
            return match;
        }

        private boolean append(MethodDeclaration method, String edge, int callerLine) {
            CompilationUnit unit = method.findCompilationUnit().get();
            String label = labels.get(unit);
            boolean local = side.equals(label);
            StringBuilder section = new StringBuilder();
            if (!local && external.keySet().stream().noneMatch(key -> key.startsWith(label))) {
                for (Map.Entry<String, CompilationUnit> entry : units.entrySet()) {
                    if (entry.getValue() == unit) section.append(label).append(' ').append(entry.getKey()).append('\n');
                }
            }
            if (callerLine > 0) section.append(method.getNameAsString()).append(' ');
            section.append(edge).append('\n');
            int start = callerLine > 0 ? Math.max(line(method), callerLine - 32) : line(method);
            int end = callerLine > 0 ? Math.min(method.getEnd().get().line, callerLine + 9) : method.getEnd().get().line;
            if (start != line(method) || end != method.getEnd().get().line) complete = false;
            Map<Integer, StringBuilder> rows = new LinkedHashMap<>();
            for (JavaToken token : method.getTokenRange().get()) {
                int n = token.getRange().get().begin.line;
                if (n > end) break;
                if (n < start || token.getCategory().isComment() || token.getCategory().isEndOfLine()) continue;
                String value = token.getText();
                if (token.getCategory().isLiteral() && (value.startsWith("\"") || value.startsWith("'"))) value = "<literal>";
                rows.computeIfAbsent(n, k -> new StringBuilder()).append(value);
            }
            Map<Integer, String> visible = new LinkedHashMap<>();
            int body = line(method.getBody().get());
            int previous = line(method) - 1;
            Map<Integer, Integer> logs = new HashMap<>();
            for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
                if (call.getParentNode().orElse(null) instanceof ExpressionStmt && call.getScope().isPresent()
                        && call.getScope().get().isNameExpr()
                        && call.getScope().get().asNameExpr().getNameAsString().matches("log|logger")
                        && call.getNameAsString().matches("info|warn|error|debug|trace"))
                    logs.put(line(call), call.getEnd().get().line);
            }
            int logEnd = -1;
            for (Map.Entry<Integer, StringBuilder> entry : rows.entrySet()) {
                int number = entry.getKey();
                String row = entry.getValue().toString().trim().replace('\t', ' ');
                if (row.isEmpty()) continue;
                if (row.startsWith("log.") || row.startsWith("logger.")) logEnd = logs.getOrDefault(number, logEnd);
                if (number <= logEnd) {
                    complete = false;
                    continue;
                }
                if (row.length() > 360 || UNSAFE.matcher(row).find() || !ReviewRepositoryQueries.sanitizeLine(row).equals(row)) {
                    complete = false;
                    continue;
                }
                if (number > previous + 1) section.append("...\n");
                previous = number;
                section.append(label).append(number).append('|').append(row).append('\n');
                if (number < body) continue;
                String code = number == body ? row.substring(row.indexOf('{') + 1) : row;
                if (code.replace("<literal>", "").matches(".*[\\p{L}\\d_$].*")) visible.put(number, row);
            }
            if (previous < method.getEnd().get().line) section.append("...\n");
            if (text.length() + section.length() > budget || visible.isEmpty()
                    || (callerLine > 0 && !visible.containsKey(callerLine))) {
                complete = false;
                return false;
            }
            text.append(section);
            if (local) lines.putAll(visible);
            else visible.forEach((n, code) -> external.put(label + n, code));
            return true;
        }
    }

    private static boolean self(MethodCallExpr call) {
        return !call.getScope().isPresent() || (call.getScope().get().isThisExpr()
            && !call.getScope().get().asThisExpr().getTypeName().isPresent());
    }

    private static boolean direct(MethodDeclaration method, MethodCallExpr call) {
        Node child = call;
        while (child != method) {
            Node parent = child.getParentNode().orElse(null);
            if (parent == null || parent instanceof LambdaExpr || (parent instanceof CallableDeclaration && parent != method))
                return false;
            if (parent instanceof IfStmt) {
                IfStmt branch = (IfStmt) parent;
                if (branch.getCondition().isBooleanLiteralExpr() && child != branch.getCondition()
                        && branch.getCondition().asBooleanLiteralExpr().getValue() != (child == branch.getThenStmt())) return false;
            }
            child = parent;
        }
        return true;
    }

    // Unknown argument types can only be ignored at positions identical in all applicable signatures.
    private static MethodDeclaration resolve(TypeDeclaration<?> type, MethodDeclaration caller, MethodCallExpr call) {
        MethodDeclaration resolved = Methods.resolve(type, caller, call);
        int count = call.getArguments().size();
        if (resolved != null || count > 16) return resolved;
        List<MethodDeclaration> candidates = new ArrayList<>();
        for (MethodDeclaration candidate : type.getMethodsByName(call.getNameAsString())) {
            int last = candidate.getParameters().size() - 1;
            if (last >= 0 && (last + 1 == count || last <= count && candidate.getParameter(last).isVarArgs()))
                candidates.add(candidate);
        }
        if (candidates.size() < 2 || candidates.size() > 16) return null;
        String[] actual = new String[count];
        for (int i = 0; i < count; i++) actual[i] = argumentType(caller, call.getArgument(i));
        for (MethodDeclaration candidate : candidates) {
            boolean exact = true;
            for (int i = 0; i < count; i++) {
                String expected = parameterType(candidate, i);
                if (actual[i] == null) {
                    for (MethodDeclaration other : candidates)
                        if (!parameterType(other, i).equals(expected)) return null;
                } else if (!expected.equals(actual[i])) exact = false;
            }
            if (!exact) continue;
            if (resolved != null) return null;
            resolved = candidate;
        }
        return resolved;
    }

    private static String parameterType(MethodDeclaration method, int index) {
        return method.getParameter(Math.min(index, method.getParameters().size() - 1)).getType().asString();
    }

    private static String argumentType(MethodDeclaration caller, Expression expr) {
        if (expr.isConditionalExpr()) {
            String a = argumentType(caller, expr.asConditionalExpr().getThenExpr());
            return a != null && a.equals(argumentType(caller, expr.asConditionalExpr().getElseExpr())) ? a : null;
        }
        if (expr.isArrayAccessExpr()) {
            String array = Methods.typeOf(caller, expr.asArrayAccessExpr().getName());
            return array != null && array.endsWith("[]") ? array.substring(0, array.length() - 2) : null;
        }
        return Methods.typeOf(caller, expr);
    }

    private static int line(Node node) {
        return node.getBegin().get().line;
    }
}
