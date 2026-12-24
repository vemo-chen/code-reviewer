package com.vemo.codereview.webhook.support;

import com.vemo.codereview.webhook.model.GitLabWebhookPayload;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.stereotype.Component;

@Component
public class IdempotencyKeyBuilder {

    public String buildForMergeRequest(GitLabWebhookPayload payload) {
        return new StringBuilder("gitlab")
            .append('-').append(payload.getProject().getId())
            .append('-').append(payload.getObjectKind())
            .append('-').append(payload.getObjectAttributes().getId())
            .toString();
    }

    public String buildForPush(GitLabWebhookPayload payload) {
        String canonical = payload.getProject().getId() + "\n"
            + GitLabWebhookPayload.branchName(payload.getRef() == null ? "" : payload.getRef().trim()) + "\n"
            + normalizeSha(payload.getBefore()) + "\n"
            + normalizeSha(payload.getAfter());
        return "gitlab-push-" + sha256Hex(canonical);
    }

    public String buildForManualCommit(Long projectId, String branch, String sha) {
        return "manual-" + projectId + "-push-" + sha256Hex(branch + "\n" + normalizeSha(sha));
    }

    private String normalizeSha(String sha) {
        return sha == null ? "" : sha.trim().toLowerCase();
    }

    private String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte item : digest) {
                hex.append(String.format("%02x", item & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
