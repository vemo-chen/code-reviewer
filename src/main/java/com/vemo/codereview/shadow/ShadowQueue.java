package com.vemo.codereview.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.shadow.api.ShadowComparison;
import com.vemo.codereview.shadow.runner.ShadowOutcome;
import com.vemo.codereview.shadow.runner.ShadowReviewRunner;
import com.vemo.codereview.shadow.runner.ShadowSkippedException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "code-reviewer.shadow.enabled", havingValue = "true")
class ShadowQueue {
    private static final int MAX_RETRIES = 2;
    private static final String ACTIVE = " AND EXISTS (SELECT 1 FROM review_shadow_project p"
        + " WHERE p.id=review_shadow_task.shadow_project_id AND p.project_id=review_shadow_task.project_id"
        + " AND p.enabled=1 AND p.round_no=review_shadow_task.round_no)";
    private static final String OWNED = " WHERE id=? AND status='RUNNING' AND execution_token=?"
        + " AND lease_until>CURRENT_TIMESTAMP" + ACTIVE;
    private static final String READY = " WHERE ((status='PENDING' AND (next_retry_at IS NULL"
        + " OR next_retry_at<=CURRENT_TIMESTAMP)) OR (status='RUNNING' AND lease_until<=CURRENT_TIMESTAMP))" + ACTIVE;
    private static final String FINISH = ",execution_token=NULL,lease_until=NULL,next_retry_at=NULL,"
        + "finished_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP" + OWNED;

    private final JdbcTemplate db;
    private final ShadowReviewRunner runner;
    private final ObjectMapper mapper;

    Claim claim() {
        List<Claim> candidates = db.query("SELECT id,status,retry_count FROM review_shadow_task" + READY
                + " ORDER BY id LIMIT 8",
            (rs, i) -> new Claim(rs.getLong(1), UUID.randomUUID().toString(), rs.getInt(3),
                "RUNNING".equals(rs.getString(2))));
        for (Claim row : candidates) {
            if (row.expired && row.retries >= MAX_RETRIES) {
                db.update("UPDATE review_shadow_task SET status='FAILED',error_message='多次执行超时',"
                    + "execution_token=NULL,lease_until=NULL,finished_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP"
                    + " WHERE id=? AND status='RUNNING' AND lease_until<=CURRENT_TIMESTAMP AND retry_count=?",
                    row.id, row.retries);
                continue;
            }
            int retries = row.retries + (row.expired ? 1 : 0);
            int claimed = db.update("UPDATE review_shadow_task SET execution_token=?,"
                    + "lease_until=TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP),retry_count=?,status='RUNNING',"
                    + "started_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,next_retry_at=NULL,error_message=NULL"
                    + READY + " AND id=? AND retry_count=? AND status=?",
                row.token, retries, row.id, row.retries, row.expired ? "RUNNING" : "PENDING");
            if (claimed == 1) return new Claim(row.id, row.token, retries, false);
        }
        return null;
    }

    boolean renew(Claim claim) {
        return db.update("UPDATE review_shadow_task SET lease_until=TIMESTAMPADD(SECOND,120,CURRENT_TIMESTAMP)"
            + OWNED, claim.id, claim.token) == 1;
    }

    void execute(Claim claim) {
        try {
            ShadowOutcome result = runner.run(claim.id, claim.token);
            ReviewSummary summary = result.getSummary();
            String snapshot = ShadowSnapshot.encode(mapper, summary);
            if (snapshot.getBytes(StandardCharsets.UTF_8).length > ShadowSnapshot.MAX_BYTES) {
                throw new ShadowSkippedException("影子审查快照过大");
            }
            String json = db.queryForObject("SELECT original_result_json FROM review_shadow_task WHERE id=?",
                String.class, claim.id);
            ReviewSummary original = mapper.readValue(json, ReviewSummary.class);
            int common = ShadowComparison.commonCount(original, summary);
            long pending = summary.getComments() == null ? 0 : summary.getComments().stream()
                .filter(item -> item != null && "NEEDS_CONFIRMATION".equalsIgnoreCase(item.getEvidenceType())).count();
            long issues = summary.getComments() == null ? 0 : summary.getComments().stream()
                .filter(item -> item != null && !"NEEDS_CONFIRMATION".equalsIgnoreCase(item.getEvidenceType())).count();
            db.update("UPDATE review_shadow_task SET status='SUCCESS',shadow_result_json=?,shadow_score=?,"
                    + "shadow_issue_count=?,common_count=?,pending_count=?,input_tokens=?,output_tokens=?,latency_ms=?,base_sha=?,head_sha=?" + FINISH,
                snapshot, summary.getFinalScore(), issues, common, pending,
                result.getInputTokens(),
                result.getOutputTokens(), result.getLatencyMs(), result.getBaseSha(), result.getHeadSha(),
                claim.id, claim.token);
        } catch (ShadowSkippedException skipped) {
            db.update("UPDATE review_shadow_task SET status='SKIPPED',error_message=?" + FINISH,
                skipped.getMessage(), claim.id, claim.token);
        } catch (RuntimeException | JsonProcessingException ex) {
            // Never persist the exception text. It may contain a model request, source or credentials.
            log.warn("Shadow task {} attempt {} failed ({})", claim.id, claim.retries + 1, ex.getClass().getSimpleName());
            if (claim.retries >= MAX_RETRIES) {
                db.update("UPDATE review_shadow_task SET status='FAILED',error_message='影子审查重试已用尽'" + FINISH,
                    claim.id, claim.token);
            } else {
                db.update("UPDATE review_shadow_task SET status='PENDING',retry_count=retry_count+1,"
                        + "next_retry_at=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP),execution_token=NULL,lease_until=NULL,"
                        + "error_message='影子审查失败，等待重试',updated_at=CURRENT_TIMESTAMP" + OWNED,
                    claim.retries == 0 ? 30 : 120, claim.id, claim.token);
            }
        }
    }

    @Value
    static class Claim {
        long id;
        String token;
        int retries;
        boolean expired;
    }
}
