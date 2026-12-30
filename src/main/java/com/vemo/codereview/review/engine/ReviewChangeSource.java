package com.vemo.codereview.review.engine;

import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.webhook.model.GitLabWebhookPayload;

/** Each engine determines how to obtain its diff, including the base of a new branch. */
public interface ReviewChangeSource {
    GitLabChangesPayload getMergeRequestChanges(String url, Long projectId, String iid, String token);

    GitLabChangesPayload getCommitChanges(String url, Long projectId, String sha, String title, String token);

    GitLabChangesPayload getPushChanges(String url, Long projectId, String before, String after, String branch,
                                       GitLabWebhookPayload push, String token);
}
