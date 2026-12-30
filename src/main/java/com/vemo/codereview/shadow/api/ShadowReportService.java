package com.vemo.codereview.shadow.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.vemo.codereview.review.model.ReviewSummary;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@Transactional(readOnly = true)
@ConditionalOnProperty(name = "code-reviewer.shadow.enabled", havingValue = "true")
class ShadowReportService {
    private static final List<String> STATUSES = Arrays.asList(
        "PENDING", "RUNNING", "SUCCESS", "FAILED", "SKIPPED", "CANCELED");
    private static final String FROM = " FROM review_shadow_task t"
        + " JOIN review_shadow_project g ON g.id=t.shadow_project_id AND g.project_id=t.project_id"
        + " JOIN project_profile p ON p.id=t.project_id WHERE 1=1";
    private static final String ORIGINAL_TOKENS = "(t.original_input_tokens+t.original_output_tokens)";
    private static final String SHADOW_TOKENS = "(t.input_tokens+t.output_tokens)";
    private static final String ROW = "SELECT t.id,t.project_id,p.project_name,t.round_no,t.original_task_id,"
        + "t.original_result_id,t.task_type,t.target_id,t.target_title,t.submit_branch,t.operator_name,t.head_sha,t.base_sha,"
        + "t.engine_version,t.model_name,t.status,t.original_finished_at,t.created_at,t.finished_at,t.original_score,"
        + "t.shadow_score,t.original_issue_count,t.shadow_issue_count,t.original_latency_ms,t.latency_ms,t.retry_count,"
        + "t.next_retry_at,t.common_count,t.pending_count,"
        + ORIGINAL_TOKENS + " AS original_tokens," + SHADOW_TOKENS + " AS shadow_tokens";
    private static final String METRICS = "COUNT(*) AS total,"
        + "COUNT(CASE WHEN t.status='PENDING' THEN 1 END) AS pending_count,"
        + "COUNT(CASE WHEN t.status='RUNNING' THEN 1 END) AS running_count,"
        + "COUNT(CASE WHEN t.status='SUCCESS' THEN 1 END) AS success_count,"
        + "COUNT(CASE WHEN t.status='FAILED' THEN 1 END) AS failed_count,"
        + "COUNT(CASE WHEN t.status='SKIPPED' THEN 1 END) AS skipped_count,"
        + "COUNT(CASE WHEN t.status='CANCELED' THEN 1 END) AS canceled_count,"
        + "SUM(CASE WHEN t.status='SUCCESS' THEN t.common_count END) AS common_issues,"
        + "SUM(CASE WHEN t.status='SUCCESS' THEN t.pending_count END) AS pending_issues,"
        + paired("SUM", "t.original_issue_count", "t.shadow_issue_count", "issues") + ","
        + paired("SUM", ORIGINAL_TOKENS, SHADOW_TOKENS, "tokens") + ","
        + paired("AVG", ORIGINAL_TOKENS, SHADOW_TOKENS, "avg_tokens") + ","
        + paired("AVG", "t.original_score", "t.shadow_score", "avg_score") + ","
        + paired("AVG", "t.original_latency_ms", "t.latency_ms", "avg_latency");

    private final NamedParameterJdbcTemplate db;
    private final ShadowProjectService projects;
    private final ObjectReader reader;

