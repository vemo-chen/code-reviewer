package com.vemo.codereview.review.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.JavaToken;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded, intraprocedural path samples plus one unambiguous same-type call edge. */
final class ReviewControlFlowAnalyzer {
    private static final int MAX_CHARS = 2400;
    private static final int MAX_PATHS = 64;
    private static final Pattern OUTBOUND = Pattern.compile(
        "(?:publish|send|emit|notify|dispatch|enqueue|submit|post|write|update|save|insert|delete|persist)(?:[A-Z_].*)?");
    private static final Pattern EFFECT = Pattern.compile(
        "(?:publish|send|emit|notify|dispatch|enqueue|submit|post|insert|update|save|write|delete|remove|"
        + "persist|mark|create|store|commit|schedule|cancel|append|put|set)(?:[A-Z_].*)?");
    private static final Pattern UNSAFE = Pattern.compile("(?i)password|secret|token|credential|api_?key|authorization|[a-f0-9]{24}|[\\p{C}\\p{Zl}\\p{Zp}]");

    String analyze(String path, String source, Set<Integer> addedLines) {
        return analyze(path, source, addedLines, false);
    }

    String analyzeBypasses(String path, String source, Set<Integer> addedLines) {
        return analyze(path, source, addedLines, true);
    }

    private String analyze(String path, String source, Set<Integer> addedLines, boolean requireBypass) {
        if (path == null || !path.endsWith(".java") || path.length() > 320 || path.contains("..")
            || UNSAFE.matcher(path).find() || source == null || source.isEmpty() || source.length() > 256 * 1024
            || addedLines == null || addedLines.isEmpty() || addedLines.size() > 8192) return "";
        try {
            ParseResult<CompilationUnit> parsed = new JavaParser(new ParserConfiguration()
                .setAttributeComments(false)).parse(source);
            if (!parsed.isSuccessful() || !parsed.getResult().isPresent()) return "";
            TreeSet<Integer> lines = new TreeSet<>(addedLines);
            Scan scan = new Scan(lines);
            for (TypeDeclaration<?> type : parsed.getResult().get().getTypes()) scan.scanType(type);
            return scan.render(path, requireBypass);
        } catch (RuntimeException | StackOverflowError ignored) {
            return "";
        }
    }

    private static final class Step {
        final Node node;
        final String text;
        final boolean effect;

        Step(Node node, String label, boolean effect) {
            this.node = node;
            this.text = "L" + line(node) + " " + label;
            this.effect = effect;
        }
    }

    private static final class Path {
        final List<Step> steps = new ArrayList<>();
        final Map<String, Boolean> facts = new HashMap<>();
        Statement exit;

        Path() {}

        Path(Path from) {
            steps.addAll(from.steps);
            facts.putAll(from.facts);
            exit = from.exit;
        }

        boolean assume(Expression expr, boolean value) {
            if (expr.isEnclosedExpr()) return assume(expr.asEnclosedExpr().getInner(), value);
            if (expr.isBooleanLiteralExpr()) return expr.asBooleanLiteralExpr().getValue() == value;
            if (expr.isUnaryExpr() && expr.asUnaryExpr().getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT)
                return assume(expr.asUnaryExpr().getExpression(), !value);
            if (expr.isBinaryExpr()) {
                BinaryExpr b = expr.asBinaryExpr();
                if ((!value && b.getOperator() == BinaryExpr.Operator.AND)
                    || (value && b.getOperator() == BinaryExpr.Operator.OR)) {
                    return new Path(this).assume(b.getLeft(), value) || new Path(this).assume(b.getRight(), value);
                }
                if ((value && b.getOperator() == BinaryExpr.Operator.AND)
                    || (!value && b.getOperator() == BinaryExpr.Operator.OR))
                    return assume(b.getLeft(), value) && assume(b.getRight(), value);
                if (b.getOperator() == BinaryExpr.Operator.NOT_EQUALS || b.getOperator() == BinaryExpr.Operator.EQUALS) {
                    boolean equal = value == (b.getOperator() == BinaryExpr.Operator.EQUALS);
                    return equality(b.getLeft(), b.getRight(), equal, false);
                }
            }
            if (expr.isMethodCallExpr()) {
                MethodCallExpr call = expr.asMethodCallExpr();
                if (call.getScope().isPresent() && call.getNameAsString().equals("equals")) {
                    Expression scope = call.getScope().get();
                    if (call.getArguments().size() == 1)
                        return equality(scope, call.getArgument(0), value, true);
                    if (call.getArguments().size() == 2 && scope.toString().equals("Objects"))
                        return equality(call.getArgument(0), call.getArgument(1), value, true);
                }
            }
            return !expr.isNameExpr() || remember(expr.asNameExpr().getNameAsString(), value);
        }

