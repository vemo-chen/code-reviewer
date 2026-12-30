package com.vemo.codereview.review.engine.v1.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class V1GitLabReviewTargetServiceTest {

    private final MockWebServer server = new MockWebServer();
    private String project;
    private V1GitLabReviewTargetService v1;
    private GitLabReviewTargetService v2;

    @BeforeEach
    void setUp() throws IOException {
        server.start();
        project = server.url("/group/repo").toString();
        GitLabApiClient client = new GitLabApiClient(new GitLabProperties(), new ObjectMapper(),
            new OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build());
        GitLabProjectResolver resolver = new GitLabProjectResolver(client);
        v1 = new V1GitLabReviewTargetService(client, resolver);
        v2 = new GitLabReviewTargetService(client, resolver);
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void v1KeepsGitLabDefaultCommitPageWhileV2FollowsPagination() throws Exception {
        String first = "[{\"new_path\":\"A.java\",\"diff\":\"+A\"}]";
        server.enqueue(new MockResponse().setHeader("X-Next-Page", "2").setBody(first));
        server.enqueue(new MockResponse().setHeader("X-Next-Page", "2").setBody(first));
        server.enqueue(new MockResponse().setBody("[{\"new_path\":\"B.java\",\"diff\":\"+B\"}]"));
        GitLabChangesPayload changes = v1.getCommitChanges(project, 1L, "abc", "test", "token");
        assertEquals(1, changes.getChanges().size());
        assertNull(changes.getSha());
        assertEquals("/api/v4/projects/1/repository/commits/abc/diff", server.takeRequest().getPath());
        assertEquals(2, v2.getCommitChanges(project, 1L, "abc", "test", "token").getChanges().size());
    }

    @Test
    void v1AllowsTheOriginalMergeRequestPageWhileV2ReportsOverflow() {
        String body = "{\"overflow\":true,\"changes_count\":\"1000+\",\"changes\":[{\"new_path\":\"A.java\"}]}";
        server.enqueue(new MockResponse().setBody(body));
        server.enqueue(new MockResponse().setBody(body));
        assertEquals(1, v1.getMergeRequestChanges(project, 1L, "7", "token").getChanges().size());
        DomainException failure = assertThrows(DomainException.class,
            () -> v2.getMergeRequestChanges(project, 1L, "7", "token"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", failure.getCode());
    }

    @Test
    void missingFileListHasOriginalEmptyDefaultOnlyInV1() {
        server.enqueue(new MockResponse().setBody("{}"));
        server.enqueue(new MockResponse().setBody("{}"));
        assertEquals(0, v1.getMergeRequestChanges(project, 1L, "7", "token").getChanges().size());
        DomainException error = assertThrows(DomainException.class,
            () -> v2.getMergeRequestChanges(project, 1L, "7", "token"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    @Test
    void v1UsesSharedTransportWithoutForwardingCredentialsOnRedirect() {
        server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")));
        server.enqueue(new MockResponse().setBody("[]"));
        DomainException error = assertThrows(DomainException.class,
            () -> v1.getCommitChanges(project, 1L, "abc", "test", "token"));
        assertEquals("GITLAB_API_ERROR", error.getCode());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void v1RejectsSuppressedCompareDiffBeforeFiltering() {
        server.enqueue(new MockResponse().setBody("{\"diffs\":[{\"new_path\":\"test.txt\",\"collapsed\":true}]}"));
        DomainException failure = assertThrows(DomainException.class,
            () -> v1.getPushChanges(project, 1L, "a", "b", "main", null, "token"));
        assertEquals("GITLAB_COMPARE_INCOMPLETE", failure.getCode());
    }

    @Test
    void v1CombinesRootFragmentsInWebhookOrder() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"id\":\"a\",\"parent_ids\":[]}"));
        server.enqueue(new MockResponse().setBody("[{\"new_path\":\"A.java\",\"diff\":\"+A\"}]"));
        server.enqueue(new MockResponse().setBody("[{\"new_path\":\"A.java\",\"diff\":\"+B\"}]"));
        GitLabWebhookPayload push = new ObjectMapper().readValue(
            "{\"commits\":[{\"id\":\"a\"},{\"id\":\"b\"}]}", GitLabWebhookPayload.class);
        GitLabChangesPayload changes = v1.getPushChanges(project, 1L, "0000", "b", "main", push, "token");
        assertEquals("# commit a\n+A\n# commit b\n+B\n", changes.getChanges().get(0).getDiff());
        assertNull(changes.getDiffRefs());
    }

    @Test
    void v1UsesExtraReachableCommitWhenTheWebhookTailIsTruncated() throws Exception {
        server.enqueue(new MockResponse().setBody("[{\"id\":\"b\"},{\"id\":\"a\",\"parent_ids\":[\"other\"]},{\"id\":\"parent\"}]"));
        server.enqueue(new MockResponse().setBody("{\"diffs\":[{\"new_path\":\"A.java\",\"diff\":\"+A\"}]}"));
        GitLabWebhookPayload push = new GitLabWebhookPayload();
        GitLabWebhookPayload.Commit tail = new GitLabWebhookPayload.Commit();
        tail.setId("b");
        push.setCommits(Arrays.asList(tail));
        push.setTotalCommitsCount(2);
        v1.getPushChanges(project, 1L, "0000", "b", "main", push, "token");
        server.takeRequest();
        assertEquals("/api/v4/projects/1/repository/compare?from=parent&to=b&straight=true",
            server.takeRequest().getPath());
    }
}
