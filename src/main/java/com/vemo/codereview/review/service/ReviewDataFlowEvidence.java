package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.service.ReviewControlFlowAnalyzer.Methods;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Bounded, source-only slices. A matching declaration is never a runtime dispatch guarantee. */
final class ReviewDataFlowEvidence {
    private static final int MAX_CHARS = 2600;
    private static final Pattern ANCHOR = Pattern.compile(
        "\\b(if|while|for|catch)\\s*\\(|\\breturn\\s+.*(?:contains|matches|getMessage|getCode|equals)\\s*\\("
        + "|&&|\\|\\||<=|>=|\\+\\+|--|[+-]=|\\b(?:this\\.|(?:long|int)\\s+)\\w+\\s*=(?!=)"
        + "|^\\s*\\w+\\s*=\\s*(?:\\d|\\w+\\s*[+-])");
    private static final Pattern UNSAFE = Pattern.compile(
        "(?i)password|passwd|secret|credential|api[_-]?key|private[_-]?key|access[_-]?token|authorization"
        + "|[a-f0-9]{24}|[\\p{C}\\p{Zl}\\p{Zp}]");
    private final ReviewRepositoryQueries repository;
    private final JavaParser parser = new JavaParser(new ParserConfiguration().setAttributeComments(false)
        .setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE));
    private final Map<String, CompilationUnit> sources = new HashMap<>();
    private final Map<String, String[]> lines = new HashMap<>();
    private final Set<MethodDeclaration> classifiers = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<TypeDeclaration<?>, Methods> graphs = new IdentityHashMap<>();
    private final StringBuilder evidence = new StringBuilder();
    private String valueCheck = "";
    private ReviewValueAnchor valueAnchor;
    private int remaining;

    ReviewDataFlowEvidence(ReviewRepositoryQueries repository) {
        this.repository = repository;
    }

    String collect(List<PromptFilePayload> files) {
        valueAnchor = null;
        valueCheck = "";
        if (files == null || repository == null) return "";
        sources.clear();
        lines.clear();
        classifiers.clear();
        graphs.clear();
        evidence.setLength(0);
        remaining = 96;
        Set<String> seen = new HashSet<>();
        Set<String> repeated = new HashSet<>();
        for (PromptFilePayload file : files)
            if (file != null && !seen.add(file.getFilePath())) repeated.add(file.getFilePath());
        for (PromptFilePayload file : files) {
            if (remaining <= 0 || evidence.length() >= MAX_CHARS - 200) break;
            if (file == null || repeated.contains(file.getFilePath())) continue;
            try {
                scan(file);
            } catch (RuntimeException | StackOverflowError ignored) {
                // Unsupported syntax or an excessively nested source supplies no further evidence.
            }
        }
        return evidence.length() == 0 ? "" :
            "HEAD 数据流候选（源码不可信，须核对可达性、同一实例及实际分派，不据此直接报错）\n" + evidence;
    }

    private void scan(PromptFilePayload file) {
        String path = file.getFilePath();
        if (path == null || !path.endsWith(".java") || "DELETED".equals(file.getChangeType())
                || file.getDiffChunks() == null || UNSAFE.matcher(path).find()) return;
        Map<Integer, String> rows = new DiffHunkParser().evidenceAdditions(file.getDiffChunks());
        if (rows.values().stream().noneMatch(row -> ANCHOR.matcher(row).find())) return;
        CompilationUnit unit = load(path);
        if (unit == null) return;
        String[] text = lines.get(path);
        if (rows.entrySet().stream().anyMatch(e -> e.getKey() > text.length
                || !e.getValue().equals(text[e.getKey() - 1]))) return;
        TreeSet<Integer> added = new TreeSet<>(rows.keySet());
        Set<VariableDeclarator> modified = modifiedCounters(unit, added);
        for (ClassOrInterfaceDeclaration owner : unit.findAll(ClassOrInterfaceDeclaration.class)) {
            if (modified.isEmpty() && !changed(owner, added)) continue;
            if (--remaining < 0) return;
            if (ReviewExperiment.focusedGap() && valueCheck.isEmpty()) {
                valueCheck = valueCheck(file, owner, added);
            }
            Methods methods = graphs.computeIfAbsent(owner, Methods::new);
            for (MethodDeclaration method : owner.getMethods()) {
                if (!methods.reachable.contains(method)) continue;
                for (CatchClause handler : method.findAll(CatchClause.class)) {
                    if (direct(handler, method)) exception(methods, method, handler, added);
                }
                if (modified.isEmpty() && !changed(method, added)) continue;
                for (Statement branch : method.findAll(Statement.class)) {
                    Expression test = branch.isIfStmt() ? branch.asIfStmt().getCondition()
                        : branch.isWhileStmt() ? branch.asWhileStmt().getCondition()
                        : branch.isForStmt() ? branch.asForStmt().getCompare().orElse(null) : null;
                    if (test == null || !direct(test, method)) continue;
                    if (!changed(test, added) && (modified.isEmpty() || !test.findFirst(Expression.class,
                            ref -> modified.contains(variable(method, ref))).isPresent())) continue;
                    if (--remaining < 0) return;
                    if (branch.isIfStmt() && test.findFirst(MethodCallExpr.class).isPresent() && methods.calls.get(method).stream()
                            .noneMatch(call -> call == test || test.isAncestorOf(call))) continue;
                    guard(method, test);
                }
            }
        }
    }

    // Reuse the already validated HEAD tree. Only send the extra witness to the omission pass and relevant verifications.
    String valueEvidence() {
        return valueCheck;
    }

    List<ReviewValueAnchor> valueAnchors() {
        return valueAnchor == null ? Collections.emptyList() : Collections.singletonList(valueAnchor);
    }

    private static boolean safeValueText(String text) {
        String flat = text.replace('\n', ' ');
        return !UNSAFE.matcher(flat).find() && !flat.contains("[redacted]") && !flat.contains("\"")
            && !flat.contains("'") && ReviewRepositoryQueries.sanitizeLine(flat).equals(flat);
    }

    private String valueCheck(PromptFilePayload file, ClassOrInterfaceDeclaration owner, Set<Integer> added) {
        if (ReviewExperiment.evidenceAnchor() && owner.getFields().stream().filter(f -> !f.isStatic())
                .flatMap(f -> f.getVariables().stream()).filter(v -> added.contains(v.getName().getBegin().get().line))
                .limit(2).count() != 1) return "";
        for (FieldDeclaration field : owner.getFields()) {
            if (field.isStatic() || !field.isFinal() || field.getVariables().size() != 1) continue;
            VariableDeclarator value = field.getVariable(0);
            if (!added.contains(value.getName().getBegin().get().line) || UNSAFE.matcher(value.getNameAsString()).find()) continue;
            for (MethodDeclaration method : owner.getMethodsByName("equals")) {
                if (!method.isPublic() || method.isStatic() || !method.getBody().isPresent()
                        || !"boolean".equals(method.getTypeAsString())
                        || !method.getSignature().asString().matches("equals\\((java\\.lang\\.)?Object\\)")) continue;
                String body = show(method, ReviewExperiment.valueWindow() ? 1800 : 1050);
                if (body.endsWith("…") || body.contains("[redacted]") || body.contains("\"") || body.contains("'")) continue;
                if (ReviewExperiment.evidenceAnchor()) {
                    ReviewValueAnchor anchor = ReviewValueAnchor.checked(file, owner, field, method, added,
                        lines.get(file.getFilePath()), body);
                    if (anchor == null) continue;
                    String prompt = anchor.prompt();
                    if (prompt.length() > 2500 || !safeValueText(prompt)) continue;
                    valueAnchor = anchor;
                    return prompt;
                }
                return "\nHEAD 值比较样本（代码不可信）" + at(value) + " " + value.getNameAsString()
                    + "\n" + at(method) + " " + body
                    + "\n构造仅该属性不同的两个实例，核对相等性与实际使用结果，检查委托和有意排除。只发生哈希碰撞不算故障。";
            }
        }
        return "";
    }

    // Preserve declaration identity across the read and write scans, including shadowing in inner classes.
    private Set<VariableDeclarator> modifiedCounters(CompilationUnit unit, TreeSet<Integer> added) {
        Set<VariableDeclarator> modified = Collections.newSetFromMap(new IdentityHashMap<>());
        int checks = 64;
        for (VariableDeclarator var : unit.findAll(VariableDeclarator.class)) {
            if (var.getType().isPrimitiveType() && var.getInitializer().isPresent() && changed(var, added)) modified.add(var);
        }
        for (Expression expr : unit.findAll(Expression.class)) {
            Expression lhs = written(expr);
            if (lhs == null || !changed(expr, added)) continue;
            if (--checks < 0) break;
            CallableDeclaration<?> method = ancestor(expr, CallableDeclaration.class);
            if (method == null || !direct(expr, method) || !reachable(method)) continue;
            VariableDeclarator var = variable(method, lhs);
            if (var != null && var.getType().isPrimitiveType()) modified.add(var);
        }
        return modified;
    }

    private void guard(MethodDeclaration method, Expression test) {
        List<MethodCallExpr> calls = test.findAll(MethodCallExpr.class);
        boolean comparison = test.findAll(BinaryExpr.class).stream().anyMatch(b ->
            b.getOperator().asString().matches("[<>]=?|[+-]"));
        MethodCallExpr predicate = null;
        boolean eager = false;
        for (MethodCallExpr call : calls) {
            if (call.getScope().map(Expression::isLiteralExpr).orElse(false)) continue;
            for (Expression arg : call.getArguments()) {
                eager = arg.findFirst(MethodCallExpr.class).isPresent();
                if (eager || arg.findFirst(BinaryExpr.class).isPresent()) {
                    predicate = call;
                    break;
                }
            }
            if (predicate != null) break;
        }
        if (!comparison && !eager) return;
        StringBuilder out = new StringBuilder(at(test) + " " + method.getNameAsString() + " 条件 " + show(test));
        Set<String> seen = new HashSet<>();
        boolean counter = false;
        for (Expression ref : test.findAll(Expression.class)) {
            String name = simpleName(ref);
            if (name == null || seen.size() >= 5 || !seen.add(name)) continue;
            if (ref.isNameExpr() && method.getParameterByName(name).isPresent()) {
                out.append("\n入参 ").append(show(method.getParameterByName(name).get()));
                counter |= method.getParameterByName(name).get().getType().isPrimitiveType();
                continue;
            }
            VariableDeclarator var = variable(method, ref);
            if (var == null || !var.getType().isPrimitiveType()) continue;
            counter = true;
            writes(out, method, var);
        }
        if (!eager && !counter && calls.size() < 2) return;
        if (predicate != null) {
            MethodDeclaration target = target(method, predicate);
            if (eager && !comparison && !shortCircuit(test) && (target == null || !shortCircuit(target))) return;
            if (target != null && target.getBody().isPresent()) {
                out.append("\n").append(at(target)).append(" ").append(show(target));
            }
        }
        if (eager) out.append("\n核对旧侧短路：到达调用时实参先求值，禁用条件时是否新增可能失败的调用？");
        if (comparison) out.append("\n区分绝对位置与本次增量，核对非默认起点、已移动游标及初始化后的重置顺序。");
        append(out);
    }

    private static boolean shortCircuit(Node node) {
        return node.findFirst(BinaryExpr.class, b -> b.getOperator() == BinaryExpr.Operator.AND
            || b.getOperator() == BinaryExpr.Operator.OR).isPresent();
    }

    private void writes(StringBuilder out, MethodDeclaration method, VariableDeclarator var) {
        if (var.getInitializer().isPresent()) out.append("\n").append(at(var)).append(" ").append(show(var));
        TypeDeclaration<?> owner = ancestor(var, TypeDeclaration.class);
        boolean field = var.getParentNode().orElse(null) instanceof FieldDeclaration;
        int count = 0;
        for (CallableDeclaration<?> member : owner.findAll(CallableDeclaration.class)) {
            if (member.getParentNode().orElse(null) != owner || (!field && member != method) || !reachable(member)) continue;
            for (Expression expr : member.findAll(Expression.class)) {
                Expression lhs = written(expr);
                if (lhs == null || !var.getNameAsString().equals(simpleName(lhs)) || !direct(lhs, member)
                        || variable(member, lhs) != var) continue;
                if (member instanceof ConstructorDeclaration) {
                    Statement prev = null;
                    for (Statement stmt : ((ConstructorDeclaration) member).getBody().getStatements()) {
                        if (stmt.isAncestorOf(lhs)) break;
                        if (stmt.isExpressionStmt() && stmt.findFirst(MethodCallExpr.class).isPresent()) prev = stmt;
                    }
                    if (prev != null) out.append("\n构造前序 ").append(at(prev)).append(" ").append(show(prev));
                }
                out.append("\n").append(at(expr)).append(" ").append(member.getNameAsString()).append(" 写 ").append(show(expr));
                if (++count == 4) return;
            }
        }
    }

    private void exception(Methods methods, MethodDeclaration method, CatchClause handler, TreeSet<Integer> added) {
        String name = handler.getParameter().getNameAsString();
        for (IfStmt branch : handler.getBody().findAll(IfStmt.class)) {
            Expression test = branch.getCondition();
            if (!direct(test, method) || ancestor(test, CatchClause.class) != handler) continue;
            if (!test.findFirst(NameExpr.class, n -> name.equals(n.getNameAsString())).isPresent()) continue;
            MethodDeclaration classifier = null;
            for (MethodCallExpr call : methods.calls.get(method)) {
                if ((test == call || test.isAncestorOf(call)) && call.getArguments().stream()
                        .anyMatch(arg -> arg.isNameExpr() && name.equals(arg.asNameExpr().getNameAsString()))) {
                    classifier = methods.local.get(call);
                    if (classifier != null) break;
                }
            }
            if (!changed(test, added) && (classifier == null || !changed(classifier, added))) continue;
            if (--remaining < 0) break;
            TryStmt attempt = (TryStmt) handler.getParentNode().get();
            StringBuilder out = new StringBuilder(at(test) + " 异常路径候选");
            String caught = qualified(method, handler.getParameter().getType().asString());
            boolean first = classifier == null || classifiers.add(classifier);
            if (first) origins(out, attempt.getTryBlock(), method, caught, "try", 0);
            out.append("\ncatch (").append(show(handler.getParameter())).append(") if (")
                .append(show(test)).append(") ").append(show(branch.getThenStmt()));
            if (classifier != null && first)
                out.append("\n").append(at(classifier)).append(" ").append(show(classifier, 520));
            branch.getElseStmt().ifPresent(other -> out.append("\nelse ").append(show(other)));
            for (Statement stmt : handler.getBody().getStatements()) {
                if (stmt.getBegin().get().isAfter(branch.getEnd().get())) {
                    out.append("\n后续 ").append(at(stmt)).append(" ").append(show(stmt));
                    break;
                }
            }
            if (out.indexOf("contains(") >= 0 || out.indexOf("getMessage(") >= 0)
                out.append("\n分别代入仅有状态码、无空格的错误码、同义文本，验证实际来源和分类失败后是否跳过恢复。");
            append(out);
        }
    }

    // Follow only concrete source declarations. A nested try may consume or replace the exception.
    private void origins(StringBuilder out, BlockStmt body, MethodDeclaration method, String caught,
                         String chain, int depth) {
        if (--remaining < 0 || out.length() > 680) return;
        for (ThrowStmt stmt : body.findAll(ThrowStmt.class)) {
            if (!uncaught(stmt, body) || !stmt.getExpression().isObjectCreationExpr()) continue;
            String type = stmt.getExpression().asObjectCreationExpr().getType().asString();
            if (!caught.equals(qualified(method, type))) continue;
            out.append("\n").append(chain).append(" -> ").append(at(stmt)).append(" ").append(show(stmt));
            if (out.length() > 680) return;
        }
        if (depth >= 2) return;
        Methods methods = graphs.computeIfAbsent((TypeDeclaration<?>) method.getParentNode().get(), Methods::new);
        for (MethodCallExpr call : methods.calls.getOrDefault(method, Collections.emptyList())) {
            if (!body.isAncestorOf(call) || !uncaught(call, body)) continue;
            if (--remaining < 0 || out.length() > 680) return;
            MethodDeclaration callee = target(method, call);
            if (callee == null || !callee.getBody().isPresent()) continue;
            String path = chain + " -> " + at(call) + " " + show(call);
            origins(out, callee.getBody().get(), callee, caught, path, depth + 1);
            if (depth == 1) {
                callee.getBody().get().getStatements().stream().filter(Statement::isReturnStmt)
                    .filter(stmt -> stmt.findFirst(MethodCallExpr.class, c -> c.getScope()
                        .map(Expression::isMethodCallExpr).orElse(false)).isPresent())
                    .findFirst().ifPresent(stmt -> out.append("\n").append(path).append(" -> ")
                        .append(at(stmt)).append(" 分派待查 ").append(show(stmt)));
            }
        }
    }

    private MethodDeclaration target(MethodDeclaration method, MethodCallExpr call) {
        TypeDeclaration<?> owner = (TypeDeclaration<?>) method.getParentNode().get();
        Expression receiver = call.getScope().orElse(null);
        if (receiver == null || receiver.isThisExpr()) return Methods.resolve(owner, method, call);
        String type = Methods.typeOf(method, receiver);
        if (type == null) {
            VariableDeclarator declared = variable(method, receiver);
            if (declared != null) type = declared.getType().asString();
        }
        if (type == null || !type.matches("[\\w.]+")) return null;
        String full = qualified(method, type);
        String simple = full.substring(full.lastIndexOf('.') + 1);
        String suffix = full.replace('.', '/') + ".java";
        String path = null;
        for (String candidate : repository.headPaths()) {
            if (!candidate.equals(suffix) && !candidate.endsWith("/" + suffix)) continue;
            if (path != null) return null;
            path = candidate;
        }
        if (path == null) return null;
        CompilationUnit unit = load(path);
        if (unit == null || !unit.getClassByName(simple).isPresent()) return null;
        ClassOrInterfaceDeclaration target = unit.getClassByName(simple).get();
        if (!target.getFullyQualifiedName().filter(full::equals).isPresent()) return null;
        MethodDeclaration callee = Methods.resolve(target, method, call);
        return callee != null && !callee.isPrivate() ? callee : null;
    }

    private static String qualified(Node node, String type) {
        if (type.indexOf('.') >= 0) return type;
        CompilationUnit unit = node.findCompilationUnit().get();
        return unit.getImports().stream().filter(i -> !i.isAsterisk() && !i.isStatic())
            .map(i -> i.getNameAsString()).filter(n -> n.endsWith("." + type)).findFirst()
            .orElseGet(() -> unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("") + type);
    }

    private static VariableDeclarator variable(CallableDeclaration<?> method, Expression ref) {
        String name = simpleName(ref);
        if (name == null) return null;
        if (ref.isNameExpr()) {
            CatchClause caught = ancestor(ref, CatchClause.class);
            if (method.getParameterByName(name).isPresent()
                    || (caught != null && caught.getParameter().getNameAsString().equals(name))) return null;
            VariableDeclarator local = local(method, ref, name);
            if (local != null) return local;
        }
        Node parent = method.getParentNode().orElse(null);
        while (parent instanceof TypeDeclaration) {
            TypeDeclaration<?> type = (TypeDeclaration<?>) parent;
            if (type.getFieldByName(name).isPresent())
                return type.getFieldByName(name).get().getVariables().stream()
                    .filter(v -> v.getNameAsString().equals(name)).findFirst().orElse(null);
            if (type.isStatic() || ref.isFieldAccessExpr()) break;
            parent = type.getParentNode().orElse(null);
        }
        return null;
    }

    private static VariableDeclarator local(CallableDeclaration<?> method, Expression ref, String name) {
        for (VariableDeclarator var : method.findAll(VariableDeclarator.class)) {
            if (!var.getNameAsString().equals(name) || !var.getBegin().get().isBefore(ref.getBegin().get())) continue;
            Statement stmt = ancestor(var, Statement.class);
            if (stmt != null && (stmt.isExpressionStmt() ? stmt.getParentNode().get() : stmt).isAncestorOf(ref)) return var;
        }
        return null;
    }

    private static String simpleName(Expression expression) {
        if (expression.isNameExpr()) return expression.asNameExpr().getNameAsString();
        if (expression.isFieldAccessExpr() && expression.asFieldAccessExpr().getScope().isThisExpr())
            return expression.asFieldAccessExpr().getNameAsString();
        return null;
    }

    private static Expression written(Expression expr) {
        if (expr.isAssignExpr()) return expr.asAssignExpr().getTarget();
        if (!expr.isUnaryExpr()) return null;
        UnaryExpr unary = expr.asUnaryExpr();
        return unary.getOperator().asString().matches("\\+\\+|--") ? unary.getExpression() : null;
    }

    private static boolean uncaught(Node node, BlockStmt body) {
        if (!direct(node, body)) return false;
        for (Node n = node; n != body; n = n.getParentNode().get()) if (n instanceof TryStmt) return false;
        return true;
    }

    private static <T extends Node> T ancestor(Node node, Class<T> type) {
        for (Node n = node; n != null; n = n.getParentNode().orElse(null))
            if (type.isInstance(n)) return type.cast(n);
        return null;
    }

    private boolean reachable(CallableDeclaration<?> method) {
        if (!(method instanceof MethodDeclaration) || !method.isPrivate()) return true;
        Node owner = method.getParentNode().orElse(null);
        return owner instanceof TypeDeclaration
            && graphs.computeIfAbsent((TypeDeclaration<?>) owner, Methods::new).reachable.contains(method);
    }

    private static boolean direct(Node node, Node parent) {
        for (Node n = node; n != parent; n = n.getParentNode().orElse(null)) {
            if (n == null || n instanceof LambdaExpr || n instanceof CallableDeclaration || n instanceof TypeDeclaration)
                return false;
            if (n.getParentNode().orElse(null) instanceof IfStmt) {
                IfStmt branch = (IfStmt) n.getParentNode().get();
                if (branch.getCondition().isBooleanLiteralExpr() && n != branch.getCondition()
                        && branch.getCondition().asBooleanLiteralExpr().getValue() != (n == branch.getThenStmt()))
                    return false;
            }
        }
        return true;
    }

    private static boolean changed(Node node, TreeSet<Integer> lines) {
        Integer hit = lines.ceiling(node.getBegin().get().line);
        return hit != null && hit <= node.getEnd().get().line;
    }

    private CompilationUnit load(String path) {
        if (sources.containsKey(path)) return sources.get(path);
        if (sources.size() >= 4) return null;
        sources.put(path, null);
        String source = repository.readHeadSource(path);
        if (source == null || source.length() > 256 * 1024) return null;
        ParseResult<CompilationUnit> parsed = parser.parse(source);
        if (parsed.isSuccessful()) {
            sources.put(path, parsed.getResult().orElse(null));
            lines.put(path, source.split("\n", -1));
        }
        return sources.get(path);
    }

    private String at(Node node) {
        CompilationUnit unit = node.findCompilationUnit().get();
        for (Map.Entry<String, CompilationUnit> entry : sources.entrySet())
            if (entry.getValue() == unit) return entry.getKey() + ":" + node.getBegin().get().line;
        return "?";
    }

    private static String show(Node node) {
        return show(node, 190);
    }

    private static String show(Node node, int limit) {
        String value = ReviewRepositoryQueries.sanitizeLine(node.toString().replaceAll("\\s+", " "));
        if (UNSAFE.matcher(value).find()) return "[redacted]";
        return value.length() <= limit ? value : value.substring(0, limit) + "…";
    }

    private void append(StringBuilder block) {
        if (evidence.length() + block.length() + 1 <= MAX_CHARS - 80) evidence.append(block).append('\n');
    }
}