        private boolean equality(Expression left, Expression right, boolean value, boolean byValue) {
            if (constant(left) && !constant(right)) return equality(right, left, value, byValue);
            if (right.isBooleanLiteralExpr() && !byValue)
                return assume(left, value == right.asBooleanLiteralExpr().getValue());
            if (!constant(right) || constant(left)) return true;
            if (!(left.isNameExpr() || left.isFieldAccessExpr() || (left.isMethodCallExpr()
                    && left.asMethodCallExpr().getArguments().isEmpty()
                    && left.asMethodCallExpr().getNameAsString().startsWith("get")))) return true;
            String prefix = left + (byValue ? ".equals:" : "==");
            String key = prefix + right;
            if (value) {
                for (String old : facts.keySet())
                    if (old.startsWith(prefix) && !key.equals(old) && facts.get(old)) return false;
            }
            return remember(key, value);
        }

        private boolean constant(Expression expr) {
            return expr.isLiteralExpr() || (expr.isFieldAccessExpr()
                && expr.asFieldAccessExpr().getNameAsString().matches("[A-Z][A-Z0-9_]*"));
        }

        boolean remember(String key, boolean value) {
            Boolean old = facts.put(key, value);
            return old == null || old == value;
        }
    }

    /** Entry points are candidates. Private helpers require a path of direct calls from one of them. */
    static final class Methods {
        final TypeDeclaration<?> owner;
        final Map<MethodDeclaration, List<MethodCallExpr>> calls = new IdentityHashMap<>();
        final Map<MethodCallExpr, MethodDeclaration> local = new IdentityHashMap<>();
        final Set<MethodDeclaration> reachable = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Map<MethodDeclaration, List<Path>> paths = new IdentityHashMap<>();

        Methods(TypeDeclaration<?> owner) {
            this(owner, new Scan(new TreeSet<>()));
        }

        private Methods(TypeDeclaration<?> owner, Scan scan) {
            this(owner, scan, owner.getMethods());
        }

        static Methods forEntry(TypeDeclaration<?> owner, MethodDeclaration entry) {
            return new Methods(owner, new Scan(new TreeSet<>()), Collections.singletonList(entry));
        }

        private Methods(TypeDeclaration<?> owner, Scan scan, List<MethodDeclaration> methods) {
            this.owner = owner;
            Deque<MethodDeclaration> pending = new ArrayDeque<>();
            for (MethodDeclaration method : methods) {
                if (scan.remaining <= 0 || paths.size() >= 128) break;
                if (!method.getBody().isPresent()) continue;
                List<Path> traces = scan.walk(method.getBody().get(), new Path(), 0);
                paths.put(method, traces);
                if (!method.isPrivate()) pending.add(method);
            }
            while (!pending.isEmpty()) {
                MethodDeclaration method = pending.removeFirst();
                if (!reachable.add(method)) continue;
                List<MethodCallExpr> direct = new ArrayList<>();
                calls.put(method, direct);
                Set<Node> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Path trace : paths.get(method)) {
                    for (Step step : trace.steps) {
                        if (!(step.node instanceof MethodCallExpr) || !seen.add(step.node)) continue;
                        MethodCallExpr call = (MethodCallExpr) step.node;
                        direct.add(call);
                        if (call.getScope().isPresent() && !call.getScope().get().isThisExpr()) continue;
                        MethodDeclaration target = resolve(owner, method, call);
                        if (target == null || !paths.containsKey(target)) continue;
                        local.put(call, target);
                        pending.addLast(target);
                    }
                }
            }
        }

