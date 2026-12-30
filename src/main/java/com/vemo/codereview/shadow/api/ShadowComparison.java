package com.vemo.codereview.shadow.api;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.springframework.util.StringUtils;

/** Only fields in these views may leave the service. Snapshots, leases and raw failure text stay private. */
@Getter
public class ShadowComparison {
    private final long id;
    private final long projectId;
    private final String projectName;
    private final int roundNo;
    private final long originalTaskId;
    private final long originalResultId;
    private final String taskType;
    private final String targetId;
    private final String targetTitle;
    private final String submitBranch;
    private final String operatorName;
    private final String headSha;
    private final String baseSha;
    private final String engineVersion;
    private final String modelName;
    private final String status;
    private final String originalFinishedAt;
    private final String createdAt;
    private final String finishedAt;
    private final Integer originalScore;
    private final Integer shadowScore;
    private final int originalIssueCount;
    private final Integer shadowIssueCount;
    private final Long originalTokens;
    private final Long shadowTokens;
    private final Long originalLatencyMs;
    private final Long shadowLatencyMs;
    private final int retryCount;
    private final String nextRetryAt;
    private String errorMessage;
    private Integer commonCount;
    private Integer shadowOnlyCount;
    private Integer originalOnlyCount;
    private Integer pendingCount;
    private Summary original;
    private Summary shadow;
    private List<Pair> issues;
    private List<Issue> pendingIssues;

    private ShadowComparison(ResultSet rs) throws SQLException {
        id = rs.getLong("id");
        projectId = rs.getLong("project_id");
        projectName = rs.getString("project_name");
        roundNo = rs.getInt("round_no");
        originalTaskId = rs.getLong("original_task_id");
        originalResultId = rs.getLong("original_result_id");
        taskType = rs.getString("task_type");
        targetId = rs.getString("target_id");
        targetTitle = rs.getString("target_title");
        submitBranch = rs.getString("submit_branch");
        operatorName = rs.getString("operator_name");
        headSha = rs.getString("head_sha");
        baseSha = rs.getString("base_sha");
        engineVersion = rs.getString("engine_version");
        modelName = rs.getString("model_name");
        status = rs.getString("status");
        originalFinishedAt = ShadowProjectService.format(rs.getTimestamp("original_finished_at"));
        createdAt = ShadowProjectService.format(rs.getTimestamp("created_at"));
        finishedAt = ShadowProjectService.format(rs.getTimestamp("finished_at"));
        originalScore = rs.getObject("original_score", Integer.class);
        shadowScore = rs.getObject("shadow_score", Integer.class);
        originalIssueCount = rs.getInt("original_issue_count");
        shadowIssueCount = rs.getObject("shadow_issue_count", Integer.class);
        originalTokens = rs.getObject("original_tokens", Long.class);
        shadowTokens = rs.getObject("shadow_tokens", Long.class);
        originalLatencyMs = rs.getObject("original_latency_ms", Long.class);
        shadowLatencyMs = rs.getObject("latency_ms", Long.class);
        retryCount = rs.getInt("retry_count");
        nextRetryAt = ShadowProjectService.format(rs.getTimestamp("next_retry_at"));
        if ("FAILED".equals(status)) {
            errorMessage = "影子审查执行失败";
        } else if ("SKIPPED".equals(status)) {
            errorMessage = "未满足影子审查条件，已跳过";
        }
    }

    ShadowComparison(ResultSet rs, ObjectReader reader, boolean detail) throws SQLException {
        this(rs);
        boolean success = "SUCCESS".equals(status);
        if (!detail) {
            if (success) {
                commonCount = rs.getObject("common_count", Integer.class);
                pendingCount = rs.getObject("pending_count", Integer.class);
                if (commonCount != null && shadowIssueCount != null) {
                    originalOnlyCount = originalIssueCount - commonCount;
                    shadowOnlyCount = shadowIssueCount - commonCount;
                }
            }
            return;
        }
        issues = new ArrayList<>();
        pendingIssues = new ArrayList<>();
        try {
            ReviewSummary left = read(reader, rs.getString("original_result_json"));
            original = new Summary(left);
            if (success) {
                ReviewSummary right = read(reader, rs.getString("shadow_result_json"));
                shadow = new Summary(right);
                commonCount = match(comments(left), comments(right), issues, pendingIssues);
                pendingCount = pendingIssues.size();
                shadowOnlyCount = 0;
                originalOnlyCount = 0;
                for (Pair issue : issues) {
                    if (issue.original == null) {
                        shadowOnlyCount++;
                    } else if (issue.shadow == null) {
                        originalOnlyCount++;
                    }
                }
            }
        } catch (IOException ex) {
            errorMessage = "审查快照不可用，无法对比";
        }
    }

