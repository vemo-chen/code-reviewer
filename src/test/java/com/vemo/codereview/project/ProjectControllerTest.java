package com.vemo.codereview.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.times;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabWebhookClient;
import org.mockito.ArgumentCaptor;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.auth.service.AuthTokenService;
import com.vemo.codereview.dashboard.mapper.ProjectProfileMapper;
import com.vemo.codereview.platform.gitlab.model.GitLabProjectPayload;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import java.util.Collections;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import java.util.List;
import com.vemo.codereview.user.entity.UserEntity;
import com.vemo.codereview.user.mapper.UserMapper;
import java.util.Date;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = CodeReviewerApplication.class)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:project-controller-db;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "spring.datasource.username=sa",
    "spring.datasource.password="
})
@Sql(scripts = "/db/schema.sql")
class ProjectControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectProfileMapper projectProfileMapper;

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private AuthTokenService authTokenService;

    @MockBean
    private GitLabProjectResolver gitLabProjectResolver;

    @MockBean
    private GitLabWebhookClient webhooks;

    private static final String ORIGIN = "http://gitlab.example.com";
    private static final String URL = ORIGIN + "/group/mas-core";

    @Autowired
    private JdbcTemplate db;

    private String adminToken;
    private String memberToken;

    @BeforeEach
    void clearData() {
        db.update("DELETE FROM gitlab_repository");
        projectProfileMapper.delete(null);
        userMapper.delete(null);
        adminToken = "Bearer " + authTokenService.createToken(createUser(1L, "admin", "ADMIN"));
        userMapper.insert(createUser(2L, "owner", "USER"));
        userMapper.insert(createUser(3L, "member", "USER"));
        memberToken = "Bearer " + authTokenService.createToken(createUser(3L, "member", "USER"));
        when(gitLabProjectResolver.resolveProject(eq("http://gitlab.example.com/group/mas-core"), eq("project-token")))
            .thenReturn(buildProjectPayload(1001L, "http://gitlab.example.com/group/mas-core"));
        when(gitLabProjectResolver.resolveProject(eq("http://gitlab.example.com/group/mas-core-updated"), eq("project-token")))
            .thenReturn(buildProjectPayload(1002L, "http://gitlab.example.com/group/mas-core-updated"));
        when(gitLabProjectResolver.listBranches(eq("http://gitlab.example.com/group/mas-core"), eq("project-token")))
            .thenReturn(Collections.emptyList());
        when(gitLabProjectResolver.listBranches(eq("http://gitlab.example.com/group/mas-core-updated"), eq("project-token")))
            .thenReturn(Collections.emptyList());
    }

    @Test
    void shouldCreateGetUpdateListRefreshAndDeleteProject() throws Exception {
        String createPayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"gitlabNoteEnabled\":true,"
            + "\"wecomNotifyEnabled\":true,"
            + "\"wecomWebhookUrl\":\"https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=test\","
            + "\"promptContent\":\"Review this project using team rules\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(post("/api/projects")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(createPayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.projectName").value("MAS Core"))
            .andExpect(jsonPath("$.data.gitlabProjectId").value(1001))
            .andExpect(jsonPath("$.data.gitlabProjectUrl").value("http://gitlab.example.com/group/mas-core"))
            .andExpect(jsonPath("$.data.aiReviewEnabled").value(false))
            .andExpect(jsonPath("$.data.reviewContextEnabled").value(true))
            .andExpect(jsonPath("$.data.wecomNotifyEnabled").value(true));

        Long projectId = loadSingleProjectId();

        mockMvc.perform(get("/api/projects/" + projectId)
                .header("Authorization", adminToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.gitlabProjectUrl").value("http://gitlab.example.com/group/mas-core"))
            .andExpect(jsonPath("$.data.reviewContextEnabled").value(true))
            .andExpect(jsonPath("$.data.promptContent").value("Review this project using team rules"));

        String updatePayload = "{"
            + "\"projectName\":\"MAS Core Updated\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core-updated\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"reviewContextEnabled\":false,"
            + "\"gitlabNoteEnabled\":false,"
            + "\"wecomNotifyEnabled\":false,"
            + "\"promptContent\":\"Review DTO boundaries\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(put("/api/projects/" + projectId)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(updatePayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.projectName").value("MAS Core Updated"))
            .andExpect(jsonPath("$.data.gitlabProjectId").value(1002))
            .andExpect(jsonPath("$.data.aiReviewEnabled").value(false))
            .andExpect(jsonPath("$.data.reviewContextEnabled").value(false))
            .andExpect(jsonPath("$.data.gitlabNoteEnabled").value(false))
            .andExpect(jsonPath("$.data.wecomNotifyEnabled").value(false));

        mockMvc.perform(get("/api/projects")
                .header("Authorization", adminToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.records[0].projectName").value("MAS Core Updated"))
            .andExpect(jsonPath("$.data.records[0].gitlabProjectId").value(1002));

        mockMvc.perform(post("/api/projects/" + projectId + "/refresh")
                .header("Authorization", adminToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.gitlabProjectId").value(1002));

        mockMvc.perform(delete("/api/projects/" + projectId)
                .header("Authorization", adminToken))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data").value("deleted"));

        assertEquals(Long.valueOf(0L), projectProfileMapper.selectCount(null));
    }

    @Test
    void shouldClearProjectPromptWhenUpdatedWithEmptyValue() throws Exception {
        String createPayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"promptContent\":\"Review this project using team rules\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(post("/api/projects")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(createPayload))
            .andExpect(status().isOk());

        Long projectId = loadSingleProjectId();
        String updatePayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"promptContent\":\"\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(put("/api/projects/" + projectId)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(updatePayload))
            .andExpect(status().isOk());

        assertNull(projectProfileMapper.selectById(projectId).getPromptContent());
    }

    @Test
    void shouldClearSupportedFileExtensionsWhenUpdatedWithEmptyValue() throws Exception {
        String createPayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"supportedFileExtensions\":\".java,.xml\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(post("/api/projects")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(createPayload))
            .andExpect(status().isOk());

        Long projectId = loadSingleProjectId();
        String updatePayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"supportedFileExtensions\":\"\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(put("/api/projects/" + projectId)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(updatePayload))
            .andExpect(status().isOk());

        assertNull(projectProfileMapper.selectById(projectId).getSupportedFileExtensions());
    }

    @Test
    void shouldPersistExcludedReviewBranches() throws Exception {
        String createPayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,"
            + "\"excludedReviewBranches\":\"develop,test\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(post("/api/projects")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(createPayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.data.excludedReviewBranches").value("develop,test"));

        Long projectId = loadSingleProjectId();
        assertEquals("develop,test", projectProfileMapper.selectById(projectId).getExcludedReviewBranches());
    }

    @Test
    void shouldValidateCustomReviewBatchRequest() throws Exception {
        String createPayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2,3],"
            + "\"aiReviewEnabled\":false,"
            + "\"gitlabNoteEnabled\":true,"
            + "\"wecomNotifyEnabled\":false,"
            + "\"promptContent\":\"Review this project using team rules\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(post("/api/projects")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(createPayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true));

        Long projectId = loadSingleProjectId();

        String invalidBatchPayload = "{"
            + "\"reviewMode\":\"SKIP_REVIEWED\""
            + "}";

        mockMvc.perform(post("/api/projects/" + projectId + "/custom-review-batches")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(invalidBatchPayload))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.code").value("CUSTOM_REVIEW_TIME_RANGE_REQUIRED"));

        String validBatchPayload = "{"
            + "\"startTime\":\"2026-05-01 00:00:00\","
            + "\"endTime\":\"2026-05-09 23:59:59\","
            + "\"reviewMode\":\"SKIP_REVIEWED\""
            + "}";

        mockMvc.perform(post("/api/projects/" + projectId + "/custom-review-batches")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(validBatchPayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.data.totalCommitCount").value(0))
            .andExpect(jsonPath("$.data.createdTaskCount").value(0))
            .andExpect(jsonPath("$.data.failedCount").value(0));
    }

    @Test
    void shouldRejectCustomReviewBatchForNonOwnerProjectMember() throws Exception {
        String createPayload = "{"
            + "\"projectName\":\"MAS Core\","
            + "\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"gitlabWebhookToken\":\"project-token\","
            + "\"ownerUserId\":2,"
            + "\"memberUserIds\":[2,3],"
            + "\"aiReviewEnabled\":false,"
            + "\"gitlabNoteEnabled\":true,"
            + "\"wecomNotifyEnabled\":false,"
            + "\"promptContent\":\"Review this project using team rules\","
            + "\"active\":true"
            + "}";

        mockMvc.perform(post("/api/projects")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", adminToken)
                .content(createPayload))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true));

        Long projectId = loadSingleProjectId();

        String validBatchPayload = "{"
            + "\"startTime\":\"2026-05-01 00:00:00\","
            + "\"endTime\":\"2026-05-09 23:59:59\","
            + "\"reviewMode\":\"SKIP_REVIEWED\""
            + "}";

        mockMvc.perform(post("/api/projects/" + projectId + "/custom-review-batches")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", memberToken)
                .content(validBatchPayload))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("$.success").value(false))
            .andExpect(jsonPath("$.code").value("AUTH_FORBIDDEN"));
    }

    private String project(String name, String include, String exclude) {
        return "{\"projectName\":\"" + name + "\",\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\","
            + "\"reviewBranches\":\"" + include + "\",\"excludedReviewBranches\":\"" + exclude + "\","
            + "\"gitlabWebhookToken\":\"project-token\",\"ownerUserId\":2,\"memberUserIds\":[2],"
            + "\"aiReviewEnabled\":false,\"active\":false}";
    }

    private ResultActions create(String data, String auth) throws Exception {
        return mockMvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
            .header("Authorization", auth).content(data));
    }

    @Test
    void createsFromUrlAndAccessTokenWithoutManualHookConfiguration() throws Exception {
        create(project("甲", "main", ""), adminToken).andExpect(status().isOk());
        create(project("乙", "release", ""), memberToken).andExpect(status().isOk());
        assertEquals(2L, projectProfileMapper.selectCount(null));
        assertEquals(1, db.queryForObject("SELECT COUNT(webhook_hash) FROM gitlab_repository", Integer.class));
        String secret = configuredSecret();
        assertTrue(secret.matches("[a-zA-Z0-9_-]{43}"));
        assertEquals(2, repositories.authenticate(1001L, URL, secret).size());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "project-token"));
        verifyNoMoreInteractions(webhooks);
    }

    private String configuredSecret() {
        ArgumentCaptor<String> secret = ArgumentCaptor.forClass(String.class);
        verify(webhooks).configure(eq(ORIGIN), eq(1001L), eq("project-token"), secret.capture());
        return secret.getValue();
    }

    @Test
    void legacyHookSurvivesTokenChangesSharingAndOriginalOwnerLeaving() throws Exception {
        create(project("甲", "main", ""), adminToken).andExpect(status().isOk());
        String old = configuredSecret();
        db.update("UPDATE gitlab_repository SET legacy_webhook_hash=webhook_hash, webhook_hash=NULL");
        Long id = loadSingleProjectId();
        when(gitLabProjectResolver.resolveProject(URL, "updated")).thenReturn(buildProjectPayload(1001L, URL));
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(project("甲", "main", "").replace("project-token", "updated")))
            .andExpect(status().isOk());
        mockMvc.perform(post("/api/projects/" + id + "/refresh").header("Authorization", adminToken))
            .andExpect(status().isOk());
        assertEquals(1, repositories.authenticate(1001L, URL, old).size());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "updated"));
        create(project("乙", "main", ""), memberToken).andExpect(jsonPath("$.code").value("PROJECT_BRANCH_CONFLICT"));
        verifyNoMoreInteractions(webhooks);

        when(gitLabProjectResolver.resolveProject(URL, "second")).thenReturn(buildProjectPayload(1001L, URL));
        create(project("乙", "release", "").replace("project-token", "second"), memberToken).andExpect(status().isOk());
        assertEquals(2, repositories.authenticate(1001L, URL, old).size());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "second"));
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, null, old));
        assertEquals("second", db.queryForObject("SELECT gitlab_webhook_token FROM project_profile "
            + "WHERE review_branches='release'", String.class));
        create(project("丙", "dev", ""), memberToken).andExpect(status().isOk());
        assertEquals(3, repositories.authenticate(1001L, URL, old).size());
        mockMvc.perform(delete("/api/projects/" + id).header("Authorization", adminToken)).andExpect(status().isOk());
        assertEquals(2, repositories.authenticate(1001L, URL, old).size());
        assertNull(db.queryForObject("SELECT webhook_hash FROM gitlab_repository", String.class));
        verifyNoMoreInteractions(webhooks);
    }

    @Test
    void failedFirstHookSetupRollsBackNewProjectAndCanBeRetried() throws Exception {
        doThrow(new DomainException("GITLAB_WEBHOOK_FORBIDDEN", "forbidden")).doNothing()
            .when(webhooks).configure(anyString(), anyLong(), anyString(), anyString());
        create(project("甲", "main", ""), adminToken).andExpect(jsonPath("$.code").value("GITLAB_WEBHOOK_FORBIDDEN"));
        assertEquals(0L, projectProfileMapper.selectCount(null));
        assertNull(db.queryForObject("SELECT webhook_hash FROM gitlab_repository", String.class));
        create(project("甲", "main", ""), adminToken).andExpect(status().isOk());
        assertEquals(1L, projectProfileMapper.selectCount(null));
        verify(webhooks, times(2)).configure(eq(ORIGIN), eq(1001L), eq("project-token"), anyString());
    }

    @Test
    void missingLegacyRowUsesOnlyTheOriginalProjectsTokenBeforeSharing() throws Exception {
        create(project("甲", "main", ""), adminToken).andExpect(status().isOk());
        configuredSecret();
        db.update("DELETE FROM gitlab_repository");
        when(gitLabProjectResolver.resolveProject(URL, "developer")).thenReturn(buildProjectPayload(1001L, URL));
        create(project("乙", "release", "").replace("project-token", "developer"), memberToken)
            .andExpect(status().isOk());
        assertEquals(2, repositories.authenticate(1001L, URL, "project-token").size());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "developer"));
        assertEquals(1, db.queryForObject("SELECT COUNT(legacy_webhook_hash) FROM gitlab_repository", Integer.class));
        verifyNoMoreInteractions(webhooks);
    }

    @Test
    void cannotGuessAMissingSharedKeyFromAnyProjectOrFromTheApplicant() throws Exception {
        create(project("甲", "main", ""), adminToken).andExpect(status().isOk());
        configuredSecret();
        create(project("乙", "release", ""), memberToken).andExpect(status().isOk());
        db.update("UPDATE gitlab_repository SET webhook_hash=NULL,legacy_webhook_hash=NULL");
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "project-token"));
        create(project("丙", "dev", ""), memberToken).andExpect(jsonPath("$.code").value("GITLAB_WEBHOOK_KEY_MISSING"));
        assertEquals(2L, projectProfileMapper.selectCount(null));
        assertNull(db.queryForObject("SELECT legacy_webhook_hash FROM gitlab_repository", String.class));
        verifyNoMoreInteractions(webhooks);
    }

    @Test
    void uncertainFirstRegistrationDoesNotLeaveAnActiveKeyAndCanRetry() throws Exception {
        doThrow(new DomainException("GITLAB_WEBHOOK_UNCONFIRMED", "uncertain")).doNothing()
            .when(webhooks).configure(anyString(), anyLong(), anyString(), anyString());
        String first = project("甲", "main", "");
        create(first, memberToken).andExpect(jsonPath("$.code").value("GITLAB_WEBHOOK_UNCONFIRMED"));
        assertEquals(0L, projectProfileMapper.selectCount(null));
        assertNull(db.queryForObject("SELECT webhook_hash FROM gitlab_repository", String.class));
        String unconfirmed = configuredSecret();
        create(first, memberToken).andExpect(status().isOk());
        ArgumentCaptor<String> attempts = ArgumentCaptor.forClass(String.class);
        verify(webhooks, times(2)).configure(eq(ORIGIN), eq(1001L), eq("project-token"), attempts.capture());
        assertEquals(1, repositories.authenticate(1001L, URL, attempts.getValue()).size());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, unconfirmed));
    }

    @Test
    void sharingOneOf171LegacyProjectsPreservesEveryDigestWithoutHookAccess() throws Exception {
        // Two GitLab origins, including a numeric ID reused on the other host.
        List<Object[]> projects = new java.util.ArrayList<>();
        List<Object[]> keys = new java.util.ArrayList<>();
        for (int i = 0; i < 171; i++) {
            String origin = i == 0 ? ORIGIN : "https://other.example.com";
            long id = i == 0 ? 1001L : 1000L + i;
            String token = "old-" + i;
            projects.add(new Object[]{"old-" + i, origin + "/group/mas-core", id, token});
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            keys.add(new Object[]{origin, id, String.format("%064x", new java.math.BigInteger(1, digest))});
        }
        db.batchUpdate("INSERT INTO project_profile(project_key,project_name,source_platform,gitlab_project_url,"
            + "gitlab_project_id,gitlab_webhook_token,review_branches,created_at,updated_at) "
            + "VALUES(?,'legacy','gitlab',?,?,?,'main',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", projects);
        db.batchUpdate("INSERT INTO gitlab_repository(origin,gitlab_project_id,legacy_webhook_hash) VALUES(?,?,?)", keys);
        assertEquals(1, repositories.authenticate(1001L, URL, "old-0").size());
        String probe = "{\"gitlabProjectUrl\":\"" + URL + "\",\"gitlabWebhookToken\":\"project-token\"}";
        for (String endpoint : Arrays.asList("test", "branches")) {
            mockMvc.perform(post("/api/projects/gitlab/" + endpoint).header("Authorization", memberToken)
                .contentType(MediaType.APPLICATION_JSON).content(probe)).andExpect(status().isOk());
        }
        verifyNoMoreInteractions(webhooks);
        create(project("乙", "release", ""), memberToken).andExpect(status().isOk());
        assertEquals(2, repositories.authenticate(1001L, URL, "old-0").size());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "old-1"));
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "project-token"));
        assertEquals(1, repositories.authenticate(1001L, "https://other.example.com/group/mas-core", "old-1").size());
        assertEquals(171, db.queryForObject("SELECT COUNT(*) FROM gitlab_repository "
            + "WHERE webhook_hash IS NULL AND legacy_webhook_hash IS NOT NULL", Integer.class));
        assertEquals(keys.stream().map(key -> key[2]).collect(java.util.stream.Collectors.toList()),
            db.queryForList("SELECT legacy_webhook_hash FROM gitlab_repository ORDER BY origin,gitlab_project_id", String.class));
        verifyNoMoreInteractions(webhooks);
    }

    @Test
    void omittedAiReviewFlagStillRequiresModelBeforeReservingBranch() throws Exception {
        String disabled = project("甲", "main", "");
        create(disabled.replace("\"aiReviewEnabled\":false,", ""), adminToken)
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("PROJECT_LLM_MODEL_REQUIRED"));
        assertEquals(0L, projectProfileMapper.selectCount(null));
        create(disabled, adminToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.aiReviewEnabled").value(false));
    }

    @Test
    void updateClearsOnlyExplicitlyEmptyProjectFields() throws Exception {
        String first = project("甲", "main", "dev").replace("\"active\":false",
            "\"promptContent\":\"rules\",\"supportedFileExtensions\":\".java\",\"active\":false");
        create(first, adminToken).andExpect(status().isOk());
        Long id = loadSingleProjectId();
        String edit = project("乙", "", "dev").replace("\"excludedReviewBranches\":\"dev\",", "")
            .replace("\"active\":false", "\"promptContent\":\"\",\"active\":false");
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(edit)).andExpect(status().isOk());
        com.vemo.codereview.dashboard.entity.ProjectProfileEntity saved = projectProfileMapper.selectById(id);
        assertNull(saved.getReviewBranches());
        assertNull(saved.getPromptContent());
        assertEquals("dev", saved.getExcludedReviewBranches());
        assertEquals(".java", saved.getSupportedFileExtensions());
    }

    @Test
    void shouldReserveInactiveBranchesAndKeepSecretsWriteOnly() throws Exception {
        String first = project("订单系统-国内版", "", "");
        create(first, adminToken).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.gitlabWebhookToken").doesNotExist())
            .andExpect(jsonPath("$.data.repositoryWebhookSecret").doesNotExist())
            .andExpect(jsonPath("$.data.wecomWebhookUrl").doesNotExist());
        Long id = loadSingleProjectId();
        String second = project("乙", "release", "");
        create(second, memberToken).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("PROJECT_BRANCH_CONFLICT"))
            .andExpect(jsonPath("$.message").value("分支 release 已被项目「订单系统-国内版」（Owner：owner）占用，请联系项目负责人处理。"));
        String edit = project("甲", "", "release；beta").replace("project-token", "");
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", memberToken)
            .contentType(MediaType.APPLICATION_JSON).content(edit)).andExpect(status().isForbidden());
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(edit)).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.excludedReviewBranches").value("release,beta"));
        assertEquals("project-token", projectProfileMapper.selectById(id).getGitlabWebhookToken());
        // Old browser tabs cannot replace an established repository secret.
        String stale = second.replace("{", "{\"repositoryWebhookSecret\":\"attempted-override\",");
        create(stale, memberToken).andExpect(status().isOk());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, "attempted-override"));
        create(project("丙", "Release，release", ""), adminToken).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("「甲」")))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("「乙」")));
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(first)).andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.code").value("PROJECT_BRANCH_CONFLICT"));
        mockMvc.perform(post("/api/projects/" + id + "/refresh").header("Authorization", adminToken))
            .andExpect(status().isOk());
        mockMvc.perform(get("/api/projects/" + id).header("Authorization", memberToken))
            .andExpect(status().isForbidden());
    }

    @Test
    void shouldRejectSharedTokenWildcardsAndUnverifiedRepo() throws Exception {
        String first = project("甲", "main", "");
        create(first.replace("main", "feature/*"), adminToken)
            .andExpect(jsonPath("$.code").value("INVALID_BRANCH"));
        create(first, adminToken).andExpect(status().isOk());
        String secret = configuredSecret();
        when(gitLabProjectResolver.resolveProject(URL, secret)).thenReturn(buildProjectPayload(1001L, URL));
        create(project("乙", "release", "").replace("project-token", secret), adminToken)
            .andExpect(jsonPath("$.code").value("WEBHOOK_SECRET_REUSED"));
        create(first.replace("project-token", "invalid"), memberToken)
            .andExpect(jsonPath("$.code").value("GITLAB_ORIGIN_INVALID"));
        create(project("乙", "Main", ""), memberToken).andExpect(status().isOk());
        create(project("丙", "", ""), memberToken).andExpect(jsonPath("$.code").value("PROJECT_BRANCH_CONFLICT"));
    }

    @Test
    void shouldProtectStoredCredentialsAndRejectRebindingHistory() throws Exception {
        create(project("甲", "main", ""), adminToken).andExpect(status().isOk());
        Long id = loadSingleProjectId();
        String saved = "{\"projectId\":" + id + ",\"gitlabProjectUrl\":\"http://gitlab.example.com/group/mas-core\"}";
        mockMvc.perform(post("/api/projects/gitlab/branches").header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(saved)).andExpect(status().isOk());
        mockMvc.perform(post("/api/projects/gitlab/branches").header("Authorization", memberToken)
            .contentType(MediaType.APPLICATION_JSON).content(saved)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/projects/gitlab/test").header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(saved.replace("gitlab.example.com", "other.example.com")))
            .andExpect(jsonPath("$.code").value("GITLAB_TOKEN_REQUIRED"));
        db.update("INSERT INTO code_review_event (source_platform,event_type,project_id,object_id,object_type,"
            + "idempotent_key,status,created_at,updated_at) VALUES ('gitlab','push',?,'old','push',"
            + "'old-identity','PROCESSED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id);
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(project("甲", "", "")
                .replace("mas-core", "mas-core-updated")))
            .andExpect(jsonPath("$.code").value("PROJECT_REPOSITORY_CHANGED"));
        assertEquals(1001L, projectProfileMapper.selectById(id).getGitlabProjectId());
        db.update("UPDATE project_profile SET owner_user_id=NULL WHERE id=?", id);
        create(project("乙", "main", ""), memberToken)
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("联系管理员")));
    }

    @Test
    void lastDeleteRevokesSecretAndCleansReferences() throws Exception {
        create(project("A", "main", ""), adminToken).andExpect(status().isOk());
        Long id = loadSingleProjectId();
        db.update("INSERT INTO llm_model_project_rel (llm_model_id,project_id,created_at) VALUES (7,?,CURRENT_TIMESTAMP)", id);
        mockMvc.perform(delete("/api/projects/" + id).header("Authorization", adminToken)).andExpect(status().isOk());
        assertNull(db.queryForObject("SELECT webhook_hash FROM gitlab_repository", String.class));
        String old = configuredSecret();
        create(project("B", "main", ""), memberToken).andExpect(status().isOk());
        assertThrows(DomainException.class, () -> repositories.authenticate(1001L, URL, old));
        verify(webhooks, times(2)).configure(eq(ORIGIN), eq(1001L), eq("project-token"), anyString());
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM sys_user_project_rel WHERE project_id=?", Integer.class,id));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM llm_model_project_rel WHERE project_id=?", Integer.class,id));
    }

    @Test
    void moveLastProjectRequiresFreshSecretAndKeepsOtherRepositoriesIntact() throws Exception {
        create(project("A", "main", ""), adminToken).andExpect(status().isOk());
        Long id = loadSingleProjectId();
        String owner = "Bearer " + authTokenService.createToken(createUser(2L, "owner", "USER"));
        String target = project("A", "main", "").replace("mas-core", "mas-core-updated");
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", owner)
            .contentType(MediaType.APPLICATION_JSON).content(target))
            .andExpect(status().isOk());
        assertNull(db.queryForObject("SELECT webhook_hash FROM gitlab_repository WHERE gitlab_project_id=1001", String.class));
        create(project("B", "main", ""), adminToken).andExpect(status().isOk());
        create(project("B", "release", "").replace("mas-core", "mas-core-updated"), adminToken)
            .andExpect(status().isOk());
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", owner)
            .contentType(MediaType.APPLICATION_JSON).content(target)).andExpect(status().isOk());
        verify(webhooks).configure(eq(ORIGIN), eq(1002L), eq("project-token"), anyString());
        mockMvc.perform(delete("/api/projects/" + id).header("Authorization", adminToken)).andExpect(status().isOk());
        create(project("C", "main", "").replace("mas-core", "mas-core-updated"), adminToken)
            .andExpect(status().isOk());
    }

    @Test
    void protectModelMaintainerAndHandleLegacyMissingIdentity() throws Exception {
        create(project("A", "main", ""), adminToken).andExpect(status().isOk());
        Long id = loadSingleProjectId();
        db.update("UPDATE project_profile SET gitlab_project_id=NULL WHERE id=?", id);
        mockMvc.perform(post("/api/projects/" + id + "/refresh").header("Authorization", adminToken))
            .andExpect(jsonPath("$.code").value("PROJECT_GITLAB_ID_REQUIRED"));
        mockMvc.perform(put("/api/projects/" + id).header("Authorization", adminToken)
            .contentType(MediaType.APPLICATION_JSON).content(project("A", "main", "")))
            .andExpect(status().isOk());
        db.update("INSERT INTO llm_model_config(config_name,provider_code,provider_name,provider_type,"
            + "base_url,model_name,maintainer_project_id,created_at,updated_at) "
            + "VALUES('test','test','test','test','https://mock.test','test',?,NOW(),NOW())", id);
        mockMvc.perform(delete("/api/projects/" + id).header("Authorization", adminToken))
            .andExpect(jsonPath("$.code").value("PROJECT_MAINTAINS_MODEL"));
        assertEquals(id, loadSingleProjectId());
    }

    @Test
    void remoteReadsMustRunOutsideTransactionAndFailClosedAfterEdit() throws Exception {
        create(project("A", "main", ""), adminToken).andExpect(status().isOk());
        Long id = loadSingleProjectId();
        String url = "http://gitlab.example.com/group/mas-core";
        when(gitLabProjectResolver.resolveProject(url, "project-token")).thenAnswer(call -> {
            org.junit.jupiter.api.Assertions.assertFalse(
                org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            db.update("UPDATE project_profile SET review_branches='release' WHERE id=?", id);
            return buildProjectPayload(1001L, url);
        });
        mockMvc.perform(post("/api/projects/" + id + "/refresh").header("Authorization", adminToken))
            .andExpect(jsonPath("$.code").value("PROJECT_CHANGED"));
        assertEquals("release", projectProfileMapper.selectById(id).getReviewBranches());
    }

    @Autowired
    private com.vemo.codereview.project.service.GitLabRepositoryService repositories;

    @Test
    void concurrentOppositeMovesPreserveCaseSensitiveOwners() throws Exception {
        String first = project("A", "main", "");
        String second = project("B", "Main", "").replace("mas-core", "mas-core-updated");
        create(project("X", "other", ""), adminToken).andExpect(status().isOk());
        create(project("Y", "other", "").replace("mas-core", "mas-core-updated"), adminToken)
            .andExpect(status().isOk());
        create(first, adminToken).andExpect(status().isOk());
        create(second, adminToken).andExpect(status().isOk());
        Long a = db.queryForObject("SELECT id FROM project_profile WHERE project_name='A'", Long.class);
        Long b = db.queryForObject("SELECT id FROM project_profile WHERE project_name='B'", Long.class);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier both = new CyclicBarrier(2);
        try {
            Future<?> moveA = pool.submit(() -> {
                both.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(put("/api/projects/" + a).header("Authorization", adminToken)
                    .contentType(MediaType.APPLICATION_JSON).content(first.replace("mas-core", "mas-core-updated")))
                    .andExpect(status().isOk());
            });
            Future<?> moveB = pool.submit(() -> {
                both.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(put("/api/projects/" + b).header("Authorization", adminToken)
                    .contentType(MediaType.APPLICATION_JSON).content(second.replace("mas-core-updated", "mas-core")))
                    .andExpect(status().isOk());
            });
            moveA.get(10, TimeUnit.SECONDS);
            moveB.get(10, TimeUnit.SECONDS);
            assertEquals(1002L, projectProfileMapper.selectById(a).getGitlabProjectId());
            assertEquals(1001L, projectProfileMapper.selectById(b).getGitlabProjectId());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void queuedRegistrationsSurviveFirstBusinessRollback() throws Exception {
        String origin = "http://gitlab.example.com";
        repositories.prepare(origin, 1001L);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(4);
        List<Future<Integer>> responses = new java.util.ArrayList<>();
        try {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> repositories.write(() -> {
                db.queryForObject("SELECT origin FROM gitlab_repository WHERE gitlab_project_id=1001 FOR UPDATE", String.class);
                for (int i = 0; i < 4; i++) {
                    responses.add(pool.submit(() -> {
                        repositories.prepare(origin, 1001L);
                        ready.countDown();
                        return create(project("A", "main", ""), adminToken).andReturn().getResponse().getStatus();
                    }));
                }
                try {
                    org.junit.jupiter.api.Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
                throw new IllegalStateException("synthetic rollback");
            }));
            List<Integer> results = new java.util.ArrayList<>();
            for (Future<Integer> response : responses) results.add(response.get(10, TimeUnit.SECONDS));
            Collections.sort(results);
            assertEquals(Arrays.asList(200, 400, 400, 400), results);
            assertEquals(1L, projectProfileMapper.selectCount(null));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shouldSerializeConcurrentFirstRegistration() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CyclicBarrier start = new CyclicBarrier(4);
        Callable<Integer> submit = () -> {
            start.await(5, TimeUnit.SECONDS);
            return create(project("甲", "main", ""), adminToken).andReturn().getResponse().getStatus();
        };
        try {
            Future<Integer> one = pool.submit(submit);
            Future<Integer> two = pool.submit(submit);
            Future<Integer> three = pool.submit(submit);
            Future<Integer> four = pool.submit(submit);
            List<Integer> results = Arrays.asList(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS),
                three.get(10, TimeUnit.SECONDS), four.get(10, TimeUnit.SECONDS));
            Collections.sort(results);
            assertEquals(Arrays.asList(200, 400, 400, 400), results);
            assertEquals(1L, projectProfileMapper.selectCount(null));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM gitlab_repository", Integer.class));
            configuredSecret();
            verifyNoMoreInteractions(webhooks);
        } finally {
            pool.shutdownNow();
        }
    }

    private Long loadSingleProjectId() {
        List<com.vemo.codereview.dashboard.entity.ProjectProfileEntity> projects = projectProfileMapper.selectList(null);
        assertEquals(1, projects.size());
        return projects.get(0).getId();
    }

    private UserEntity createUser(Long id, String username, String role) {
        Date now = new Date();
        UserEntity user = new UserEntity();
        user.setId(id);
        user.setUsername(username);
        user.setPasswordHash("hash");
        user.setDisplayName(username);
        user.setRole(role);
        user.setStatus("ENABLE");
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        return user;
    }

    private GitLabProjectPayload buildProjectPayload(Long id, String webUrl) {
        GitLabProjectPayload payload = new GitLabProjectPayload();
        payload.setId(id);
        payload.setName("mas-core");
        payload.setPathWithNamespace("group/mas-core");
        payload.setWebUrl(webUrl);
        return payload;
    }
}
