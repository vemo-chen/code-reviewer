package com.vemo.codereview.platform.gitlab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitLabReviewTargetServiceTest {
    private final MockWebServer server = new MockWebServer();
    private final AppProperties properties = new AppProperties();
    private GitLabReviewTargetService service;
    private String url;

    @BeforeEach
    void setUp() throws IOException {
        server.start();
        GitLabApiClient client = new GitLabApiClient(new GitLabProperties(), new ObjectMapper());
        service = new GitLabReviewTargetService(client, new GitLabProjectResolver(client), properties);
        url = server.url("/group/repo").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void looksUpOnlyTheFirstParentOnDemand() throws Exception {
        server.enqueue(new MockResponse().setBody("[{\"new_path\":\"src/A.java\",\"diff\":\"+a\"}]"));
        server.enqueue(new MockResponse().setBody("{\"id\":\"head\",\"parent_ids\":[\"parent\",\"other\"]}"));
        GitLabChangesPayload result = service.getCommitChanges(url, 1L, "head", "title", "t");
        assertEquals("head", result.getSha());
        assertEquals(1, server.getRequestCount());
        assertEquals("parent", service.findFirstParentSha(url, 1L, "head", "t"));
        server.takeRequest();
        assertEquals("/api/v4/projects/1/repository/commits/head", server.takeRequest().getPath());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{\"id\":\"head\"}", "{\"id\":\"head\",\"parent_ids\":[]}",
        "{\"id\":\"other\",\"parent_ids\":[\"wrong\"]}", "{\"id\":\"head\",\"parent_ids\":[\"0000\"]}"})
    void declinesUnverifiedOrMissingParentMetadata(String body) {
        server.enqueue(new MockResponse().setBody(body));
        assertNull(service.findFirstParentSha(url, 1L, "head", "t"));
    }

    @Test
    void parentLookupFailureDoesNotInvalidateTheCommitDiff() {
        server.enqueue(new MockResponse().setResponseCode(503));
        assertNull(service.findFirstParentSha(url, 1L, "head", "t"));
    }

    @Test
    void rejectsPushWithoutEndpointsOrWithAnUnrelatedWebhookTail() {
        assertThrows(DomainException.class, () -> service.getPushChanges(url, 1L, null, "head", "dev", push(), "t"));
        assertThrows(DomainException.class, () -> service.getPushChanges(url, 1L, "base", "0000", "dev", push(), "t"));
        assertThrows(DomainException.class, () -> service.getPushChanges(url, 1L, "0000", "other", "dev", push(), "t"));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void refusesToInterpretMissingAncestryAsARootCommit() {
        server.enqueue(new MockResponse().setBody("{\"id\":\"first\"}"));
        DomainException error = assertThrows(DomainException.class, this::reviewNewBranch);
        assertEquals("PUSH_BASE_UNRESOLVED", error.getCode());
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void retainsTheResolvedBaseForNewBranches() {
        server.enqueue(new MockResponse().setBody("{\"id\":\"first\",\"parent_ids\":[\"parent\"]}"));
        server.enqueue(new MockResponse().setBody("{\"diffs\":[{\"new_path\":\"file\",\"diff\":\"+a\"}]}"));
        GitLabChangesPayload result = reviewNewBranch();
        assertEquals("parent", result.getDiffRefs().getBaseSha());
        assertEquals("head", result.getDiffRefs().getHeadSha());
        assertEquals("head", result.getSha());
    }

    @Test
    void usesFirstParentWhenTheWebhookContainsOnlyTheTailOfANewBranch() {
        GitLabWebhookPayload push = push();
        push.setTotalCommitsCount(3);
        server.enqueue(new MockResponse().setBody("[{\"id\":\"head\"},{\"id\":\"first\"},"
            + "{\"id\":\"earlier\",\"parent_ids\":[\"base\"]},{\"id\":\"other-branch\"}]"));
        server.enqueue(new MockResponse().setBody("{\"diffs\":[{\"new_path\":\"file\",\"diff\":\"+a\"}]}"));
        GitLabChangesPayload result = service.getPushChanges(url, 1L, "0000", "head", "dev", push, "t");
        assertEquals("base", result.getDiffRefs().getBaseSha());
    }

    @Test
    void boundsFileReadsInBytesIncludingWhenContentLengthIsUnknown() {
        properties.getReviewContext().setMaxFileBytes(6);
        server.enqueue(new MockResponse().setChunkedBody("中文", 2));
        server.enqueue(new MockResponse().setChunkedBody("中文!", 2));
        assertEquals("中文", service.getRepositoryFileRaw(url, 1L, "A", "head", "t"));
        DomainException error = assertThrows(DomainException.class, () ->
            service.getRepositoryFileRaw(url, 1L, "B", "head", "t"));
        assertEquals("GITLAB_FILE_TOO_LARGE", error.getCode());
    }

    @Test
    void rejectsIncompleteSnapshotWithoutSendingUnplannedRequests() {
        properties.getReviewContext().setMaxFiles(0);
        enqueueRootComparison();
        assertEquals("GITLAB_DIFF_INCOMPLETE", assertThrows(DomainException.class, this::reviewNewBranch).getCode());
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void preservesUnavailableRootAndHeadPatchesThroughRenameAndReconstruction() {
        server.enqueue(new MockResponse().setBody("{\"id\":\"first\",\"parent_ids\":[]}"));
        server.enqueue(new MockResponse().setBody(
            "[{\"new_path\":\"old.java\",\"new_file\":true,\"collapsed\":true,\"diff\":\"\"}]"));
        server.enqueue(new MockResponse().setBody("{\"diffs\":["
            + "{\"new_path\":\"large.py\",\"too_large\":true,\"diff\":\"\"},"
            + "{\"old_path\":\"old.java\",\"new_path\":\"renamed.java\",\"renamed_file\":true,\"diff\":\"\"},"
            + "{\"new_path\":\"unavailable.js\",\"diff\":null}]}"));
        GitLabChangesPayload result = reviewNewBranch();
        assertEquals(3, server.getRequestCount());
        assertEquals(3, result.getChanges().size());
        ChangeReviewFilter filter = new ChangeReviewFilter();
        assertTrue(filter.filterReviewableChanges(result.getChanges(), "cpp").isEmpty());
        for (String extension : Arrays.asList("java", "py", "js")) {
            DomainException error = assertThrows(DomainException.class, () ->
                filter.filterReviewableChanges(result.getChanges(), extension));
            assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
        }
    }

    @Test
    void producesOnlyFinalRootPushAdditionsAndReadsEditedFilesOnceAtHead() throws Exception {
        enqueueRootComparison();
        server.enqueue(new MockResponse().setBody("first line\nlast line"));

        GitLabChangesPayload result = reviewNewBranch();
        assertNull(result.getDiffRefs().getBaseSha());
        assertEquals("head", result.getDiffRefs().getHeadSha());
        Map<String, GitLabChangesPayload.Change> files = result.getChanges().stream()
            .collect(Collectors.toMap(GitLabChangesPayload.Change::getNewPath, change -> change));
        assertEquals(3, files.size());
        assertEquals("@@ -0,0 +1,2 @@\n+first line\n+last line\n\\ No newline at end of file\n",
            files.get("edited.java").getDiff());
        assertEquals("@@ -0,0 +1 @@\n+before\n", files.get("moved.java").getDiff());
        assertEquals("@@ -0,0 +1 @@\n+new\n", files.get("new.java").getDiff());
        assertTrue(files.values().stream().allMatch(change ->
            Boolean.TRUE.equals(change.getNewFile()) && change.getNewPath().equals(change.getOldPath())));
        assertEquals(4, server.getRequestCount());
        server.takeRequest();
        server.takeRequest();
        assertEquals("/api/v4/projects/1/repository/compare?from=first&to=head&straight=true",
            server.takeRequest().getPath());
        assertEquals("/api/v4/projects/1/repository/files/edited.java/raw?ref=head", server.takeRequest().getPath());
    }

    @ParameterizedTest
    @ValueSource(strings = {"二三", "a\0b"})
    void rejectsOversizedAndBinarySnapshotsBeforeGeneratingDiffs(String body) {
        properties.getReviewContext().setMaxFileBytes(5);
        enqueueRootComparison();
        server.enqueue(new MockResponse().setChunkedBody(body, 2));
        DomainException error = assertThrows(DomainException.class, this::reviewNewBranch);
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    private void enqueueRootComparison() {
        server.enqueue(new MockResponse().setBody("{\"id\":\"first\",\"parent_ids\":[]}"));
        server.enqueue(new MockResponse().setBody("["
            + "{\"new_path\":\"edited.java\",\"new_file\":true,\"diff\":\"@@ -0,0 +1 @@\\n+old\\n\"},"
            + "{\"new_path\":\"old.java\",\"new_file\":true,\"diff\":\"@@ -0,0 +1 @@\\n+before\\n\"},"
            + "{\"new_path\":\"removed.java\",\"new_file\":true,\"diff\":\"@@ -0,0 +1 @@\\n+gone\\n\"}]"));
        server.enqueue(new MockResponse().setBody("{\"diffs\":["
            + "{\"new_path\":\"edited.java\",\"diff\":\"@@ -1 +1,2 @@\\n-old\\n+first line\\n+last line\\n\"},"
            + "{\"old_path\":\"old.java\",\"new_path\":\"moved.java\",\"renamed_file\":true,\"diff\":\"\"},"
            + "{\"old_path\":\"removed.java\",\"deleted_file\":true,\"diff\":\"@@ -1 +0,0 @@\\n-gone\\n\"},"
            + "{\"new_path\":\"new.java\",\"new_file\":true,\"diff\":\"@@ -0,0 +1 @@\\n+new\\n\"}]}"));
    }

    private GitLabChangesPayload reviewNewBranch() {
        return service.getPushChanges(url, 1L, "0000", "head", "dev", push(), "t");
    }

    private GitLabWebhookPayload push() {
        GitLabWebhookPayload push = new GitLabWebhookPayload();
        GitLabWebhookPayload.Commit first = new GitLabWebhookPayload.Commit();
        first.setId("first");
        GitLabWebhookPayload.Commit head = new GitLabWebhookPayload.Commit();
        head.setId("head");
        push.setCommits(Arrays.asList(first, head));
        push.setTotalCommitsCount(2);
        return push;
    }
}