    @JsonIgnoreProperties({"issues", "pendingIssues", "commonCount", "pendingCount", "originalOnlyCount", "shadowOnlyCount"})
    static final class Reports extends ShadowComparison {
        Reports(ResultSet rs, ObjectReader reader) throws SQLException {
            super(rs);
            ObjectReader strict = reader.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            super.original = report(strict, rs.getString("original_result_json"), false);
            boolean success = "SUCCESS".equals(getStatus());
            if (success) {
                super.shadow = report(strict, rs.getString("shadow_result_json"), true);
            }
            if (super.original == null || (success && super.shadow == null)) {
                super.errorMessage = "审查快照不可用";
            }
        }

        private static Report report(ObjectReader reader, String json, boolean shadow) {
            try {
                ReviewSummary result = read(reader, json);
                // Both snapshot writers persist a list, even when empty. An oversized V1 snapshot is stored as {}.
                if (result.getComments() == null || result.getComments().contains(null)) {
                    return null;
                }
                return new Report(result, shadow);
            } catch (IOException ex) {
                return null;
            }
        }
    }

    private static ReviewSummary read(ObjectReader reader, String json) throws IOException {
        ReviewSummary summary = json == null ? null : reader.readValue(json);
        if (summary == null) {
            throw new IOException("Missing review snapshot");
        }
        return summary;
    }

    private static List<ReviewCommentDraft> comments(ReviewSummary summary) {
        return summary.getComments() == null ? Collections.emptyList() : summary.getComments();
    }

    /** Compute once at completion so neither pagination nor aggregate reports read large JSON columns. */
    public static int commonCount(ReviewSummary original, ReviewSummary shadow) {
        return match(comments(original), comments(shadow), null, null);
    }

    // One-to-one matches preserve duplicate counts. Shared location alone is insufficient evidence.
    private static int match(List<ReviewCommentDraft> left, List<ReviewCommentDraft> right,
                             List<Pair> issues, List<Issue> pendingIssues) {
        Map<Key, Deque<Integer>> originalByKey = new HashMap<>();
        boolean[] matched = new boolean[left.size()];
        for (int i = 0; i < left.size(); i++) {
            Key key = Key.from(left.get(i));
            if (key != null) {
                originalByKey.computeIfAbsent(key, k -> new ArrayDeque<>()).add(i);
            }
        }
        int common = 0;
        for (ReviewCommentDraft item : right) {
            if (item == null) {
                continue;
            }
            if ("NEEDS_CONFIRMATION".equalsIgnoreCase(item.getEvidenceType())) {
                if (pendingIssues != null) {
                    pendingIssues.add(new Issue(item));
                }
                continue;
            }
            Deque<Integer> candidates = originalByKey.get(Key.from(item));
            Integer index = candidates == null ? null : candidates.pollFirst();
            if (index == null) {
                if (issues != null) {
                    issues.add(new Pair("SHADOW_ONLY", null, new Issue(item)));
                }
            } else {
                matched[index] = true;
                common++;
                if (issues != null) {
                    issues.add(new Pair("COMMON", new Issue(left.get(index)), new Issue(item)));
                }
            }
        }
        if (issues != null) {
            for (int i = 0; i < left.size(); i++) {
                if (left.get(i) != null && !matched[i]) {
                    issues.add(new Pair("ORIGINAL_ONLY", new Issue(left.get(i)), null));
                }
            }
        }
        return common;
    }

