package com.vemo.codereview.shadow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.shadow.runner.ShadowOutcome;
import com.vemo.codereview.shadow.runner.ShadowReviewRunner;
import com.vemo.codereview.shadow.runner.ShadowSkippedException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ShadowQueueTest {
    private JdbcTemplate db;
    private ShadowScanner scanner;
    private ShadowQueue queue;
    private final ShadowReviewRunner runner = mock(ShadowReviewRunner.class);

    @Test
    void oversizedCodeEnrichmentKeepsTheOriginalReportAndAccountsForModelUsage() {
        AggregatedReviewOutput output = new AggregatedReviewOutput();
        ReviewCommentDraft issue = new ReviewCommentDraft();
        issue.setMessage("original finding");
        ReviewSummary summary = new ReviewSummary();
        summary.setFinalScore(84);
        summary.setComments(Arrays.asList(issue));
        output.setSummary(summary);
        ShadowSnapshot.withOptionalCode(new ObjectMapper(), output, () -> {
            issue.setSuggestedCode(new String(new char[ShadowSnapshot.MAX_BYTES / 2]).replace('\0', '界'));
            output.setOutputTokens(100);
        });
        assertThat(output.getSummary().getFinalScore()).isEqualTo(84);
        assertThat(output.getSummary().getComments().get(0).getMessage()).isEqualTo("original finding");
        assertThat(output.getSummary().getComments().get(0).getSuggestedCode()).isNull();
        assertThat(output.getOutputTokens()).isEqualTo(100);
    }

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("db/schema.sql"),
            new ClassPathResource("db/shadow.sql")).execute(ds);
        db = new JdbcTemplate(ds);
        scanner = new ShadowScanner(db, new ObjectMapper(), new DataSourceTransactionManager(ds));
        queue = new ShadowQueue(db, runner, new ObjectMapper());
        db.update("INSERT INTO project_profile(id,project_key,project_name,source_platform,created_at,updated_at)"
            + " VALUES(7,'p','project','gitlab',NOW(),NOW())");
        db.update("INSERT INTO review_shadow_project(project_id,start_result_id) VALUES(7,10)");
        seed(9);
        seed(20);
    }

    private void seed(int id) {
        db.update("INSERT INTO code_review_event(id,source_platform,event_type,project_id,object_id,object_type,"
            + "submit_branch,idempotent_key,payload_json,status,created_at,updated_at)"
            + " VALUES(?,'gitlab','push',7,'head','push','main',?,?,'PROCESSED',NOW(),NOW())",
            id, "event-" + id, "{\"before\":\"base\",\"after\":\"head\",\"private\":\"omit-me\"}");
        db.update("INSERT INTO code_review_task(id,event_id,task_type,source_platform,project_id,target_id,status,"
            + "created_at,updated_at) VALUES(?,?,'PUSH_REVIEW','gitlab',7,'head','SUCCESS',NOW(),NOW())", id, id);
        db.update("INSERT INTO code_review_result(id,task_id,provider_name,model_name,risk_level,summary,final_score,"
            + "input_tokens,output_tokens,raw_response,created_at) VALUES(?,?,'provider','model','LOW','ok',85,"
            + "12,34,'omit-me',NOW())", id, id);
    }

    @Test
    void snapshotsOnceEvenAcrossConcurrentReplicasAndCountsPendingSeparately() throws Exception {
        db.update("INSERT INTO code_review_comment(id,result_id,file_path,line_no,severity,category,message,comment_hash,"
            + "created_at) VALUES(1,20,'A.java',3,'ERROR','BUG','issue','code',NOW())");
        db.update("INSERT INTO code_review_comment_code_snapshot(comment_id,file_path,current_code,start_line,end_line,"
            + "created_at) VALUES(1,'A.java','visible snippet',2,4,NOW())");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            Callable<Void> scan = () -> { scanner.scan(); return null; };
            for (Future<Void> task : pool.invokeAll(Arrays.asList(scan, scan, scan, scan))) task.get();
            assertThat(count()).isEqualTo(1);
            assertThat(text("original_result_json")).contains("visible snippet", "issue").doesNotContain("omit-me");
            assertThat(text("base_sha")).isEqualTo("base");
            assertThat(text("head_sha")).isEqualTo("head");
            List<Future<ShadowQueue.Claim>> results = pool.invokeAll(Arrays.asList(queue::claim, queue::claim,
                queue::claim, queue::claim));
            ShadowQueue.Claim winner = null;
            for (Future<ShadowQueue.Claim> task : results) {
                if (task.get() != null) {
                    assertThat(winner).isNull();
                    winner = task.get();
                }
            }
            assertThat(winner).isNotNull();
            ReviewSummary summary = new ReviewSummary();
            ReviewCommentDraft common = new ReviewCommentDraft();
            common.setFilePath("A.java");
            common.setLine(3);
            common.setCategory("BUG");
            common.setMessage("issue");
            ReviewCommentDraft pending = new ReviewCommentDraft();
            pending.setEvidenceType("NEEDS_CONFIRMATION");
            summary.setComments(Arrays.asList(common, pending));
            when(runner.run(anyLong(), anyString())).thenReturn(new ShadowOutcome(summary, 18, 9, 130L, "base", "head"));
            queue.execute(winner);
            assertThat(text("status")).isEqualTo("SUCCESS");
            assertThat(text("common_count")).isEqualTo("1");
            assertThat(text("shadow_issue_count")).isEqualTo("1");
            assertThat(text("pending_count")).isEqualTo("1");
            assertThat(text("original_input_tokens")).isEqualTo("12");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sweepFindsLateTransactionsButNotPreActivationResultsOrAnEarlierRound() {
        scanner.scan();
        seed(18);
        scanner.scan();
        assertThat(count()).isEqualTo(2);
        db.update("UPDATE review_shadow_project SET enabled=0");
        assertThat(queue.claim()).isNull();
        db.update("UPDATE review_shadow_project SET enabled=1,round_no=2,start_result_id=20,scan_result_id=0");
        assertThat(queue.claim()).isNull();
        seed(21);
        scanner.scan();
        assertThat(count()).isEqualTo(3);
        ShadowQueue.Claim fresh = queue.claim();
        assertThat(db.queryForObject("SELECT original_result_id FROM review_shadow_task WHERE id=?", Long.class,
            fresh.getId())).isEqualTo(21);
    }

    @Test
    void samplingIsStableAndAnIncreaseCannotBackfillSkippedCharges() {
        assertThat(ShadowScanner.sampled(7, 20, 1)).isFalse();
        db.update("UPDATE review_shadow_project SET sample_rate=1");
        scanner.scan();
        assertThat(count()).isZero();
        db.update("UPDATE review_shadow_project SET sample_rate=100,rescan_floor_id=scan_result_id");
        seed(21);
        scanner.scan();
        assertThat(count()).isEqualTo(1);
        assertThat(text("original_result_id")).isEqualTo("21");
    }

    @Test
    void rejectsLateCompletionAfterLeaseTakeoverOrProjectCancellation() {
        scanner.scan();
        ShadowQueue.Claim first = queue.claim();
        expire();
        assertThat(queue.renew(first)).isFalse();
        ShadowQueue.Claim next = queue.claim();
        assertThat(next.getToken()).isNotEqualTo(first.getToken());
        when(runner.run(anyLong(), anyString())).thenThrow(new ShadowSkippedException("已过期"));
        queue.execute(first);
        assertThat(text("execution_token")).isEqualTo(next.getToken());
        db.update("UPDATE review_shadow_project SET enabled=0");
        db.update("UPDATE review_shadow_task SET status='CANCELED',execution_token=NULL,lease_until=NULL");
        queue.execute(next);
        assertThat(text("status")).isEqualTo("CANCELED");
        assertThat(text("shadow_result_json")).isNull();
    }

    @Test
    void capsAbandonedLeasesAndDoesNotResurrectTerminalTasks() {
        scanner.scan();
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThat(queue.claim().getRetries()).isEqualTo(attempt);
            expire();
        }
        assertThat(queue.claim()).isNull();
        assertThat(text("status")).isEqualTo("FAILED");
        assertThat(queue.claim()).isNull();
    }

    @Test
    void failuresHaveBackoffAndSanitizedReasonsAndNeverChangeTheFormalResult() {
        scanner.scan();
        when(runner.run(anyLong(), anyString())).thenThrow(new IllegalStateException("omit-me"));
        for (int attempt = 0; attempt < 3; attempt++) {
            queue.execute(queue.claim());
            assertThat(queue.claim()).isNull();
            assertThat(text("error_message")).doesNotContain("omit-me");
            db.update("UPDATE review_shadow_task SET next_retry_at=NOW() WHERE status='PENDING'");
        }
        assertThat(text("status")).isEqualTo("FAILED");
        assertThat(db.queryForObject("SELECT status FROM code_review_task WHERE id=20", String.class)).isEqualTo("SUCCESS");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM code_review_result", Integer.class)).isEqualTo(2);
    }

    @Test
    void oversizedEvidenceDoesNotStallFollowingResults() {
        db.update("INSERT INTO code_review_comment(id,result_id,file_path,severity,category,message,comment_hash,"
            + "created_at) VALUES(1,20,'A.java','ERROR','BUG','issue','code',NOW())");
        db.update("INSERT INTO code_review_comment_code_snapshot(comment_id,file_path,current_code,created_at)"
            + " VALUES(1,'A.java',REPEAT('x',?),NOW())", ShadowSnapshot.MAX_BYTES);
        seed(21);
        scanner.scan();
        assertThat(db.queryForObject("SELECT status FROM review_shadow_task WHERE original_result_id=20", String.class))
            .isEqualTo("SKIPPED");
        assertThat(queue.claim()).isNotNull();
        assertThat(count()).isEqualTo(2);
    }

    private void expire() {
        db.update("UPDATE review_shadow_task SET lease_until=TIMESTAMPADD(SECOND,-1,NOW())");
    }

    private int count() {
        return db.queryForObject("SELECT COUNT(*) FROM review_shadow_task", Integer.class);
    }

    private String text(String column) {
        return db.queryForObject("SELECT " + column + " FROM review_shadow_task", String.class);
    }
}
