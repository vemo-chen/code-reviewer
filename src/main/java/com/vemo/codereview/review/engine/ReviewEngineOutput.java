package com.vemo.codereview.review.engine;

import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewSummary;
import java.util.Collections;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Preserve the original response format for both single and multi-batch reviews. */
@Getter
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class ReviewEngineOutput {
    private final ReviewSummary summary;
    private final ChatCompletionResponse response;
    private final AggregatedReviewOutput aggregate;
    private final int remainingExtraCalls;

    public static ReviewEngineOutput single(ReviewSummary summary, ChatCompletionResponse response) {
        return new ReviewEngineOutput(summary, response, null, 0);
    }

    public static ReviewEngineOutput batched(AggregatedReviewOutput aggregate) {
        return batched(aggregate, 0);
    }

    public static ReviewEngineOutput batched(AggregatedReviewOutput aggregate, int remainingExtraCalls) {
        return new ReviewEngineOutput(aggregate.getSummary(), null, aggregate, remainingExtraCalls);
    }

    public static ReviewEngineOutput empty(LlmRuntimeConfig runtimeConfig) {
        ReviewSummary summary = new ReviewSummary();
        summary.setRiskLevel("LOW");
        summary.setSummary("本次变更未包含符合审查范围的代码文件");
        summary.setBriefSummary(summary.getSummary());
        summary.setComments(Collections.emptyList());
        AggregatedReviewOutput output = new AggregatedReviewOutput();
        output.setSummary(summary);
        output.setProviderName("openai-compatible");
        output.setModelName(runtimeConfig.getModelName());
        output.setInputTokens(0);
        output.setOutputTokens(0);
        output.setLatencyMs(0L);
        output.setRawResponse("[]");
        return batched(output);
    }
}
