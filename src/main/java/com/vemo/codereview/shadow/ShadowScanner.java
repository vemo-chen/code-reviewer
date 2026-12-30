package com.vemo.codereview.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.zip.CRC32;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Pull after formal commit. Never lock a formal row, including when reading code snapshots. */
@Service
@ConditionalOnProperty(name = "code-reviewer.shadow.enabled", havingValue = "true")
@RequiredArgsConstructor
class ShadowScanner {
    private static final Logger log = LoggerFactory.getLogger(ShadowScanner.class);
    private static final int PAGE = 25;
    private static final int WINDOW = 2000;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final PlatformTransactionManager transactions;

    void scan() {
        List<Project> projects = db.query("SELECT id,project_id,round_no,start_result_id,scan_result_id,"
                + "GREATEST(start_result_id,rescan_floor_id),rescan_result_id,sample_rate,rescan_at IS NULL OR rescan_at<=CURRENT_TIMESTAMP AS due"
                + " FROM review_shadow_project WHERE enabled=1 AND EXISTS (SELECT 1 FROM project_profile p"
                + " WHERE p.id=review_shadow_project.project_id AND p.active=1) ORDER BY id",
            (rs, i) -> new Project(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getLong(4),
                rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getInt(8), rs.getBoolean(9)));
        if (projects.isEmpty()) return;
        long high = db.queryForObject("SELECT COALESCE(MAX(id),0) FROM code_review_result", Long.class);
        for (Project project : projects) {
            try {
                if (high > Math.max(project.start, project.cursor)) {
                    page(project, project.cursor, high, false);
                }
                // Auto-increment IDs are assigned before commit. Sweep bounded pages independently so a
                // transaction committing out of order is eventually picked up without delaying new reviews.
                if (project.due && project.cursor > project.rescanFloor) {
                    page(project, project.rescan, project.cursor, true);
                }
            } catch (RuntimeException ex) {
                log.warn("Shadow scan failed for project {} ({})", project.projectId, ex.getClass().getSimpleName());
            }
        }
    }

    private void page(Project project, long cursor, long high, boolean sweep) {
        long from = Math.max(sweep ? project.rescanFloor : project.start, cursor);
        long end = Math.min(high, from + WINDOW);
        List<Long> ids = db.queryForList("SELECT r.id FROM code_review_result r JOIN code_review_task t ON t.id=r.task_id"
                + " WHERE r.id>? AND r.id<=? AND t.project_id=? AND t.status='SUCCESS'"
                + " AND NOT EXISTS (SELECT 1 FROM review_shadow_task s WHERE s.shadow_project_id=?"
                + " AND s.round_no=? AND s.original_result_id=r.id) ORDER BY r.id LIMIT " + PAGE,
            Long.class, from, end, project.projectId, project.id, project.round);
        TransactionTemplate snapshot = new TransactionTemplate(transactions);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        for (long id : ids) {
            if (!sampled(project.projectId, id, project.rate)) continue;
            try {
                snapshot.execute(status -> {
                    capture(project, id);
                    return null;
                });
            } catch (DuplicateKeyException alreadyCaptured) {
                // Another scanner won the unique (configuration, round, result) key.
            } catch (ConcurrencyFailureException conflict) {
                // A competing scanner or config edit can invalidate the transaction snapshot.
                // Only advance past it if the concurrent insert really committed.
                if (!captured(project, id)) throw conflict;
            }
        }
        long next = ids.size() == PAGE ? ids.get(ids.size() - 1) : end;
        if (sweep) {
            db.update("UPDATE review_shadow_project SET rescan_result_id=?,"
                    + "rescan_at=TIMESTAMPADD(SECOND,60,CURRENT_TIMESTAMP) WHERE id=? AND round_no=?"
                    + " AND enabled=1 AND rescan_result_id=?",
                next >= high ? 0 : next, project.id, project.round, cursor);
        } else {
            db.update("UPDATE review_shadow_project SET scan_result_id=?"
                + " WHERE id=? AND round_no=? AND enabled=1 AND scan_result_id=? AND sample_rate=?",
                next, project.id, project.round, cursor, project.rate);
        }
    }

    static boolean sampled(long projectId, long resultId, int rate) {
        // Stable across restarts, retries and replicas.
        CRC32 checksum = new CRC32();
        checksum.update((projectId + ":" + resultId).getBytes(StandardCharsets.US_ASCII));
        return checksum.getValue() % 100 < rate;
    }

    private boolean captured(Project project, long resultId) {
        return !db.queryForList("SELECT id FROM review_shadow_task WHERE shadow_project_id=? AND round_no=?"
            + " AND original_result_id=?", Long.class, project.id, project.round, resultId).isEmpty();
    }