    @Value
    private static class Key {
        private static final Pattern WHITESPACE = Pattern.compile("\\s+");
        String path;
        int line;
        String category;
        String message;

        static Key from(ReviewCommentDraft item) {
            if (item == null || !StringUtils.hasText(item.getFilePath()) || item.getLine() == null || item.getLine() < 1
                    || !StringUtils.hasText(item.getMessage())) {
                return null;
            }
            return new Key(item.getFilePath(), item.getLine(), item.getCategory(),
                WHITESPACE.matcher(item.getMessage().trim()).replaceAll(" "));
        }
    }

    @Getter
    static class Summary {
        private final String summary;
        private final String briefSummary;
        private final String riskLevel;
        private final String scoreReason;
        private final String advice;

        Summary(ReviewSummary result) {
            this(result, result.getSummary(), result.getBriefSummary());
        }

        Summary(ReviewSummary result, String summary, String briefSummary) {
            this.summary = summary;
            this.briefSummary = briefSummary;
            riskLevel = result.getRiskLevel();
            scoreReason = result.getScoreReason();
            advice = result.getAdvice();
        }
    }

    @Getter
    static final class Report extends Summary {
        // Match only complete paragraphs emitted by ReviewBatchAggregator and ReviewVerifier.
        private static final Pattern NOTICE = Pattern.compile(
            "明确问题 \\d+ 项，待确认 \\d+ 项。待确认项不计入风险等级和硬性规则扣分。"
                + "|独立复核后确认 \\d+ 项，待确认 \\d+ 项。");
        private final String status = "SUCCESS";
        private final Integer finalScore;
        private final Integer suggestedScore;
        private final Integer deductionScore;
        private final List<ReportComment> comments = new ArrayList<>();

        Report(ReviewSummary result, boolean shadow) {
            super(result, shadow ? clean(result.getSummary()) : result.getSummary(),
                shadow ? clean(result.getBriefSummary()) : result.getBriefSummary());
            finalScore = result.getFinalScore();
            suggestedScore = result.getSuggestedScore();
            deductionScore = result.getDeductionScore();
            for (ReviewCommentDraft item : result.getComments()) {
                if (!shadow || !"NEEDS_CONFIRMATION".equalsIgnoreCase(item.getEvidenceType())) {
                    comments.add(new ReportComment(item));
                }
            }
        }

        private static String clean(String value) {
            if (value == null || !value.contains("待确认")) {
                return value;
            }
            List<String> body = new ArrayList<>();
            for (String paragraph : value.split("\n\n", -1)) {
                if (!NOTICE.matcher(paragraph).matches()) {
                    body.add(paragraph);
                }
            }
            return body.isEmpty() ? null : String.join("\n\n", body);
        }
    }

    @JsonIgnoreProperties({"line", "existingCode"})
    static final class ReportComment extends Issue {
        ReportComment(ReviewCommentDraft item) {
            super(item);
        }

        public Integer getLineNo() {
            return getLine();
        }

        public String getCurrentCode() {
            return getExistingCode();
        }
    }

    @Getter
    @RequiredArgsConstructor
    static class Pair {
        private final String kind;
        private final Issue original;
        private final Issue shadow;
    }

    @Getter
    static class Issue {
        private final String filePath;
        private final Integer line;
        private final String severity;
        private final String category;
        private final String message;
        private final String suggestion;
        private final String existingCode;
        private final String suggestedCode;
        private final String evidenceType;
        private final String confidence;
        private final Integer codeStartLine;
        private final Integer codeEndLine;

        Issue(ReviewCommentDraft item) {
            filePath = item.getFilePath();
            line = item.getLine();
            severity = item.getSeverity();
            category = item.getCategory();
            message = item.getMessage();
            suggestion = item.getSuggestion();
            existingCode = item.getVerifiedCurrentCode();
            suggestedCode = item.getSuggestedCode();
            evidenceType = item.getEvidenceType();
            confidence = item.getConfidence();
            codeStartLine = existingCode == null ? null : item.getCodeStartLine();
            codeEndLine = existingCode == null ? null : item.getCodeEndLine();
        }
    }
}
