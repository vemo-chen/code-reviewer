package com.vemo.codereview.review.engine;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import java.util.function.Supplier;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Per-execution data. Contains credentials and must never be logged or persisted. */
@Getter
@RequiredArgsConstructor
public final class ReviewEngineInput {
    private final ReviewExecutionContext context;
    @JsonIgnore
    private final ProjectProfileEntity project;
    private final Long gitLabProjectId;
    private final String gitLabProjectUrl;
    @JsonIgnore
    private final String gitLabApiToken;
    @JsonIgnore
    private final Supplier<LlmRuntimeConfig> model;

    // Formal review resolves the model after loading context. Shadow supplies a pre-validated snapshot.
    @JsonIgnore
    public LlmRuntimeConfig getRuntimeConfig() {
        return model.get();
    }
}
