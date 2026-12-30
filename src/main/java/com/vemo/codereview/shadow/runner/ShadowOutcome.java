package com.vemo.codereview.shadow.runner;

import com.vemo.codereview.review.model.ReviewSummary;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Only the fields used for comparison. Excludes credentials, prompts and raw model output. */
@Getter
@RequiredArgsConstructor
public final class ShadowOutcome {
    private final ReviewSummary summary;
    private final Integer inputTokens;
    private final Integer outputTokens;
    private final Long latencyMs;
    private final String baseSha;
    private final String headSha;
}
