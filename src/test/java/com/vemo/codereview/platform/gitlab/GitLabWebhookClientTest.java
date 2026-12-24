package com.vemo.codereview.platform.gitlab;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.platform.gitlab.client.GitLabWebhookClient;
import java.io.IOException;
import java.util.Collections;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GitLabWebhookClientTest {
    private static final String CALLBACK = "https://review.example.org/api/webhooks/gitlab";
    private static final String HOOK = "{\"push_events\":true,\"merge_requests_events\":true,"
        + "\"id\":17,\"project_id\":42,\"url\":\"" + CALLBACK + "\"}";
    private final MockWebServer server = new MockWebServer();
    private final ObjectMapper mapper = new ObjectMapper();
    private final GitLabProperties properties = new GitLabProperties();
    private GitLabWebhookClient client;
    private String origin;

    @BeforeEach
    void open() throws IOException {
        server.start();
        origin = server.url("/").toString().replaceFirst("/$", "");
        properties.setWebhookUrl(CALLBACK);
        properties.setTrustedOrigins(Collections.singletonList(origin));
        client = new GitLabWebhookClient(properties, mapper);
    }

    @AfterEach
    void close() throws IOException {
        server.shutdown();
    }

    private void configure() {
        client.configure(origin, 42L, "synthetic-api", "synthetic-inbound");
    }

    @Test
    void createsOnlyOurCallbackWithAnIndependentToken() throws Exception {
        server.enqueue(new MockResponse().setBody("[{\"id\":4,\"url\":\"https://other.example.org/hooks\"}]"));
        server.enqueue(new MockResponse().setResponseCode(201).setBody(HOOK));
        configure();
        RecordedRequest list = server.takeRequest();
        assertEquals("GET", list.getMethod());
        assertEquals("/api/v4/projects/42/hooks?per_page=100&page=1", list.getPath());
        assertEquals("synthetic-api", list.getHeader("PRIVATE-TOKEN"));
        RecordedRequest create = server.takeRequest();
        assertEquals("POST", create.getMethod());
        assertEquals("/api/v4/projects/42/hooks", create.getPath());
        assertEquals("synthetic-api", create.getHeader("PRIVATE-TOKEN"));
        JsonNode body = mapper.readTree(create.getBody().readUtf8());
        assertEquals(CALLBACK, body.get("url").asText());
        assertEquals("synthetic-inbound", body.get("token").asText());
        assertTrue(body.get("push_events").asBoolean());
        assertTrue(body.get("merge_requests_events").asBoolean());
        assertFalse(body.toString().contains("synthetic-api"));
    }

    @Test
    void matchesOnLaterPagesAndUpdatesOnlyTheMatchingProjectHook() throws Exception {
        server.enqueue(new MockResponse().setBody("[]").setHeader("X-Next-Page", "2"));
        server.enqueue(new MockResponse().setBody("[" + HOOK + "]"));
        server.enqueue(new MockResponse().setBody(HOOK));
        configure();
        server.takeRequest();
        assertTrue(server.takeRequest().getPath().endsWith("page=2"));
        RecordedRequest update = server.takeRequest();
        assertEquals("PUT", update.getMethod());
        assertEquals("/api/v4/projects/42/hooks/17", update.getPath());
        assertEquals("all_branches", mapper.readTree(update.getBody().readUtf8()).get("branch_filter_strategy").asText());
    }

    @Test
    void refusesAmbiguousCallbacksAcrossPages() {
        server.enqueue(new MockResponse().setBody("[" + HOOK + "]").setHeader("X-Next-Page", "2"));
        server.enqueue(new MockResponse().setBody("[" + HOOK + "]"));
        assertEquals("GITLAB_WEBHOOK_CONFLICT", assertThrows(DomainException.class, this::configure).getCode());
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void missingConfigurationAndUntrustedOriginCannotSendTheToken() {
        properties.setWebhookUrl(null);
        assertEquals("GITLAB_WEBHOOK_URL_INVALID", assertThrows(DomainException.class, this::configure).getCode());
        properties.setWebhookUrl(CALLBACK);
        properties.setTrustedOrigins(Collections.singletonList("https://other.example.org"));
        assertEquals("GITLAB_ORIGIN_INVALID", assertThrows(DomainException.class, this::configure).getCode());
        assertEquals(0, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 422, 500})
    void mapsErrorsWithoutExposingGitLabPayloads(int status) {
        server.enqueue(new MockResponse().setBody("[]"));
        server.enqueue(new MockResponse().setResponseCode(status).setBody("synthetic-inbound synthetic-api"));
        DomainException failure = assertThrows(DomainException.class, this::configure);
        String expected = status == 500 ? "GITLAB_WEBHOOK_UNCONFIRMED" : "GITLAB_WEBHOOK_FAILED";
        assertEquals(status <= 404 ? "GITLAB_WEBHOOK_FORBIDDEN" : expected, failure.getCode());
        assertFalse(failure.getMessage().contains("synthetic"));
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void requiresGitLabToConfirmTheCallbackAndBothEvents() {
        server.enqueue(new MockResponse().setBody("[]"));
        server.enqueue(new MockResponse().setResponseCode(201).setBody(HOOK.replace("true", "false")));
        assertEquals("GITLAB_WEBHOOK_UNCONFIRMED", assertThrows(DomainException.class, this::configure).getCode());
        server.enqueue(new MockResponse().setBody("[" + HOOK + "]"));
        server.enqueue(new MockResponse().setBody(HOOK.replace("review.example.org", "other.example.org")));
        assertEquals("GITLAB_WEBHOOK_UNCONFIRMED", assertThrows(DomainException.class, this::configure).getCode());
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void cannotFollowRedirectsOrCreateAfterMalformedList() {
        server.enqueue(new MockResponse().setResponseCode(302).setHeader("Location", server.url("/redirect")));
        server.enqueue(new MockResponse().setBody("{\"unexpected\":true}"));
        assertThrows(DomainException.class, this::configure);
        assertEquals(1, server.getRequestCount());
        assertThrows(DomainException.class, this::configure);
        assertEquals(2, server.getRequestCount());
    }
}
