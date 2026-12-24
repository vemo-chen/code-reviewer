package com.vemo.codereview.webhook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.vemo.codereview.project.service.GitLabRepositoryService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.dashboard.mapper.ProjectProfileMapper;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.entity.CodeReviewTaskEntity;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.mapper.ReviewTaskStoreMapper;
import java.util.Date;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(classes = CodeReviewerApplication.class)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:webhook-project-routing-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "spring.datasource.username=sa",
    "spring.datasource.password="
})
@Sql(scripts = "/db/schema.sql")
class GitLabWebhookProjectRoutingTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ReviewEventStoreMapper reviewEventStoreMapper;

    @Autowired
    private ReviewTaskStoreMapper reviewTaskStoreMapper;

    @Autowired
    private ProjectProfileMapper projectProfileMapper;

    @Autowired private GitLabRepositoryService repositories;
    @Autowired private TransactionTemplate transactions;
    @Autowired private JdbcTemplate db;

    @BeforeEach
    void clearData() {
        db.update("DELETE FROM gitlab_repository");
        reviewTaskStoreMapper.delete(new QueryWrapper<CodeReviewTaskEntity>());
        reviewEventStoreMapper.delete(new QueryWrapper<CodeReviewEventEntity>());
        projectProfileMapper.delete(new QueryWrapper<ProjectProfileEntity>());
    }

    @Test
    void shouldRejectWebhookWhenProjectIsNotManaged() throws Exception {
        invokeMergeRequestWebhook(9001L, status().isBadRequest());

        CodeReviewEventEntity event = reviewEventStoreMapper.selectOne(
            new QueryWrapper<CodeReviewEventEntity>().eq("project_id", 9001L).eq("object_id", "501"));
        Long taskCount = reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>());

        assertEquals(null, event);
        assertEquals(Long.valueOf(0L), taskCount);
    }

    @Test
    void shouldIgnoreWebhookWhenProjectIsInactive() throws Exception {
        insertProject(9002L, false, true);

        invokeMergeRequestWebhook(9002L);

        CodeReviewEventEntity event = reviewEventStoreMapper.selectOne(
            new QueryWrapper<CodeReviewEventEntity>().eq("object_id", "501"));
        Long taskCount = reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>());

        assertEquals("IGNORED", event.getStatus());
        assertEquals(Long.valueOf(0L), taskCount);
    }

    @Test
    void shouldIgnoreWebhookWhenAiReviewIsDisabled() throws Exception {
        insertProject(9003L, true, false);

        invokeMergeRequestWebhook(9003L);

        CodeReviewEventEntity event = reviewEventStoreMapper.selectOne(
            new QueryWrapper<CodeReviewEventEntity>().eq("object_id", "501"));
        Long taskCount = reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>());

        assertEquals("IGNORED", event.getStatus());
        assertEquals(Long.valueOf(0L), taskCount);
    }

    @Test
    void shouldCreateTaskWhenProjectAllowsAiReview() throws Exception {
        insertProject(9004L, true, true);

        invokeMergeRequestWebhook(9004L)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data").value("accepted"));

        CodeReviewEventEntity event = reviewEventStoreMapper.selectOne(
            new QueryWrapper<CodeReviewEventEntity>().eq("object_id", "501"));
        CodeReviewTaskEntity task = reviewTaskStoreMapper.selectOne(
            new QueryWrapper<CodeReviewTaskEntity>().eq("target_id", "7"));

        assertEquals("TASK_CREATED", event.getStatus());
        assertEquals("MR_REVIEW", task.getTaskType());
        assertEquals(event.getProjectId(), task.getProjectId());
    }

    @Test
    void returningBranchRequeuesCanceledCurrentHeadOnlyOnce() throws Exception {
        ProjectProfileEntity first = scoped("main", ORIGIN, "incoming");
        ProjectProfileEntity second = scoped("release", ORIGIN, null);
        deliver("incoming", ORIGIN, mr("main", 2)).andExpect(status().isOk());
        CodeReviewTaskEntity task = reviewTaskStoreMapper.selectOne(null);
        db.update("UPDATE project_profile SET review_branches='dev' WHERE id=?", first.getId());
        db.update("UPDATE project_profile SET review_branches='release,main' WHERE id=?", second.getId());
        db.update("UPDATE code_review_task SET status='CANCELED',finished_at=NOW() WHERE id=?", task.getId());
        db.update("UPDATE project_profile SET review_branches='release' WHERE id=?", second.getId());
        db.update("UPDATE project_profile SET review_branches='main' WHERE id=?", first.getId());
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        assertEquals("CANCELED", reviewTaskStoreMapper.selectOne(null).getStatus());
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        CodeReviewTaskEntity resumed = reviewTaskStoreMapper.selectOne(null);
        assertEquals(task.getId(), resumed.getId());
        assertEquals("PENDING", resumed.getStatus());
        assertNull(resumed.getFinishedAt());
        db.update("UPDATE code_review_task SET status='RUNNING',execution_token='current' WHERE id=?", task.getId());
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        assertEquals("current", reviewTaskStoreMapper.selectOne(null).getExecutionToken());
    }

    @Test
    void equalTimestampCannotUndoMergeOrOverwriteItsPayload() throws Exception {
        scoped("main", ORIGIN, "incoming");
        String merge = mr("main", 2).replace("\"open\"", "\"merge\",\"title\":\"merged title\"");
        deliver("incoming", ORIGIN, merge).andExpect(status().isOk());
        String mergedPayload = reviewEventStoreMapper.selectOne(null).getPayloadJson();
        String older = mr("main", 2).replace("\"open\"", "\"update\",\"state\":\"opened\",\"title\":\"old\"");
        deliver("incoming", ORIGIN, older).andExpect(status().isOk());
        CodeReviewEventEntity stored = reviewEventStoreMapper.selectOne(null);
        assertEquals("MERGED", stored.getMrState());
        assertEquals("same-sha", stored.getMergedSha());
        assertEquals(mergedPayload, stored.getPayloadJson());
        assertEquals("merged title", reviewTaskStoreMapper.selectOne(null).getTargetTitle());
    }

    @Test
    void closedMrRequiresNewerTimeToReopen() throws Exception {
        scoped("main", ORIGIN, "incoming");
        String closed = mr("main", 2).replace("\"open\"", "\"close\",\"state\":\"closed\"");
        deliver("incoming", ORIGIN, closed).andExpect(status().isOk());
        String opened = mr("main", 2).replace("\"open\"", "\"reopen\",\"state\":\"opened\"");
        deliver("incoming", ORIGIN, opened).andExpect(status().isOk());
        assertEquals("CLOSED", reviewEventStoreMapper.selectOne(null).getMrState());
        deliver("incoming", ORIGIN, opened.replace("09:02:", "09:03:")).andExpect(status().isOk());
        assertEquals("OPEN", reviewEventStoreMapper.selectOne(null).getMrState());
    }

    @Test
    void sameTimestampCannotRetargetOrReplaceAnAlreadyReviewedHead() throws Exception {
        ProjectProfileEntity main = scoped("main", ORIGIN, "incoming");
        scoped("release", ORIGIN, null);
        deliver("incoming", ORIGIN, mr("main", 2)).andExpect(status().isOk());
        CodeReviewTaskEntity task = reviewTaskStoreMapper.selectOne(null);
        db.update("UPDATE code_review_task SET status='SUCCESS' WHERE id=?", task.getId());
        db.update("INSERT INTO code_review_result (task_id,provider_name,model_name,risk_level,created_at) "
            + "VALUES (?, 'test', 'test', 'LOW', NOW())", task.getId());
        deliver("incoming", ORIGIN, mr("main", 2).replace("same-sha", "stale")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("outside", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 2).replace("\"open\"", "\"merge\"")).andExpect(status().isOk());

        CodeReviewEventEntity event = reviewEventStoreMapper.selectOne(null);
        assertEquals(main.getId(), event.getProjectId());
        assertEquals("same-sha", event.getMrHeadSha());
        assertEquals("MERGED", event.getMrState());
        assertEquals("SUCCESS", reviewTaskStoreMapper.selectOne(null).getStatus());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM code_review_result WHERE task_id=?", Integer.class, task.getId()));
    }

    @Test
    void retargetAllowsSameTimeLifecycleUpdateOnlyOnTheCurrentReview() throws Exception {
        scoped("main", ORIGIN, "incoming");
        scoped("release", ORIGIN, null);
        deliver("incoming", ORIGIN, mr("main", 2)).andExpect(status().isOk());
        db.update("UPDATE code_review_event SET idempotent_key='gitlab-42-merge_request-77'");
        deliver("incoming", ORIGIN, mr("release", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 2).replace("same-sha", "older")).andExpect(status().isOk());
        CodeReviewEventEntity original = reviewEventStoreMapper.selectOne(null);
        assertEquals("main", original.getSubmitBranch());
        assertEquals("same-sha", original.getMrHeadSha());
        deliver("incoming", ORIGIN, mr("release", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 3).replace("same-sha", "stale")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 3).replace("\"open\"", "\"merge\"")).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
        assertEquals("SUPERSEDED", reviewEventStoreMapper.selectById(original.getId()).getMrState());
        CodeReviewEventEntity current = reviewEventStoreMapper.selectOne(
            new QueryWrapper<CodeReviewEventEntity>().eq("submit_branch", "release"));
        assertEquals("same-sha", current.getMrHeadSha());
        assertEquals("MERGED", current.getMrState());
    }

    @Test
    void branchSwitchWithinOneProjectUsesGitLabMillisecondsDespiteLocalUpdates() throws Exception {
        scoped("main,release", ORIGIN, "incoming");
        deliver("incoming", ORIGIN, mr("main", 1).replace("00Z", "00.100Z")).andExpect(status().isOk());
        db.update("UPDATE code_review_event SET updated_at='2030-01-01 00:00:00'");
        deliver("incoming", ORIGIN, mr("release", 1).replace("00Z", "00.300Z")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 1).replace("00Z", "00.200Z")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 1).replace("00Z", "00.300Z")).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
        CodeReviewTaskEntity current = reviewTaskStoreMapper.selectOne(
            new QueryWrapper<CodeReviewTaskEntity>().eq("status", "PENDING"));
        assertEquals("release", reviewEventStoreMapper.selectById(current.getEventId()).getSubmitBranch());
        deliver("incoming", ORIGIN, mr("main", 1).replace("00Z", "00.301Z")).andExpect(status().isOk());
        assertEquals("CANCELED", reviewTaskStoreMapper.selectById(current.getId()).getStatus());
        assertEquals(3L, reviewEventStoreMapper.selectCount(null));
    }

    @Test
    void firstUnmanagedTargetCreatesNoHistoryOrProjectAssignment() throws Exception {
        ProjectProfileEntity main = scoped("main", ORIGIN, "incoming");
        deliver("incoming", ORIGIN, mr("outside", 3)).andExpect(status().isOk());
        assertEquals(0L, reviewEventStoreMapper.selectCount(null));
        assertEquals(0L, reviewTaskStoreMapper.selectCount(null));
        // With no stored event, the first managed delivery establishes the ordering baseline.
        deliver("incoming", ORIGIN, mr("main", 2)).andExpect(status().isOk());
        assertEquals(main.getId(), reviewTaskStoreMapper.selectOne(null).getProjectId());
        deliver("incoming", ORIGIN, mr("outside", 1)).andExpect(status().isOk());
        assertEquals("PENDING", reviewTaskStoreMapper.selectOne(null).getStatus());
    }

    @Test
    void orderingIsScopedToGitLabInstanceAndMr() throws Exception {
        scoped("main", ORIGIN, "incoming");
        String other = "https://other.example.test";
        scoped("main", other, "other");
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 2).replace("same-sha", "older")).andExpect(status().isOk());
        assertEquals("same-sha", reviewEventStoreMapper.selectOne(null).getMrHeadSha());
        deliver("other", other, mr("main", 1)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 1).replace("\"id\":77", "\"id\":78")).andExpect(status().isOk());
        assertEquals(3L, reviewTaskStoreMapper.selectCount(null));
    }

    @Test
    void repeatedIgnoredDeliveriesAdvanceOrderingWithoutCreatingTasks() throws Exception {
        ProjectProfileEntity main = scoped("main", ORIGIN, "incoming");
        scoped("release", ORIGIN, null);
        db.update("UPDATE project_profile SET ai_review_enabled=0 WHERE id=?", main.getId());
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 3).replace("same-sha", "new")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 3)).andExpect(status().isOk());
        assertEquals(0L, reviewTaskStoreMapper.selectCount(null));
        CodeReviewEventEntity ignored = reviewEventStoreMapper.selectOne(null);
        assertEquals("IGNORED", ignored.getStatus());
        assertEquals("new", ignored.getMrHeadSha());
        assertTrue(ignored.getPayloadJson().contains("2026-12-22T09:03:00Z"));
        db.update("UPDATE project_profile SET ai_review_enabled=1 WHERE id=?", main.getId());
        deliver("incoming", ORIGIN, mr("main", 3).replace("same-sha", "new")).andExpect(status().isOk());
        assertEquals("PENDING", reviewTaskStoreMapper.selectOne(null).getStatus());
        assertEquals(ignored.getId(), reviewTaskStoreMapper.selectOne(null).getEventId());
    }

    @Test
    void disabledHeadChangeKeepsCompletedReviewOnItsOriginalCommit() throws Exception {
        ProjectProfileEntity main = scoped("main", ORIGIN, "incoming");
        scoped("release", ORIGIN, null);
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        CodeReviewTaskEntity original = reviewTaskStoreMapper.selectOne(null);
        db.update("UPDATE code_review_task SET status='SUCCESS' WHERE id=?", original.getId());
        db.update("UPDATE project_profile SET active=0 WHERE id=?", main.getId());
        deliver("incoming", ORIGIN, mr("main", 3).replace("same-sha", "new")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 2)).andExpect(status().isOk());
        assertEquals("SUCCESS", reviewTaskStoreMapper.selectOne(null).getStatus());
        assertEquals("same-sha", reviewEventStoreMapper.selectById(original.getEventId()).getMrHeadSha());
        CodeReviewEventEntity ignored = reviewEventStoreMapper.selectOne(
            new QueryWrapper<CodeReviewEventEntity>().eq("status", "IGNORED"));
        assertEquals("new", ignored.getMrHeadSha());
        db.update("UPDATE project_profile SET active=1 WHERE id=?", main.getId());
        deliver("incoming", ORIGIN, mr("main", 4).replace("same-sha", "new")).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
        assertEquals("SUCCESS", reviewTaskStoreMapper.selectById(original.getId()).getStatus());
    }

    @Test
    void repeatedUnownedRetargetAdvancesLastArchivedEventWithoutCreatingAnother() throws Exception {
        scoped("main", ORIGIN, "incoming");
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("outside", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("other", 4)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("outside", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 4)).andExpect(status().isOk());
        assertEquals(java.time.Instant.parse("2026-12-22T09:04:00Z").toEpochMilli(),
            reviewEventStoreMapper.selectOne(null).getMrSupersededAtMs());
        assertEquals("CANCELED", reviewTaskStoreMapper.selectOne(null).getStatus());
        deliver("incoming", ORIGIN, mr("main", 5)).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
    }

    @Test
    void unownedRetargetMustFenceEarlierEqualAndUndatedDeliveries() throws Exception {
        scoped("main", ORIGIN, "incoming");
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("outside", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 4).replace("2026-12-22T09:04:00Z", "")).andExpect(status().isOk());
        assertEquals(1L, reviewTaskStoreMapper.selectCount(null));
        assertEquals("CANCELED", reviewTaskStoreMapper.selectOne(null).getStatus());
        deliver("incoming", ORIGIN, mr("main", 4)).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
    }

    @Test
    void retargetCancelsScheduledRetryButKeepsFinishedHistory() throws Exception {
        scoped("main", ORIGIN, "incoming");
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        db.update("UPDATE code_review_task SET status='FAILED', next_retry_at=NOW()");
        deliver("incoming", ORIGIN, mr("outside", 2)).andExpect(status().isOk());
        CodeReviewTaskEntity canceled = reviewTaskStoreMapper.selectOne(null);
        assertEquals("CANCELED", canceled.getStatus());
        assertNull(canceled.getNextRetryAt());
        deliver("incoming", ORIGIN, mr("main", 3)).andExpect(status().isOk());
        db.update("UPDATE code_review_task SET status='SUCCESS' WHERE status='PENDING'");
        deliver("incoming", ORIGIN, mr("outside", 4)).andExpect(status().isOk());
        assertEquals(1L, reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("status", "SUCCESS")));
    }

    @Test
    void distinctCaseOwnersStayIsolatedForPushAndMr() throws Exception {
        ProjectProfileEntity lower = scoped("main", ORIGIN, "incoming");
        ProjectProfileEntity upper = scoped("Main", ORIGIN, null);
        deliver("incoming", ORIGIN, push("main")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, push("Main")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("Main", 1)).andExpect(status().isOk());
        assertEquals(1L, reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("project_id", lower.getId())));
        assertEquals(2L, reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("project_id", upper.getId())));
    }

    @Test
    void undatedUnmanagedTargetStopsOldExecutionEvenAfterDatedEvent() throws Exception {
        scoped("main", ORIGIN, "incoming");
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("outside", 3).replace("2026-12-22T09:03:00Z", ""))
            .andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        assertEquals("CANCELED", reviewTaskStoreMapper.selectOne(null).getStatus());
        assertEquals("SUPERSEDED", reviewEventStoreMapper.selectOne(null).getMrState());
    }

    @Test
    void badSiblingAndBadTokenCannotAffectValidInstance() throws Exception {
        ProjectProfileEntity a = scoped("main", ORIGIN, "incoming");
        ProjectProfileEntity bad = scoped("other", "https://bad.example.test", "other");
        db.update("UPDATE project_profile SET gitlab_project_url=NULL WHERE id=?", bad.getId());
        deliver("incoming", ORIGIN, push("main")).andExpect(status().isOk());
        assertEquals(a.getId(), reviewTaskStoreMapper.selectOne(null).getProjectId());
        deliver("wrong", ORIGIN, push("main")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectedAuthenticationDoesNotCreateLockRowEvenWithoutRollback() {
        org.junit.jupiter.api.Assertions.assertThrows(com.vemo.codereview.common.exception.DomainException.class,
            () -> repositories.authenticate(87878L, ORIGIN + "/test/app", "wrong"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM gitlab_repository WHERE gitlab_project_id=87878", Integer.class));
    }

    @Test
    void invalidTokenDoesNotWaitForRepositoryWriter() {
        scoped("main", ORIGIN, "incoming");
        java.util.concurrent.ExecutorService caller = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            repositories.write(() -> {
                db.queryForObject("SELECT origin FROM gitlab_repository WHERE gitlab_project_id=42 FOR UPDATE", String.class);
                java.util.concurrent.Future<Integer> rejected = caller.submit(() ->
                    deliver("invalid", ORIGIN, push("main")).andReturn().getResponse().getStatus());
                try {
                    assertEquals(400, rejected.get(2, java.util.concurrent.TimeUnit.SECONDS));
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                return null;
            });
            assertEquals(0L, reviewEventStoreMapper.selectCount(null));
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    void rotationBetweenPreflightAndRoutingInvalidatesOldAuthentication() {
        ProjectProfileEntity project = scoped("main", ORIGIN, "incoming");
        repositories.authenticate(42L, ORIGIN + "/team/app", "incoming");
        repositories.write(() -> {
            setHook(ORIGIN, "rotated");
            return null;
        });
        org.junit.jupiter.api.Assertions.assertThrows(com.vemo.codereview.common.exception.DomainException.class,
            () -> repositories.write(() -> repositories.authenticateLocked(ORIGIN, 42L, "incoming", false)));
        assertEquals(1, repositories.authenticate(42L, ORIGIN + "/team/app", "rotated").size());
        assertEquals(0L, reviewTaskStoreMapper.selectCount(null));
    }

    @Test
    void whitespaceOnlyNeverAuthenticatesLegacyHooks() {
        scoped("main", ORIGIN, "incoming");
        db.update("UPDATE gitlab_repository SET webhook_hash=NULL,legacy_webhook_hash=NULL");
        db.update("UPDATE project_profile SET gitlab_webhook_token=?", " \t legacy \n");
        assertEquals(1, repositories.authenticate(42L, ORIGIN + "/team/app", "legacy").size());
        db.update("UPDATE project_profile SET gitlab_webhook_token=?", " \t \n");
        org.junit.jupiter.api.Assertions.assertThrows(com.vemo.codereview.common.exception.DomainException.class,
            () -> repositories.authenticate(42L, ORIGIN + "/team/app", "\u00a0"));
    }

    private static final String ORIGIN = "https://gitlab.example.test";

    private void setHook(String origin, String secret) {
        String hash;
        try {
            byte[] bytes = java.security.MessageDigest.getInstance("SHA-256")
                .digest(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            hash = String.format("%064x", new java.math.BigInteger(1, bytes));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
        db.update("UPDATE gitlab_repository SET webhook_hash=?,legacy_webhook_hash=NULL "
            + "WHERE origin=? AND gitlab_project_id=42", hash, origin);
    }

    private ProjectProfileEntity scoped(String branch, String origin, String secret) {
        ProjectProfileEntity row = new ProjectProfileEntity();
        row.setProjectKey("p:" + java.util.UUID.randomUUID());
        row.setSourcePlatform("gitlab");
        row.setProjectName(branch);
        row.setGitlabProjectId(42L);
        row.setGitlabProjectUrl(origin + "/team/app");
        row.setReviewBranches(branch);
        row.setGitlabWebhookToken("api-" + branch);
        row.setActive(true);
        row.setAiReviewEnabled(true);
        row.setCreatedAt(new Date());
        row.setUpdatedAt(new Date());
        repositories.prepare(origin, 42L);
        transactions.executeWithoutResult(status -> {
            repositories.validate(row);
            if (secret != null) setHook(origin, secret);
            projectProfileMapper.insert(row);
        });
        return row;
    }

    private ResultActions deliver(String token, String origin, String fields) throws Exception {
        String payload = "{\"project\":{\"id\":42,\"web_url\":\"" + origin + "/team/app\"}," + fields + "}";
        return mockMvc.perform(post("/api/webhooks/gitlab").header("X-Gitlab-Token", token)
            .contentType(MediaType.APPLICATION_JSON).content(payload));
    }

    private String push(String branch) {
        return "\"object_kind\":\"push\",\"ref\":\"refs/heads/" + branch + "\",\"before\":\"abc\",\"after\":\"def\"";
    }

    private String mr(String target, int minute) {
        return "\"object_kind\":\"merge_request\",\"object_attributes\":{\"id\":77,\"iid\":7,"
            + "\"action\":\"open\",\"source_branch\":\"main\",\"target_branch\":\"" + target + "\","
            + "\"updated_at\":\"2026-12-22T09:0" + minute + ":00Z\",\"last_commit\":{\"id\":\"same-sha\"}}";
    }

    @Test
    void shouldAuthenticateByInstanceBeforeRoutingAndDeduplicatingPush() throws Exception {
        ProjectProfileEntity a = scoped("main", ORIGIN, "incoming");
        ProjectProfileEntity b = scoped("release", ORIGIN, null);
        String other = "https://second.example.test";
        scoped("release", other, "other-key");
        deliver("api-main", ORIGIN, push("release")).andExpect(status().isBadRequest());
        deliver("incoming", other, push("release")).andExpect(status().isBadRequest());
        deliver("incoming", ORIGIN, push("Release")).andExpect(status().isOk());
        assertEquals(0L, reviewEventStoreMapper.selectCount(null));
        deliver("incoming", ORIGIN, push("main")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, push("release")).andExpect(status().isOk());
        deliver("incoming", ORIGIN, push("release")).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
        for (Long id : new Long[]{a.getId(), b.getId()}) {
            CodeReviewEventEntity row = reviewEventStoreMapper.selectOne(new QueryWrapper<CodeReviewEventEntity>()
                .eq("project_id", id));
            assertTrue(row.getIdempotentKey().startsWith("p" + id + "-gitlab-push-"));
        }
        b.setReviewBranches("main");
        projectProfileMapper.updateById(b);
        deliver("incoming", ORIGIN, push("main")).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("AMBIGUOUS_BRANCH"));
    }

    @Test
    void sharedLegacyHookAuthenticatesBeforePushAndMrRoutingButNeverUsesTheNewToken() throws Exception {
        ProjectProfileEntity a = scoped("main", ORIGIN, "original-hook");
        db.update("UPDATE gitlab_repository SET legacy_webhook_hash=webhook_hash,webhook_hash=NULL");
        ProjectProfileEntity b = scoped("release", ORIGIN, null);
        deliver("api-release", ORIGIN, push("release")).andExpect(status().isBadRequest());
        deliver("api-main", ORIGIN, mr("main", 1)).andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/webhooks/gitlab").header("X-Gitlab-Token", "original-hook")
            .contentType(MediaType.APPLICATION_JSON).content("{\"project\":{\"id\":42}," + push("main") + "}"))
            .andExpect(status().isBadRequest());
        assertEquals(0L, reviewEventStoreMapper.selectCount(null));
        deliver("original-hook", ORIGIN, push("main")).andExpect(status().isOk());
        deliver("original-hook", ORIGIN, push("release")).andExpect(status().isOk());
        deliver("original-hook", ORIGIN, push("release")).andExpect(status().isOk());
        deliver("original-hook", ORIGIN, mr("release", 1)).andExpect(status().isOk());
        assertEquals(1L, reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("project_id", a.getId())));
        assertEquals(2L, reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("project_id", b.getId())));
    }

    @Test
    void shouldKeepLegacySecretUntilAdminRotationAndOnlyReadOwnPushKeys() throws Exception {
        ProjectProfileEntity a = scoped("main", ORIGIN, "incoming");
        db.update("UPDATE gitlab_repository SET webhook_hash=NULL");
        transactions.executeWithoutResult(status -> {
            repositories.lockExisting(a, null);
            a.setGitlabWebhookToken("new-api");
            projectProfileMapper.updateById(a);
        });
        deliver("new-api", ORIGIN, push("main")).andExpect(status().isBadRequest());
        deliver("api-main", ORIGIN, push("main")).andExpect(status().isOk());
        db.update("UPDATE code_review_event SET idempotent_key=SUBSTRING(idempotent_key,?)",
            ("p" + a.getId() + "-").length() + 1);
        deliver("api-main", ORIGIN, push("main")).andExpect(status().isOk());
        assertEquals(1L, reviewTaskStoreMapper.selectCount(null));
        transactions.executeWithoutResult(status -> {
            a.setReviewBranches("renamed");
            repositories.validate(a);
            setHook(ORIGIN, "incoming");
            projectProfileMapper.updateById(a);
        });
        ProjectProfileEntity b = scoped("main", ORIGIN, null);
        deliver("api-main", ORIGIN, push("main")).andExpect(status().isBadRequest());
        deliver("incoming", ORIGIN, push("main")).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
        assertEquals(1L, reviewTaskStoreMapper.selectCount(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("project_id", b.getId())));
    }

    @Test
    void shouldScopeLegacyMrAndCancelOnlyTheOldTargetOnReplay() throws Exception {
        ProjectProfileEntity a = scoped("main", ORIGIN, "incoming");
        ProjectProfileEntity b = scoped("release", ORIGIN, null);
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        db.update("UPDATE code_review_event SET idempotent_key='gitlab-42-merge_request-77'");
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        assertEquals(1L, reviewTaskStoreMapper.selectCount(null));
        db.update("UPDATE code_review_task SET status='RUNNING', execution_token='old'");
        deliver("incoming", ORIGIN, mr("release", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("release", 2)).andExpect(status().isOk());
        deliver("incoming", ORIGIN, mr("main", 1)).andExpect(status().isOk());
        assertEquals(2L, reviewTaskStoreMapper.selectCount(null));
        CodeReviewTaskEntity old = reviewTaskStoreMapper.selectOne(new QueryWrapper<CodeReviewTaskEntity>()
            .eq("project_id", a.getId()));
        assertEquals("CANCELED", old.getStatus());
        assertNull(old.getExecutionToken());
        assertEquals("SUPERSEDED", reviewEventStoreMapper.selectById(old.getEventId()).getMrState());
        CodeReviewEventEntity current = reviewEventStoreMapper.selectOne(new QueryWrapper<CodeReviewEventEntity>()
            .eq("project_id", b.getId()));
        assertEquals("release", current.getSubmitBranch());
        assertEquals("p" + b.getId() + "-gitlab-42-merge_request-77", current.getIdempotentKey());
    }

    private ResultActions invokeMergeRequestWebhook(Long projectId) throws Exception {
        return invokeMergeRequestWebhook(projectId, status().isOk());
    }

    private ResultActions invokeMergeRequestWebhook(Long projectId,
                                                    org.springframework.test.web.servlet.ResultMatcher statusMatcher) throws Exception {
        String payload = "{"
            + "\"object_kind\":\"merge_request\","
            + "\"event_type\":\"merge_request\","
            + "\"user\":{\"id\":12,\"name\":\"alice\"},"
            + "\"project\":{\"id\":" + projectId + ",\"name\":\"code-reviewer\"},"
            + "\"object_attributes\":{"
            + "\"id\":501,"
            + "\"iid\":7,"
            + "\"title\":\"Add review pipeline\","
            + "\"action\":\"open\","
            + "\"source_branch\":\"feature/review\","
            + "\"target_branch\":\"main\","
            + "\"last_commit\":{\"id\":\"abcdef123456\"}"
            + "}"
            + "}";

        return mockMvc.perform(post("/api/webhooks/gitlab")
            .header("X-Gitlab-Token", "test-gitlab-token")
            .contentType(MediaType.APPLICATION_JSON)
            .content(payload))
            .andExpect(statusMatcher);
    }

    private void insertProject(Long gitlabProjectId, boolean active, boolean aiReviewEnabled) {
        ProjectProfileEntity entity = new ProjectProfileEntity();
        entity.setProjectKey("project:" + gitlabProjectId);
        entity.setProjectName("Project " + gitlabProjectId);
        entity.setSourcePlatform("gitlab");
        entity.setGitlabProjectId(gitlabProjectId);
        entity.setGitlabProjectUrl("http://gitlab.example.com/group/project-" + gitlabProjectId);
        entity.setGitlabWebhookToken("test-gitlab-token");
        entity.setAiReviewEnabled(aiReviewEnabled);
        entity.setGitlabNoteEnabled(true);
        entity.setWecomNotifyEnabled(false);
        entity.setActive(active);
        entity.setCreatedAt(new Date());
        entity.setUpdatedAt(new Date());
        projectProfileMapper.insert(entity);
    }
}
