package com.vemo.codereview.review.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.vemo.codereview.review.service.ReviewControlFlowAnalyzer.Methods;
import java.util.ArrayList;
import java.util.List;

/** Counterexamples are local to a claim. An explicit conflict warrants review, never automatic rejection. */
final class ReviewCounterEvidence {
    private ReviewCounterEvidence() {}

    static String instructions() {
        if (!ReviewExperiment.counterEvidence()) return "";
        return "\n每条 verdict 的 counterCode 必须是单个大写英文枚举，解释只写在 reason。按原主张的输入和执行顺序验证。"
            + "核实每个前置条件、重试或后备分支能否匹配整个输入，尤其检查 &&、||、提前退出以及被调方法的空值保护。"
            + "比较旧入口及其委托的实际返回、异常和副作用，reason 简述决定性一步。"
            + (ReviewExperiment.outcomeCheck()
                ? "区分局部行为与整个入口的最终结果。旧方法已有相同异常不代表新消费者也曾退出，旧捷径相同不代表新规则曾经存在。"
                    + "对照同一触发下的最后一次写入、外部动作、清理及下一次消费。SAME 必须证明约束和最终故障均相同。"
                    + "OTHER 必须指出与主张冲突的实际执行结果，不能仅凭意图或未找到代码。"
                : "")
            + "CONFIRM 用 NEW（新故障或新契约确实可达）。REFUTE 用 SAME（原来已有同一故障）、GUARD（被保护）、"
            + "INPUT（输入无法走通）或 OTHER（其他明确反证）。看不到决定性代码用 OPEN 和 UNCERTAIN，指出 gap。\n";
    }

    static String schemaField() {
        return ReviewExperiment.counterEvidence() ? "\"counterCode\":\"NEW|SAME|GUARD|INPUT|OTHER|OPEN\"," : "";
    }

    static String conflict(JsonNode row, boolean paired, List<String> trace) {
        if (!ReviewExperiment.counterEvidence()) return null;
        // Older model replies only include decision + reason. Preserve their existing evidence checks.
        if (!row.has("counterCode") && !row.has("counter")) {
            trace.add("COUNTER_DETAIL C" + row.get("id").intValue() + " OMITTED");
            return null;
        }
        String decision = row.path("decision").asText();
        String counter = row.path(row.has("counterCode") ? "counterCode" : "counter").asText("").trim();
        if (row.has("counterCode") && row.has("counter")
                && !counter.equals(row.path("counter").asText("").trim())) return "COUNTER_CONFLICT";
        String expected;
        switch (counter) {
            case "NEW": expected = "CONFIRM"; break;
            case "SAME":
            case "GUARD":
            case "INPUT":
            case "OTHER": expected = "REFUTE"; break;
            case "OPEN": expected = "UNCERTAIN"; break;
            default: return "INVALID_COUNTER";
        }
        trace.add("COUNTER_DETAIL C" + row.get("id").intValue() + " " + counter);
        if (!decision.equals(expected)) return "COUNTER_CONFLICT";
        if (paired && "SAME".equals(counter) && !"SAME".equals(row.at("/delta/kind").asText().trim()))
            return "MISSING_SAME_EVIDENCE";
        return null;
    }

    // A direct invocation on an unchanged parameter cannot run with a null receiver
    // when every such invocation on the indicated line requires that parameter to be non-null.
    static boolean guarded(CallableDeclaration<?> site, int line, String name) {
        if (site == null || name.isEmpty() || !site.getParameterByName(name).isPresent()) return false;
        for (AssignExpr write : site.findAll(AssignExpr.class)) {
            Expression target = write.getTarget();
            while (target.isEnclosedExpr()) target = target.asEnclosedExpr().getInner();
            if (target.isNameExpr() && name.equals(target.asNameExpr().getNameAsString())) return false;
        }
        boolean found = false;
        for (MethodCallExpr call : site.findAll(MethodCallExpr.class)) {
            if (call.getName().getBegin().get().line != line || !call.getScope().isPresent()) continue;
            Expression scope = call.getScope().get();
            if (!scope.isNameExpr() || !name.equals(scope.asNameExpr().getNameAsString())) continue;
            if (call.findAncestor(CallableDeclaration.class).orElse(null) != site
                    || call.findAncestor(LambdaExpr.class).isPresent() || !guardedCall(site, call, name)) return false;
            found = true;
        }
        return found;
    }

