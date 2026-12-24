package com.vemo.codereview.common.config;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.project.service.GitLabProjectResolver;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "code-reviewer.gitlab")
public class GitLabProperties {

    private List<String> trustedOrigins = new ArrayList<>();

    public List<String> getTrustedOrigins() {
        return trustedOrigins;
    }

    public void setTrustedOrigins(List<String> trustedOrigins) {
        List<String> normalized = new ArrayList<>();
        for (String raw : trustedOrigins) {
            URI uri = URI.create(raw.trim());
            if (!("".equals(uri.getPath()) || "/".equals(uri.getPath()))) {
                throw new IllegalArgumentException("GitLab trusted origin must not contain a path");
            }
            normalized.add(GitLabProjectResolver.origin(raw));
        }
        this.trustedOrigins = normalized;
    }

    public void requireTrustedOrigin(String origin) {
        if (!trustedOrigins.isEmpty() && !trustedOrigins.contains(GitLabProjectResolver.origin(origin))) {
            throw new DomainException("GITLAB_ORIGIN_INVALID", "此 GitLab 实例未获授权，请联系管理员。");
        }
    }

    private String webhookUrl;

    public String getWebhookUrl() {
        return webhookUrl;
    }

    public void setWebhookUrl(String webhookUrl) {
        this.webhookUrl = webhookUrl;
    }

    private int connectTimeoutMs = 5000;
    private int readTimeoutMs = 15000;

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }
}