        // Resolve only an exact declared signature among overloads. Null, conversions and unknown
        // argument types are insufficient to choose between two applicable declarations.
        static MethodDeclaration resolve(TypeDeclaration<?> owner, MethodDeclaration caller, MethodCallExpr call) {
            List<MethodDeclaration> candidates = new ArrayList<>();
            int size = call.getArguments().size();
            for (MethodDeclaration m : owner.getMethodsByName(call.getNameAsString())) {
                int n = m.getParameters().size();
                if (n == size || (n > 0 && m.getParameter(n - 1).isVarArgs() && size >= n - 1)) candidates.add(m);
            }
            if (candidates.size() == 1) return candidates.get(0);
            if (candidates.isEmpty() || size > 16) return null;
            MethodDeclaration match = null;
            List<String> types = new ArrayList<>();
            for (Expression arg : call.getArguments()) {
                String type = typeOf(caller, arg);
                if (type == null) return null;
                types.add(type);
            }
            for (MethodDeclaration candidate : candidates) {
                if (candidate.getParameters().size() != size) continue;
                boolean exact = true;
                for (int i = 0; i < size; i++) {
                    if (candidate.getParameter(i).isVarArgs()
                        || !types.get(i).equals(candidate.getParameter(i).getType().asString())) exact = false;
                }
                if (!exact) continue;
                if (match != null) return null;
                match = candidate;
            }
            return match;
        }

