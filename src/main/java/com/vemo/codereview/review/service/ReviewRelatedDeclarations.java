package com.vemo.codereview.review.service;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.PatternExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.vemo.codereview.review.service.ReviewControlFlowAnalyzer.Methods;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Same-owner comparisons only. An edge selects evidence, it does not certify runtime dispatch. */
final class ReviewRelatedDeclarations {
    private static final int MAX_DECLARATIONS = 512;

    static final class Link {
        final String key;
        final String relation;
        final int baseLine;
        final int headLine;
        private final int priority;

        private Link(String key, String relation, int baseLine, int headLine, int priority) {
            this.key = key;
            this.relation = relation;
            this.baseLine = baseLine;
            this.headLine = headLine;
            this.priority = priority;
        }
    }

    static List<Link> find(Map<String, CallableDeclaration<?>> old, Map<String, CallableDeclaration<?>> current,
                           String primaryKey, int baseLine, int headLine) {
        CallableDeclaration<?> before = old.get(primaryKey);
        CallableDeclaration<?> after = current.get(primaryKey);
        if (before == null || after == null || old.size() > MAX_DECLARATIONS
                || current.size() > MAX_DECLARATIONS) return Collections.emptyList();
        TypeDeclaration<?> owner = (TypeDeclaration<?>) before.getParentNode().get();
        TypeDeclaration<?> next = (TypeDeclaration<?>) after.getParentNode().get();
        if (!owner.getFullyQualifiedName().isPresent() || !owner.getFullyQualifiedName().equals(next.getFullyQualifiedName()))
            return Collections.emptyList();

        Methods beforeFlow = new Methods(owner);
        Methods afterFlow = new Methods(next);
        Set<String> oldFields = uniqueFields(owner);
        Set<String> newFields = uniqueFields(next);
        Map<String, Member> base = new HashMap<>();
        Map<String, Member> head = new HashMap<>();
        for (String key : current.keySet()) {
            CallableDeclaration<?> b = old.get(key);
            CallableDeclaration<?> h = current.get(key);
            if (b == null || h == null || b.getParentNode().orElse(null) != owner || h.getParentNode().orElse(null) != next
                    || b.isStatic() != h.isStatic() || !b.getSignature().equals(h.getSignature())) continue;
            base.put(key, new Member(owner, b, oldFields, beforeFlow));
            head.put(key, new Member(next, h, newFields, afterFlow));
        }
        Member a = base.get(primaryKey);
        Member z = head.get(primaryKey);
        if (a == null || z == null) return Collections.emptyList();
        Map<String, Link> links = new HashMap<>();
        // A new superclass delegate may replace local state. Follow a returned accessor to the
        // old field it replaced, then include the former writer even if the field disappeared.
        String wrapper = z.wrapper(headLine);
        if (!wrapper.isEmpty() && !wrapper.equals(a.wrapper(baseLine))) {
            for (String key : head.keySet()) {
                Member read = base.get(key);
                Member delegated = head.get(key);
                if (!delegated.returnedVia.contains(wrapper)) continue;
                for (String field : read.returnedFields) {
                    if (next.getFieldByName(field).isPresent()) continue;
                    offer(links, new Link(key, "DELEGATE_READ", read.focus, delegated.focus, 1));
                    for (String writer : base.keySet()) {
                        Integer write = base.get(writer).writes.get(field);
                        if (write != null && !writer.equals(primaryKey))
                            offer(links, new Link(writer, "FORMER_WRITE", write, head.get(writer).focus, 0));
                    }
                }
            }
        }

        for (String key : head.keySet()) {
            if (key.equals(primaryKey)) continue;
            Member b = base.get(key);
            Member h = head.get(key);
            if (a.valuePair(b) && z.valuePair(h)) {
                offer(links, new Link(key, "VALUE_CONTRACT", b.focus, h.focus, 0));
            }
            Integer callerB = b.calls.get(before);
            Integer callerH = h.calls.get(after);
            if (callerB != null && callerH != null) {
                offer(links, new Link(key, "CALLER", b.callerFocus(callerB), h.callerFocus(callerH), h.method.isPrivate() ? 5 : 2));
            }
            if (a.calls.containsKey(b.method) && z.calls.containsKey(h.method)) {
                int distance = Math.min(Math.abs(a.calls.get(b.method) - baseLine), Math.abs(z.calls.get(h.method) - headLine));
                if (distance <= 3) offer(links, new Link(key, "CALLEE", b.focus, h.focus, 4 + distance));
            }
            shared(links, key, a, z, b, h, baseLine, headLine, false);
            shared(links, key, a, z, b, h, baseLine, headLine, true);
            if (z.contract != null && h.method.isConstructorDeclaration() && links.containsKey(key)) {
                int previous = b.focus;
                for (String field : h.writes.keySet()) {
                    if (!owner.getFieldByName(field).isPresent()) {
                        offer(links, new Link(key, "VALUE_INIT", previous, h.writes.get(field), 2));
                        break;
                    }
                    previous = b.writes.getOrDefault(field, previous);
                }
            }
        }
        List<Link> result = new ArrayList<>(links.values());
        result.sort(Comparator.comparingInt((Link link) -> link.priority).thenComparing(link -> link.key));
        return result.subList(0, Math.min(2, result.size()));
    }

