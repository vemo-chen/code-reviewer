package com.vemo.codereview.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.CodeReviewerApplication;
import com.vemo.codereview.auth.service.AuthTokenService;
import com.vemo.codereview.user.entity.UserEntity;
import com.vemo.codereview.user.mapper.UserMapper;
import java.util.Date;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(classes = CodeReviewerApplication.class)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.url=jdbc:h2:mem:managed-hook;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "code-reviewer.gitlab.webhook-url=https://review.example.org/api/webhooks/gitlab"
})
@Sql(scripts = "/db/schema.sql")
class ManagedGitLabWebhookTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService auth;
    @Autowired private UserMapper users;
    @Autowired private JdbcTemplate db;
    @Autowired private ObjectMapper mapper;

    private String login(String username) {
        UserEntity user = new UserEntity();
        user.setUsername(username);
        user.setDisplayName("Hook owner");
        user.setPasswordHash("test");
        user.setRole("USER");
        user.setStatus("ENABLE");
        user.setCreatedAt(new Date());
        user.setUpdatedAt(new Date());
        users.insert(user);
        return "Bearer " + auth.createToken(user);
    }

    @Test
    void developerAddsToLegacyRepositoryWithoutReadingOrChangingGitLabHooks() throws Exception {
        String session = login("developer");
        try (MockWebServer gitlab = new MockWebServer()) {
            gitlab.start();
            String origin = gitlab.url("/").toString().replaceFirst("/$", "");
            String url = origin + "/team/legacy";
            String repo = "{\"id\":88,\"web_url\":\"" + url + "\",\"path_with_namespace\":\"team/legacy\",\"name\":\"legacy\"}";
            db.update("INSERT INTO project_profile(project_key,project_name,source_platform,gitlab_project_url,"
                + "gitlab_project_id,gitlab_webhook_token,review_branches,created_at,updated_at) "
                + "VALUES('legacy-88','legacy','gitlab',?,88,'changed-api','main',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", url);
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest("original-hook".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            db.update("INSERT INTO gitlab_repository(origin,gitlab_project_id,legacy_webhook_hash) VALUES(?,88,?)",
                origin, String.format("%064x", new java.math.BigInteger(1, hash)));
            gitlab.enqueue(new MockResponse().setBody(repo));
            gitlab.enqueue(new MockResponse().setResponseCode(403));
            mvc.perform(post("/api/projects").header("Authorization", session)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"projectName\":\"secondary\",\"gitlabProjectUrl\":\"" + url
                    + "\",\"gitlabWebhookToken\":\"developer-api\",\"reviewBranches\":\"stable\",\"aiReviewEnabled\":false}"))
                .andExpect(status().isOk());
            assertEquals(1, gitlab.getRequestCount());
            RecordedRequest request = gitlab.takeRequest();
            assertEquals("GET", request.getMethod());
            assertEquals("/api/v4/projects/team%2Flegacy", request.getPath());
            assertEquals("developer-api", request.getHeader("PRIVATE-TOKEN"));
            String push = "{\"object_kind\":\"push\",\"project\":" + repo
                + ",\"ref\":\"refs/heads/stable\",\"before\":\"abc\",\"after\":\"def\"}";
            mvc.perform(post("/api/webhooks/gitlab").header("X-Gitlab-Token", "original-hook")
                .contentType(MediaType.APPLICATION_JSON).content(push)).andExpect(status().isOk());
            assertEquals("secondary", db.queryForObject("SELECT p.project_name FROM code_review_event e "
                + "JOIN project_profile p ON p.id=e.project_id WHERE p.gitlab_project_id=88", String.class));
        }
    }

    @Test
    void oneGeneratedHookRoutesByBranchAndRejectsApiTokens() throws Exception {
        String session = login("hook-owner");
        try (MockWebServer gitlab = new MockWebServer()) {
            gitlab.start();
            String url = gitlab.url("/team/app").toString();
            String repo = "{\"id\":42,\"web_url\":\"" + url + "\",\"path_with_namespace\":\"team/app\",\"name\":\"app\"}";
            gitlab.enqueue(new MockResponse().setBody(repo));
            gitlab.enqueue(new MockResponse().setBody("[]"));
            gitlab.enqueue(new MockResponse().setResponseCode(201).setBody("{\"id\":71,\"project_id\":42,"
                + "\"url\":\"https://review.example.org/api/webhooks/gitlab\",\"push_events\":true,\"merge_requests_events\":true}"));
            gitlab.enqueue(new MockResponse().setBody(repo));
            for (String branch : new String[]{"main", "release"}) {
                mvc.perform(post("/api/projects").header("Authorization", session)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"projectName\":\"" + branch + "\",\"gitlabProjectUrl\":\"" + url
                        + "\",\"gitlabWebhookToken\":\"api-" + branch + "\",\"reviewBranches\":\"" + branch
                        + "\",\"aiReviewEnabled\":false}")).andExpect(status().isOk());
            }
            assertEquals(4, gitlab.getRequestCount());
            assertEquals("api-main", gitlab.takeRequest().getHeader("PRIVATE-TOKEN"));
            assertEquals("GET", gitlab.takeRequest().getMethod());
            RecordedRequest hook = gitlab.takeRequest();
            assertEquals("POST", hook.getMethod());
            String secret = mapper.readTree(hook.getBody().readUtf8()).get("token").asText();
            assertNotEquals("api-main", secret);
            assertEquals("api-release", gitlab.takeRequest().getHeader("PRIVATE-TOKEN"));
            String push = "{\"object_kind\":\"push\",\"project\":" + repo
                + ",\"ref\":\"refs/heads/release\",\"before\":\"abc\",\"after\":\"def\"}";
            for (String token : new String[]{"api-main", "api-release", secret, secret}) {
                mvc.perform(post("/api/webhooks/gitlab").header("X-Gitlab-Token", token)
                    .contentType(MediaType.APPLICATION_JSON).content(push))
                    .andExpect(token.equals(secret) ? status().isOk() : status().isBadRequest());
            }
            assertEquals("release", db.queryForObject("SELECT p.project_name FROM code_review_event e "
                + "JOIN project_profile p ON p.id=e.project_id WHERE e.submit_branch='release'", String.class));
        }
    }
}
