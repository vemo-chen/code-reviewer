package com.vemo.codereview.review.engine.v1.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.llm.client.ChatModelClient;
import com.vemo.codereview.llm.model.ChatCompletionRequest;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.ChatModelClientFactory;
import com.vemo.codereview.llm.service.LlmConfigResolverService;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class V1LlmGatewayServiceTest {
    @Test
    void v1SizesAndSendsOnlyCurrentContextAtTheModelLimit() throws Exception {
        LlmConfigResolverService resolver = mock(LlmConfigResolverService.class);
        ChatModelClientFactory factory = mock(ChatModelClientFactory.class);
        ChatModelClient client = mock(ChatModelClient.class);
        ObjectMapper mapper = new ObjectMapper();
        LlmRuntimeConfig config = new LlmRuntimeConfig();
        config.setMaxTokens(8192);
        config.setProviderType("OPENAI_COMPATIBLE");
        when(resolver.resolve(1L)).thenReturn(config);
        when(factory.getClient(config.getProviderType())).thenReturn(client);

        ReviewPromptPayload prompt = new ReviewPromptPayload();
        prompt.setOutputTokenLimit(1024);
        prompt.setUserPrompt("Review");
        ReviewPromptPayload.PromptFilePayload file = new ReviewPromptPayload.PromptFilePayload();
        file.setFilePath("A.java");
        file.setChangeType("MODIFY");
        file.setDiffChunks(Collections.singletonList("+a();"));
        ReviewCodeSnippet current = new ReviewCodeSnippet();
        current.setTitle("method");
        current.setStartLine(5);
        current.setEndLine(5);
        current.setContent("a();");
        file.setContextSnippets(Collections.singletonList(current));
        file.setRelatedSnippets(Collections.singletonList(current));
        file.setOldContentStatus("OK");
        prompt.setFiles(Collections.singletonList(file));

        V1LlmGatewayService v1 = new V1LlmGatewayService(resolver, factory, mapper);
        long bytes = v1.requestBodyBytes(config, prompt);
        v1.review(1L, prompt);
        ArgumentCaptor<ChatCompletionRequest> request = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(client).chatCompletion(request.capture(), same(config));
        assertEquals(8192, request.getValue().getMaxTokens());
        assertEquals(bytes, mapper.writeValueAsBytes(request.getValue()).length);
        assertEquals("Review\n\nFile: A.java\nChange Type: MODIFY\nChunk 1:\n+a();\n"
            + "Context Status: null\nSemantic Context:\nSnippet: method, lines 5-5\na();\n\n",
            request.getValue().getMessages().get(1).getContent());

        LlmGatewayService v2 = new LlmGatewayService(resolver, factory, mapper);
        assertTrue(v2.requestBodyBytes(config, prompt) > bytes);
        assertEquals(1024, prompt.getOutputTokenLimit());
    }
}
