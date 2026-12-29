package com.vemo.codereview.platform.gitlab;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitLabRepositoryTreeTest {
    private static final String SHA = "1234567890abcdef1234567890abcdef12345678";
    private final MockWebServer server = new MockWebServer();
    private final MockWebServer other = new MockWebServer();
    private GitLabReviewTargetService service;
    private String url;

    @BeforeEach
    void setUp() throws IOException {
        server.start();
        other.start();
        GitLabProperties properties = new GitLabProperties();
        properties.setTrustedOrigins(Collections.singletonList(server.url("/").toString()));
        GitLabApiClient client = new GitLabApiClient(properties, new ObjectMapper(), new OkHttpClient());
        service = new GitLabReviewTargetService(client, new GitLabProjectResolver(client));
        url = server.url("/group/project").toString();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
        other.shutdown();
    }

    @Test
    void onlyListsBlobsUnderThePinnedDirectoryAndNeverFollowsLinkTargets() throws Exception {
        server.enqueue(new MockResponse().setHeader("Link", "<" + other.url("/untrusted") + ">; rel=\"next\"")
            .setBody("[{\"type\":\"tree\",\"path\":\"src/a b/sub\"},"
                + "{\"type\":\"blob\",\"path\":\"src/a b/sub/A.java\",\"mode\":\"100644\",\"name\":\"A.java\"},"
                + "{\"type\":\"blob\",\"path\":\"src/a b/../outside.java\"},"
                + "{\"type\":\"blob\",\"path\":\"src/a b/link\",\"mode\":\"120000\"},"
                + "{\"type\":\"blob\",\"path\":\"src/a bad/B.java\"},"
                + "{\"type\":\"commit\",\"path\":\"src/a b/module\"}]"));
        server.enqueue(new MockResponse().setHeader("X-Next-Page", "3")
            .setBody("[{\"type\":\"blob\",\"path\":\"src/a b/C.java\"}]"));
        other.enqueue(new MockResponse().setBody("[]"));

        List<String> paths = service.listSourcePaths(url, 7L, SHA, "src/a b/", 2, "t");

        assertEquals(Arrays.asList("src/a b/sub/A.java", "src/a b/C.java"), paths);
        assertEquals(0, other.getRequestCount());
        assertEquals(2, server.getRequestCount());
        for (int page = 1; page <= 2; page++) {
            RecordedRequest request = server.takeRequest();
            HttpUrl target = request.getRequestUrl();
            assertEquals("GET", request.getMethod());
            assertEquals("t", request.getHeader("PRIVATE-TOKEN"));
            assertEquals("/api/v4/projects/7/repository/tree", target.encodedPath());
            assertEquals(SHA, target.queryParameter("ref"));
            assertEquals("src/a b", target.queryParameter("path"));
            assertEquals("true", target.queryParameter("recursive"));
            assertEquals("100", target.queryParameter("per_page"));
            assertEquals(String.valueOf(page), target.queryParameter("page"));
        }
    }

    @Test
    void stopsOnARepeatedTreePageEvenWhenTheNextHeaderKeepsAdvancing() throws Exception {
        String sha256 = SHA + "abcdef1234567890abcdef12";
        String page = "[{\"type\":\"blob\",\"mode\":\"100755\",\"path\":\"run.sh\"}]";
        server.enqueue(new MockResponse().setHeader("X-Next-Page", "2").setBody(page));
        server.enqueue(new MockResponse().setHeader("X-Next-Page", "3").setBody(page));
        server.enqueue(new MockResponse().setBody("[]"));

        assertEquals(Collections.singletonList("run.sh"), service.listSourcePaths(url, 7L, sha256, "", 5, "t"));
        assertEquals(2, server.getRequestCount());
        assertEquals(sha256, server.takeRequest().getRequestUrl().queryParameter("ref"));
        assertEquals(sha256, server.takeRequest().getRequestUrl().queryParameter("ref"));
    }

    @Test
    void supportsRootQueriesAndZeroPageBudgets() throws Exception {
        assertTrue(service.listSourcePaths(url, 7L, SHA, "", 0, "t").isEmpty());
        assertEquals(0, server.getRequestCount());
        server.enqueue(new MockResponse().setBody("[{\"type\":\"blob\",\"path\":\"README.md\"}]"));
        assertEquals(Collections.singletonList("README.md"), service.listSourcePaths(url, 7L, SHA, null, 3, "t"));
        assertNull(server.takeRequest().getRequestUrl().queryParameter("path"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"main", "abc123", "", "0000000000000000000000000000000000000000", "HEAD&ref=other"})
    void refusesUnpinnedRefsBeforeSendingRequests(String ref) {
        assertThrows(DomainException.class, () -> service.listSourcePaths(url, 7L, ref, "", 1, "t"));
        assertEquals(0, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/home", "C:/tmp", "src/./main", "src/../tmp", "src//tmp", "src\\main",
        "src/%2E%2E/tmp", "src/.git/config", "src\nInjected"})
    void rejectsUnsafePathsForTreeAndFileRequests(String path) {
        assertThrows(DomainException.class, () -> service.listSourcePaths(url, 7L, SHA, path, 1, "t"));
        assertThrows(DomainException.class, () -> service.getRepositoryFileRaw(url, 7L, path, SHA, "t"));
        assertEquals(0, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "3", "other"})
    void rejectsInconsistentNextPages(String next) {
        server.enqueue(new MockResponse().setHeader("X-Next-Page", next)
            .setBody("[{\"type\":\"blob\",\"path\":\"A.java\"}]"));
        assertThrows(DomainException.class, () -> service.listSourcePaths(url, 7L, SHA, "", 3, "t"));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void readsTheSameFileAtTwoDifferentPinnedCommits() throws Exception {
        String second = "abcdef1234567890abcdef1234567890abcdef12";
        server.enqueue(new MockResponse().setBody("before"));
        server.enqueue(new MockResponse().setBody("after"));
        assertEquals("before", service.getRepositoryFileRaw(url, 7L, "src/a b.java", SHA, "t"));
        assertEquals("after", service.getRepositoryFileRaw(url, 7L, "src/a b.java", second, "t"));
        String path = "/api/v4/projects/7/repository/files/src%2Fa%20b.java/raw?ref=";
        assertEquals(path + SHA, server.takeRequest().getPath());
        assertEquals(path + second, server.takeRequest().getPath());
    }

    @Test
    void refusesRedirectsAndUntrustedOriginsEvenWithAnInjectedHttpClient() {
        String rejected = other.url("/project").toString();
        other.enqueue(new MockResponse().setBody("should not be read"));
        server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", rejected));
        server.enqueue(new MockResponse().setResponseCode(307).setHeader("Location", rejected));
        assertThrows(DomainException.class, () -> service.getRepositoryFileRaw(url, 7L, "A.java", SHA, "t"));
        assertThrows(DomainException.class, () -> service.listSourcePaths(url, 7L, SHA, "", 1, "t"));
        assertThrows(DomainException.class, () -> service.getRepositoryFileRaw(rejected, 7L, "A.java", SHA, "t"));
        assertThrows(DomainException.class, () -> service.listSourcePaths(rejected, 7L, SHA, "", 1, "t"));
        assertEquals(0, other.getRequestCount());
    }
}
