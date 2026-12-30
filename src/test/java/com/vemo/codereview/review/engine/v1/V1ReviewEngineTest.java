package com.vemo.codereview.review.engine.v1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.config.ReviewRuleProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.common.model.ReviewEngine;
import com.vemo.codereview.dashboard.entity.ProjectProfileEntity;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.platform.gitlab.model.GitLabChangesPayload;
import com.vemo.codereview.review.engine.ReviewEngineInput;
import com.vemo.codereview.review.engine.ReviewEngineOutput;
import com.vemo.codereview.review.engine.v1.io.V1GitLabReviewTargetService;
import com.vemo.codereview.review.engine.v1.io.V1LlmGatewayService;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.service.CppSemanticContextExpansionStrategy;
import com.vemo.codereview.review.service.FrontendSemanticContextExpansionStrategy;
import com.vemo.codereview.review.service.PythonSemanticContextExpansionStrategy;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import com.vemo.codereview.review.service.ReviewContextRiskAnalyzer;
import com.vemo.codereview.review.service.ReviewRuleService;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class V1ReviewEngineTest {
    private final V1GitLabReviewTargetService targets = mock(V1GitLabReviewTargetService.class);
    private final V1LlmGatewayService gateway = mock(V1LlmGatewayService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReviewResponseParser parser = new ReviewResponseParser(mapper);
    private final V1ReviewEngine engine = engine();

    @Test
    void batchedReviewUsesOnlyCurrentMethodAndRetainsV1ScoringAndTrace() {
        ReviewEngineInput input = input(true, true);
        when(targets.getRepositoryFileRaw("url", 22L, "Counter.java", "head", null))
            .thenReturn("class Counter {\n    int count() {\n        return 2;\n    }\n    int other() {return 1;}\n}");
        when(gateway.review(eq(input.getRuntimeConfig()), any(ReviewPromptPayload.class))).thenReturn(response());

        ReviewEngineOutput result = engine.execute(input);
        assertEquals(ReviewEngine.V1, engine.version());
        assertSame(targets, engine.changes());
        ArgumentCaptor<ReviewPromptPayload> prompt = ArgumentCaptor.forClass(ReviewPromptPayload.class);
        verify(gateway).review(eq(input.getRuntimeConfig()), prompt.capture());
        ReviewPromptPayload.PromptFilePayload file = prompt.getValue().getFiles().get(0);
        assertEquals("method count", file.getContextSnippets().get(0).getTitle());
        assertFalse(file.getContextSnippets().get(0).getContent().contains("other"));
        assertNull(file.getRelatedSnippets());
        assertNull(file.getOldSnippets());
        assertEquals(84, result.getSummary().getFinalScore());
        assertFalse(result.getAggregate().getRawResponse().contains("investigation"));
        assertNull(result.getResponse());
    }

    @Test
    void singleReviewResolvesByProjectAndSkipsDisabledContext() {
        ReviewEngineInput input = input(false, false);
        ChatCompletionResponse response = response();
        when(gateway.review(eq(7L), any(ReviewPromptPayload.class))).thenReturn(response);

        ReviewEngineOutput output = engine.execute(input);
        assertEquals(84, output.getSummary().getFinalScore());
        assertSame(response, output.getResponse());
        assertNull(output.getAggregate());
        verifyNoInteractions(targets);
    }

    @Test
    void missingFileListPreservesTheEmptyBatchWithoutModelCalls() {
        ReviewEngineInput input = input(true, true);
        input.getContext().setMergeRequestChanges(new GitLabChangesPayload());
        ReviewEngineOutput result = engine.execute(input);
        assertEquals("[]", result.getAggregate().getRawResponse());
        assertEquals(0, result.getAggregate().getInputTokens());
        verifyNoInteractions(targets, gateway);
    }

    @Test
    void parseFailureDoesNotExposeModelContent() {
        ChatCompletionResponse response = response();
        response.getChoices().get(0).getMessage().setContent("unparseable model content");
        DomainException error = assertThrows(DomainException.class, () -> parser.parse(response));
        assertEquals("REVIEW_RESULT_PARSE_ERROR", error.getCode());
        assertFalse(error.getMessage().contains("unparseable"));
    }

    private V1ReviewEngine engine() {
        AppProperties properties = new AppProperties();
        ChangeReviewFilter filter = new ChangeReviewFilter();
        ReviewContextBudgetService budget = new ReviewContextBudgetService(properties);
        PromptBuilderService prompts = new PromptBuilderService(filter, new DiffChunkService(),
            new ReviewRuleService(new ReviewRuleProperties()));
        ReviewContextEnrichmentService enrichment = new ReviewContextEnrichmentService(filter, targets,
            new ReviewRefResolver(mock(ReviewEventStoreMapper.class), mapper), new DiffHunkParser(),
            new ReviewContextRiskAnalyzer(properties), budget, new CppSemanticContextExpansionStrategy(),
            new FrontendSemanticContextExpansionStrategy(), new PythonSemanticContextExpansionStrategy());
        ReviewScoreService scoring = new ReviewScoreService();
        return new V1ReviewEngine(targets, enrichment, prompts, gateway, parser, scoring,
            new ReviewSemanticUnitPlanner(filter), new ReviewBatchPlanner(),
            new ReviewBatchExecutor(prompts, gateway, parser, budget), new ReviewBatchAggregator(scoring, mapper));
    }

    private ReviewEngineInput input(boolean contextEnabled, boolean batched) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setProjectId(7L);
        context.setTaskId(99L);
        context.setTargetType("commit");
        context.setTargetId("head");
        GitLabChangesPayload.Change change = new GitLabChangesPayload.Change();
        change.setNewPath("Counter.java");
        change.setDiff("@@ -3 +3 @@\n-        return 1;\n+        return 2;");
        GitLabChangesPayload payload = new GitLabChangesPayload();
        payload.setChanges(Collections.singletonList(change));
        context.setMergeRequestChanges(payload);
        ProjectProfileEntity project = new ProjectProfileEntity();
        project.setReviewContextEnabled(contextEnabled);
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setMaxTokens(4096);
        return new ReviewEngineInput(context, project, 22L, "url", null, () -> batched ? config : null);
    }

    private ChatCompletionResponse response() {
        ChatCompletionResponse response = new ChatCompletionResponse();
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent("{\"suggestedScore\":90,\"comments\":[{\"category\":\"HARD_RULE\",\"severity\":\"HIGH\","
            + "\"filePath\":\"Counter.java\",\"line\":3,\"message\":\"使用常量\",\"evidenceType\":\"NEEDS_CONFIRMATION\"}]}");
        choice.setMessage(message);
        response.setChoices(Collections.singletonList(choice));
        return response;
    }
}
