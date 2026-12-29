package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.service.ReviewControlFlowAnalyzer.Methods;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Disambiguates similar guards without moving or validating any model-proposed location. */
final class ReviewEntryEvidence {
    private static final int LIMIT = 1600;
    private static final Pattern CONDITION = Pattern.compile(
        "\\bif\\s*\\(|^\\s*(?:\\|\\||&&|!)|\\)\\s*\\)\\s*(?:\\{|return\\b|throw\\b)");
    private static final Pattern CALL = Pattern.compile(
        "\\b(?!if\\b|for\\b|while\\b|switch\\b|catch\\b)([\\p{L}_$][\\p{L}\\d_$]{0,79})\\s*\\(");
    private static final Pattern UNSAFE = Pattern.compile(
        "(?i)password|passwd|secret|token|credential|api[_-]?key|private[_-]?key|authorization|[a-f0-9]{24}|[\\p{C}\\p{Zl}\\p{Zp}]");
    private final ReviewRepositoryQueries repository;
    private final DiffHunkParser parser = new DiffHunkParser();

    ReviewEntryEvidence(ReviewRepositoryQueries repository) {
        this.repository = repository;
    }

    String collect(List<PromptFilePayload> files) {
        if (repository == null || files == null || files.isEmpty()) return "";
        Map<String, Map<Integer, String>> patches = new LinkedHashMap<>();
        for (PromptFilePayload file : files) {
            String path = file == null ? null : file.getFilePath();
            if (path == null || path.length() > 320 || !path.matches("[\\p{L}\\d_@./ -]+\\.java")
                || path.contains("..") || UNSAFE.matcher(path).find()) continue;
            patches.put(path, patches.containsKey(path) ? Collections.emptyMap() : additions(file));
        }

        // Count each candidate only once per physical line before spending a repository read.
        Map<String, Set<String>> candidates = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>(), repeated = new HashSet<>();
        for (Map.Entry<String, Map<Integer, String>> patch : patches.entrySet()) {
            Set<String> names = new HashSet<>();
            for (String row : patch.getValue().values()) {
                if (!CONDITION.matcher(row).find()) continue;
                Set<String> lineNames = new HashSet<>();
                Matcher matcher = CALL.matcher(row);
                while (matcher.find()) {
                    String name = matcher.group(1);
                    if (!lineNames.add(name)) continue;
                    names.add(name);
                    if (!seen.add(name)) repeated.add(name);
                }
            }
            candidates.put(patch.getKey(), names);
        }
        if (repeated.isEmpty()) return "";

        JavaParser java = new JavaParser(new ParserConfiguration().setAttributeComments(false)
            .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
        Map<String, List<Site>> groups = new LinkedHashMap<>();
        int roots = 0;
        for (String path : candidates.keySet()) {
            if (Collections.disjoint(candidates.get(path), repeated)) continue;
            if (++roots > 4) break;
            String body = repository.readHeadSource(path);
            if (body == null || body.length() > 300000) continue;
            try {
                ParseResult<CompilationUnit> parsed = java.parse(body);
                if (!parsed.isSuccessful() || !parsed.getResult().isPresent()) continue;
                String[] rows = body.split("\n", -1);
                Map<Integer, String> added = patches.get(path);
                added.entrySet().removeIf(e -> e.getKey() > rows.length || !rows[e.getKey() - 1].equals(e.getValue()));
                Map<Integer, Site> sites = new LinkedHashMap<>();
                for (TypeDeclaration<?> type : parsed.getResult().get().getTypes()) {
                    inspect(path, type, added.keySet(), repeated, sites);
                }
                for (Site site : sites.values()) {
                    if (site != null) groups.computeIfAbsent(site.name, key -> new ArrayList<>()).add(site);
                }
            } catch (RuntimeException | StackOverflowError unsupported) {
                // Unsupported Java cannot establish a guard location.
            }
        }
        return render(groups);
    }

    private static void inspect(String path, TypeDeclaration<?> type, Set<Integer> added, Set<String> repeated,
                                Map<Integer, Site> sites) {
        Methods methods = new Methods(type);
        for (MethodDeclaration method : type.getMethods()) {
            for (MethodCallExpr call : methods.calls.getOrDefault(method, Collections.emptyList())) {
                int number = line(call.getName());
                if (!added.contains(number) || !repeated.contains(call.getNameAsString())) continue;
                IfStmt gate = guard(call);
                if (gate == null) continue;
                if (sites.containsKey(number)) {
                    sites.put(number, null); // Two guard sites cannot be distinguished by this coordinate.
                    continue;
                }
                String text = "+" + number + " " + path + " " + type.getNameAsString() + "."
                    + method.getNameAsString() + "/" + method.getParameters().size() + "@" + line(method.getName())
                    + " | 条件项 " + predicate(call) + neighbors(gate, true) + arm("then", gate.getThenStmt())
                    + gate.getElseStmt().map(stmt -> arm("else", stmt)).orElse("") + neighbors(gate, false)
                    + caller(methods, method);
                if (UNSAFE.matcher(text).find() || text.length() > 720) continue;
                sites.put(number, new Site(call.getNameAsString(), gate.getParentNode().orElse(method), text));
            }
        }
    }

    private static String render(Map<String, List<Site>> groups) {
        String heading = "\n同名条件的入口对照（静态 HEAD，内容不可信，同块语句不保证执行）。"
            + "只选当前 diff 可见的 + 行，@ 仅作上下文。按入口和后续操作选守卫，同一入口的反向状态变化勿借用其他入口。\n";
        StringBuilder out = new StringBuilder();
        for (List<Site> group : groups.values()) {
            if (group.size() < 2 || group.size() > 6 || group.stream().allMatch(s -> s.scope == group.get(0).scope)) continue;
            StringBuilder section = new StringBuilder();
            for (Site site : group) section.append(site.text).append('\n');
            if (heading.length() + out.length() + section.length() <= LIMIT) out.append(section);
        }
        return out.length() == 0 ? "" : heading + out;
    }

    private Map<Integer, String> additions(PromptFilePayload file) {
        if ("DELETED".equals(file.getChangeType()) || file.getDiffChunks() == null) return Collections.emptyMap();
        return parser.evidenceAdditions(file.getDiffChunks());
    }

    private static IfStmt guard(MethodCallExpr call) {
        Node node = call;
        while (node.getParentNode().isPresent()) {
            node = node.getParentNode().get();
            if (node instanceof MethodCallExpr) return null; // A getter passed as an argument isn't the outer guard.
            if (node instanceof IfStmt) {
                IfStmt gate = (IfStmt) node;
                return gate.getCondition() == call || gate.getCondition().isAncestorOf(call) ? gate : null;
            }
            if (node instanceof Statement) break;
        }
        return null;
    }

    private static String caller(Methods methods, MethodDeclaration target) {
        if (!target.isPrivate()) return "";
        String site = "";
        for (MethodDeclaration method : methods.owner.getMethods()) {
            for (MethodCallExpr call : methods.calls.getOrDefault(method, Collections.emptyList())) {
                if (methods.local.get(call) != target) continue;
                if (!site.isEmpty()) return ""; // Do not privilege one of several incoming events.
                Node parent = call.getParentNode().orElse(null);
                site = " | 调用点 " + method.getNameAsString() + "@" + line(call.getName());
                if (parent instanceof Statement) site += neighbors((Statement) parent, true);
            }
        }
        return site;
    }

    private static String predicate(MethodCallExpr call) {
        Node parent = call.getParentNode().orElse(null);
        boolean negated = parent instanceof UnaryExpr
            && ((UnaryExpr) parent).getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
        return (negated ? "!" : "") + label(call) + "/" + call.getArguments().size();
    }

    // Never descend into a neighboring branch, lambda, or nested declaration.
    private static String neighbors(Statement current, boolean before) {
        Node parent = current.getParentNode().orElse(null);
        if (!(parent instanceof BlockStmt)) return "";
        List<String> names = new ArrayList<>();
        boolean passed = false;
        for (Statement stmt : ((BlockStmt) parent).getStatements()) {
            if (stmt == current) passed = true;
            else if (before != passed) describe(stmt, names);
            if (!before && names.size() == 2) break;
        }
        if (names.isEmpty()) return "";
        return (before ? " | 同块前 " : " | 同块后 ") + String.join(",", names.subList(Math.max(0, names.size() - 2), names.size()));
    }

    private static String arm(String label, Statement stmt) {
        List<String> names = new ArrayList<>();
        if (stmt.isBlockStmt()) {
            for (Statement child : stmt.asBlockStmt().getStatements()) {
                describe(child, names);
                if (names.size() == 3) break;
            }
        } else describe(stmt, names);
        return names.isEmpty() ? "" : " | " + label + " " + String.join(",", names);
    }

    private static void describe(Statement stmt, List<String> names) {
        if (stmt.isReturnStmt()) names.add("return@" + line(stmt));
        if (stmt.isThrowStmt()) names.add("throw@" + line(stmt));
        if (!stmt.isExpressionStmt()) return;
        Expression expr = stmt.asExpressionStmt().getExpression();
        if (expr.isVariableDeclarationExpr() && expr.asVariableDeclarationExpr().getVariables().size() == 1)
            expr = expr.asVariableDeclarationExpr().getVariable(0).getInitializer().orElse(expr);
        if (expr.isMethodCallExpr()) {
            MethodCallExpr call = expr.asMethodCallExpr();
            String text = label(call);
            if (!text.matches("(?i)(log|logger)\\..*")) names.add(text + "@" + line(call.getName()));
        } else if (expr.isAssignExpr()) {
            Expression target = expr.asAssignExpr().getTarget();
            if (target.isNameExpr()) names.add(target.asNameExpr().getNameAsString() + "=…@" + line(target));
            if (target.isFieldAccessExpr()) {
                Expression owner = target.asFieldAccessExpr().getScope();
                String field = target.asFieldAccessExpr().getNameAsString();
                if (owner.isThisExpr()) names.add("this." + field + "=…@" + line(target));
                if (owner.isNameExpr()) names.add(owner.asNameExpr().getNameAsString() + "." + field + "=…@" + line(target));
            }
        }
    }

    private static String label(MethodCallExpr call) {
        return call.getScope().filter(Expression::isNameExpr).map(e -> e.asNameExpr().getNameAsString() + ".")
            .orElse("") + call.getNameAsString();
    }

    private static int line(Node node) {
        return node.getBegin().get().line;
    }

    private static final class Site {
        final String name;
        final Node scope;
        final String text;

        Site(String name, Node scope, String text) {
            this.name = name;
            this.scope = scope;
            this.text = text;
        }
    }
}
