package com.vemo.codereview.review.service;

import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ReviewScoreService {

    private static final int DEFAULT_SUGGESTED_SCORE = 80;

    public void applyScores(ReviewSummary summary) {
        if (summary == null) {
            return;
        }

        int suggestedScore = clampScore(summary.getSuggestedScore());
        if (summary.getSuggestedScore() == null) {
            suggestedScore = DEFAULT_SUGGESTED_SCORE;
        }
        Map<String, Integer> countsBySeverity = countHardRulesBySeverity(summary.getComments());
        int deductionScore = countsBySeverity.entrySet().stream()
            .mapToInt(entry -> resolveDeduction(entry.getKey()) * entry.getValue()).sum();
        int finalScore = Math.max(0, suggestedScore - deductionScore);

        summary.setSuggestedScore(suggestedScore);
        summary.setDeductionScore(deductionScore);
        summary.setFinalScore(finalScore);
        summary.setScoreReason(buildScoreReason(countsBySeverity, suggestedScore, finalScore));
    }

    private Map<String, Integer> countHardRulesBySeverity(List<ReviewCommentDraft> comments) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (comments == null || comments.isEmpty()) {
            return counts;
        }
        Map<String, String> strongestByProblem = new LinkedHashMap<>();
        for (ReviewCommentDraft comment : comments) {
            if (!isHardRuleViolation(comment)) {
                continue;
            }
            strongestByProblem.merge(buildProblemTypeKey(comment), normalizeSeverity(comment.getSeverity()),
                (first, next) -> resolveDeduction(first) >= resolveDeduction(next) ? first : next);
        }
        for (String severity : strongestByProblem.values()) {
            counts.merge(severity, 1, Integer::sum);
        }
        return counts;
    }

    private String buildScoreReason(Map<String, Integer> countsBySeverity, int suggestedScore, int finalScore) {
        List<String> parts = new ArrayList<String>();
        parts.add("模型建议分: " + suggestedScore);

        if (countsBySeverity.isEmpty()) {
            parts.add("未命中项目硬性规则扣分");
        }

        for (Map.Entry<String, Integer> entry : countsBySeverity.entrySet()) {
            int count = entry.getValue();
            int amount = resolveDeduction(entry.getKey()) * count;
            parts.add("命中 " + count + " 个" + toChineseSeverity(entry.getKey()) + "级项目硬性规则问题，扣 " + amount + " 分");
        }
        parts.add("最终得分: " + finalScore);
        return String.join("；", parts);
    }

    private boolean isHardRuleViolation(ReviewCommentDraft comment) {
        if (comment == null || !StringUtils.hasText(comment.getCategory()) || !StringUtils.hasText(comment.getMessage())
            || "NEEDS_CONFIRMATION".equalsIgnoreCase(comment.getEvidenceType())) {
            return false;
        }
        String category = comment.getCategory().trim().toUpperCase(Locale.ROOT);
        return "项目硬性规范".equals(category) || "项目硬性规则".equals(category)
            || "PROJECT HARD RULE".equals(category) || "PROJECT_HARD_RULE".equals(category)
            || "HARD_RULE".equals(category) || "HARD_RULES".equals(category);
    }

    private String buildProblemTypeKey(ReviewCommentDraft comment) {
        // All accepted category labels denote the same hard-rule class across files.
        return normalizeText(comment.getMessage());
    }

    private String normalizeText(String value) {
        if (!StringUtils.hasText(value)) {
            return "-";
        }
        return value.replaceAll("\\s+", "")
            .replace('，', ':')
            .toLowerCase(Locale.ROOT);
    }

    private int clampScore(Integer score) {
        if (score == null) {
            return DEFAULT_SUGGESTED_SCORE;
        }
        return Math.max(0, Math.min(100, score));
    }

    private int resolveDeduction(String severity) {
        String normalized = normalizeSeverity(severity);
        if ("CRITICAL".equals(normalized)) {
            return 10;
        }
        if ("HIGH".equals(normalized)) {
            return 6;
        }
        if ("LOW".equals(normalized)) {
            return 2;
        }
        return 4;
    }

    private String normalizeSeverity(String severity) {
        if (!StringUtils.hasText(severity)) {
            return "MEDIUM";
        }
        String normalized = severity.trim().toUpperCase(Locale.ROOT);
        if ("CRITICAL".equals(normalized) || "HIGH".equals(normalized)
            || "MEDIUM".equals(normalized) || "LOW".equals(normalized)) {
            return normalized;
        }
        return "MEDIUM";
    }

    private String toChineseSeverity(String severity) {
        String normalized = normalizeSeverity(severity);
        if ("CRITICAL".equals(normalized)) {
            return "严重";
        }
        if ("HIGH".equals(normalized)) {
            return "高";
        }
        if ("LOW".equals(normalized)) {
            return "低";
        }
        return "中";
    }
}
