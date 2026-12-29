package com.vemo.codereview.review.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class ReviewBatchAggregator {
    private static final int RAW_LIMIT = 60000;
    private final ReviewScoreService scoreService;
    private final ObjectMapper objectMapper;

    public ReviewBatchAggregator(ReviewScoreService scoreService, ObjectMapper objectMapper) {
        this.scoreService = scoreService;
        this.objectMapper = objectMapper;
    }

    public AggregatedReviewOutput aggregate(List<ReviewBatchOutput> outputs) {
        ReviewSummary summary = new ReviewSummary();
        Map<String, ReviewCommentDraft> byHash = new LinkedHashMap<>();
        List<String> summaries = new ArrayList<String>();
        List<String> advice = new ArrayList<String>();
        Integer score = null;
        String risk = "LOW";
        String brief = null;
        int input = 0;
        int outputTokens = 0;
        long latency = 0;
        String model = null;
        for (ReviewBatchOutput item : outputs) {
            ReviewSummary current = item.getSummary();
            if (current.getSuggestedScore() != null) score = score == null
                ? current.getSuggestedScore() : Math.min(score, current.getSuggestedScore());
            boolean hasPending = current.getComments() != null && current.getComments().stream().anyMatch(this::pending);
            if (!hasPending) {
                if (rank(current.getRiskLevel()) > rank(risk)) {
                    risk = current.getRiskLevel();
                    brief = current.getBriefSummary();
                }
                addDistinct(summaries, current.getSummary());
                addDistinct(advice, current.getAdvice());
            }
            if (current.getComments() != null) for (ReviewCommentDraft comment : current.getComments()) {
                // A batch verdict may mix unverified claims with findings that survived location checks.
                if (hasPending && !pending(comment)) {
                    if (rank(comment.getSeverity()) > rank(risk)) {
                        risk = comment.getSeverity();
                        brief = comment.getMessage();
                    }
                    addDistinct(summaries, comment.getMessage());
                    addDistinct(advice, comment.getSuggestion());
                }
                String hash = StringUtils.hasText(comment.getCommentHash()) ? comment.getCommentHash() : hash(comment);
                comment.setCommentHash(hash);
                ReviewCommentDraft previous = byHash.get(hash);
                if (previous == null || (pending(previous) && !pending(comment))) {
                    byHash.put(hash, comment);
                }
            }
            if (item.getResponse() != null) {
                model = item.getResponse().getModel();
                if (item.getResponse().getUsage() != null) {
                    input += value(item.getResponse().getUsage().getPromptTokens());
                    outputTokens += value(item.getResponse().getUsage().getCompletionTokens());
                }
            }
            input += item.getAdditionalInputTokens();
            outputTokens += item.getAdditionalOutputTokens();
            latency += item.getLatencyMs();
        }
        List<ReviewCommentDraft> comments = new ArrayList<>(byHash.values());
        long pendingCount = comments.stream().filter(this::pending).count();
        if (pendingCount > 0) {
            brief = "明确问题 " + (comments.size() - pendingCount) + " 项，待确认 " + pendingCount
                + " 项。待确认项不计入风险等级和硬性规则扣分。";
            summaries.add(0, brief);
        }
        summary.setSuggestedScore(score);
        summary.setRiskLevel(risk);
        summary.setBriefSummary(brief == null && !summaries.isEmpty() ? summaries.get(0) : brief);
        summary.setSummary(joinWithin(summaries, 30000));
        summary.setAdvice(joinWithin(advice, 30000));
        summary.setComments(comments);
        if (!outputs.isEmpty()) scoreService.applyScores(summary);
        AggregatedReviewOutput result = new AggregatedReviewOutput();
        result.setSummary(summary);
        result.setProviderName("openai-compatible");
        result.setModelName(model);
        result.setInputTokens(input);
        result.setOutputTokens(outputTokens);
        result.setLatencyMs(latency);
        result.setRawResponse(rawTrace(outputs, byHash));
        return result;
    }

    private boolean pending(ReviewCommentDraft comment) {
        return "NEEDS_CONFIRMATION".equalsIgnoreCase(comment.getEvidenceType());
    }

    private String rawTrace(List<ReviewBatchOutput> outputs, Map<String, ReviewCommentDraft> retained) {
        List<Map<String, Object>> trace = new ArrayList<Map<String, Object>>();
        for (ReviewBatchOutput output : outputs) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("batchIndex", output.getBatchIndex());
            item.put("content", output.getRawContent() == null ? "" : output.getRawContent());
            item.put("truncated", false);
            if (!output.getInvestigationTrace().isEmpty()) {
                List<String> events = new ArrayList<>(output.getInvestigationTrace());
                if (output.getSummary().getComments() != null) {
                    for (ReviewCommentDraft candidate : output.getSummary().getComments()) {
                        if (candidate.getInvestigationId() == null) continue;
                        boolean kept = retained.get(candidate.getCommentHash()) == candidate;
                        String status = !kept ? "DUPLICATE" : pending(candidate) ? "PENDING" : "RETAINED";
                        events.add("AGGREGATE C" + candidate.getInvestigationId() + " " + status);
                    }
                }
                item.put("investigation", events);
            }
            trace.add(item);
        }
        int limit = RAW_LIMIT / Math.max(1, trace.size());
        String json = write(trace);
        while (json.getBytes(StandardCharsets.UTF_8).length > RAW_LIMIT) {
            // Trim all large contents in one pass before sacrificing any diagnostic events.
            if (limit >= 0) {
                boolean hasContent = false;
                for (Map<String, Object> item : trace) {
                    String content = (String) item.get("content");
                    hasContent |= !content.isEmpty();
                    if (content.codePointCount(0, content.length()) <= limit) continue;
                    item.put("content", content.substring(0, content.offsetByCodePoints(0, limit)));
                    item.put("truncated", true);
                }
                limit = !hasContent || limit == 0 ? -1 : limit / 2;
            } else {
                trimEvents(trace);
            }
            json = write(trace);
        }
        return json;
    }

    private void trimEvents(List<Map<String, Object>> trace) {
        boolean reduced = false;
        for (Map<String, Object> item : trace) {
            if (!item.containsKey("investigation")) continue;
            List<?> events = (List<?>) item.get("investigation");
            if (events.size() == 1 && events.contains("TRACE_TRUNCATED")) continue;
            int slice = events.size() / 4;
            List<Object> compact = new ArrayList<>(events.subList(0, slice));
            compact.add("TRACE_TRUNCATED");
            compact.addAll(events.subList(events.size() - slice, events.size()));
            item.put("investigation", compact);
            item.put("truncated", true);
            reduced = true;
        }
        if (!reduced) {
            // Batch metadata alone exceeds the limit. Retain a prefix and mark the last record.
            trace.subList(trace.size() / 2, trace.size()).clear();
            trace.get(trace.size() - 1).put("truncated", true);
        }
    }

    private String write(Object value) {
        try { return objectMapper.writeValueAsString(value); }
        catch (JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }
    private int rank(String risk) { return Arrays.asList("LOW", "MEDIUM", "HIGH", "CRITICAL").indexOf(risk); }
    private int value(Integer value) { return value == null ? 0 : value; }
    private void addDistinct(List<String> values, String value) { if (StringUtils.hasText(value) && !values.contains(value)) values.add(value); }
    private String joinWithin(List<String> values, int maxBytes) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            String candidate = result.length() == 0 ? value : result + "\n\n" + value;
            if (candidate.getBytes(StandardCharsets.UTF_8).length > maxBytes) break;
            if (result.length() > 0) result.append("\n\n");
            result.append(value);
        }
        return result.toString();
    }
    private String hash(ReviewCommentDraft comment) {
        try {
            String normalized = comment.getFilePath() + "|" + comment.getLine() + "|"
                + comment.getCategory() + "|" + comment.getMessage();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (byte item : digest) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
}
