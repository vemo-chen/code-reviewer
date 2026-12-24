package com.vemo.codereview.platform.gitlab.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.GitLabProperties;
import com.vemo.codereview.common.exception.DomainException;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.stereotype.Component;

@Component
public class GitLabWebhookClient {
    private final GitLabProperties properties;
    private final ObjectMapper mapper;
    private final OkHttpClient http;

    public GitLabWebhookClient(GitLabProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.http = GitLabApiClient.buildClient(properties).newBuilder()
            .retryOnConnectionFailure(false).build();
    }

    public void configure(String origin, long projectId, String accessToken, String secret) {
        properties.requireTrustedOrigin(origin);
        HttpUrl callback = callback();
        String endpoint = origin + "/api/v4/projects/" + projectId + "/hooks";
        String token = GitLabApiClient.resolveApiToken(accessToken);
        // Bound the entire operation, including pagination, while this repository is locked.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        try {
            Long hook = findHook(endpoint, projectId, token, callback, deadline);
            byte[] body = mapper.writeValueAsBytes(mapper.createObjectNode()
                .put("url", callback.toString()).put("token", secret)
                .put("push_events", true).put("merge_requests_events", true)
                .put("push_events_branch_filter", "").put("branch_filter_strategy", "all_branches"));
            Request request = new Request.Builder().url(hook == null ? endpoint : endpoint + "/" + hook)
                .header("PRIVATE-TOKEN", token).method(hook == null ? "POST" : "PUT",
                    RequestBody.create(body, MediaType.get("application/json"))).build();
            try (Response response = execute(request, deadline)) {
                if (response.body() == null || response.code() != (hook == null ? 201 : 200)) throw unconfirmed();
                JsonNode saved = mapper.readTree(response.body().byteStream());
                if (saved == null || !matches(saved, callback, projectId)
                    || (hook != null && saved.path("id").asLong() != hook)
                    || !saved.path("push_events").asBoolean() || !saved.path("merge_requests_events").asBoolean()) {
                    throw unconfirmed();
                }
            } catch (IOException ex) {
                throw unconfirmed();
            }
        } catch (IOException ex) {
            // Never expose GitLab response bodies or request headers, even on parse errors.
            throw failed();
        }
    }

    private HttpUrl callback() {
        String configured = properties.getWebhookUrl();
        HttpUrl url = configured == null ? null : HttpUrl.parse(configured.trim());
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
            || url.query() != null || url.fragment() != null || !url.encodedPath().endsWith("/api/webhooks/gitlab")) {
            throw new DomainException("GITLAB_WEBHOOK_URL_INVALID", "请联系平台管理员配置 GitLab 可访问的回调地址。");
        }
        return url;
    }

    private Long findHook(String endpoint, long projectId, String token, HttpUrl callback, long deadline)
        throws IOException {
        Long match = null;
        for (int page = 1; page <= 100; page++) {
            Request request = new Request.Builder().url(endpoint + "?per_page=100&page=" + page)
                .header("PRIVATE-TOKEN", token).build();
            try (Response response = execute(request, deadline)) {
                if (response.code() != 200 || response.body() == null) throw failed();
                JsonNode hooks = mapper.readTree(response.body().byteStream());
                if (hooks == null || !hooks.isArray()) throw failed();
                for (JsonNode hook : hooks) {
                    if (!hook.path("url").isTextual() || hook.path("id").asLong() <= 0) throw failed();
                    if (!callback.equals(HttpUrl.parse(hook.path("url").asText()))) continue;
                    if (match != null || !matches(hook, callback, projectId)) {
                        throw new DomainException("GITLAB_WEBHOOK_CONFLICT", "无法唯一确定项目回调，请联系仓库管理员核对 Webhook。");
                    }
                    match = hook.path("id").asLong();
                }
                String next = response.header("X-Next-Page");
                if (next == null ? hooks.size() < 100 : next.isEmpty()) return match;
                if (next != null && !String.valueOf(page + 1).equals(next)) throw failed();
            }
        }
        throw failed();
    }

    private boolean matches(JsonNode hook, HttpUrl callback, long projectId) {
        return hook.path("id").asLong() > 0 && hook.path("url").isTextual()
            && callback.equals(HttpUrl.parse(hook.path("url").asText()))
            && (!hook.has("project_id") || hook.path("project_id").asLong() == projectId);
    }

    private Response execute(Request request, long deadline) throws IOException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw failed();
        Call call = http.newCall(request);
        call.timeout().timeout(remaining, TimeUnit.NANOSECONDS);
        Response response = call.execute();
        if (response.isSuccessful()) return response;
        response.close();
        if (response.code() >= 500 && !"GET".equals(request.method())) throw unconfirmed();
        if (response.code() == 401 || response.code() == 403 || response.code() == 404) {
            throw new DomainException("GITLAB_WEBHOOK_FORBIDDEN",
                "当前账号无法管理仓库回调。请检查自己的 Access Token 是否勾选 api，或联系仓库的 Maintainer 或 Owner 完成接入。");
        }
        throw failed();
    }

    private DomainException unconfirmed() {
        return new DomainException("GITLAB_WEBHOOK_UNCONFIRMED", "GitLab 回调配置结果未确认，请重新保存项目。");
    }

    private DomainException failed() {
        return new DomainException("GITLAB_WEBHOOK_FAILED", "自动配置 GitLab 回调失败，请重试或联系管理员检查回调地址和网络。");
    }
}
