package com.vemo.codereview.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.llm.client.ChatModelClient;
import com.vemo.codereview.llm.model.ChatCompletionRequest;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.ChatModelClientFactory;
import com.vemo.codereview.llm.service.LlmConfigResolverService;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class LlmGatewayServiceTest {
    @Test
    void stageLimitIsUsedForSizingAndSendingWithoutChangingModelConfiguration() throws Exception {
        ChatModelClientFactory factory = mock(ChatModelClientFactory.class);
        ChatModelClient client = mock(ChatModelClient.class);
        ObjectMapper mapper = new ObjectMapper();
        LlmGatewayService service = new LlmGatewayService(null, factory, mapper);
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setProviderType("OPENAI_COMPATIBLE");
        config.setMaxTokens(64000);
        when(factory.getClient(config.getProviderType())).thenReturn(client);
        ReviewPromptPayload prompt = new ReviewPromptPayload();
        prompt.setOutputTokenLimit(3072);
        long bytes = service.requestBodyBytes(config, prompt);
        service.review(config, prompt);
        assertEquals(64000, config.getMaxTokens());
        config.setMaxTokens(512);
        service.review(config, prompt);
        prompt.setOutputTokenLimit(null);
        service.review(config, prompt);
        org.mockito.ArgumentCaptor<ChatCompletionRequest> requests =
            org.mockito.ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(client, org.mockito.Mockito.times(3)).chatCompletion(requests.capture(), org.mockito.ArgumentMatchers.same(config));
        assertEquals(3072, requests.getAllValues().get(0).getMaxTokens());
        assertEquals(bytes, mapper.writeValueAsBytes(requests.getAllValues().get(0)).length);
        assertEquals(512, requests.getAllValues().get(1).getMaxTokens());
        assertEquals(512, requests.getAllValues().get(2).getMaxTokens());
    }


    @Test
    void shouldRequestJsonOutputForNonDeepSeekProvider() {
        LlmConfigResolverService resolver = mock(LlmConfigResolverService.class);
        ChatModelClientFactory factory = mock(ChatModelClientFactory.class);
        ChatModelClient client = mock(ChatModelClient.class);
        LlmGatewayService service = new LlmGatewayService(resolver, factory, new ObjectMapper());
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setProviderCode("OPENAI");
        config.setProviderType("OPENAI_COMPATIBLE");
        config.setModelName("gpt-5.5");
        config.setMaxTokens(1024);
        config.setTemperature(new BigDecimal("0.1"));
        when(factory.getClient("OPENAI_COMPATIBLE")).thenReturn(client);
        when(client.chatCompletion(any(ChatCompletionRequest.class), any(LlmRuntimeConfig.class)))
            .thenReturn(new ChatCompletionResponse());

        service.review(config, new ReviewPromptPayload());

        org.mockito.ArgumentCaptor<ChatCompletionRequest> requestCaptor =
            org.mockito.ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(client).chatCompletion(requestCaptor.capture(), org.mockito.ArgumentMatchers.same(config));
        assertEquals("json_object", requestCaptor.getValue().getResponseFormat().getType());
    }

    @Test
    void shouldEstimateSerializedRequestBodyBytes() {
        LlmConfigResolverService resolver = mock(LlmConfigResolverService.class);
        ChatModelClientFactory factory = mock(ChatModelClientFactory.class);
        LlmGatewayService service = new LlmGatewayService(resolver, factory, new ObjectMapper());
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setProviderCode("OPENAI");
        config.setProviderType("OPENAI_COMPATIBLE");
        config.setModelName("gpt-5.5");
        config.setMaxTokens(1024);
        config.setTemperature(new BigDecimal("0.1"));
        ReviewPromptPayload prompt = new ReviewPromptPayload();
        prompt.setSystemPrompt("system");
        prompt.setUserPrompt("user");

        long bytes = service.requestBodyBytes(config, prompt);

        assertTrue(bytes > "systemuser".length());
    }
}
