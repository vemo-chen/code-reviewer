package com.vemo.codereview.review.engine.v1;

import com.vemo.codereview.common.model.ReviewEngine;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.review.engine.ReviewChangeSource;
import com.vemo.codereview.review.engine.ReviewEngineExecutor;
import com.vemo.codereview.review.engine.ReviewEngineInput;
import com.vemo.codereview.review.engine.ReviewEngineOutput;
import com.vemo.codereview.review.engine.v1.io.V1GitLabReviewTargetService;
import com.vemo.codereview.review.engine.v1.io.V1LlmGatewayService;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSummary;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class V1ReviewEngine implements ReviewEngineExecutor {

    private final V1GitLabReviewTargetService targets;
    private final ReviewContextEnrichmentService enrichment;
    private final PromptBuilderService prompts;
    private final V1LlmGatewayService gateway;
    private final ReviewResponseParser parser;
    private final ReviewScoreService scoring;
    private final ReviewSemanticUnitPlanner units;
    private final ReviewBatchPlanner planner;
    private final ReviewBatchExecutor executor;
    private final ReviewBatchAggregator aggregator;

    @Override
    public ReviewEngine version() {
        return ReviewEngine.V1;
    }

    @Override
    public ReviewChangeSource changes() {
        return targets;
    }

    @Override
    public ReviewEngineOutput execute(ReviewEngineInput input) {
        ReviewExecutionContext context = input.getContext();
        ProjectProfileEntity project = input.getProject();
        enrichment.enrich(context, project, input.getGitLabProjectId(), input.getGitLabProjectUrl(),
            input.getGitLabApiToken());
        LlmRuntimeConfig config = input.getRuntimeConfig();
        if (config == null) {
            ReviewPromptPayload prompt = prompts.build(context);
            ChatCompletionResponse response = gateway.review(context.getProjectId(), prompt);
            ReviewSummary summary = parser.parse(response);
            scoring.applyScores(summary);
            return ReviewEngineOutput.single(summary, response);
        }

        boolean contextEnabled = project == null || !Boolean.FALSE.equals(project.getReviewContextEnabled());
        List<ReviewExecutionBatch> batches = planner.plan(units.plan(context, contextEnabled), config.getMaxTokens());
        if (batches.isEmpty()) {
            return ReviewEngineOutput.empty(config);
        }
        List<ReviewBatchOutput> outputs = executor.execute(context.getTaskId(), context.getProjectId(), context,
            batches, config);
        return ReviewEngineOutput.batched(aggregator.aggregate(outputs));
    }
}
