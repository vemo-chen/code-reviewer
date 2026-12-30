package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ReviewResponseParser {

    private static final int DEFAULT_SUGGESTED_SCORE = 80;

    private final ObjectMapper objectMapper;

    public ReviewResponseParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public ReviewSummary parse(ChatCompletionResponse response) {
        String content = response == null ? null : response.getFirstContent();
        if (content == null || content.trim().isEmpty()) {
            throw new DomainException("REVIEW_RESULT_EMPTY", "Model response content is empty");
        }
        if (isLengthTruncated(response)) {
            throw new DomainException(
                "REVIEW_RESULT_TRUNCATED",
                "Model response was truncated before JSON completed. Increase max tokens or reduce prompt size."
            );
        }

        try {
            JsonNode root = readReviewJson(extractJson(content));
            ReviewSummary summary = new ReviewSummary();
            summary.setSuggestedScore(readScore(root, "suggestedScore", DEFAULT_SUGGESTED_SCORE));
            summary.setSummary(readText(root, "summary", "No summary provided"));
            summary.setBriefSummary(readText(root, "briefSummary", summary.getSummary()));
            summary.setRiskLevel(normalizeRiskLevel(readText(root, "riskLevel", "MEDIUM")));
            summary.setScoreReason(readText(root, "scoreReason", null));
            summary.setAdvice(readText(root, "advice", null));
            summary.setComments(parseComments(root.path("comments")));
            return summary;
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new DomainException(
                "REVIEW_RESULT_PARSE_ERROR",
                "Failed to parse review result JSON. Response length: " + content.length()
            );
        }
    }

    private JsonNode readReviewJson(String json) throws JsonProcessingException {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException ex) {
            return objectMapper.readTree(repairJsonStringLiterals(json));
        }
    }

    public static boolean isLengthTruncated(ChatCompletionResponse response) {
        if (response == null || response.getChoices() == null || response.getChoices().isEmpty()) {
            return false;
        }
        ChatCompletionResponse.Choice choice = response.getChoices().get(0);
        return choice != null && "length".equalsIgnoreCase(choice.getFinishReason());
    }

    private String extractJson(String content) {
        String trimmed = content == null ? "" : content.trim();
        if (trimmed.startsWith("```")) {
            int firstLineBreak = trimmed.indexOf('\n');
            if (firstLineBreak >= 0) {
                trimmed = trimmed.substring(firstLineBreak + 1).trim();
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.lastIndexOf("```")).trim();
            }
        }

        int jsonStart = trimmed.indexOf('{');
        int jsonEnd = trimmed.lastIndexOf('}');
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            return trimmed.substring(jsonStart, jsonEnd + 1);
        }
        return trimmed;
    }

    private String repairJsonStringLiterals(String json) {
        if (json == null || json.isEmpty()) {
            return json;
        }
        StringBuilder repaired = new StringBuilder(json.length() + 32);
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < json.length(); i++) {
            char current = json.charAt(i);
            if (!inString) {
                if (current == '"') {
                    inString = true;
                }
                repaired.append(current);
                continue;
            }
            if (escaped) {
                repaired.append(current);
                escaped = false;
                continue;
            }
            if (current == '\\') {
                repaired.append(current);
                escaped = true;
                continue;
            }
            if (current == '"') {
                if (isLikelyClosingQuote(json, i)) {
                    inString = false;
                    repaired.append(current);
                } else {
                    repaired.append("\\\"");
                }
                continue;
            }
            if (current == '\n') {
                repaired.append("\\n");
                continue;
            }
            if (current == '\r') {
                repaired.append("\\r");
                continue;
            }
            if (current == '\t') {
                repaired.append("\\t");
                continue;
            }
            repaired.append(current);
        }
        return repaired.toString();
    }

    private boolean isLikelyClosingQuote(String json, int quoteIndex) {
        for (int i = quoteIndex + 1; i < json.length(); i++) {
            char next = json.charAt(i);
            if (Character.isWhitespace(next)) {
                continue;
            }
            return next == ':' || next == ',' || next == '}' || next == ']';
        }
        return true;
    }

    private List<ReviewCommentDraft> parseComments(JsonNode commentsNode) {
        if (commentsNode == null || !commentsNode.isArray()) {
            throw new DomainException("REVIEW_RESULT_PARSE_ERROR", "Review result must contain a comments array");
        }

        List<ReviewCommentDraft> comments = new ArrayList<ReviewCommentDraft>();
        for (JsonNode commentNode : commentsNode) {
            if (!commentNode.isObject()) {
                throw new DomainException("REVIEW_RESULT_PARSE_ERROR", "Each review comment must be an object");
            }
            ReviewCommentDraft draft = new ReviewCommentDraft();
            draft.setFilePath(readText(commentNode, "filePath", "UNKNOWN"));
            draft.setLine(positiveLine(commentNode.path("line")));
            draft.setMalformedLine(commentNode.hasNonNull("line") && draft.getLine() == null);
            if (ReviewExperiment.deletionMapping() && commentNode.hasNonNull("oldLine")) {
                draft.setOldLine(positiveLine(commentNode.path("oldLine")));
                if (draft.getOldLine() == null) draft.setMappingStatus("INVALID_OLD");
            }
            draft.setSeverity(normalizeSeverity(readText(commentNode, "severity", "MEDIUM")));
            draft.setCategory(normalizeCategory(readText(commentNode, "category", "General")));
            draft.setMessage(readText(commentNode, "message", ""));
            draft.setSuggestion(readText(commentNode, "suggestion", null));
            JsonNode existingCode = commentNode.get("existingCode");
            if (existingCode != null && !existingCode.isNull()) {
                // Preserve indentation. Invalid excerpts must not enable the legacy line-only fallback.
                draft.setExistingCode(existingCode.isTextual() ? existingCode.textValue() : "");
            }
            draft.setSuggestedCode(readText(commentNode, "suggestedCode", null));
            draft.setCodeStartLine(positiveLine(commentNode.path("codeStartLine")));
            draft.setCodeEndLine(positiveLine(commentNode.path("codeEndLine")));
            draft.setEvidenceType(normalizeEvidenceType(commentNode.path("evidenceType"), draft.getLine()));
            draft.setConfidence(normalizeConfidence(readText(commentNode, "confidence", "MEDIUM")));
            draft.setCommentHash(buildCommentHash(draft));
            comments.add(draft);
        }
        return comments;
    }

    private Integer positiveLine(JsonNode field) {
        return field.isInt() && field.intValue() > 0 ? field.intValue() : null;
    }

    private String readText(JsonNode node, String fieldName, String defaultValue) {
        JsonNode field = node.path(fieldName);
        if (field.isMissingNode() || field.isNull()) {
            return defaultValue;
        }
        String value = field.asText();
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }

    private Integer readScore(JsonNode node, String fieldName, int defaultValue) {
        JsonNode field = node.path(fieldName);
        if (field.isInt() || field.isLong()) {
            return clampScore(field.asInt());
        }
        if (field.isTextual()) {
            try {
                return clampScore(Integer.parseInt(field.asText().trim()));
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private int clampScore(int value) {
        return Math.max(0, Math.min(100, value));
    }

    private String normalizeRiskLevel(String value) {
        return normalizeEnum(value, "LOW", "MEDIUM", "HIGH", "CRITICAL");
    }

    private String normalizeSeverity(String value) {
        return normalizeEnum(value, "LOW", "MEDIUM", "HIGH", "CRITICAL");
    }

    private String normalizeEvidenceType(JsonNode field, Integer line) {
        if (line == null) {
            return "NEEDS_CONFIRMATION";
        }
        if (field.isMissingNode() || field.isNull()) {
            return "DIFF_ONLY";
        }
        String value = field.asText().trim().toUpperCase(Locale.ROOT);
        return "DIFF_ONLY".equals(value) || "DIFF_WITH_CONTEXT".equals(value) ? value : "NEEDS_CONFIRMATION";
    }

    private String normalizeConfidence(String value) {
        return normalizeEnum(value, "LOW", "MEDIUM", "HIGH");
    }

    private String normalizeCategory(String value) {
        if (!StringUtils.hasText(value)) {
            return "General";
        }
        String normalized = value.trim();
        String upper = normalized.toUpperCase(Locale.ROOT);
        if ("CORRECTNESS".equals(upper) || "FUNCTIONALITY".equals(upper)) {
            return "Correctness";
        }
        if ("SECURITY".equals(upper)) {
            return "Security";
        }
        if ("MAINTAINABILITY".equals(upper) || "MAINTAINABLE".equals(upper)) {
            return "Maintainability";
        }
        if ("PERFORMANCE".equals(upper)) {
            return "Performance";
        }
        if ("PROJECT_HARD_RULE".equals(upper) || "PROJECT HARD RULE".equals(upper)
            || "HARD_RULE".equals(upper) || "HARD_RULES".equals(upper)) {
            return "Project hard rule";
        }
        if ("GENERAL".equals(upper) || "OTHER".equals(upper)) {
            return "General";
        }
        return normalized;
    }

    private String normalizeEnum(String value, String... allowed) {
        if (value == null) {
            return "MEDIUM";
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        for (String item : allowed) {
            if (item.equals(normalized)) {
                return normalized;
            }
        }
        return "MEDIUM";
    }

    static String buildCommentHash(ReviewCommentDraft draft) {
        String raw = new StringBuilder()
            .append(draft.getFilePath()).append('|')
            .append(draft.getLine()).append('|')
            .append(draft.getSeverity()).append('|')
            .append(draft.getCategory()).append('|')
            .append(draft.getMessage()).append('|')
            .append(draft.getSuggestion())
            .toString();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte item : bytes) {
                hex.append(String.format("%02x", item));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new DomainException("REVIEW_HASH_ERROR", "Failed to generate comment hash");
        }
    }
}