    private static boolean guardedCall(CallableDeclaration<?> method, Node child, String name) {
        while (child != method) {
            Node parent = child.getParentNode().get();
            if (parent instanceof BinaryExpr) {
                BinaryExpr binary = (BinaryExpr) parent;
                if (binary.getRight() == child && (binary.getOperator() == BinaryExpr.Operator.AND
                        || binary.getOperator() == BinaryExpr.Operator.OR)
                        && requiresNonNull(binary.getLeft(), name, binary.getOperator() == BinaryExpr.Operator.AND)) return true;
            } else if (parent instanceof ConditionalExpr) {
                ConditionalExpr choice = (ConditionalExpr) parent;
                if (choice.getCondition() != child && requiresNonNull(choice.getCondition(), name,
                        choice.getThenExpr() == child)) return true;
            } else if (parent instanceof BlockStmt) {
                for (Statement previous : ((BlockStmt) parent).getStatements()) {
                    if (previous == child) break;
                    if (!previous.isIfStmt()) continue;
                    IfStmt branch = previous.asIfStmt();
                    Statement exit = branch.getThenStmt();
                    if (exit.isBlockStmt() && exit.asBlockStmt().getStatements().size() == 1)
                        exit = exit.asBlockStmt().getStatement(0);
                    if ((exit.isReturnStmt() || exit.isThrowStmt())
                            && requiresNonNull(branch.getCondition(), name, false)) return true;
                }
            } else if (parent instanceof IfStmt) {
                IfStmt test = (IfStmt) parent;
                if (test.getCondition() != child && requiresNonNull(test.getCondition(), name,
                        test.getThenStmt() == child)) return true;
            }
            child = parent;
        }
        return false;
    }

    private static boolean requiresNonNull(Expression condition, String name, boolean positive) {
        while (condition.isEnclosedExpr()) condition = condition.asEnclosedExpr().getInner();
        if (!condition.isBinaryExpr()) return false;
        BinaryExpr guard = condition.asBinaryExpr();
        if (guard.getOperator() != (positive ? BinaryExpr.Operator.NOT_EQUALS : BinaryExpr.Operator.EQUALS)) return false;
        Expression value = guard.getLeft().isNullLiteralExpr() ? guard.getRight() : guard.getLeft();
        return (guard.getLeft().isNullLiteralExpr() || guard.getRight().isNullLiteralExpr())
            && value.isNameExpr() && name.equals(value.asNameExpr().getNameAsString());
    }

    // The independent recheck has no original diff. A new helper has no B/H pair, yet can
    // contain the decisive guard or failure. Show at most two local declarations as HEAD only.
    static List<MethodDeclaration> callees(CallableDeclaration<?> site, int anchor) {
        List<MethodDeclaration> result = new ArrayList<>();
        if (!site.isMethodDeclaration() || !(site.getParentNode().orElse(null) instanceof TypeDeclaration)) return result;
        TypeDeclaration<?> type = (TypeDeclaration<?>) site.getParentNode().get();
        collect(site.asMethodDeclaration(), type, anchor, result);
        if (result.size() == 1) collect(result.get(0), type, -1, result);
        return result;
    }

    private static void collect(MethodDeclaration method, TypeDeclaration<?> type, int anchor,
                                List<MethodDeclaration> result) {
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (anchor > 0 && call.getName().getBegin().get().line != anchor) continue;
            if (call.findAncestor(MethodDeclaration.class).orElse(null) != method
                    || call.findAncestor(LambdaExpr.class).isPresent()) continue;
            if (call.getScope().isPresent() && (!call.getScope().get().isThisExpr()
                    || call.getScope().get().asThisExpr().getTypeName().isPresent())) continue;
            MethodDeclaration target = Methods.resolve(type, method, call);
            if (target == null || target == method || result.contains(target) || !target.getBody().isPresent()) continue;
            result.add(target);
            if (result.size() == 2) break;
        }
    }
}
