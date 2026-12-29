package com.vemo.codereview.platform.gitlab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabComparePayload;
import com.vemo.codereview.review.service.ChangeReviewFilter;
import java.io.IOException;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitLabCompareApiTest {

    private MockWebServer server;
    private GitLabApiClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
        GitLabProperties properties = new GitLabProperties();
        properties.setConnectTimeoutMs(3000);
        properties.setReadTimeoutMs(3000);
        client = new GitLabApiClient(properties, new ObjectMapper(), new OkHttpClient());
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void shouldCompareStraightRangeAndMapDiffs() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"compare_timeout\":false,\"compare_same_ref\":false,"
            + "\"diffs\":[{\"old_path\":\"src/A.java\",\"new_path\":\"src/A.java\","
            + "\"diff\":\"@@ -1 +1 @@\",\"collapsed\":false,\"too_large\":false}]}"));

        GitLabComparePayload result = client.compare(server.url("").toString(), 1001L,
            "base-a", "head-c", "token");

        RecordedRequest request = server.takeRequest();
        assertEquals("/api/v4/projects/1001/repository/compare?from=base-a&to=head-c&straight=true",
            request.getPath());
        assertEquals(1, result.getDiffs().size());
        assertEquals("src/A.java", result.getDiffs().get(0).getNewPath());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"compare_timeout\":true,\"diffs\":[]}", "{\"diffs\":null}", "{\"diffs\":[null]}",
        "{\"diffs\":[{}]}",
        "{\"diffs\":[],\"overflow\":true,\"compare_same_ref\":true}",
        "{\"compare_timeout\":false,\"compare_same_ref\":false,\"diffs\":[]}"
    })
    void shouldRejectIncompleteCompare(String body) {
        server.enqueue(new MockResponse().setBody(body));
        DomainException exception = assertThrows(DomainException.class,
            () -> client.compare(server.url("").toString(), 1001L, "base", "head", "token"));
        assertEquals("GITLAB_COMPARE_INCOMPLETE", exception.getCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"new_path\":\"A.java\"}",
        "{\"new_path\":\"A.java\",\"diff\":\"\",\"too_large\":true}",
        "{\"new_path\":\"A.java\",\"diff\":\"\",\"collapsed\":true}"})
    void keepsPerFileAvailabilityUntilProjectFiltering(String change) {
        server.enqueue(new MockResponse().setBody("{\"diffs\":[" + change + "]}"));
        GitLabComparePayload result = client.compare(server.url("").toString(), 1001L, "base", "head", "token");
        ChangeReviewFilter filter = new ChangeReviewFilter();
        assertEquals(0, filter.filterReviewableChanges(result.getDiffs(), "py").size());
        DomainException error = assertThrows(DomainException.class, () ->
            filter.filterReviewableChanges(result.getDiffs(), "java"));
        assertEquals("GITLAB_DIFF_INCOMPLETE", error.getCode());
    }

    @Test
    void allowsAnEmptyCompareWithTheSameRef() {
        server.enqueue(new MockResponse().setBody(
            "{\"compare_timeout\":false,\"compare_same_ref\":true,\"diffs\":[]}"));
        assertEquals(0, client.compare(server.url("").toString(), 1001L, "head", "head", "token").getDiffs().size());
    }
}
