package com.vemo.codereview.shadow.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.auth.service.AuthTokenService;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.user.entity.UserEntity;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest(classes = CodeReviewerApplication.class, properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:shadow-api;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
    "code-reviewer.shadow.enabled=true",
    "code-reviewer.shadow.worker-enabled=false",
    "code-reviewer.app.review-worker.enabled=false"
})
@AutoConfigureMockMvc
@Sql({"/db/schema.sql", "/db/shadow.sql"})
class ShadowControllerTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate db;
    @Autowired private ObjectMapper mapper;
    private String admin;
    private String owner;
    private String member;

    @BeforeEach
    void setup() {
        for (String table : Arrays.asList("review_shadow_task", "review_shadow_project", "code_review_result",
                "sys_user_project_rel", "project_profile", "sys_user")) {
            db.update("DELETE FROM " + table);
        }
        admin = user(1, "ADMIN");
        owner = user(2, "USER");
        member = user(3, "USER");
        user(4, "USER");
        for (int id : new int[]{2, 4}) {
            db.update("INSERT INTO project_profile(id,project_key,project_name,source_platform,owner_user_id,created_at,updated_at)"
                + " VALUES(?,?,?,'gitlab',?,NOW(),NOW())", id, "p" + id, "Project " + id, id);
        }
        db.update("INSERT INTO sys_user_project_rel(user_id,project_id,created_at) VALUES(3,2,NOW()),(2,4,NOW())");
    }

    @Test
    void adminAloneCanConfigureProjectsAndInvalidWritesAreRejected() throws Exception {
        mvc.perform(get("/api/shadow/access")).andExpect(status().isUnauthorized());
        read(admin, "access").andExpect(status().isOk()).andExpect(jsonPath("$.data.admin").value(true));
        read(owner, "access").andExpect(status().isOk()).andExpect(jsonPath("$.data.visible").value(false));
        read(admin, "projects").andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2));
        for (String actor : Arrays.asList(owner, member)) {
            read(actor, "projects").andExpect(status().isForbidden());
            configure(actor, 2, true, 40).andExpect(status().isForbidden());
        }
        configure(admin, 999, true, 30).andExpect(status().isBadRequest());
        for (String payload : Arrays.asList("{}", "{\"enabled\":true}", "{\"enabled\":false,\"sampleRate\":0}",
                "{\"enabled\":true,\"sampleRate\":101}", "{\"enabled\":true,\"sampleRate\":4.5}")) {
            mvc.perform(put("/api/shadow/projects/2").header("Authorization", admin)
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isBadRequest());
        }
        assertThat(number("COUNT(*) FROM review_shadow_project")).isZero();
        db.update("UPDATE sys_user SET role='USER' WHERE id=1");
        configure(admin, 2, true, 30).andExpect(status().isForbidden());
        read(admin, "projects").andExpect(status().isForbidden());
    }

    @Test
    void permissionsApplyToIndividualRowsAggregatesAndPreviouslyIssuedTokens() throws Exception {
        configure(admin, 2, true, 50).andExpect(status().isOk());
        configure(admin, 4, true, 80).andExpect(status().isOk());
        task(10, 2, "SUCCESS");
        task(11, 4, "SUCCESS");
        read(owner, "access").andExpect(status().isOk()).andExpect(jsonPath("$.data.projects.length()").value(1))
            .andExpect(jsonPath("$.data.projects[0].projectId").value(2));
        read(owner, "comparisons").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        read(owner, "stats").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        read(owner, "comparisons/10").andExpect(status().isOk());
        read(owner, "comparisons/10?view=reports").andExpect(status().isOk());
        read(owner, "comparisons/11?view=reports").andExpect(status().isForbidden());
        read(owner, "comparisons/888?view=reports").andExpect(status().isForbidden());
        read(member, "comparisons/10?view=reports").andExpect(status().isForbidden());
        read(owner, "comparisons/10?view=unknown").andExpect(status().isBadRequest());
        read(admin, "comparisons").andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(2));
        for (String path : Arrays.asList("stats?projectId=4", "comparisons?projectId=4", "comparisons/11", "comparisons/888")) {
            read(owner, path).andExpect(status().isForbidden());
        }
        for (String path : Arrays.asList("stats", "comparisons", "comparisons/10")) {
            read(member, path).andExpect(status().isForbidden());
        }
        db.update("UPDATE project_profile SET owner_user_id=3 WHERE id=2");
        read(owner, "comparisons/10").andExpect(status().isForbidden());
        read(member, "comparisons/10").andExpect(status().isOk());
        db.update("UPDATE sys_user SET status='DISABLE' WHERE id IN (1,3)");
        read(member, "comparisons/10").andExpect(status().isForbidden());
        read(admin, "stats").andExpect(status().isForbidden());
    }

    @Test
    void disablingCancelsOutstandingWorkAndReactivationStartsANewOwnerScope() throws Exception {
        db.update("INSERT INTO code_review_result(id,task_id,provider_name,model_name,risk_level,created_at)"
            + " VALUES(9,7,'provider','model','LOW',NOW())");
        configure(admin, 2, true, 70).andExpect(status().isOk());
        assertThat(number("start_result_id FROM review_shadow_project")).isEqualTo(9);
        task(20, 2, "SUCCESS");
        task(21, 2, "PENDING");
        task(22, 2, "RUNNING");
        db.update("UPDATE review_shadow_task SET execution_token='old',lease_until=NOW(),next_retry_at=NOW() WHERE id<>20");
        db.update("UPDATE review_shadow_project SET scan_result_id=30,rescan_result_id=15,rescan_at=NOW()");
        configure(admin, 2, true, 5).andExpect(status().isOk());
        assertThat(number("scan_result_id FROM review_shadow_project")).isEqualTo(30);
        assertThat(number("rescan_floor_id FROM review_shadow_project")).isEqualTo(30);
        assertThat(number("sample_rate FROM review_shadow_project")).isEqualTo(5);
        db.update("UPDATE review_shadow_project SET scan_result_id=32");
        configure(admin, 2, true, 5).andExpect(status().isOk());
        assertThat(number("rescan_floor_id FROM review_shadow_project")).isEqualTo(30);
        configure(admin, 2, true, 80).andExpect(status().isOk());
        assertThat(number("rescan_floor_id FROM review_shadow_project")).isEqualTo(32);
        configure(admin, 2, false, 5).andExpect(status().isOk());
        assertThat(number("COUNT(*) FROM review_shadow_task WHERE status='CANCELED' AND execution_token IS NULL"
            + " AND lease_until IS NULL AND next_retry_at IS NULL AND finished_at IS NOT NULL")).isEqualTo(2);
        read(owner, "access").andExpect(jsonPath("$.data.visible").value(false));
        read(owner, "comparisons/20").andExpect(status().isForbidden());
        read(admin, "comparisons/20").andExpect(status().isOk());
        db.update("INSERT INTO code_review_result(id,task_id,provider_name,model_name,risk_level,created_at)"
            + " VALUES(37,8,'provider','model','LOW',NOW())");
        configure(admin, 2, true, 100).andExpect(status().isOk());
        assertThat(number("COUNT(*) FROM review_shadow_project WHERE round_no=2 AND start_result_id=37"
            + " AND scan_result_id=0 AND rescan_result_id=0 AND rescan_floor_id=0 AND rescan_at IS NULL")).isEqualTo(1);
        task(23, 2, "SUCCESS");
        task(38, 2, "SUCCESS");
        read(owner, "comparisons/20").andExpect(status().isForbidden());
        read(owner, "comparisons/23").andExpect(status().isForbidden());
        read(owner, "comparisons/38").andExpect(status().isOk());
        read(owner, "stats").andExpect(jsonPath("$.data.total").value(1));
        read(admin, "stats").andExpect(jsonPath("$.data.total").value(5));
        assertThat(number("COUNT(*) FROM code_review_result")).isEqualTo(2);
    }

    @Test
    void disabledOrDeletedProjectsCannotGrantAccessDespiteAValidToken() throws Exception {
        configure(admin, 2, true, 100).andExpect(status().isOk());
        task(28, 2, "SUCCESS");
        db.update("UPDATE project_profile SET active=0 WHERE id=2");
        read(owner, "access").andExpect(jsonPath("$.data.visible").value(false));
        read(owner, "comparisons/28").andExpect(status().isForbidden());
        read(owner, "stats").andExpect(status().isForbidden());
        read(admin, "projects").andExpect(jsonPath("$.data[0].active").value(false));
        read(admin, "comparisons/28").andExpect(status().isOk());
        configure(admin, 2, true, 90).andExpect(status().isBadRequest());
        configure(admin, 2, false, 100).andExpect(status().isOk());
        db.update("DELETE FROM project_profile WHERE id=2");
        read(admin, "comparisons/28").andExpect(status().isForbidden());
        read(admin, "stats").andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    void concurrentEnablesCannotStartDuplicateRounds() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Integer> enable = () -> configure(admin, 2, true, 40).andReturn().getResponse().getStatus();
        try {
            for (int round = 1; round <= 2; round++) {
                for (Future<Integer> result : pool.invokeAll(Arrays.asList(enable, enable), 10, TimeUnit.SECONDS)) {
                    assertThat(result.get()).isEqualTo(200);
                }
                assertThat(number("COUNT(*) FROM review_shadow_project")).isEqualTo(1);
                assertThat(number("round_no FROM review_shadow_project")).isEqualTo(round);
                configure(admin, 2, false, 40).andExpect(status().isOk());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void listFiltersEscapeWildcardsRespectDayBoundariesAndPageAfterAuthorization() throws Exception {
        configure(admin, 2, true, 30).andExpect(status().isOk());
        configure(admin, 4, true, 90).andExpect(status().isOk());
        task(30, 2, "SUCCESS");
        task(31, 2, "PENDING");
        task(32, 2, "SUCCESS");
        task(33, 4, "SUCCESS");
        db.update("UPDATE review_shadow_task SET created_at='2026-05-11 00:00:00',submit_branch='bugfix_78' WHERE id=32");
        read(owner, "comparisons?startDate=2026-05-10&endDate=2026-05-10&pageSize=1&pageNo=2")
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(2))
            .andExpect(jsonPath("$.data.records.length()").value(1)).andExpect(jsonPath("$.data.records[0].id").value(30));
        read(owner, "comparisons?keyword=_").andExpect(jsonPath("$.data.total").value(1))
            .andExpect(jsonPath("$.data.records[0].id").value(32));
        read(owner, "comparisons?status=SUCCESS&keyword=title").andExpect(jsonPath("$.data.total").value(2))
            .andExpect(jsonPath("$.data.records[0].id").value(32));
        read(owner, "comparisons?pageSize=51").andExpect(status().isBadRequest());
        read(owner, "comparisons?pageNo=-1").andExpect(status().isBadRequest());
        read(owner, "comparisons?status=UNKNOWN").andExpect(status().isBadRequest());
        read(owner, "stats?startDate=2026-05-11&endDate=2026-05-01").andExpect(status().isBadRequest());
        read(owner, "stats?endDate=2026-05-09").andExpect(jsonPath("$.data.total").value(0))
            .andExpect(jsonPath("$.data.projects").isEmpty()).andExpect(jsonPath("$.data.original.avgScore").isEmpty());
    }

    @Test
    void countsAllStatusesButUsesOnlyPairedMeasurementsForEachMetric() throws Exception {
        configure(admin, 2, true, 30).andExpect(status().isOk());
        configure(admin, 4, true, 90).andExpect(status().isOk());
        int id = 40;
        for (String status : Arrays.asList("SUCCESS", "SUCCESS", "PENDING", "RUNNING", "FAILED", "SKIPPED", "CANCELED")) {
            task(id++, 2, status);
        }
        task(47, 4, "SUCCESS");
        db.update("UPDATE review_shadow_task SET common_count=1,pending_count=3");
        db.update("UPDATE review_shadow_task SET original_score=20,shadow_score=NULL,original_input_tokens=500,"
            + "output_tokens=NULL,original_latency_ms=NULL,latency_ms=900 WHERE id=41");
        read(owner, "stats").andExpect(status().isOk()).andExpect(jsonPath("$.data.projects.length()").value(1))
            .andExpect(jsonPath("$.data.total").value(7)).andExpect(jsonPath("$.data.success").value(2))
            .andExpect(jsonPath("$.data.pending").value(1)).andExpect(jsonPath("$.data.running").value(1))
            .andExpect(jsonPath("$.data.failed").value(1)).andExpect(jsonPath("$.data.skipped").value(1))
            .andExpect(jsonPath("$.data.canceled").value(1)).andExpect(jsonPath("$.data.original.issueCount").value(4))
            .andExpect(jsonPath("$.data.shadow.issueCount").value(8))
            .andExpect(jsonPath("$.data.commonCount").value(2))
            .andExpect(jsonPath("$.data.pendingCount").value(6))
            .andExpect(jsonPath("$.data.originalOnlyCount").value(2))
            .andExpect(jsonPath("$.data.shadowOnlyCount").value(6))
            .andExpect(jsonPath("$.data.original.avgScore").value(70.0))
            .andExpect(jsonPath("$.data.shadow.avgScore").value(85.0))
            .andExpect(jsonPath("$.data.original.totalTokens").value(10))
            .andExpect(jsonPath("$.data.shadow.totalTokens").value(20))
            .andExpect(jsonPath("$.data.original.avgTokens").value(10.0))
            .andExpect(jsonPath("$.data.shadow.avgTokens").value(20.0))
            .andExpect(jsonPath("$.data.original.avgLatencyMs").value(120.0))
            .andExpect(jsonPath("$.data.shadow.avgLatencyMs").value(450.0));
        read(admin, "stats").andExpect(jsonPath("$.data.projects.length()").value(2))
            .andExpect(jsonPath("$.data.total").value(8))
            .andExpect(jsonPath("$.data.projects[0].projectId").value(2))
            .andExpect(jsonPath("$.data.projects[0].original.issueCount").value(4))
            .andExpect(jsonPath("$.data.projects[0].pendingCount").value(6))
            .andExpect(jsonPath("$.data.projects[1].commonCount").value(1))
            .andExpect(jsonPath("$.data.projects[1].shadow.issueCount").value(4));
        read(admin, "stats?projectId=4").andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    void matchesOneToOneSeparatesUnconfirmedFindingsAndOnlyReturnsVerifiedExcerpts() throws Exception {
        configure(admin, 2, true, 100).andExpect(status().isOk());
        task(51, 2, "SUCCESS");
        String issue = "{\"filePath\":\"Test.java\",\"line\":9,\"category\":\"logic\",\"message\":\"same issue\","
            + "\"existingCode\":\"private-test-marker\",\"verifiedCurrentCode\":\"verified\","
            + "\"suggestedCode\":\"fix\",\"codeStartLine\":8,\"codeEndLine\":10}";
        String shared = issue.replace("same issue", "same  issue");
        String other = issue.replace("same issue", "different");
        String pending = issue.replace("{", "{\"evidenceType\":\"NEEDS_CONFIRMATION\",");
        String invalid = issue.replace("\"line\":9", "\"line\":0");
        String original = "{\"comments\":[" + issue + "," + invalid + "],\"rawResponse\":\"private-test-marker\"}";
        String shadow = "{\"summary\":\"V2\",\"comments\":[" + String.join(",", shared, shared, other, invalid, pending) + "]}";
        ObjectReader reader = mapper.readerFor(ReviewSummary.class).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        int common = ShadowComparison.commonCount(reader.readValue(original), reader.readValue(shadow));
        assertThat(common).isEqualTo(1);
        db.update("UPDATE review_shadow_task SET original_result_json=?,shadow_result_json=?,common_count=?,pending_count=1,"
            + "execution_token='private-test-marker',error_message='private-test-marker' WHERE id=51", original, shadow, common);
        read(owner, "comparisons").andExpect(status().isOk())
            .andExpect(content().string(not(containsString("private-test-marker"))))
            .andExpect(content().string(not(containsString("verified"))))
            .andExpect(jsonPath("$.data.records[0].originalTokens").value(10))
            .andExpect(jsonPath("$.data.records[0].shadowTokens").value(20))
            .andExpect(jsonPath("$.data.records[0].pendingCount").value(1))
            .andExpect(jsonPath("$.data.records[0].commonCount").value(1))
            .andExpect(jsonPath("$.data.records[0].originalOnlyCount").value(1))
            .andExpect(jsonPath("$.data.records[0].shadowOnlyCount").value(3));
        read(owner, "comparisons/51").andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(content().string(not(containsString("private-test-marker"))))
            .andExpect(jsonPath("$.data.shadow.summary").value("V2"))
            .andExpect(jsonPath("$.data.issues.length()").value(5))
            .andExpect(jsonPath("$.data.issues[0].kind").value("COMMON"))
            .andExpect(jsonPath("$.data.issues[0].original.existingCode").value("verified"))
            .andExpect(jsonPath("$.data.issues[0].shadow.codeStartLine").value(8))
            .andExpect(jsonPath("$.data.issues[1].kind").value("SHADOW_ONLY"))
            .andExpect(jsonPath("$.data.issues[4].kind").value("ORIGINAL_ONLY"))
            .andExpect(jsonPath("$.data.pendingIssues.length()").value(1))
            .andExpect(jsonPath("$.data.pendingIssues[0].evidenceType").value("NEEDS_CONFIRMATION"));
    }

    @Test
    void reportsPreserveSnapshotOrderAndReturnOnlyVerifiedCodeWithoutMatching() throws Exception {
        configure(admin, 2, true, 100).andExpect(status().isOk());
        task(52, 2, "SUCCESS");
        String issue = "{\"filePath\":\"Test.java\",\"line\":9,\"category\":\"logic\",\"severity\":\"HIGH\","
            + "\"message\":\"shared\",\"suggestion\":\"guard\",\"evidenceType\":\"DIFF_ONLY\",\"confidence\":\"HIGH\","
            + "\"existingCode\":\"private-test-marker\",\"verifiedCurrentCode\":\"verified\","
            + "\"suggestedCode\":\"fix\",\"codeStartLine\":8,\"codeEndLine\":10}";
        String originalOnly = "{\"message\":\"V1 first\",\"evidenceType\":\"NEEDS_CONFIRMATION\"}";
        String shadowOnly = "{\"message\":\"V2 last\",\"existingCode\":\"private-test-marker\","
            + "\"codeStartLine\":1,\"codeEndLine\":2}";
        String pending = "{\"message\":\"private-test-marker\",\"evidenceType\":\"needs_confirmation\"}";
        String original = "{\"summary\":\"V1\",\"briefSummary\":\"待确认订单\",\"riskLevel\":\"HIGH\","
            + "\"finalScore\":70,\"suggestedScore\":80,\"deductionScore\":10,\"scoreReason\":\"reason1\","
            + "\"advice\":\"advice1\",\"rawResponse\":\"private-test-marker\",\"comments\":[" + originalOnly + "," + issue + "]}";
        String brief = "明确问题 3 项，待确认 1 项。待确认项不计入风险等级和硬性规则扣分。";
        String shadow = "{\"summary\":\"" + brief + "\\n\\n待确认订单不能提交。\",\"briefSummary\":\"" + brief + "\","
            + "\"riskLevel\":\"MEDIUM\",\"finalScore\":85,\"suggestedScore\":89,\"deductionScore\":4,"
            + "\"scoreReason\":\"reason2\",\"advice\":\"advice2\",\"comments\":["
            + String.join(",", issue, pending, issue, shadowOnly) + "]}";
        db.update("UPDATE review_shadow_task SET original_result_json=?,shadow_result_json=?,common_count=1,pending_count=1,"
            + "execution_token='private-test-marker',error_message='private-test-marker' WHERE id=52", original, shadow);
        read(owner, "comparisons/52?view=reports").andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(content().string(not(containsString("private-test-marker"))))
            .andExpect(jsonPath("$.data.issues").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.pendingIssues").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.commonCount").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.pendingCount").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.errorMessage").isEmpty())
            .andExpect(jsonPath("$.data.original.status").value("SUCCESS"))
            .andExpect(jsonPath("$.data.original.summary").value("V1"))
            .andExpect(jsonPath("$.data.original.briefSummary").value("待确认订单"))
            .andExpect(jsonPath("$.data.original.riskLevel").value("HIGH"))
            .andExpect(jsonPath("$.data.original.finalScore").value(70))
            .andExpect(jsonPath("$.data.original.suggestedScore").value(80))
            .andExpect(jsonPath("$.data.original.deductionScore").value(10))
            .andExpect(jsonPath("$.data.original.scoreReason").value("reason1"))
            .andExpect(jsonPath("$.data.original.advice").value("advice1"))
            .andExpect(jsonPath("$.data.original.comments.length()").value(2))
            .andExpect(jsonPath("$.data.original.comments[0].message").value("V1 first"))
            .andExpect(jsonPath("$.data.original.comments[0].evidenceType").value("NEEDS_CONFIRMATION"))
            .andExpect(jsonPath("$.data.original.comments[1].lineNo").value(9))
            .andExpect(jsonPath("$.data.original.comments[1].currentCode").value("verified"))
            .andExpect(jsonPath("$.data.shadow.status").value("SUCCESS"))
            .andExpect(jsonPath("$.data.shadow.summary").value("待确认订单不能提交。"))
            .andExpect(jsonPath("$.data.shadow.briefSummary").isEmpty())
            .andExpect(jsonPath("$.data.shadow.riskLevel").value("MEDIUM"))
            .andExpect(jsonPath("$.data.shadow.finalScore").value(85))
            .andExpect(jsonPath("$.data.shadow.suggestedScore").value(89))
            .andExpect(jsonPath("$.data.shadow.deductionScore").value(4))
            .andExpect(jsonPath("$.data.shadow.scoreReason").value("reason2"))
            .andExpect(jsonPath("$.data.shadow.advice").value("advice2"))
            .andExpect(jsonPath("$.data.shadow.comments.length()").value(3))
            .andExpect(jsonPath("$.data.shadow.comments[0].message").value("shared"))
            .andExpect(jsonPath("$.data.shadow.comments[0].severity").value("HIGH"))
            .andExpect(jsonPath("$.data.shadow.comments[0].category").value("logic"))
            .andExpect(jsonPath("$.data.shadow.comments[0].suggestion").value("guard"))
            .andExpect(jsonPath("$.data.shadow.comments[0].filePath").value("Test.java"))
            .andExpect(jsonPath("$.data.shadow.comments[0].lineNo").value(9))
            .andExpect(jsonPath("$.data.shadow.comments[0].line").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.shadow.comments[0].currentCode").value("verified"))
            .andExpect(jsonPath("$.data.shadow.comments[0].existingCode").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.data.shadow.comments[0].suggestedCode").value("fix"))
            .andExpect(jsonPath("$.data.shadow.comments[0].codeStartLine").value(8))
            .andExpect(jsonPath("$.data.shadow.comments[0].codeEndLine").value(10))
            .andExpect(jsonPath("$.data.shadow.comments[0].evidenceType").value("DIFF_ONLY"))
            .andExpect(jsonPath("$.data.shadow.comments[0].confidence").value("HIGH"))
            .andExpect(jsonPath("$.data.shadow.comments[1].message").value("shared"))
            .andExpect(jsonPath("$.data.shadow.comments[2].message").value("V2 last"))
            .andExpect(jsonPath("$.data.shadow.comments[2].currentCode").isEmpty())
            .andExpect(jsonPath("$.data.shadow.comments[2].codeStartLine").isEmpty())
            .andExpect(jsonPath("$.data.shadow.comments[2].codeEndLine").isEmpty());
    }

    @Test
    void reportsHideOnlyGeneratedV2NoticesIncludingZeroPendingAndKeepBusinessText() throws Exception {
        configure(admin, 2, true, 100).andExpect(status().isOk());
        task(53, 2, "SUCCESS");
        String notice = "独立复核后确认 0 项，待确认 0 项。";
        String original = "{\"summary\":\"" + notice + "\",\"comments\":[]}";
        String shadow = "{\"summary\":\"" + notice + "\",\"briefSummary\":\"" + notice + "\",\"comments\":[]}";
        db.update("UPDATE review_shadow_task SET original_result_json=?,shadow_result_json=? WHERE id=53", original, shadow);
        read(owner, "comparisons/53?view=reports").andExpect(status().isOk())
            .andExpect(jsonPath("$.data.original.summary").value(notice))
            .andExpect(jsonPath("$.data.shadow.summary").isEmpty())
            .andExpect(jsonPath("$.data.shadow.briefSummary").isEmpty())
            .andExpect(jsonPath("$.data.shadow.comments").isArray())
            .andExpect(jsonPath("$.data.shadow.comments").isEmpty());
        String body = notice + "属于测试文案，待确认状态未校验。";
        db.update("UPDATE review_shadow_task SET shadow_result_json=? WHERE id=53", shadow.replace(notice, body));
        read(owner, "comparisons/53?view=reports").andExpect(status().isOk())
            .andExpect(jsonPath("$.data.shadow.summary").value(body))
            .andExpect(jsonPath("$.data.shadow.briefSummary").value(body));
        db.update("UPDATE review_shadow_task SET shadow_result_json=? WHERE id=53",
            shadow.replace(notice, body + "\\n\\n" + notice));
        read(owner, "comparisons/53?view=reports").andExpect(status().isOk())
            .andExpect(jsonPath("$.data.shadow.summary").value(body));
    }

    @Test
    void reportsNeverShowAnUnfinishedShadowAndKeepTheOtherReportWhenASnapshotIsUnavailable() throws Exception {
        configure(admin, 2, true, 100).andExpect(status().isOk());
        task(54, 2, "PENDING");
        String good = "{\"summary\":\"available\",\"comments\":[]}";
        String stale = "{\"summary\":\"private-test-marker\",\"comments\":[]}";
        for (String state : Arrays.asList("PENDING", "RUNNING", "FAILED", "SKIPPED", "CANCELED")) {
            db.update("UPDATE review_shadow_task SET status=?,original_result_json=?,shadow_result_json=?,"
                + "error_message='private-test-marker' WHERE id=54", state, good, stale);
            read(admin, "comparisons/54?view=reports").andExpect(status().isOk())
                .andExpect(content().string(not(containsString("private-test-marker"))))
                .andExpect(jsonPath("$.data.status").value(state))
                .andExpect(jsonPath("$.data.original.summary").value("available"))
                .andExpect(jsonPath("$.data.shadow").isEmpty());
        }
        for (String bad : Arrays.asList("{private-test-marker", "null", "{}", "{\"comments\":[null]}", stale + "{}")) {
            db.update("UPDATE review_shadow_task SET status='SUCCESS',original_result_json=?,shadow_result_json=?"
                + " WHERE id=54", good, bad);
            read(admin, "comparisons/54?view=reports").andExpect(status().isOk())
                .andExpect(content().string(not(containsString("private-test-marker"))))
                .andExpect(jsonPath("$.data.original.summary").value("available"))
                .andExpect(jsonPath("$.data.shadow").isEmpty())
                .andExpect(jsonPath("$.data.errorMessage").isNotEmpty());
        }
        db.update("UPDATE review_shadow_task SET original_result_json='{}',shadow_result_json=? WHERE id=54", good);
        read(admin, "comparisons/54?view=reports").andExpect(status().isOk())
            .andExpect(jsonPath("$.data.original").isEmpty())
            .andExpect(jsonPath("$.data.shadow.summary").value("available"))
            .andExpect(jsonPath("$.data.errorMessage").isNotEmpty());
    }

    @Test
    void failedAndMalformedSnapshotsDoNotExposeRawDataOrImplyZeroDifferences() throws Exception {
        configure(admin, 2, true, 100).andExpect(status().isOk());
        task(60, 2, "FAILED");
        task(61, 2, "SUCCESS");
        db.update("UPDATE review_shadow_task SET shadow_result_json='{private-test-marker',error_message='private-test-marker'");
        for (int id : new int[]{60, 61}) {
            read(admin, "comparisons/" + id).andExpect(status().isOk())
                .andExpect(content().string(not(containsString("private-test-marker"))))
                .andExpect(jsonPath("$.data.commonCount").isEmpty())
                .andExpect(jsonPath("$.data.errorMessage").isNotEmpty())
                .andExpect(jsonPath("$.data.issues").isEmpty());
        }
    }

    private int number(String sql) {
        return db.queryForObject("SELECT " + sql, Integer.class);
    }

    private String user(int id, String role) {
        db.update("INSERT INTO sys_user(id,username,password_hash,display_name,role,status,created_at,updated_at)"
            + " VALUES(?,?,'-',?,?,'ENABLE',NOW(),NOW())", id, "u" + id, "user" + id, role);
        UserEntity user = new UserEntity();
        user.setId((long) id);
        user.setRole(role);
        user.setUsername("u" + id);
        return "Bearer " + tokens.createToken(user);
    }

    private ResultActions configure(String actor, int id, boolean enabled, int rate) throws Exception {
        return mvc.perform(put("/api/shadow/projects/" + id).header("Authorization", actor)
            .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":" + enabled + ",\"sampleRate\":" + rate + "}"));
    }

    private ResultActions read(String actor, String path) throws Exception {
        return mvc.perform(get("/api/shadow/" + path).header("Authorization", actor));
    }

    private void task(int id, int projectId, String status) {
        db.update("INSERT INTO review_shadow_task(id,shadow_project_id,round_no,project_id,original_task_id,"
            + "original_result_id,event_id,task_type,target_id,target_title,status,original_result_json,shadow_result_json,"
            + "original_issue_count,shadow_issue_count,original_score,shadow_score,original_input_tokens,original_output_tokens,"
            + "input_tokens,output_tokens,original_latency_ms,latency_ms,created_at)"
            + " SELECT ?,id,round_no,project_id,5,?,99,'MR_REVIEW','7',?,?, '{}','{}',2,4,70,85,7,3,13,7,120,450,?"
            + " FROM review_shadow_project WHERE project_id=?", id, id, "title" + id, status,
            java.sql.Timestamp.valueOf("2026-05-10 23:59:59"), projectId);
    }
}