        static String typeOf(MethodDeclaration caller, Expression arg) {
            if (arg.isEnclosedExpr()) return typeOf(caller, arg.asEnclosedExpr().getInner());
            if (arg.isStringLiteralExpr()) return "String";
            if (arg.isIntegerLiteralExpr()) return "int";
            if (arg.isLongLiteralExpr()) return "long";
            if (arg.isCharLiteralExpr()) return "char";
            if (arg.isBooleanLiteralExpr()) return "boolean";
            if (arg.isCastExpr()) return arg.asCastExpr().getType().asString();
            if (arg.isObjectCreationExpr()) return arg.asObjectCreationExpr().getType().asString();
            String name;
            if (arg.isNameExpr()) {
                name = arg.asNameExpr().getNameAsString();
                if (caller.getParameterByName(name).isPresent())
                    return caller.getParameterByName(name).get().getType().asString();
                for (VariableDeclarator local : caller.findAll(VariableDeclarator.class)) {
                    if (!local.getNameAsString().equals(name) || !local.getBegin().get().isBefore(arg.getBegin().get())) continue;
                    Node block = local.getParentNode().orElse(null);
                    while (block != null && !(block instanceof Statement)) block = block.getParentNode().orElse(null);
                    if (block instanceof ExpressionStmt) block = block.getParentNode().orElse(null);
                    if (block != null && block.isAncestorOf(arg)) return local.getType().asString();
                }
            } else if (arg.isFieldAccessExpr() && arg.asFieldAccessExpr().getScope().isThisExpr()) {
                name = arg.asFieldAccessExpr().getNameAsString();
            } else return null;
            Node owner = caller.getParentNode().orElse(null);
            if (!(owner instanceof TypeDeclaration)) return null;
            return ((TypeDeclaration<?>) owner).getFieldByName(name)
                .map(field -> field.getElementType().asString()).orElse(null);
        }
    }

    private static final class Scan {
        final TreeSet<Integer> added;
        final Set<String> outbound = new LinkedHashSet<>();
        final Set<String> early = new LinkedHashSet<>();
        final Map<String, Node> normal = new LinkedHashMap<>();
        final Set<Node> compared = Collections.newSetFromMap(new IdentityHashMap<>());
        int remaining = 12000;

        Scan(TreeSet<Integer> added) {
            this.added = added;
        }

        boolean changed(Node node) {
            Integer next = added.ceiling(line(node));
            return next != null && node.getEnd().isPresent() && next <= node.getEnd().get().line;
        }

        void scanType(TypeDeclaration<?> type) {
            Methods methods = new Methods(type, this);
            Map<MethodDeclaration, List<IfStmt>> guards = new IdentityHashMap<>();
            Set<IfStmt> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (MethodDeclaration m : type.getMethods()) {
                if (!methods.reachable.contains(m)) continue;
                for (Path trace : methods.paths.get(m)) {
                    for (Step step : trace.steps) {
                        if (step.node instanceof IfStmt && changed(((IfStmt) step.node).getCondition())) {
                            IfStmt guard = (IfStmt) step.node;
                            if (seen.add(guard)) guards.computeIfAbsent(m, k -> new ArrayList<>()).add(guard);
                            describe(m, trace, step);
                        }
                    }
                }
            }
            for (MethodDeclaration method : type.getMethods()) {
                if (!methods.reachable.contains(method)) continue;
                List<Path> traces = methods.paths.get(method);
                Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Path trace : traces) {
                    for (Step step : trace.steps) {
                        if (!visited.add(step.node) || outbound.size() + early.size() >= 32) continue;
                        if (step.node instanceof IfStmt && changed(((IfStmt) step.node).getCondition())) {
                            siblings(method, traces, trace, (IfStmt) step.node, (IfStmt) step.node, null, null);
                        } else if (step.node instanceof MethodCallExpr) {
                            MethodCallExpr call = (MethodCallExpr) step.node;
                            MethodDeclaration target = methods.local.get(call);
                            if (target == null || target == method || !guards.containsKey(target)) continue;
                            Node parent = call;
                            while (!(parent instanceof Statement) && parent.getParentNode().isPresent())
                                parent = parent.getParentNode().get();
                            Statement anchor = parent instanceof Statement ? (Statement) parent : null;
                            if (anchor == null) continue;
                            for (IfStmt guard : guards.get(target)) {
                                siblings(method, traces, trace, anchor, guard, call, target);
                            }
                        }
                    }
                }
            }
        }

        void describe(MethodDeclaration method, Path path, Step start) {
            if (normal.size() >= 32) return;
            StringBuilder text = new StringBuilder(method.getNameAsString()).append(" ").append(start.text);
            for (int i = path.steps.indexOf(start) + 1; i < path.steps.size(); i++) {
                Step next = path.steps.get(i);
                if (next.effect || next.node instanceof ReturnStmt || next.node instanceof ThrowStmt) {
                    text.append(" → ").append(next.text);
                    break;
                }
                if (next.node instanceof IfStmt || next.node instanceof CatchClause || next.node instanceof TryStmt)
                    text.append(" → ").append(next.text);
                if (text.length() > 260) break;
            }
            normal.put(text.toString(), start.node);
        }

        void siblings(MethodDeclaration method, List<Path> paths, Path guarded, Statement anchor, IfStmt gate,
                      MethodCallExpr call, MethodDeclaration target) {
            Node block = anchor.getParentNode().orElse(null);
            if (!(block instanceof BlockStmt)) return;
            Set<Node> shared = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Step s : guarded.steps) {
                if (s.node == gate || s.node == call) break;
                if (s.effect) shared.add(s.node);
            }
            for (Path path : paths) {
                if (--remaining < 0 || outbound.size() + early.size() >= 32) return;
                if (!(path.exit instanceof ReturnStmt) || !block.isAncestorOf(path.exit)
                    || !path.exit.getEnd().get().isBefore(anchor.getBegin().get())) continue;
                List<String> route = new ArrayList<>();
                boolean effect = false;
                boolean external = false;
                for (Step s : path.steps) {
                    if (s.node == path.exit) break;
                    if (s.effect && !shared.contains(s.node) && block.isAncestorOf(s.node)) {
                        effect = true;
                        if (s.node instanceof MethodCallExpr && OUTBOUND.matcher(
                            ((MethodCallExpr) s.node).getNameAsString()).matches()) external = true;
                    }
                    if ((s.effect && !shared.contains(s.node)) || s.node instanceof IfStmt || s.node instanceof TryStmt || s.node instanceof CatchClause
                        || s.node instanceof WhileStmt || s.node instanceof ForStmt || s.node instanceof ForEachStmt
                        || s.node instanceof DoStmt) route.add(s.text);
                }
                if (!effect) continue;
                Path inputs = call == null ? path : arguments(path, call, target);
                if ((call != null && !compatibleEnclosingBranches(inputs, gate))
                    || !new Path(inputs).assume(gate.getCondition(), true)
                    || !new Path(inputs).assume(gate.getCondition(), false)) continue;
                compared.add(gate);
                String via = (call == null ? "" : "L" + line(call) + " " + call.getNameAsString() + "() → ")
                    + guardLabel(gate);
                (external ? outbound : early).add(method.getNameAsString() + " 提前返回 " + String.join(" → ",
                    route.subList(Math.max(0, route.size() - 7), route.size())) + " → L" + line(path.exit)
                    + " return，该路径未经过 " + via);
            }
        }

        private boolean compatibleEnclosingBranches(Path inputs, IfStmt gate) {
            Node child = gate;
            while (child.getParentNode().isPresent()) {
                Node parent = child.getParentNode().get();
                if (parent instanceof MethodDeclaration) break;
                if (parent instanceof IfStmt) {
                    IfStmt branch = (IfStmt) parent;
                    if (!inputs.assume(branch.getCondition(), branch.getThenStmt() == child)) return false;
                }
                child = parent;
            }
            return true;
        }

        // Carry only facts about arguments across the call. Same-spelled locals in the two
        // methods are unrelated and must not constrain the callee.
        Path arguments(Path caller, MethodCallExpr call, MethodDeclaration target) {
            Path result = new Path();
            for (int i = 0; i < Math.min(call.getArguments().size(), target.getParameters().size()); i++) {
                Expression arg = call.getArgument(i);
                String param = target.getParameter(i).getNameAsString();
                if (arg.isBooleanLiteralExpr()) result.remember(param, arg.asBooleanLiteralExpr().getValue());
                else if (arg.isStringLiteralExpr()) result.remember(param + ".equals:" + arg, true);
                else if (arg.isNameExpr()) {
                    String name = arg.asNameExpr().getNameAsString();
                    for (Map.Entry<String, Boolean> fact : caller.facts.entrySet()) {
                        String key = fact.getKey();
                        if (key.equals(name) || key.startsWith(name + ".") || key.startsWith(name + "=="))
                            result.remember(param + key.substring(name.length()), fact.getValue());
                    }
                }
            }
            return result;
        }

        List<Path> walk(Statement statement, Path path, int depth) {
            if (--remaining < 0 || depth > 36 || path.steps.size() > 100) return Collections.emptyList();
            if (statement.isBlockStmt()) {
                List<Path> active = Collections.singletonList(path);
                for (Statement child : statement.asBlockStmt().getStatements()) {
                    List<Path> next = new ArrayList<>();
                    for (Path p : active) {
                        if (p.exit == null) next.addAll(walk(child, p, depth + 1));
                        else next.add(p);
                        if (next.size() >= MAX_PATHS) break;
                    }
                    active = limit(next);
                    if (remaining <= 0 || active.stream().noneMatch(p -> p.exit == null)) break;
                }
                return active;
            }
            if (statement.isIfStmt()) {
                IfStmt branch = statement.asIfStmt();
                collectCalls(branch.getCondition(), path, 0);
                List<Path> result = new ArrayList<>();
                for (boolean yes : new boolean[]{true, false}) {
                    Path p = new Path(path);
                    if (!p.assume(branch.getCondition(), yes)) continue;
                    p.steps.add(new Step(branch, (yes ? "if " : "else !") + "(" + compact(branch.getCondition()) + ")", false));
                    Statement arm = yes ? branch.getThenStmt() : branch.getElseStmt().orElse(null);
                    if (arm == null) result.add(p);
                    else result.addAll(walk(arm, p, depth + 1));
                }
                return limit(result);
            }
            if (statement.isTryStmt()) {
                TryStmt attempt = statement.asTryStmt();
                Path entering = new Path(path);
                entering.steps.add(new Step(statement, "try", false));
                List<Path> paths = new ArrayList<>(walk(attempt.getTryBlock(), entering, depth + 1));
                for (CatchClause handler : attempt.getCatchClauses()) {
                    Path caught = new Path(path);
                    caught.steps.add(new Step(handler, "catch", false));
                    paths.addAll(walk(handler.getBody(), caught, depth + 1));
                    if (paths.size() >= MAX_PATHS) break;
                }
                if (!attempt.getFinallyBlock().isPresent()) return limit(paths);
                List<Path> result = new ArrayList<>();
                for (Path p : paths) {
                    Statement exit = p.exit;
                    p.exit = null;
                    p.steps.add(new Step(attempt, "finally", false));
                    for (Path end : walk(attempt.getFinallyBlock().get(), p, depth + 1)) {
                        if (end.exit == null) end.exit = exit;
                        result.add(end);
                    }
                    if (result.size() >= MAX_PATHS) break;
                }
                return limit(result);
            }
            if (statement.isWhileStmt() || statement.isForStmt() || statement.isForEachStmt() || statement.isDoStmt()) {
                return loop(statement, path, depth);
            }
            if (statement.isSynchronizedStmt()) return walk(statement.asSynchronizedStmt().getBody(), path, depth + 1);
            if (statement.isExpressionStmt()) expression(statement.asExpressionStmt().getExpression(), path);
            else if (statement.isReturnStmt() || statement.isThrowStmt() || statement.isBreakStmt() || statement.isContinueStmt()) {
                if (statement.isReturnStmt()) statement.asReturnStmt().getExpression().ifPresent(e -> expression(e, path));
                path.steps.add(new Step(statement, statement.isReturnStmt() ? "return" : statement.isThrowStmt() ? "throw" : "loop exit", false));
                path.exit = statement;
            } else if (!statement.isEmptyStmt() && !statement.isAssertStmt()) return Collections.emptyList();
            return Collections.singletonList(path);
        }

        List<Path> loop(Statement loop, Path path, int depth) {
            Statement body;
            Expression condition = null;
            if (loop.isWhileStmt()) {
                body = loop.asWhileStmt().getBody();
                condition = loop.asWhileStmt().getCondition();
            } else if (loop.isForStmt()) {
                body = loop.asForStmt().getBody();
                condition = loop.asForStmt().getCompare().orElse(new BooleanLiteralExpr(true));
            } else if (loop.isDoStmt()) {
                body = loop.asDoStmt().getBody();
                condition = loop.asDoStmt().getCondition();
            } else body = loop.asForEachStmt().getBody();
            List<Path> result = new ArrayList<>();
            Path skip = new Path(path);
            if (!loop.isDoStmt() && (condition == null || skip.assume(condition, false))) result.add(skip);
            if (!loop.isDoStmt() && condition != null && !path.assume(condition, true)) return result;
            path.steps.add(new Step(loop, "loop " + (condition == null ? "" : compact(condition)), false));
            for (Path p : walk(body, path, depth + 1)) {
                if (p.exit instanceof BreakStmt) p.exit = null;
                else if (p.exit == null || p.exit instanceof ContinueStmt) {
                    // Retain evidence inside one sampled iteration without manufacturing a loop exit.
                    p.exit = loop.isDoStmt() && p.assume(condition, false) ? null : loop;
                }
                result.add(p);
            }
            return limit(result);
        }

        void expression(Expression expr, Path path) {
            if (expr.isVariableDeclarationExpr()) {
                expr.asVariableDeclarationExpr().getVariables().forEach(v ->
                    v.getInitializer().ifPresent(e -> expression(e, path)));
            } else if (expr.isAssignExpr()) {
                path.facts.clear();
                expression(expr.asAssignExpr().getValue(), path);
                if (!expr.asAssignExpr().getTarget().isNameExpr())
                    path.steps.add(new Step(expr, compact(expr.asAssignExpr().getTarget()) + " = …", true));
            } else collectCalls(expr, path, 0);
        }

        void collectCalls(Expression expr, Path path, int depth) {
            if (--remaining < 0 || depth > 24 || path.steps.size() > 100) return;
            if (expr.isMethodCallExpr()) {
                MethodCallExpr call = expr.asMethodCallExpr();
                call.getScope().ifPresent(e -> collectCalls(e, path, depth + 1));
                for (Expression arg : call.getArguments()) collectCalls(arg, path, depth + 1);
                String name = call.getNameAsString();
                boolean effect = depth == 0 && EFFECT.matcher(name).matches();
                path.steps.add(new Step(call, name + "()", effect));
            } else if (expr.isBinaryExpr()) {
                BinaryExpr binary = expr.asBinaryExpr();
                collectCalls(binary.getLeft(), path, depth + 1);
                BinaryExpr.Operator op = binary.getOperator();
                if ((op == BinaryExpr.Operator.AND || op == BinaryExpr.Operator.OR)
                    && !new Path(path).assume(binary.getLeft(), op == BinaryExpr.Operator.AND)) return;
                collectCalls(binary.getRight(), path, depth + 1);
            } else if (expr.isUnaryExpr()) collectCalls(expr.asUnaryExpr().getExpression(), path, depth + 1);
            else if (expr.isEnclosedExpr()) collectCalls(expr.asEnclosedExpr().getInner(), path, depth + 1);
        }

        String render(String path, boolean requireBypass) {
            if (requireBypass && outbound.isEmpty() && early.isEmpty()) return "";
            boolean hasBypass = false;
            StringBuilder text = new StringBuilder();
            Set<String> controls = normal.keySet();
            for (Set<String> rows : Arrays.asList(outbound, controls, early)) {
                for (String row : rows) {
                    if (requireBypass && rows == controls && !compared.contains(normal.get(row))) continue;
                    if (row.length() > 900 || UNSAFE.matcher(row).find()) continue;
                    if (text.length() == 0) text.append(path).append("（Java 控制流样本，副作用按调用名推断，条件差异不代表缺陷）");
                    int budget = rows == outbound ? MAX_CHARS - 650 : MAX_CHARS;
                    if (text.length() + row.length() + 1 <= budget) {
                        text.append('\n').append(row);
                        if (rows != controls) hasBypass = true;
                    }
                }
            }
            return requireBypass && !hasBypass ? "" : text.toString();
        }
    }

    private static String guardLabel(IfStmt branch) {
        return "L" + line(branch) + " if (" + compact(branch.getCondition()) + ")";
    }

    private static int line(Node node) {
        return node.getBegin().get().line;
    }

    private static List<Path> limit(List<Path> paths) {
        return paths.size() > MAX_PATHS ? new ArrayList<>(paths.subList(0, MAX_PATHS)) : paths;
    }

    private static String compact(Node node) {
        StringBuilder out = new StringBuilder();
        if (!node.getTokenRange().isPresent()) return "?";
        for (JavaToken token : node.getTokenRange().get()) {
            if (token.getCategory().isWhitespaceOrComment()) continue;
            String value = token.getText();
            if (token.getCategory().isLiteral() && !"true".equals(value) && !"false".equals(value)
                && !"null".equals(value)) value = "…";
            if (out.length() + value.length() > 160) return out.append("…").toString();
            out.append(value);
        }
        return out.toString();
    }
}