    private static Set<String> uniqueFields(TypeDeclaration<?> owner) {
        Set<String> fields = new HashSet<>();
        Set<String> duplicates = new HashSet<>();
        for (FieldDeclaration declaration : owner.getFields()) {
            for (VariableDeclarator v : declaration.getVariables())
                if (!fields.add(v.getNameAsString())) duplicates.add(v.getNameAsString());
        }
        fields.removeAll(duplicates);
        return fields;
    }

    private static void offer(Map<String, Link> links, Link link) {
        if (link.baseLine > 0 && link.headLine > 0 && (!links.containsKey(link.key)
                || link.priority < links.get(link.key).priority)) links.put(link.key, link);
    }

    private static void shared(Map<String, Link> links, String key, Member a, Member z, Member b, Member h,
                               int baseLine, int headLine, boolean reader) {
        Map<String, Integer> oldRefs = reader ? a.writes : a.reads;
        Map<String, Integer> newRefs = reader ? z.writes : z.reads;
        Map<String, Integer> oldSites = reader ? b.reads : b.writes;
        Map<String, Integer> newSites = reader ? h.reads : h.writes;
        Set<String> fields = new TreeSet<>(oldRefs.keySet());
        fields.addAll(newRefs.keySet());
        for (String field : fields) {
            boolean oldEdge = oldRefs.containsKey(field) && oldSites.containsKey(field);
            boolean newEdge = newRefs.containsKey(field) && newSites.containsKey(field);
            if (!oldEdge && !newEdge) continue;
            int distance = Math.min(Math.abs(baseLine - oldRefs.getOrDefault(field, -100)),
                Math.abs(headLine - newRefs.getOrDefault(field, -100)));
            if (distance > 3) continue;
            offer(links, new Link(key, reader ? "FIELD_READ" : "FIELD_WRITE",
                oldSites.getOrDefault(field, b.focus), newSites.getOrDefault(field, h.focus),
                oldEdge != newEdge ? 1 : 7 + distance));
        }
    }

    private static final class Member {
        final CallableDeclaration<?> method;
        final Map<CallableDeclaration<?>, Integer> calls = new IdentityHashMap<>();
        final Map<String, Integer> reads = new LinkedHashMap<>();
        final Map<String, Integer> writes = new LinkedHashMap<>();
        final Set<String> returnedVia = new HashSet<>();
        final Set<String> returnedFields = new TreeSet<>();
        final List<Integer> exits = new ArrayList<>();
        String contract;
        int focus;

