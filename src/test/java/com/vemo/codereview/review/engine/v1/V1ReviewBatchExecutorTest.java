package com.vemo.codereview.review.engine.v1;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.client.OpenAiCompatibleClient;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.ChatModelClientFactory;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.review.engine.v1.io.V1LlmGatewayService;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptMode;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class V1ReviewBatchExecutorTest {
    @Mock private PromptBuilderService promptBuilderService;
    @Mock private V1LlmGatewayService gatewayService;
    @Mock private ReviewResponseParser parser;
    @Mock private ReviewContextBudgetService budgetService;

    @Test
    void shouldSplitLengthTruncatedBatchLeftThenRight() {
        ReviewBatchExecutor executor = new ReviewBatchExecutor(promptBuilderService, gatewayService, parser, budgetService);
        ReviewExecutionBatch batch = batch("u1", "u2", "u3", "u4");
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setModelName("model");
        config.setMaxTokens(8192);
        ChatCompletionResponse truncated = response("length", "partial");
        ChatCompletionResponse left = response("stop", "left");
        ChatCompletionResponse right = response("stop", "right");
        when(budgetService.maxRequestBodyBytes()).thenReturn(1024);
        when(gatewayService.requestBodyBytes(any(LlmRuntimeConfig.class), any(ReviewPromptPayload.class))).thenReturn(100L);
        when(promptBuilderService.build(any(), any(), any(Integer.class), any(Integer.class), any())).thenReturn(new ReviewPromptPayload());
        when(gatewayService.review(any(LlmRuntimeConfig.class), any(ReviewPromptPayload.class)))
            .thenReturn(truncated, left, right);
        when(parser.parse(left)).thenReturn(new ReviewSummary());
        when(parser.parse(right)).thenReturn(new ReviewSummary());

        List<ReviewBatchOutput> outputs = executor.execute(1L, 2L, new ReviewExecutionContext(),
            Collections.singletonList(batch), config);

        assertEquals(2, outputs.size());
        assertEquals(1, outputs.get(0).getBatchIndex());
        assertEquals(2, outputs.get(1).getBatchIndex());
        verify(gatewayService, times(3)).review(any(LlmRuntimeConfig.class), any(ReviewPromptPayload.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"LLM_API_ERROR", "LLM_INPUT_TOO_LARGE"})
    void shouldSplitRequestTooLargeProviderErrorLeftThenRight(String code) {
        ReviewBatchExecutor executor = new ReviewBatchExecutor(promptBuilderService, gatewayService, parser, budgetService);
        ReviewExecutionBatch batch = batch("u1", "u2", "u3", "u4");
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setModelName("model");
        config.setMaxTokens(8192);
        DomainException requestTooLarge = new DomainException(code, "Request failed with status 413");
        ChatCompletionResponse left = response("stop", "left");
        ChatCompletionResponse right = response("stop", "right");
        when(budgetService.maxRequestBodyBytes()).thenReturn(1024);
        when(gatewayService.requestBodyBytes(any(LlmRuntimeConfig.class), any(ReviewPromptPayload.class))).thenReturn(100L);
        when(promptBuilderService.build(any(), any(), any(Integer.class), any(Integer.class), any()))
            .thenReturn(new ReviewPromptPayload());
        when(gatewayService.review(any(LlmRuntimeConfig.class), any(ReviewPromptPayload.class)))
            .thenThrow(requestTooLarge)
            .thenReturn(left, right);
        when(parser.parse(left)).thenReturn(new ReviewSummary());
        when(parser.parse(right)).thenReturn(new ReviewSummary());

        List<ReviewBatchOutput> outputs = executor.execute(1L, 2L, new ReviewExecutionContext(),
            Collections.singletonList(batch), config);

        assertEquals(2, outputs.size());
        verify(gatewayService, times(3)).review(any(LlmRuntimeConfig.class), any(ReviewPromptPayload.class));
    }

    @ParameterizedTest
    @CsvSource({"400,input length exceeds limit", "422,prompt too long", "400,token budget reached"})
    void recoversFormalBatchesWithoutChangingShadowErrors(int status, String hint) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String marker = UUID.randomUUID().toString();
            server.enqueue(new MockResponse().setResponseCode(status).setBody(hint + marker));
            server.enqueue(new MockResponse().setBody("{}"));
            server.enqueue(new MockResponse().setBody("{}"));
            server.enqueue(new MockResponse().setResponseCode(status).setBody(hint + marker));
            server.start();
            ObjectMapper mapper = new ObjectMapper();
            ChatModelClientFactory clients = new ChatModelClientFactory(new OpenAiCompatibleClient(mapper), null);
            V1LlmGatewayService formal = new V1LlmGatewayService(null, clients, mapper);
            LlmGatewayService shadow = new LlmGatewayService(null, clients, mapper);
            LlmRuntimeConfig config = new LlmRuntimeConfig();
            config.setBaseUrl(server.url("/").toString());
            config.setApiKey(UUID.randomUUID().toString());
            ReviewBatchExecutor executor = new ReviewBatchExecutor(promptBuilderService, formal, parser, budgetService);
            when(promptBuilderService.build(any(), any(), any(Integer.class), any(Integer.class), any()))
                .thenReturn(new ReviewPromptPayload());
            List<ReviewBatchOutput> results = executor.execute(1L, 2L, new ReviewExecutionContext(),
                Collections.singletonList(batch("u1", "u2")), config);
            assertEquals(2, results.size());
            assertEquals(3, server.getRequestCount());
            DomainException failure = assertThrows(DomainException.class,
                () -> shadow.review(config, new ReviewPromptPayload()));
            assertEquals("LLM_API_ERROR", failure.getCode());
            assertFalse(failure.getMessage().contains(marker));
        }
    }

    @ParameterizedTest
    @CsvSource({"token budget reached,COMPACT", "length limit,COMPACT",
        "input too long,REVIEW_SINGLE_UNIT_REQUEST_TOO_LARGE", "unavailable,LLM_API_ERROR"})
    void keepsFormalSingleUnitRecoveryAndRedactsProviderText(String hint, String expected) throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            String marker = UUID.randomUUID().toString();
            server.enqueue(new MockResponse().setResponseCode(400).setBody(hint + marker));
            server.enqueue(new MockResponse().setBody("{}"));
            server.start();
            ObjectMapper mapper = new ObjectMapper();
            ChatModelClientFactory clients = new ChatModelClientFactory(new OpenAiCompatibleClient(mapper), null);
            V1LlmGatewayService formal = new V1LlmGatewayService(null, clients, mapper);
            LlmRuntimeConfig config = new LlmRuntimeConfig();
            config.setBaseUrl(server.url("/").toString());
            config.setApiKey(UUID.randomUUID().toString());
            ReviewBatchExecutor executor = new ReviewBatchExecutor(promptBuilderService, formal, parser, budgetService);
            when(promptBuilderService.build(any(), any(), any(Integer.class), any(Integer.class), any()))
                .thenReturn(new ReviewPromptPayload());
            ReviewExecutionBatch single = batch("u1");
            ReviewExecutionContext context = new ReviewExecutionContext();
            if ("COMPACT".equals(expected)) {
                executor.execute(1L, 2L, context, Collections.singletonList(single), config);
                verify(promptBuilderService).build(context, single, 1, 1, ReviewPromptMode.COMPACT);
                assertEquals(2, server.getRequestCount());
            } else {
                DomainException failure = assertThrows(DomainException.class,
                    () -> executor.execute(1L, 2L, context, Collections.singletonList(single), config));
                assertEquals(expected, failure.getCode());
                assertFalse(failure.getMessage().contains(marker));
                assertEquals(1, server.getRequestCount());
            }
        }
    }

    @Test
    void shouldSplitBeforeProviderCallWhenRequestBodyExceedsBudget() {
        ReviewBatchExecutor executor = new ReviewBatchExecutor(promptBuilderService, gatewayService, parser, budgetService);
        ReviewExecutionBatch batch = batch("u1", "u2");
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setModelName("model");
        config.setMaxTokens(8192);
        ReviewPromptPayload fullPrompt = new ReviewPromptPayload();
        ReviewPromptPayload leftPrompt = new ReviewPromptPayload();
        ReviewPromptPayload rightPrompt = new ReviewPromptPayload();
        ChatCompletionResponse left = response("stop", "left");
        ChatCompletionResponse right = response("stop", "right");
        when(budgetService.maxRequestBodyBytes()).thenReturn(200);
        when(promptBuilderService.build(any(), any(), any(Integer.class), any(Integer.class), any()))
            .thenReturn(fullPrompt, leftPrompt, rightPrompt);
        when(gatewayService.requestBodyBytes(config, fullPrompt)).thenReturn(201L);
        when(gatewayService.requestBodyBytes(config, leftPrompt)).thenReturn(100L);
        when(gatewayService.requestBodyBytes(config, rightPrompt)).thenReturn(100L);
        when(gatewayService.review(config, leftPrompt)).thenReturn(left);
        when(gatewayService.review(config, rightPrompt)).thenReturn(right);
        when(parser.parse(left)).thenReturn(new ReviewSummary());
        when(parser.parse(right)).thenReturn(new ReviewSummary());

        List<ReviewBatchOutput> outputs = executor.execute(1L, 2L, new ReviewExecutionContext(),
            Collections.singletonList(batch), config);

        assertEquals(2, outputs.size());
        verify(gatewayService, times(0)).review(config, fullPrompt);
        verify(gatewayService).review(config, leftPrompt);
        verify(gatewayService).review(config, rightPrompt);
    }

    private ReviewExecutionBatch batch(String... keys) {
        ReviewExecutionBatch batch = new ReviewExecutionBatch();
        for (String key : keys) {
            ReviewSemanticUnit unit = new ReviewSemanticUnit();
            unit.setUnitKey(key);
            unit.setFilePath(key + ".java");
            batch.add(unit);
        }
        return batch;
    }

    private ChatCompletionResponse response(String finishReason, String content) {
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("model");
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent(content);
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setFinishReason(finishReason);
        choice.setMessage(message);
        response.setChoices(Arrays.asList(choice));
        return response;
    }
}
