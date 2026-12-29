package com.vemo.codereview.platform.gitlab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.model.GitLabBranchPayload;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitPayload;
import com.vemo.codereview.platform.gitlab.model.GitLabCommitNoteRequest;
import com.vemo.codereview.platform.gitlab.model.GitLabNoteRequest;
import com.vemo.codereview.platform.gitlab.model.GitLabProjectPayload;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitLabApiClientTest {

    private MockWebServer mockWebServer;
    private GitLabApiClient gitLabApiClient;

    @BeforeEach
    void setUp() throws IOException {
        mockWebServer = new MockWebServer();
        mockWebServer.start();

        GitLabProperties gitLabProperties = new GitLabProperties();
        gitLabProperties.setConnectTimeoutMs(3000);
        gitLabProperties.setReadTimeoutMs(3000);

        gitLabApiClient = new GitLabApiClient(gitLabProperties, new ObjectMapper(), new OkHttpClient());
    }

    @AfterEach
    void tearDown() throws IOException {
        mockWebServer.shutdown();
    }

    @Test
    void shouldFetchProjectByPath() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("{\"id\":1001,\"name\":\"mas-core\",\"path_with_namespace\":\"group/subgroup/mas-core\",\"web_url\":\"http://gitlab.example.com/group/subgroup/mas-core\"}"));

        GitLabProjectPayload payload = gitLabApiClient.getProjectByPath(
            mockWebServer.url("").toString(),
            "group/subgroup/mas-core",
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/group%2Fsubgroup%2Fmas-core", request.getPath());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(Long.valueOf(1001L), payload.getId());
        assertEquals("group/subgroup/mas-core", payload.getPathWithNamespace());
        assertEquals("http://gitlab.example.com/group/subgroup/mas-core", payload.getWebUrl());
    }

    @Test
    void shouldFetchProjectByPathFromExplicitBaseUrl() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("{\"id\":1002,\"name\":\"mas-core\",\"path_with_namespace\":\"group/subgroup/mas-core\",\"web_url\":\"http://gitlab.example.com/group/subgroup/mas-core\"}"));

        GitLabProjectPayload payload = gitLabApiClient.getProjectByPath(
            mockWebServer.url("").toString(),
            "group/subgroup/mas-core",
            "project-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/group%2Fsubgroup%2Fmas-core", request.getPath());
        assertEquals("project-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(Long.valueOf(1002L), payload.getId());
    }

    @Test
    void shouldListProjectBranches() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("[{\"name\":\"main\",\"default\":true,\"protected\":true},{\"name\":\"develop\",\"default\":false,\"protected\":false}]"));

        List<GitLabBranchPayload> branches = gitLabApiClient.listProjectBranches(
            mockWebServer.url("").toString(),
            "group/subgroup/mas-core",
            "project-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/group%2Fsubgroup%2Fmas-core/repository/branches?per_page=100&page=1", request.getPath());
        assertEquals("project-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(2, branches.size());
        assertEquals("main", branches.get(0).getName());
        assertEquals(Boolean.TRUE, branches.get(0).getDefaultBranch());
        assertEquals(Boolean.TRUE, branches.get(0).getProtectedBranch());
    }

    @Test
    void shouldListProjectBranchesAcrossPages() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setHeader("X-Next-Page", "2")
            .setBody("[{\"name\":\"main\",\"default\":true,\"protected\":true}]"));
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("[{\"name\":\"release/2026\",\"default\":false,\"protected\":true}]"));

        List<GitLabBranchPayload> branches = gitLabApiClient.listProjectBranches(
            mockWebServer.url("").toString(),
            "group/subgroup/mas-core",
            "project-token"
        );

        RecordedRequest firstRequest = mockWebServer.takeRequest();
        RecordedRequest secondRequest = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/group%2Fsubgroup%2Fmas-core/repository/branches?per_page=100&page=1",
            firstRequest.getPath());
        assertEquals("/api/v4/projects/group%2Fsubgroup%2Fmas-core/repository/branches?per_page=100&page=2",
            secondRequest.getPath());
        assertEquals("project-token", firstRequest.getHeader("PRIVATE-TOKEN"));
        assertEquals("project-token", secondRequest.getHeader("PRIVATE-TOKEN"));
        assertEquals(2, branches.size());
        assertEquals("main", branches.get(0).getName());
        assertEquals("release/2026", branches.get(1).getName());
    }

    @Test
    void shouldFetchMergeRequestChanges() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("{\"id\":501,\"iid\":7,\"title\":\"Add review pipeline\",\"target_branch\":\"main\","
                + "\"sha\":\"current\",\"diff_refs\":{\"head_sha\":\"diff-head\",\"base_sha\":\"base\",\"start_sha\":\"start\"},"
                + "\"changes\":[{\"old_path\":\"src/A.java\",\"new_path\":\"src/A.java\",\"diff\":\"@@ -1 +1 @@\",\"new_file\":false,\"deleted_file\":false,\"renamed_file\":false}]}"));

        GitLabChangesPayload response = gitLabApiClient.getMergeRequestChanges(
            mockWebServer.url("").toString(),
            1001L,
            "7",
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/1001/merge_requests/7/changes", request.getPath());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(Long.valueOf(501L), response.getId());
        assertEquals("main", response.getTargetBranch());
        assertEquals("current", response.getSha());
        assertEquals("diff-head", response.getDiffRefs().getHeadSha());
        assertEquals("base", response.getDiffRefs().getBaseSha());
        assertEquals("start", response.getDiffRefs().getStartSha());
        assertEquals(1, response.getChanges().size());
        assertEquals("src/A.java", response.getChanges().get(0).getNewPath());
        assertEquals(Boolean.FALSE, response.getChanges().get(0).getNewFile());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "null", "{}", "{\"changes\":null}", "{\"changes\":[null]}",
        "{\"overflow\":true,\"changes\":[]}",
        "{\"changes_count\":\"1000+\",\"changes\":[]}",
        "{\"changes_count\":\"2\",\"changes\":[{\"new_path\":\"A.java\",\"diff\":\"+a\"}]}",
        "{\"changes\":[{\"diff\":\"+a\"}]}"
    })
    void rejectsIncompleteMergeRequestDiff(String body) {
        mockWebServer.enqueue(new MockResponse().setBody(body));
        DomainException error = assertThrows(DomainException.class, () ->
            gitLabApiClient.getMergeRequestChanges(mockWebServer.url("").toString(), 1001L, "7", "token"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    @Test
    void filtersGeneratedFilesBeforeRequiringAnAvailablePatch() {
        mockWebServer.enqueue(new MockResponse().setBody("{\"changes_count\":\"3\",\"changes\":["
            + "{\"new_path\":\"A.java\",\"diff\":\"+a\"},"
            + "{\"new_path\":\"Generated.java\",\"generated_file\":true,\"too_large\":true},"
            + "{\"new_path\":\"dist/bundle.js\",\"collapsed\":true}]}"));
        List<GitLabChangesPayload.Change> changes = gitLabApiClient.getMergeRequestChanges(
            mockWebServer.url("").toString(), 1001L, "7", "token").getChanges();
        assertEquals(3, changes.size());
        assertEquals(1, new ChangeReviewFilter().filterReviewableChanges(changes, "").size());
    }

    @Test
    void distinguishesEmptyChangesAndMetadataOnlyChangesFromIncompleteDiffs() {
        mockWebServer.enqueue(new MockResponse().setBody("{\"changes_count\":\"0\",\"changes\":[]}"));
        mockWebServer.enqueue(new MockResponse().setBody("{\"changes_count\":\"2\",\"changes\":["
            + "{\"old_path\":\"A.java\",\"new_path\":\"B.java\",\"renamed_file\":true,\"diff\":\"\"},"
            + "{\"new_path\":\"script\",\"a_mode\":\"100644\",\"b_mode\":\"100755\",\"diff\":\"\"}]}"));
        String origin = mockWebServer.url("").toString();
        assertTrue(gitLabApiClient.getMergeRequestChanges(origin, 1001L, "7", "token").getChanges().isEmpty());
        List<GitLabChangesPayload.Change> changes = gitLabApiClient.getMergeRequestChanges(origin, 1001L, "8", "token").getChanges();
        assertEquals(2, changes.size());
        assertEquals("100644", changes.get(1).getAMode());
        assertEquals("100755", changes.get(1).getBMode());
    }

    @Test
    void shouldFetchCommitDiff() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("[{\"old_path\":\"src/A.java\",\"new_path\":\"src/A.java\",\"diff\":\"@@ -1 +1 @@\",\"new_file\":false,\"deleted_file\":false,\"renamed_file\":false}]"));

        List<GitLabChangesPayload.Change> changes = gitLabApiClient.getCommitDiff(
            mockWebServer.url("").toString(),
            1001L,
            "abcdef123456",
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/1001/repository/commits/abcdef123456/diff?per_page=100&page=1", request.getPath());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(1, changes.size());
        assertEquals("src/A.java", changes.get(0).getNewPath());
        assertEquals(Boolean.FALSE, changes.get(0).getDeletedFile());
    }

    @Test
    void followsCommitDiffPagesAtTheTrustedOrigin() throws Exception {
        mockWebServer.enqueue(new MockResponse().setHeader("X-Next-Page", "2")
            .setBody("[{\"new_path\":\"one.java\",\"diff\":\"+a\"}]"));
        mockWebServer.enqueue(new MockResponse().setHeader("Link", "<https://other.invalid/?page=3>; rel=\"next\"")
            .setBody("[{\"new_path\":\"two.java\",\"diff\":\"+b\"}]"));
        mockWebServer.enqueue(new MockResponse().setHeader("X-Next-Page", "")
            .setBody("[{\"new_path\":\"three.java\",\"diff\":\"+c\"}]"));

        List<GitLabChangesPayload.Change> result = gitLabApiClient.getCommitDiff(
            mockWebServer.url("").toString(), 1001L, "abc", "token");

        assertEquals(3, result.size());
        assertEquals("three.java", result.get(2).getNewPath());
        for (int page = 1; page <= 3; page++) {
            RecordedRequest request = mockWebServer.takeRequest();
            assertEquals("/api/v4/projects/1001/repository/commits/abc/diff?per_page=100&page=" + page, request.getPath());
            assertEquals("token", request.getHeader("PRIVATE-TOKEN"));
        }
    }

    @Test
    void probesAnotherPageWhenAFullPageHasNoPaginationHeaders() {
        StringBuilder body = new StringBuilder("[");
        for (int index = 0; index < 100; index++) {
            if (index != 0) body.append(',');
            body.append("{\"new_path\":\"file").append(index).append("\",\"diff\":\"+a\"}");
        }
        mockWebServer.enqueue(new MockResponse().setBody(body.append(']').toString()));
        mockWebServer.enqueue(new MockResponse().setBody("[]"));
        assertEquals(100, gitLabApiClient.getCommitDiff(mockWebServer.url("").toString(), 1L, "abc", "t").size());
        assertEquals(2, mockWebServer.getRequestCount());
    }

    @Test
    void rejectsRepeatedFilesWhenServerIgnoresPagination() {
        String body = "[{\"new_path\":\"one.java\",\"diff\":\"+a\"}]";
        mockWebServer.enqueue(new MockResponse().setHeader("X-Next-Page", "2").setBody(body));
        mockWebServer.enqueue(new MockResponse().setBody(body));
        DomainException error = assertThrows(DomainException.class, () ->
            gitLabApiClient.getCommitDiff(mockWebServer.url("").toString(), 1L, "abc", "t"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[null]", "[{}]", "[]"})
    void rejectsIncompleteCommitDiffEvenOnLaterPages(String body) {
        mockWebServer.enqueue(new MockResponse().setHeader("X-Next-Page", "2")
            .setBody("[{\"new_path\":\"one.java\",\"diff\":\"+a\"}]"));
        mockWebServer.enqueue(new MockResponse().setBody(body));
        DomainException error = assertThrows(DomainException.class, () ->
            gitLabApiClient.getCommitDiff(mockWebServer.url("").toString(), 1001L, "abc", "token"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"new_path\":\"A.java\",\"diff\":\"\",\"too_large\":true}",
        "{\"new_path\":\"A.java\",\"diff\":\"\",\"collapsed\":true}",
        "{\"new_path\":\"A.java\",\"new_file\":true,\"diff\":null}",
        "{\"new_path\":\"A.java\",\"new_file\":true,\"a_mode\":\"000000\",\"b_mode\":\"100644\",\"diff\":null}"})
    void validatesSuppressedFilesOnLaterPagesOnlyWhenInScope(String change) {
        mockWebServer.enqueue(new MockResponse().setHeader("X-Next-Page", "2")
            .setBody("[{\"new_path\":\"one.py\",\"diff\":\"+a\"}]"));
        mockWebServer.enqueue(new MockResponse().setBody("[" + change + "]"));
        List<GitLabChangesPayload.Change> changes = gitLabApiClient.getCommitDiff(
            mockWebServer.url("").toString(), 1001L, "abc", "token");
        ChangeReviewFilter filter = new ChangeReviewFilter();
        assertEquals(1, filter.filterReviewableChanges(changes, "py").size());
        DomainException error = assertThrows(DomainException.class, () -> filter.filterReviewableChanges(changes, "java"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "3", "not-a-number"})
    void rejectsLoopsAndSkippedCommitDiffPages(String nextPage) {
        mockWebServer.enqueue(new MockResponse().setHeader("X-Next-Page", nextPage)
            .setBody("[{\"new_path\":\"one.java\",\"diff\":\"+a\"}]"));
        DomainException error = assertThrows(DomainException.class, () ->
            gitLabApiClient.getCommitDiff(mockWebServer.url("").toString(), 1001L, "abc", "token"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
        assertEquals(1, mockWebServer.getRequestCount());
    }

    @Test
    void shouldFetchRepositoryFileRawContentWithEncodedPathAndRef() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "text/plain")
            .setBody("public class App {}"));

        String content = gitLabApiClient.getRepositoryFileRaw(
            mockWebServer.url("").toString(),
            1001L,
            "src/main/java/com/example/App.java",
            "feature/context review",
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/1001/repository/files/src%2Fmain%2Fjava%2Fcom%2Fexample%2FApp.java/raw?ref=feature%2Fcontext+review",
            request.getPath());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals("public class App {}", content);
    }

    @Test
    void shouldListRepositoryCommitsWithBranchAndTimeRange() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("[{\"id\":\"abcdef123456\",\"title\":\"Fix auth bug\",\"message\":\"Fix auth bug\\n\\nmore\",\"author_name\":\"alice\",\"committed_date\":\"2026-05-09T10:00:00+08:00\",\"web_url\":\"http://gitlab.example.com/group/repo/-/commit/abcdef123456\"}]"));

        List<GitLabCommitPayload> commits = gitLabApiClient.listRepositoryCommits(
            mockWebServer.url("").toString(),
            1001L,
            "feature/custom review",
            "2026-05-01T00:00:00+08:00",
            "2026-05-09T23:59:59+08:00",
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/1001/repository/commits?ref_name=feature%2Fcustom+review&since=2026-05-01T00%3A00%3A00%2B08%3A00&until=2026-05-09T23%3A59%3A59%2B08%3A00&per_page=100",
            request.getPath());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(1, commits.size());
        assertEquals("abcdef123456", commits.get(0).getId());
        assertEquals("Fix auth bug", commits.get(0).getTitle());
        assertEquals("alice", commits.get(0).getAuthorName());
    }

    @Test
    void shouldCreateMergeRequestNote() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("{\"id\":1}"));

        gitLabApiClient.createMergeRequestNote(
            mockWebServer.url("").toString(),
            1001L,
            "7",
            new GitLabNoteRequest("review summary"),
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/1001/merge_requests/7/notes", request.getPath());
        assertEquals("POST", request.getMethod());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertTrue(request.getBody().readUtf8().contains("review summary"));
    }

    @Test
    void shouldCreateCommitNote() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("{\"id\":1}"));

        gitLabApiClient.createCommitNote(
            mockWebServer.url("").toString(),
            1001L,
            "abcdef123456",
            new GitLabCommitNoteRequest("push review summary"),
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/1001/repository/commits/abcdef123456/comments", request.getPath());
        assertEquals("POST", request.getMethod());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertTrue(request.getBody().readUtf8().contains("push review summary"));
    }
}
