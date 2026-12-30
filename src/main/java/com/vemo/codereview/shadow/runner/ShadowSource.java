package com.vemo.codereview.shadow.runner;

import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** Resolve one claimed snapshot against the current result. No lock is held across GitLab or LLM calls. */
final class ShadowSource {
    private static final String SOURCE =
        " FROM review_shadow_task s"
        + " JOIN review_shadow_project p ON p.id=s.shadow_project_id AND p.project_id=s.project_id"
        + " AND p.enabled=1 AND p.round_no=s.round_no AND s.original_result_id>p.start_result_id"
        + " JOIN code_review_task t ON t.id=s.original_task_id AND t.event_id=s.event_id AND t.project_id=s.project_id"
        + " AND t.status='SUCCESS' AND t.task_type=s.task_type AND t.target_id=s.target_id"
        + " JOIN code_review_result r ON r.id=s.original_result_id AND r.task_id=t.id AND r.model_name=s.model_name"
        + " JOIN code_review_event e ON e.id=s.event_id AND e.project_id=s.project_id AND e.submit_branch=s.submit_branch"
        + " JOIN project_profile project ON project.id=s.project_id AND project.active=1"
        + " AND (project.ai_review_enabled=1 OR e.event_type='manual_commit_review')"
        + " WHERE s.id=? AND s.status='RUNNING' AND s.engine_version='V2'"
        + " AND s.execution_token=? AND s.lease_until>CURRENT_TIMESTAMP"
        + " AND (e.mr_state IS NULL OR e.mr_state<>'SUPERSEDED')"
        + " AND (t.task_type<>'MR_REVIEW' OR e.mr_head_sha=s.head_sha)"
        + " AND NOT EXISTS (SELECT 1 FROM code_review_result newer WHERE newer.task_id=t.id AND newer.id>r.id)";

    final long shadowId;
    final long taskId;
    final String taskType;
    final String targetId;
    final String title;
    final String base;
    final String head;
    final String model;
    final Instant resultTime;
    final CodeReviewEventEntity event = new CodeReviewEventEntity();
    private final String executionToken;

    static ShadowSource load(JdbcTemplate db, long id, String token) {
        List<ShadowSource> sources = db.query(
            "SELECT s.id,s.original_task_id,s.task_type,s.target_id,s.target_title,s.base_sha,s.head_sha,"
            + "s.execution_token,s.model_name,s.project_id,s.event_id,s.submit_branch,"
            + "r.created_at AS result_time,t.target_id AS current_target,r.model_name AS current_model,"
            + "e.submit_branch AS current_branch,"
            + "e.event_type,e.object_type,e.object_id,e.mr_head_sha,e.payload_json" + SOURCE,
            (rs, row) -> new ShadowSource(rs), id, token);
        if (sources.isEmpty() || !sources.get(0).executionToken.equals(token)) {
            throw new ShadowSkippedException("灰度配置、正式审查结果或事件版本已变更");
        }
        return sources.get(0);
    }

    private ShadowSource(ResultSet rs) throws SQLException {
        shadowId = rs.getLong("id");
        taskId = rs.getLong("original_task_id");
        executionToken = rs.getString("execution_token");
        taskType = rs.getString("task_type");
        targetId = rs.getString("target_id");
        title = rs.getString("target_title");
        head = rs.getString("head_sha");
        base = rs.getString("base_sha");
        model = rs.getString("model_name");
        resultTime = rs.getTimestamp("result_time").toInstant();
        event.setId(rs.getLong("event_id"));
        event.setProjectId(rs.getLong("project_id"));
        event.setEventType(rs.getString("event_type"));
        event.setObjectType(rs.getString("object_type"));
        event.setObjectId(rs.getString("object_id"));
        event.setSubmitBranch(rs.getString("submit_branch"));
        event.setMrHeadSha(rs.getString("mr_head_sha"));
        event.setPayloadJson(rs.getString("payload_json"));
        // MySQL's default collation is case-insensitive, unlike Git ref names and some model identifiers.
        if (!targetId.equals(rs.getString("current_target")) || !model.equals(rs.getString("current_model"))
            || !event.getSubmitBranch().equals(rs.getString("current_branch"))) {
            throw new ShadowSkippedException("正式审查目标、模型或分支已变更");
        }
    }

    void checkClaim(JdbcTemplate db) {
        Integer current = db.queryForObject("SELECT COUNT(*)" + SOURCE,
            Integer.class, shadowId, executionToken);
        if (!Integer.valueOf(1).equals(current)) {
            throw new ShadowSkippedException("影子任务已失效或正式审查结果已更换");
        }
    }
}