    private void capture(Project project, long resultId) {
        // Only this configuration row is locked. Closing the round either sees and cancels this new row
        // or wins the lock first and prevents insertion. Do not use INSERT ... SELECT from formal tables.
        if (db.queryForList("SELECT id FROM review_shadow_project WHERE id=? AND enabled=1 AND round_no=?"
                + " AND sample_rate=? FOR UPDATE", Long.class, project.id, project.round, project.rate).isEmpty()) return;
        if (captured(project, resultId)) return;
        db.query("SELECT t.id,t.task_type,t.target_id,t.target_title,t.finished_at,e.id AS event_id,e.object_type,"
                + "e.mr_head_sha,e.payload_json,e.submit_branch,e.operator_name,r.suggested_score,r.deduction_score,"
                + "r.final_score,r.summary,r.brief_summary,r.risk_level,r.score_reason,r.advice,r.model_name,"
                + "r.created_at,r.input_tokens,r.output_tokens,r.latency_ms FROM code_review_result r"
                + " JOIN code_review_task t ON r.task_id=t.id JOIN code_review_event e ON e.id=t.event_id"
                + " WHERE r.id=? AND t.status='SUCCESS' AND t.project_id=? AND e.project_id=t.project_id",
            rs -> { insert(project, resultId, rs); }, resultId, project.projectId);
    }

    private void insert(Project project, long resultId, ResultSet rs) throws SQLException {
        ReviewSummary summary = BeanPropertyRowMapper.newInstance(ReviewSummary.class).mapRow(rs, 0);
        summary.setComments(db.query("SELECT c.file_path,c.line_no AS line,c.severity,c.category,c.message,c.suggestion,"
                + "s.current_code AS verified_current_code,s.suggested_code,s.start_line AS code_start_line,"
                + "s.end_line AS code_end_line,s.evidence_type,s.confidence FROM code_review_comment c"
                + " LEFT JOIN code_review_comment_code_snapshot s ON s.id="
                + "(SELECT MAX(x.id) FROM code_review_comment_code_snapshot x WHERE x.comment_id=c.id)"
                + " WHERE c.result_id=? ORDER BY c.id", BeanPropertyRowMapper.newInstance(ReviewCommentDraft.class), resultId));
        String kind = rs.getString("object_type");
        String head = rs.getString("target_id");
        String base = null;
        if ("merge_request".equals(kind)) {
            head = rs.getString("mr_head_sha");
        } else if ("push".equals(kind)) {
            JsonNode payload = payload(rs.getString("payload_json"));
            head = payload.path("after").asText(null);
            base = payload.path("before").asText(null);
        }
        String json;
        try {
            json = ShadowSnapshot.encode(mapper, summary);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize formal review snapshot");
        }
        // Bound snapshot writes even when a formal result contains many very large code excerpts.
        boolean oversized = json.getBytes(StandardCharsets.UTF_8).length > ShadowSnapshot.MAX_BYTES;
        db.update("INSERT INTO review_shadow_task (shadow_project_id,round_no,project_id,original_task_id,"
                + "original_result_id,event_id,task_type,target_id,target_title,submit_branch,operator_name,"
                + "base_sha,head_sha,original_finished_at,model_name,original_result_json,original_score,"
                + "original_issue_count,original_input_tokens,original_output_tokens,original_latency_ms,"
                + "status,error_message,finished_at)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            project.id, project.round, project.projectId, rs.getLong("id"), resultId, rs.getLong("event_id"),
            rs.getString("task_type"), rs.getString("target_id"), rs.getString("target_title"),
            rs.getString("submit_branch"), rs.getString("operator_name"), sha(base), sha(head),
            rs.getTimestamp("finished_at") == null ? rs.getTimestamp("created_at") : rs.getTimestamp("finished_at"),
            rs.getString("model_name"), oversized ? "{}" : json, summary.getFinalScore(), summary.getComments().size(),
            rs.getObject("input_tokens"), rs.getObject("output_tokens"), rs.getObject("latency_ms"),
            oversized ? "SKIPPED" : "PENDING", oversized ? "正式审查快照过大" : null,
            oversized ? new java.sql.Timestamp(System.currentTimeMillis()) : null);
    }

    private JsonNode payload(String json) {
        if (json != null) {
            try {
                JsonNode node = mapper.readTree(json);
                if (node != null) return node;
            } catch (JsonProcessingException ignored) {
                // The runner records an unverifiable event as skipped. Never log a webhook body.
            }
        }
        return mapper.createObjectNode();
    }

    private String sha(String value) {
        return value != null && value.length() <= 64 ? value : null;
    }

    @Value
    private static class Project {
        long id;
        long projectId;
        int round;
        long start;
        long cursor;
        long rescanFloor;
        long rescan;
        int rate;
        boolean due;
    }
}
