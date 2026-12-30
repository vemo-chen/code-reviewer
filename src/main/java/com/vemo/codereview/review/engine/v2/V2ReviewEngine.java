package com.vemo.codereview.review.engine.v2;

import com.vemo.codereview.common.model.ReviewEngine;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.platform.gitlab.service.GitLabReviewTargetService;
import com.vemo.codereview.review.engine.ReviewChangeSource;
import com.vemo.codereview.review.engine.ReviewEngineExecutor;
import com.vemo.codereview.review.engine.ReviewEngineInput;
import com.vemo.codereview.review.engine.ReviewEngineOutput;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.PromptBuilderService;
import com.vemo.codereview.review.service.ReviewBatchAggregator;
import com.vemo.codereview.review.service.ReviewBatchExecutor;
import com.vemo.codereview.review.service.ReviewBatchPlanner;
import com.vemo.codereview.review.service.ReviewContextEnrichmentService;
import com.vemo.codereview.review.service.ReviewInvestigationService;
import com.vemo.codereview.review.service.ReviewRelatedSourceService;
import com.vemo.codereview.review.service.ReviewResponseParser;
import com.vemo.codereview.review.service.ReviewScoreService;
import com.vemo.codereview.review.service.ReviewSemanticUnitPlanner;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class V2ReviewEngine implements ReviewEngineExecutor {
    private final GitLabReviewTargetService repository;
    private final ReviewContextEnrichmentService enrichment;
    private final PromptBuilderService prompts;
    private final LlmGatewayService gateway;
    private final ReviewResponseParser parser;
    private final ReviewScoreService scores;
    private final ReviewSemanticUnitPlanner unitPlanner;
    private final ReviewBatchPlanner batchPlanner;
    private final ReviewBatchExecutor batchExecutor;
    private final ReviewBatchAggregator aggregator;
    private final ReviewRelatedSourceService relatedSources;
    private final ReviewInvestigationService investigations;

    @Override
    public ReviewEngine version() {
        return ReviewEngine.V2;
    }

    @Override
    public ReviewChangeSource changes() {
        return repository;
    }

    @Override
    public ReviewEngineOutput execute(ReviewEngineInput input) {
        ReviewExecutionContext context = input.getContext();
        Long gitLabId = input.getGitLabProjectId();
        String url = input.getGitLabProjectUrl();
        String token = input.getGitLabApiToken();
        enrichment.enrich(context, input.getProject(), gitLabId, url, token);
        LlmRuntimeConfig config = input.getRuntimeConfig();
        if (config == null) {
            ChatCompletionResponse response = gateway.review(context.getProjectId(), prompts.build(context));
            ReviewSummary summary = parser.parse(response);
            scores.applyScores(summary);
            return ReviewEngineOutput.single(summary, response);
        }

        boolean contextEnabled = input.getProject() != null && !Boolean.FALSE.equals(input.getProject().getReviewContextEnabled());
        List<ReviewSemanticUnit> units = unitPlanner.plan(context, contextEnabled);
        if (contextEnabled) {
            relatedSources.attach(context, units, gitLabId, url, token);
        }
        ReviewInvestigationService.Session session = investigations.openForV2Task(context, contextEnabled, gitLabId, url, token);
        Integer limit = config.getMaxTokens();
        List<ReviewExecutionBatch> batches = batchPlanner.plan(units, session == null ? limit : session.reviewOutputLimit(limit));
        if (batches.isEmpty()) {
            return ReviewEngineOutput.empty(config);
        }
        List<ReviewBatchOutput> outputs = batchExecutor.execute(context.getTaskId(), context.getProjectId(),
            context, batches, config, session);
        return ReviewEngineOutput.batched(aggregator.aggregate(outputs), session == null ? 0 : session.remainingExtraCalls());
    }
}
