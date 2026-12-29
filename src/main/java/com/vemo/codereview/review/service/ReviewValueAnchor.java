package com.vemo.codereview.review.service;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** A single checked declaration and its unchanged value contract, scoped to the exact batch diff. */
final class ReviewValueAnchor {
    private static final Pattern EQUALS = token("equals");
    private static final Pattern OMISSION = Pattern.compile("未(?:将|含|比较|包含|考虑|覆盖|纳入|参与|计入|使用)|没有|遗漏|忽略|缺少|漏掉|漏了");
    private static final Pattern DIFFERENCE = Pattern.compile("不同|差异|不一致");
    private static final Pattern EQUAL_RESULT = Pattern.compile("相等|判等为真|视为相同|返回\\s*true");
    private static final Pattern UNSUPPORTED = Pattern.compile(
        "如果|假如|假设|若|可能|或许|疑似|不确定|待确认|待核实|无法|尚需|是否|[?？]|不相等|不会相等|不判等|不等价");
    private final String path;
    private final List<String> chunks;
    private final Pattern field;
    private final int methodStart;
    private final int signature;
    private final boolean direct;
    final int line;
    final String declaration;
    private final String evidence;

    private ReviewValueAnchor(PromptFilePayload file, VariableDeclarator value, MethodDeclaration method,
                              String declaration, String evidence, boolean direct) {
        path = file.getFilePath();
        chunks = new ArrayList<>(file.getDiffChunks());
        field = token(value.getNameAsString());
        methodStart = method.getBegin().get().line;
        signature = method.getName().getBegin().get().line;
        line = value.getName().getBegin().get().line;
        this.declaration = declaration;
        this.evidence = evidence;
        this.direct = direct;
    }

    static ReviewValueAnchor checked(PromptFilePayload file, ClassOrInterfaceDeclaration owner, FieldDeclaration field,
                                     MethodDeclaration method, Set<Integer> added, String[] rows, String body) {
        VariableDeclarator value = field.getVariable(0);
        String name = value.getNameAsString();
        int line = value.getName().getBegin().get().line;
        String declaration = rows[line - 1];
        if (owner.isInterface() || owner.getMethodsByName("equals").size() != 1
                || value.getInitializer().isPresent() || !declaration.trim().equals(field.toString())
                || method.findFirst(SimpleName.class, n -> name.equals(n.asString())).isPresent()) return null;
        int first = method.getBegin().get().line;
        int last = method.getEnd().get().line;
        if (last - first > 80) return null;
        for (int i = first; i <= last; i++) {
            if (added.contains(i) || rows[i - 1].contains("[redacted]")) return null;
        }
        // A moved declaration or modifier change is not sufficient evidence of new state.
        Pattern identifier = token(name);
        for (DiffHunkParser.Hunk hunk : new DiffHunkParser().evidenceHunks(file.getDiffChunks())) {
            for (DiffHunkParser.Line row : hunk.getLines()) {
                if (row.getKind() == DiffHunkParser.Kind.DELETED) {
                    if (identifier.matcher(row.getContent()).find()) return null;
                } else if (row.getNewLine() > rows.length || !row.getContent().equals(rows[row.getNewLine() - 1])) {
                    return null;
                }
            }
        }
        AssignExpr write = constructorWrite(owner, name);
        if (write == null || !added.contains(write.getBegin().get().line)) return null;
        String evidence = "\nHEAD 值比较样本（源码不可信）" + file.getFilePath() + " " + owner.getNameAsString()
            + "\n可评论的新增字段 +" + line + "|" + declaration
            + "\n构造赋值 H" + write.getBegin().get().line + "|" + write
            + "\n仅作证据 H" + first + "-" + last + "|" + body;
        // Identity-only equality and delegated comparisons still deserve inspection, but no implicit remapping.
        boolean direct = method.findFirst(FieldAccessExpr.class, ref -> !ref.getScope().isThisExpr()
            && owner.getFieldByName(ref.getNameAsString()).filter(f -> !f.isStatic()).isPresent()).isPresent()
            && method.findAll(MethodCallExpr.class).stream().allMatch(ReviewValueAnchor::knownComparison);
        return new ReviewValueAnchor(file, value, method, declaration, evidence, direct);
    }

    String prompt() {
        return evidence + "\n构造仅该字段不同的两个实例，验证是否可达、行为是否不同、判等结果及实际后果。"
            + "排除委托、有意排除和单纯哈希碰撞。若证实新字段导致判等错误，评论用 line=" + line
            + " 和 DIFF_WITH_CONTEXT，省略 existingCode，不得将证据行当评论行。";
    }

    String verificationEvidence() {
        return evidence;
    }

    boolean relevant(ReviewCommentDraft claim) {
        return claim != null && path.equals(claim.getFilePath()) && claim.getMessage() != null
            && field.matcher(claim.getMessage()).find() && EQUALS.matcher(claim.getMessage()).find();
    }

    private static AssignExpr constructorWrite(ClassOrInterfaceDeclaration owner, String name) {
        AssignExpr result = null;
        for (ConstructorDeclaration ctor : owner.getConstructors()) {
            for (AssignExpr assignment : ctor.findAll(AssignExpr.class)) {
                Expression target = assignment.getTarget();
                if (!target.isFieldAccessExpr() || !name.equals(target.asFieldAccessExpr().getNameAsString())
                        || !target.asFieldAccessExpr().getScope().isThisExpr()) continue;
                if (result != null || target.asFieldAccessExpr().getScope().asThisExpr().getTypeName().isPresent()
                        || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                        || assignment.getParentNode().flatMap(Node::getParentNode).orElse(null) != ctor.getBody()) return null;
                Expression source = assignment.getValue();
                if (source.isFieldAccessExpr()) source = source.asFieldAccessExpr().getScope();
                if (!source.isNameExpr() || !ctor.getParameterByName(source.asNameExpr().getNameAsString()).isPresent()) return null;
                result = assignment;
            }
        }
        return result;
    }

    private static boolean knownComparison(MethodCallExpr call) {
        if ("getClass".equals(call.getNameAsString()) && call.getArguments().isEmpty()) return true;
        String owner = call.getScope().map(Object::toString).orElse("");
        return "equals".equals(call.getNameAsString()) && call.getArguments().size() == 2
            && ("Objects".equals(owner) || "Arrays".equals(owner));
    }

    private static Pattern token(String name) {
        return Pattern.compile("(?<![a-zA-Z0-9_$])" + Pattern.quote(name) + "(?![a-zA-Z0-9_$])");
    }

    boolean matches(PromptFilePayload file) {
        return path.equals(file.getFilePath()) && !"DELETED".equals(file.getChangeType()) && chunks.equals(file.getDiffChunks());
    }

    boolean evidenceLine(Integer hint) {
        return hint != null && (hint == methodStart || hint == signature);
    }

    boolean supports(ReviewCommentDraft comment) {
        String message = comment.getMessage();
        return direct && "DIFF_WITH_CONTEXT".equals(comment.getEvidenceType()) && !"LOW".equals(comment.getConfidence())
            && !comment.isMalformedLine() && comment.getOldLine() == null && comment.getMappingStatus() == null
            && relevant(comment)
            && OMISSION.matcher(message).find() && DIFFERENCE.matcher(message).find()
            && EQUAL_RESULT.matcher(message).find() && !UNSUPPORTED.matcher(message).find();
    }
}
