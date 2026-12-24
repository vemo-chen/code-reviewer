package com.vemo.codereview.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabApiClient;
import com.vemo.codereview.platform.gitlab.model.GitLabProjectPayload;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GitLabProjectResolverTest {

    private MockWebServer mockWebServer;
    private GitLabProjectResolver gitLabProjectResolver;

    @BeforeEach
    void setUp() throws IOException {
        mockWebServer = new MockWebServer();
        mockWebServer.start();

        GitLabProperties properties = new GitLabProperties();
        properties.setConnectTimeoutMs(3000);
        properties.setReadTimeoutMs(3000);

        GitLabApiClient client = new GitLabApiClient(properties, new ObjectMapper(), new OkHttpClient());
        gitLabProjectResolver = new GitLabProjectResolver(client);
    }

    @AfterEach
    void tearDown() throws IOException {
        mockWebServer.shutdown();
    }

    @Test
    void shouldResolveProjectByGitLabUrl() throws Exception {
        mockWebServer.enqueue(new MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody("{\"id\":888,\"name\":\"mas-core\",\"path_with_namespace\":\"group/subgroup/mas-core\",\"web_url\":\"http://gitlab.example.com/group/subgroup/mas-core\"}"));

        GitLabProjectPayload payload = gitLabProjectResolver.resolveProject(
            mockWebServer.url("/group/subgroup/mas-core.git").toString(),
            "gitlab-access-token"
        );

        RecordedRequest request = mockWebServer.takeRequest();
        assertEquals("/api/v4/projects/group%2Fsubgroup%2Fmas-core", request.getPath());
        assertEquals("gitlab-access-token", request.getHeader("PRIVATE-TOKEN"));
        assertEquals(Long.valueOf(888L), payload.getId());
        assertEquals("group/subgroup/mas-core", payload.getPathWithNamespace());
    }

    @Test
    void shouldExtractProjectPathFromGitLabUrl() {
        assertEquals(
            "group/subgroup/mas-core",
            gitLabProjectResolver.extractProjectPath("http://gitlab.example.com/group/subgroup/mas-core.git")
        );
    }

    @Test
    void shouldExtractGitLabBaseUrlFromProjectUrl() {
        assertEquals(
            "http://gitlab.example.com:6060",
            gitLabProjectResolver.extractGitLabBaseUrl("http://gitlab.example.com:6060/group/subgroup/mas-core.git")
        );
    }

    @Test
    void shouldNormalizePortsAndBlockUntrustedInstancesBeforeSendingCredentials() {
        assertEquals("https://gitlab.example.test", GitLabProjectResolver.origin("HTTPS://Gitlab.Example.Test:443/a/b"));
        assertThrows(DomainException.class, () -> GitLabProjectResolver.origin("https://user@host.test/a/b"));
        GitLabProperties properties = new GitLabProperties();
        properties.setTrustedOrigins(java.util.Collections.singletonList(" HTTPS://Gitlab.Example.Test:443/ "));
        properties.requireTrustedOrigin("https://gitlab.example.test");
        properties.requireTrustedOrigin("HTTPS://Gitlab.Example.Test:443/");
        assertThrows(DomainException.class, () -> GitLabProjectResolver.origin("http://lab.test:99999/a/b"));
        assertThrows(DomainException.class, () -> GitLabProjectResolver.origin("ftp://lab.test/a/b"));
        GitLabApiClient client = new GitLabApiClient(properties, new ObjectMapper(), new OkHttpClient());
        assertThrows(DomainException.class, () -> client.getProjectByPath(
            mockWebServer.url("/").toString(), "team/project", "synthetic"));
        assertEquals(0, mockWebServer.getRequestCount());
    }

    @Test
    void shouldRejectInvalidGitLabUrl() {
        assertThrows(DomainException.class, () -> gitLabProjectResolver.extractProjectPath("not-a-url"));
    }
}