        Member(TypeDeclaration<?> owner, CallableDeclaration<?> method, Set<String> fields, Methods flow) {
            this.method = method;
            if (method.isMethodDeclaration() && method.isPublic() && !method.isStatic()) {
                MethodDeclaration m = method.asMethodDeclaration();
                if ("hashCode()".equals(m.getSignature().asString()) && "int".equals(m.getTypeAsString())) contract = "hashCode";
                if (m.getSignature().asString().matches("equals\\((java\\.lang\\.)?Object\\)")
                        && "boolean".equals(m.getTypeAsString())) contract = "equals";
            }
            Set<String> shadowed = new HashSet<>();
            for (Parameter p : method.findAll(Parameter.class)) shadowed.add(p.getNameAsString());
            for (VariableDeclarator local : method.findAll(VariableDeclarator.class)) shadowed.add(local.getNameAsString());
            for (PatternExpr local : method.findAll(PatternExpr.class)) shadowed.add(local.getNameAsString());
            for (Statement stmt : method.findAll(Statement.class)) {
                if (stmt.isBlockStmt() || !direct(stmt)) continue;
                int line = stmt.getBegin().get().line;
                if (focus == 0) focus = line;
                if (stmt.isReturnStmt()) {
                    exits.add(line);
                    focus = (line + stmt.getEnd().get().line) / 2;
                }
            }
            for (Expression expr : method.findAll(Expression.class)) {
                if (!direct(expr)) continue;
                int line = expr.getBegin().get().line;
                if (expr.isMethodCallExpr() && method.isMethodDeclaration()) {
                    MethodCallExpr call = expr.asMethodCallExpr();
                    List<MethodCallExpr> reachable = flow.calls.get(method.asMethodDeclaration());
                    if (reachable == null || reachable.stream().noneMatch(c -> c == call)) continue;
                    Expression receiver = call.getScope().orElse(null);
                    boolean qualified = receiver != null && !self(receiver);
                    if (qualified && (!receiver.isNameExpr() || !receiver.asNameExpr().getNameAsString().equals(owner.getNameAsString())
                            || shadowed.contains(owner.getNameAsString()) || owner.getFieldByName(owner.getNameAsString()).isPresent()))
                        continue;
                    MethodDeclaration target = Methods.resolve(owner, method.asMethodDeclaration(), call);
                    if (target == null || (qualified && !target.isStatic())) continue;
                    calls.putIfAbsent(target, line);
                    Node parent = call.getParentNode().orElse(null);
                    if (parent instanceof MethodCallExpr && ((MethodCallExpr) parent).getScope().orElse(null) == call
                            && parent.getParentNode().orElse(null) instanceof ReturnStmt)
                        returnedVia.add(target.getTypeAsString());
                    continue;
                }
                String field;
                if (expr.isNameExpr()) {
                    field = expr.asNameExpr().getNameAsString();
                    if (shadowed.contains(field)) continue;
                } else if (expr.isFieldAccessExpr() && self(expr.asFieldAccessExpr().getScope())) {
                    field = expr.asFieldAccessExpr().getNameAsString();
                } else continue;
                if (!fields.contains(field)) continue;
                Node parent = expr.getParentNode().orElse(null);
                if (parent instanceof ReturnStmt) returnedFields.add(field);
                if (parent instanceof Expression && writes((Expression) parent, expr)) writes.putIfAbsent(field, line);
                else reads.putIfAbsent(field, line);
            }
        }

        private boolean valuePair(Member other) {
            return contract != null && other.contract != null && !contract.equals(other.contract);
        }

        private boolean self(Expression scope) {
            return scope.isThisExpr() && !scope.asThisExpr().getTypeName().isPresent();
        }

        private boolean writes(Expression parent, Expression value) {
            return (parent.isAssignExpr() && parent.asAssignExpr().getTarget() == value)
                || (parent.isUnaryExpr() && parent.asUnaryExpr().getOperator().asString().matches("\\+\\+|--"));
        }

        private boolean direct(Node node) {
            for (Node n = node; n != method; n = n.getParentNode().orElse(null)) {
                if (n == null || n instanceof BodyDeclaration || n instanceof LambdaExpr) return false;
                Node parent = n.getParentNode().orElse(null);
                if (parent instanceof IfStmt) {
                    IfStmt branch = (IfStmt) parent;
                    if (branch.getCondition().isBooleanLiteralExpr() && n != branch.getCondition()
                            && branch.getCondition().asBooleanLiteralExpr().getValue() != (n == branch.getThenStmt())) return false;
                }
            }
            return true;
        }

        private String wrapper(int line) {
            if (!method.isConstructorDeclaration()) return "";
            for (Statement stmt : method.asConstructorDeclaration().getBody().getStatements()) {
                if (!(stmt instanceof ExplicitConstructorInvocationStmt)) continue;
                ExplicitConstructorInvocationStmt init = (ExplicitConstructorInvocationStmt) stmt;
                if (init.isThis() || init.getBegin().get().line > line || init.getEnd().get().line < line) continue;
                if (init.getArguments().size() == 1 && init.getArgument(0).isObjectCreationExpr())
                    return init.getArgument(0).asObjectCreationExpr().getType().asString();
            }
            return "";
        }

        private int callerFocus(int call) {
            // Include a nearby early exit in the same window as the invocation.
            for (int exit : exits) if (exit < call && exit >= call - 9) return exit;
            return call;
        }
    }
}