    ShadowReportService(NamedParameterJdbcTemplate db, ShadowProjectService projects, ObjectMapper mapper) {
        this.db = db;
        this.projects = projects;
        this.reader = mapper.readerFor(ReviewSummary.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    // Each metric uses the same successful samples on both sides. Missing measurements are never imputed as zero.
    private static String paired(String fn, String original, String shadow, String name) {
        String prefix = fn + "(CASE WHEN t.status='SUCCESS' AND " + original + " IS NOT NULL AND "
            + shadow + " IS NOT NULL THEN ";
        return prefix + original + " END) AS original_" + name + "," + prefix + shadow + " END) AS shadow_" + name;
    }

    public Page comparisons(Long projectId, LocalDate start, LocalDate end, String status, String keyword,
                            int pageNo, int pageSize) {
        Filter filter = scope(projectId, start, end);
        if (pageNo < 1 || pageSize < 1 || pageSize > 50) {
            throw new IllegalArgumentException("分页参数无效");
        }
        if (StringUtils.hasText(status)) {
            if (!STATUSES.contains(status)) {
                throw new IllegalArgumentException("无效的影子审查状态");
            }
            filter.sql += " AND t.status=:status";
            filter.params.addValue("status", status);
        }
        if (StringUtils.hasText(keyword)) {
            if (keyword.length() > 128) {
                throw new IllegalArgumentException("搜索内容过长");
            }
            filter.sql += " AND (t.target_title LIKE :keyword ESCAPE '!' OR t.operator_name LIKE :keyword ESCAPE '!'"
                + " OR t.submit_branch LIKE :keyword ESCAPE '!' OR t.head_sha LIKE :keyword ESCAPE '!'"
                + " OR t.target_id LIKE :keyword ESCAPE '!')";
            String value = keyword.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_");
            filter.params.addValue("keyword", "%" + value + "%");
        }
        long total = db.queryForObject("SELECT COUNT(*)" + filter.sql, filter.params, Long.class);
        filter.params.addValue("limit", pageSize).addValue("offset", (long) (pageNo - 1) * pageSize);
        List<ShadowComparison> records = db.query(ROW + filter.sql + " ORDER BY t.id DESC LIMIT :limit OFFSET :offset",
            filter.params, (rs, index) -> new ShadowComparison(rs, reader, false));
        return new Page(total, pageNo, pageSize, records);
    }

    public ShadowComparison detail(long id, String view) {
        Filter filter = scope(null, null, null);
        if (view != null && !"reports".equals(view)) {
            throw new IllegalArgumentException("无效的影子审查详情视图");
        }
        List<ShadowComparison> matches = db.query(ROW + ",t.original_result_json,t.shadow_result_json"
                + filter.sql + " AND t.id=:id",
            filter.params.addValue("id", id), (rs, index) -> view == null
                ? new ShadowComparison(rs, reader, true)
                : new ShadowComparison.Reports(rs, reader));
        if (matches.isEmpty()) {
            throw ShadowProjectService.forbidden();
        }
        return matches.get(0);
    }

    public Totals stats(Long projectId, LocalDate start, LocalDate end) {
        Filter filter = scope(projectId, start, end);
        Totals totals = db.queryForObject("SELECT " + METRICS + filter.sql, filter.params, (rs, index) -> new Totals(rs));
        totals.projects = db.query("SELECT p.id,p.project_name," + METRICS + filter.sql
                + " GROUP BY p.id,p.project_name ORDER BY total DESC,p.id", filter.params,
            (rs, index) -> new ProjectStats(rs));
        return totals;
    }

    private Filter scope(Long projectId, LocalDate start, LocalDate end) {
        ShadowProjectService.Viewer viewer = projects.requireReader(projectId);
        Filter filter = new Filter();
        if (!viewer.admin) {
            filter.sql += " AND p.owner_user_id=:owner AND p.active=1 AND g.enabled=1"
                + " AND g.round_no=t.round_no AND t.original_result_id>g.start_result_id";
            filter.params.addValue("owner", viewer.id);
        }
        if (projectId != null) {
            filter.sql += " AND t.project_id=:project";
            filter.params.addValue("project", projectId);
        }
        if ((start != null && end != null && start.isAfter(end)) || invalidDate(start) || invalidDate(end)) {
            throw new IllegalArgumentException("日期范围无效");
        }
        if (start != null) {
            filter.sql += " AND t.created_at>=:start";
            filter.params.addValue("start", Timestamp.valueOf(start.atStartOfDay()));
        }
        if (end != null) {
            filter.sql += " AND t.created_at<:end";
            filter.params.addValue("end", Timestamp.valueOf(end.plusDays(1).atStartOfDay()));
        }
        return filter;
    }

    private static boolean invalidDate(LocalDate date) {
        return date != null && (date.getYear() < 1000 || date.getYear() >= 9999);
    }

    private static class Filter {
        private String sql = FROM;
        private final MapSqlParameterSource params = new MapSqlParameterSource();
    }

    @Getter
    @RequiredArgsConstructor
    static class Page {
        private final long total;
        private final int pageNo;
        private final int pageSize;
        private final List<ShadowComparison> records;
    }

    @Getter
    static class Stats {
        private final long total;
        private final long success;
        private final long commonCount;
        private final long shadowOnlyCount;
        private final long originalOnlyCount;
        private final long pendingCount;
        private final Side original;
        private final Side shadow;

        Stats(ResultSet rs) throws SQLException {
            total = rs.getLong("total");
            success = rs.getLong("success_count");
            original = new Side(rs, "original_");
            shadow = new Side(rs, "shadow_");
            commonCount = rs.getLong("common_issues");
            pendingCount = rs.getLong("pending_issues");
            originalOnlyCount = original.issueCount - commonCount;
            shadowOnlyCount = shadow.issueCount - commonCount;
        }
    }

    @Getter
    static class Side {
        private final long issueCount;
        private final Long totalTokens;
        private final BigDecimal avgScore;
        private final BigDecimal avgTokens;
        private final BigDecimal avgLatencyMs;

        Side(ResultSet rs, String prefix) throws SQLException {
            issueCount = rs.getLong(prefix + "issues");
            totalTokens = rs.getObject(prefix + "tokens", Long.class);
            avgScore = rs.getBigDecimal(prefix + "avg_score");
            avgTokens = rs.getBigDecimal(prefix + "avg_tokens");
            avgLatencyMs = rs.getBigDecimal(prefix + "avg_latency");
        }
    }

    @Getter
    static class Totals extends Stats {
        private final long pending;
        private final long running;
        private final long failed;
        private final long skipped;
        private final long canceled;
        private List<ProjectStats> projects;

        Totals(ResultSet rs) throws SQLException {
            super(rs);
            pending = rs.getLong("pending_count");
            running = rs.getLong("running_count");
            failed = rs.getLong("failed_count");
            skipped = rs.getLong("skipped_count");
            canceled = rs.getLong("canceled_count");
        }
    }

    @Getter
    static class ProjectStats extends Stats {
        private final long projectId;
        private final String projectName;

        ProjectStats(ResultSet rs) throws SQLException {
            super(rs);
            projectId = rs.getLong("id");
            projectName = rs.getString("project_name");
        }
    }
}
