package com.vemo.codereview.review.service;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewContextRisk;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class JavaSemanticContextExpansionStrategy extends AbstractTextContextExpansionStrategy implements ContextExpansionStrategy {

    @Override
    public boolean supports(String filePath) {
        return filePath != null && filePath.toLowerCase().endsWith(".java");
    }

    @Override
    public List<ReviewCodeSnippet> expand(
        GitLabChangesPayload.Change change,
        String fileContent,
        List<Integer> changedLines,
        ReviewContextRisk risk) {
        if (!StringUtils.hasText(fileContent) || changedLines == null || changedLines.isEmpty()) {
            return Collections.emptyList();
        }
        try {
            CompilationUnit compilationUnit = StaticJavaParser.parse(fileContent);
            List<String> lines = lines(fileContent);
            List<ReviewCodeSnippet> snippets = new ArrayList<ReviewCodeSnippet>();
            List<BodyDeclaration> declarations = compilationUnit.findAll(BodyDeclaration.class);
            declarations.sort(Comparator.comparingInt(this::nodeLength).thenComparingInt(this::declarationPriority));
            // Each line belongs to the smallest declaration covering it. Emit that declaration only once.
            NavigableSet<Integer> remaining = new TreeSet<Integer>(changedLines);
            for (Node node : declarations) {
                if (remaining.isEmpty()) {
                    break;
                }
                if (!node.getRange().isPresent()) {
                    continue;
                }
                int start = node.getRange().get().begin.line;
                int end = node.getRange().get().end.line;
                // A blank line between methods can select the entire type. Let the local window
                // cover these lines instead of repeating hundreds of unrelated declarations.
                if (node instanceof TypeDeclaration && end - start > 60) continue;
                NavigableSet<Integer> covered = remaining.subSet(start, true, end, true);
                if (!covered.isEmpty()) {
                    snippets.add(snippet(title(node), lines, start, end));
                    covered.clear();
                }
            }
            snippets.sort(Comparator.comparing(ReviewCodeSnippet::getStartLine));
            return snippets;
        } catch (RuntimeException ex) {
            return Collections.emptyList();
        }
    }

    private int declarationPriority(Node node) {
        if (node instanceof MethodDeclaration) return 0;
        if (node instanceof ConstructorDeclaration) return 1;
        if (node instanceof FieldDeclaration) return 2;
        return 3;
    }

    private int nodeLength(Node node) {
        return node.getRange().map(range -> range.end.line - range.begin.line).orElse(Integer.MAX_VALUE);
    }

    private String title(Node node) {
        if (node instanceof MethodDeclaration) {
            return "method " + ((MethodDeclaration) node).getNameAsString();
        }
        if (node instanceof ConstructorDeclaration) {
            return "constructor " + ((ConstructorDeclaration) node).getNameAsString();
        }
        if (node instanceof FieldDeclaration) {
            return "field";
        }
        return "java semantic block";
    }
}
