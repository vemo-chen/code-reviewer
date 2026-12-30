package com.vemo.codereview.shadow;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.review.service.ReviewTaskPollingWorker;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;

@SpringBootTest(classes = CodeReviewerApplication.class, properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:shadow-flow;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
    "code-reviewer.app.instance-role=PLATFORM",
    "code-reviewer.app.review-worker.enabled=false",
    "code-reviewer.shadow.enabled=true",
    "code-reviewer.shadow.worker-enabled=false"
})
@Sql({"/db/schema.sql", "/db/shadow.sql"})
class ShadowFlowTest {
    private static final String HEAD = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String BASE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    @Autowired private ReviewTaskPollingWorker worker;
    @Autowired private JdbcTemplate db;
    @Autowired private ShadowScanner scanner;
    @Autowired private ShadowQueue queue;

    @Test
    void bothProjectsReceiveFormalReviewsAndOnlyOptedInProjectGetsIndependentShadow() throws Exception {
        Fixture fixture = new Fixture();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(fixture);
            server.start();
            String url = server.url("/").toString();
            db.update("INSERT INTO llm_model_config(id,config_name,provider_code,provider_name,provider_type,"
                + "base_url,api_key,model_name,max_tokens,timeout_ms,created_at,updated_at)"
                + " VALUES(1,'fixture','fixture','fixture','OPENAI_COMPATIBLE',?,?,'fixture',8192,5000,NOW(),NOW())",
                url + "v1", UUID.randomUUID().toString());
            seed(1, url);
            seed(2, url);
            db.update("INSERT INTO review_shadow_project(project_id) VALUES(1)");
            scanner.scan();
            assertThat(queue.claim()).isNull();
            assertThat(worker.runOnce()).isTrue();
            assertThat(worker.runOnce()).isTrue();
            assertThat(worker.runOnce()).isFalse();
            assertThat(status(1)).isEqualTo("SUCCESS");
            assertThat(status(2)).isEqualTo("SUCCESS");
            assertThat(fixture.calls.get()).isEqualTo(2);
            assertThat(fixture.plans.get()).isZero();
            String original = raw(1);
            assertThat(original).doesNotContain("GAP_TURN");
            scanner.scan();
            scanner.scan();
            ShadowQueue.Claim claim = queue.claim();
            assertThat(claim).isNotNull();
            assertThat(queue.renew(claim)).isTrue();
            queue.execute(claim);
            assertThat(queue.claim()).isNull();
            assertThat(db.queryForObject("SELECT original_task_id FROM review_shadow_task", Long.class)).isEqualTo(1);
            assertThat(db.queryForObject("SELECT status FROM review_shadow_task", String.class)).isEqualTo("SUCCESS");
            assertThat(db.queryForObject("SELECT input_tokens FROM review_shadow_task", Integer.class))
                .isEqualTo((fixture.calls.get() - 2) * 44);
            assertThat(fixture.plans.get()).isPositive();
            assertThat(raw(1)).isEqualTo(original);
            assertThat(status(1)).isEqualTo("SUCCESS");
            assertThat(fixture.writes.get()).isZero();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM code_review_result", Integer.class)).isEqualTo(2);
        }
    }

    private void seed(int id, String url) {
        db.update("INSERT INTO project_profile(id,project_key,project_name,source_platform,gitlab_project_id,"
            + "gitlab_project_url,gitlab_webhook_token,review_branches,supported_file_extensions,llm_model_id,"
            + "gitlab_note_enabled,wecom_notify_enabled,created_at,updated_at)"
            + " VALUES(?,?,'test','gitlab',?,?,?,'main','java',1,0,0,NOW(),NOW())",
            id, "p" + id, id, url + "group/project" + id, UUID.randomUUID().toString());
        db.update("INSERT INTO code_review_event(id,source_platform,event_type,project_id,object_id,object_type,"
            + "submit_branch,idempotent_key,status,payload_json,created_at,updated_at)"
            + " VALUES(?,'gitlab','manual_commit_review',?,?,'commit','main',?,'TASK_CREATED',?,NOW(),NOW())",
            id, id, HEAD, "e" + id, "{\"project\":{\"id\":" + id + "},\"ref\":\"refs/heads/main\",\"after\":\"" + HEAD + "\"}");
        db.update("INSERT INTO code_review_task(id,event_id,task_type,source_platform,project_id,target_id,"
            + "target_title,status,created_at,updated_at)"
            + " VALUES(?,?,'PUSH_REVIEW','gitlab',?,?,'test','PENDING',NOW(),NOW())", id, id, id, HEAD);
    }

    private String status(int id) {
        return db.queryForObject("SELECT status FROM code_review_task WHERE id=?", String.class, id);
    }

    private String raw(int id) {
        return db.queryForObject("SELECT raw_response FROM code_review_result WHERE task_id=?", String.class, id);
    }

    private static class Fixture extends Dispatcher {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger plans = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        private final ObjectMapper json = new ObjectMapper();

        @Override
        public MockResponse dispatch(RecordedRequest request) {
            String path = request.getRequestUrl().encodedPath();
            if (path.equals("/v1/chat/completions")) {
                calls.incrementAndGet();
                boolean plan = request.getBody().readUtf8().contains("evidence planner");
                if (plan) plans.incrementAndGet();
                String content = plan ? "{\"queries\":[]}" : "{\"summary\":\"ok\",\"suggestedScore\":100,"
                    + "\"riskLevel\":\"LOW\",\"comments\":[]}";
                return new MockResponse().setBody("{\"model\":\"fixture\",\"choices\":[{\"finish_reason\":\"stop\","
                    + "\"message\":{\"role\":\"assistant\",\"content\":" + json.valueToTree(content) + "}}],"
                    + "\"usage\":{\"prompt_tokens\":44,\"completion_tokens\":10}}");
            }
            if (!"GET".equals(request.getMethod())) {
                writes.incrementAndGet();
                return new MockResponse().setResponseCode(405);
            }
            if (path.endsWith("/diff")) {
                String diff = "@@ -1,3 +1,3 @@\n class Demo {\n-    int value() { return 1; }\n"
                    + "+    int value() { return 2; }\n }\n";
                return new MockResponse().setBody("[{\"old_path\":\"Demo.java\",\"new_path\":\"Demo.java\","
                    + "\"diff\":" + json.valueToTree(diff) + "}]");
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
