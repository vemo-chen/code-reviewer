package com.vemo.codereview.shadow.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.review.engine.v2.V2ReviewEngine;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(classes = CodeReviewerApplication.class, properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:shadow-runner;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
    "code-reviewer.app.review-worker.enabled=false", "code-reviewer.shadow.enabled=false"
})
@Transactional
@Sql({"/db/schema.sql", "/db/shadow.sql"})
class ShadowReviewRunnerTest {
    private static final String HEAD = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String BASE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String OTHER = "cccccccccccccccccccccccccccccccccccccccc";
    private static final String VERSION = "{\"head_commit_sha\":\"" + HEAD + "\",\"base_commit_sha\":\"" + BASE
        + "\",\"merge_request_id\":45,\"created_at\":\"2023-02-01T12:34:56.000Z\"}";
    private final String token = UUID.randomUUID().toString();
    private final MockWebServer server = new MockWebServer();
    private final Fixture fixture = new Fixture();
    @Autowired private JdbcTemplate db;
    @Autowired private ShadowReviewRunner runner;
    @SpyBean private V2ReviewEngine engine;

    @BeforeEach
    void start() throws Exception {
        server.setDispatcher(fixture);
        server.start();
        String url = server.url("/").toString();
        db.update("INSERT INTO llm_model_config(id,config_name,provider_code,provider_name,provider_type,"
            + "base_url,api_key,model_name,max_tokens,timeout_ms,created_at,updated_at)"
            + " VALUES(1,'fixture','fixture','fixture','OPENAI_COMPATIBLE',?,?,'fixture',8192,5000,NOW(),NOW())",
            url + "v1", UUID.randomUUID().toString());
        db.update("INSERT INTO project_profile(id,project_key,project_name,source_platform,gitlab_project_id,"
            + "gitlab_project_url,gitlab_webhook_token,review_branches,supported_file_extensions,llm_model_id,"
            + "gitlab_note_enabled,wecom_notify_enabled,wecom_webhook_url,created_at,updated_at)"
            + " VALUES(1,'proj','proj','gitlab',123,?,?,'main','java',1,1,1,?,NOW(),NOW())",
            url + "group/proj", UUID.randomUUID().toString(), url + "wecom");
        db.update("INSERT INTO review_shadow_project (id,project_id) VALUES (1,1)");
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
        assertThat(fixture.nonModelWrites.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"merge_request", "push", "commit"})
    void runsRealV2WithBoundRevisionsAndLeavesFormalReviewUntouched(String type) {
        seed(type);
        List<?> formal = db.queryForList("SELECT t.*,r.* FROM code_review_task t JOIN code_review_result r ON t.id=r.task_id");
        ShadowOutcome outcome = runner.run(5, token);
        assertThat(outcome.getBaseSha()).isEqualTo(BASE);
        assertThat(outcome.getHeadSha()).isEqualTo(HEAD);
        assertThat(outcome.getSummary().getComments()).isEmpty();
        assertThat(fixture.plans.get()).isPositive();
        assertThat(outcome.getInputTokens()).isEqualTo(44 * fixture.calls.get());
        assertThat(outcome.getOutputTokens()).isEqualTo(10 * fixture.calls.get());
        assertThat(outcome.getLatencyMs()).isNotNull();
        assertThat(db.queryForList("SELECT t.*,r.* FROM code_review_task t JOIN code_review_result r ON t.id=r.task_id"))
            .isEqualTo(formal);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM code_review_comment", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT status FROM review_shadow_task", String.class)).isEqualTo("RUNNING");
        assertThat(fixture.paths).noneMatch(path -> path.contains("ref=main"));
        if ("merge_request".equals(type)) {
            assertThat(fixture.paths).contains("/api/v4/projects/123/merge_requests/7/versions?per_page=100");
        } else if ("push".equals(type)) {
            assertThat(fixture.paths).contains("/api/v4/projects/123/repository/compare?from=" + BASE
                + "&to=" + HEAD + "&straight=true");
        } else {
            assertThat(fixture.paths).contains("/api/v4/projects/123/repository/commits/" + HEAD + "/diff?per_page=100&page=1");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completesConfirmedLineOnlyFindingAfterVerificationAndAccountsForEveryCall(boolean contextEnabled) {
        seed("commit");
        db.update("UPDATE project_profile SET review_context_enabled=? WHERE id=1", contextEnabled);
        fixture.reportFinding = true;

        ShadowOutcome outcome = runner.run(5, token);

        assertThat(fixture.findingSteps).containsExactly("review", "verify", "fix");
        assertThat(fixture.fixRequest).contains("Demo.java", "int value() { return 2; }").doesNotContain("return 1;");
        assertThat(outcome.getSummary().getComments()).hasSize(1);
        ReviewCommentDraft comment = outcome.getSummary().getComments().get(0);
        assertThat(comment.getFilePath()).isEqualTo("Demo.java");
        assertThat(comment.getLine()).isEqualTo(2);
        assertThat(comment.getEvidenceType()).isEqualTo("DIFF_ONLY");
        assertThat(comment.getVerifiedCurrentCode()).isEqualTo("class Demo {\n    int value() { return 2; }\n}");
        assertThat(comment.getCodeStartLine()).isEqualTo(1);
        assertThat(comment.getCodeEndLine()).isEqualTo(3);
        assertThat(comment.getSuggestion()).isEqualTo("恢复原有返回值");
        assertThat(comment.getSuggestedCode()).isEqualTo("    int value() { return 1; }");
        assertThat(outcome.getSummary().getFinalScore()).isEqualTo(86);
        assertThat(outcome.getInputTokens()).isEqualTo(44 * fixture.calls.get());
        assertThat(outcome.getOutputTokens()).isEqualTo(10 * fixture.calls.get());
        assertThat(db.queryForObject("SELECT COUNT(*) FROM code_review_comment", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE review_shadow_project SET enabled=0",
        "UPDATE review_shadow_task SET execution_token='reclaimed'",
        "UPDATE review_shadow_task SET lease_until=NOW()",
        "UPDATE review_shadow_project SET round_no=2",
        "UPDATE review_shadow_task SET status='PENDING'",
        "UPDATE review_shadow_task SET original_result_id=9",
        "UPDATE code_review_task SET status='RUNNING'",
        "UPDATE code_review_event SET project_id=2",
        "UPDATE code_review_event SET mr_head_sha='stale'",
        "UPDATE project_profile SET active=0",
        "UPDATE project_profile SET gitlab_project_id=456",
        "UPDATE project_profile SET review_branches='release'",
        "UPDATE llm_model_config SET enabled=0",
        "UPDATE llm_model_config SET model_name='different'",
        "INSERT INTO code_review_result(id,task_id,provider_name,model_name,risk_level,created_at)"
            + " VALUES(6,3,'fixture','fixture','LOW',NOW())"
    })
    void rejectsStaleOrIneligibleSourceBeforeAnyRemoteCall(String update) {
        seed("merge_request");
        db.update(update);
        assertThatThrownBy(() -> runner.run(5, token)).isInstanceOf(ShadowSkippedException.class);
        assertThat(server.getRequestCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"head", "diffHead", "branch", "ambiguous", "future", "missing", "partial", "wrongBase"})
    void rejectsWrongMrOrUnprovenHistoryBeforeModel(String change) {
        seed("merge_request");
        switch (change) {
            case "head": fixture.head = OTHER; break;
            case "diffHead": fixture.diffHead = OTHER; break;
            case "branch": fixture.branch = "release"; break;
            case "ambiguous": fixture.history = "[" + VERSION + "," + VERSION.replace(BASE, OTHER) + "]"; break;
            case "future": fixture.history = fixture.history.replace("2023", "2099"); break;
            case "missing": fixture.history = "[]"; break;
            case "partial": fixture.paginated = true; break;
            case "wrongBase": db.update("UPDATE review_shadow_task SET base_sha=?", OTHER); break;
            default: throw new AssertionError(change);
        }
        assertThatThrownBy(() -> runner.run(5, token)).isInstanceOf(ShadowSkippedException.class);
        assertThat(fixture.calls.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE review_shadow_project SET round_no=2",
        "UPDATE review_shadow_task SET execution_token='other'",
        "UPDATE project_profile SET active=0",
        "UPDATE code_review_result SET id=7"
    })
    void discardsResponseIfClaimOrSourceChangesDuringComputation(String update) {
        seed("commit");
        doAnswer(invocation -> {
            Object computed = invocation.callRealMethod();
            db.update(update);
            return computed;
        }).when(engine).execute(any());
        assertThatThrownBy(() -> runner.run(5, token)).isInstanceOf(ShadowSkippedException.class)
            .hasMessageContaining("任务已失效");
        assertThat(fixture.calls.get()).isPositive();
    }

    @Test
    void avoidsHistoryLookupWhenTheOriginalBaseIsAlreadyPinned() {
        seed("merge_request");
        db.update("UPDATE review_shadow_task SET base_sha=?", BASE);
        assertThat(runner.run(5, token).getBaseSha()).isEqualTo(BASE);
        assertThat(fixture.paths).noneMatch(path -> path.contains("/versions"));
    }

    @Test
    void rejectsDifferentProviderResponseEvenIfTheRequestUsedTheSameModel() {
        seed("commit");
        fixture.replyModel = "unexpected";
        assertThatThrownBy(() -> runner.run(5, token)).isInstanceOf(ShadowSkippedException.class)
            .hasMessageContaining("模型响应");
        assertThat(fixture.calls.get()).isPositive();
    }

    @Test
    void rejectsMalformedEventWithoutExposingItsContents() {
        seed("commit");
        String marker = UUID.randomUUID().toString();
        db.update("UPDATE code_review_event SET payload_json=?", marker);
        assertThatThrownBy(() -> runner.run(5, token)).isInstanceOf(ShadowSkippedException.class)
            .hasMessageNotContaining(marker).hasNoCause();
        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void rejectsTruncatedNewBranchRangeBeforeFetchingDiff() {
        seed("push");
        String zeros = HEAD.replace('b', '0');
        db.update("UPDATE code_review_event SET payload_json=REPLACE(payload_json,?,?)", BASE, zeros);
        db.update("UPDATE review_shadow_task SET base_sha=?", zeros);
        assertThatThrownBy(() -> runner.run(5, token)).isInstanceOf(ShadowSkippedException.class)
            .hasMessageContaining("新分支");
        assertThat(server.getRequestCount()).isZero();
    }

    private void seed(String type) {
        boolean mr = "merge_request".equals(type);
        String task = mr ? "MR_REVIEW" : "PUSH_REVIEW";
        String target = mr ? "7" : HEAD;
        String event = "commit".equals(type) ? "manual_commit_review" : type;
        String payload = "{\"object_kind\":\"" + event + "\",\"project\":{\"id\":123},"
            + (mr ? "\"object_attributes\":{\"id\":45,\"iid\":7,\"target_branch\":\"main\",\"last_commit\":{\"id\":\"" + HEAD + "\"}}"
                : "\"ref\":\"refs/heads/main\",\"before\":\"" + BASE + "\",\"after\":\"" + HEAD + "\",\"total_commits_count\":2")
            + "}";
        db.update("INSERT INTO code_review_event(id,project_id,source_platform,event_type,object_type,object_id,"
            + "submit_branch,mr_head_sha,payload_json,idempotent_key,status,created_at,updated_at)"
            + " VALUES(2,1,'gitlab',?,?,?,'main',?,?,'event','PROCESSED',NOW(),NOW())",
            event, type, mr ? "45" : HEAD, mr ? HEAD : null, payload);
        db.update("INSERT INTO code_review_task(id,event_id,task_type,source_platform,project_id,target_id,"
            + "target_title,status,created_at,updated_at) VALUES(3,2,?,'gitlab',1,?,'example','SUCCESS',NOW(),NOW())",
            task, target);
        db.update("INSERT INTO code_review_result(id,task_id,provider_name,model_name,risk_level,created_at)"
            + " VALUES(4,3,'fixture','fixture','LOW',NOW())");
        db.update("INSERT INTO review_shadow_task(id,shadow_project_id,project_id,event_id,original_task_id,"
            + "original_result_id,task_type,target_id,target_title,submit_branch,model_name,head_sha,base_sha,"
            + "status,execution_token,lease_until,original_result_json)"
            + " VALUES(5,1,1,2,3,4,?,?,'example','main','fixture',?,?,'RUNNING',?,TIMESTAMPADD(MINUTE,5,NOW()),'{}')",
            task, target, HEAD, "push".equals(type) ? BASE : null, token);
    }

    private static final class Fixture extends Dispatcher {
        final List<String> paths = new CopyOnWriteArrayList<>();
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger plans = new AtomicInteger();
        final AtomicInteger nonModelWrites = new AtomicInteger();
        final ObjectMapper json = new ObjectMapper();
        volatile String head = HEAD;
        volatile String diffHead = HEAD;
        volatile String branch = "main";
        volatile String history = "[" + VERSION + "]";
        volatile boolean paginated;
        volatile String replyModel = "fixture";
        volatile boolean reportFinding;
        volatile String fixRequest;
        final List<String> findingSteps = new CopyOnWriteArrayList<>();

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            paths.add(request.getPath());
            String path = request.getRequestUrl().encodedPath();
            if (path.equals("/v1/chat/completions")) {
                calls.incrementAndGet();
                String body = request.getBody().readUtf8();
                boolean plan = body.contains("evidence planner");
                if (plan) plans.incrementAndGet();
                String content = plan ? "{\"queries\":[]}" : "{\"summary\":\"ok\",\"suggestedScore\":100,"
                    + "\"riskLevel\":\"LOW\",\"comments\":[]}";
                if (reportFinding && body.contains("senior code reviewer")) {
                    findingSteps.add("review");
                    content = "{\"comments\":[{\"filePath\":\"Demo.java\",\"line\":2,\"severity\":\"HIGH\","
                        + "\"message\":\"value() 不再返回约定的 1\",\"evidenceType\":\"DIFF_ONLY\"}]}";
                } else if (reportFinding && body.contains("independent verifier")) {
                    findingSteps.add("verify");
                    content = "{\"suggestedScore\":86,\"verdicts\":[{\"id\":1,\"decision\":\"CONFIRM\","
                        + "\"counterCode\":\"NEW\",\"reason\":\"value() 的返回值从 1 改为 2\","
                        + "\"delta\":{\"kind\":\"REGRESSION\",\"baseLine\":2,\"input\":\"value()\","
                        + "\"before\":\"返回 1\",\"after\":\"返回 2\"}}]}";
                } else if (reportFinding && body.contains("Complete only missing fixes")) {
                    findingSteps.add("fix");
                    fixRequest = body;
                    content = "{\"fixes\":[{\"id\":1,\"line\":2,\"suggestion\":\"恢复原有返回值\","
                        + "\"suggestedCode\":\"    int value() { return 1; }\"}]}";
                }
                return new MockResponse().setBody("{\"model\":\"" + replyModel + "\",\"choices\":[{\"finish_reason\":\"stop\","
                    + "\"message\":{\"role\":\"assistant\",\"content\":" + json.valueToTree(content) + "}}],"
                    + "\"usage\":{\"prompt_tokens\":44,\"completion_tokens\":10}}");
            }
            if (!"GET".equals(request.getMethod())) {
                nonModelWrites.incrementAndGet();
                return new MockResponse().setResponseCode(405);
            }
            String diff = "@@ -1,3 +1,3 @@\n class Demo {\n-    int value() { return 1; }\n"
                + "+    int value() { return 2; }\n }\n";
            String files = "[{\"old_path\":\"Demo.java\",\"new_path\":\"Demo.java\",\"diff\":" + json.valueToTree(diff) + "}]";
            if (path.endsWith("/diff")) return new MockResponse().setBody(files);
            if (path.endsWith("/compare")) return new MockResponse().setBody("{\"diffs\":" + files + "}");
            if (path.endsWith("/changes")) {
                return new MockResponse().setBody("{\"id\":45,\"iid\":7,\"sha\":\"" + head + "\",\"target_branch\":\"" + branch
                    + "\",\"diff_refs\":{\"base_sha\":\"" + BASE + "\",\"head_sha\":\"" + diffHead + "\"},\"changes\":" + files + "}");
            }
            if (path.endsWith("/versions")) {
                MockResponse response = new MockResponse().setBody(history);
                return paginated ? response.addHeader("X-Next-Page", "2") : response;
            }
            if (path.endsWith("/raw")) {
                int value = request.getPath().contains(BASE) ? 1 : 2;
                return new MockResponse().setBody("class Demo {\n    int value() { return " + value + "; }\n}\n");
            }
            if (path.endsWith("/tree")) return new MockResponse().setBody("[]");
            if (path.endsWith("/commits/" + HEAD)) {
                return new MockResponse().setBody("{\"id\":\"" + HEAD + "\",\"parent_ids\":[\"" + BASE + "\"]}");
            }
            return new MockResponse().setResponseCode(404);
        }
    }
}
