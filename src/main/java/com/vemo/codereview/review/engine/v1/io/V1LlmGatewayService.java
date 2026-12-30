package com.vemo.codereview.review.engine.v1.io;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.llm.client.ChatModelClient;
import com.vemo.codereview.llm.client.OpenAiCompatibleClient;
import com.vemo.codereview.llm.service.ChatModelClientFactory;
import com.vemo.codereview.llm.service.LlmConfigResolverService;
import com.vemo.codereview.llm.service.ReviewModelGateway;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import org.springframework.stereotype.Service;

@Service
public class V1LlmGatewayService extends ReviewModelGateway {

    public V1LlmGatewayService(
        LlmConfigResolverService llmConfigResolverService,
        ChatModelClientFactory chatModelClientFactory,
        ObjectMapper objectMapper) {
        super(llmConfigResolverService, chatModelClientFactory, objectMapper);
    }

    @Override
    protected ChatModelClient reviewClient(ChatModelClient client) {
        if (client instanceof OpenAiCompatibleClient) {
            return ((OpenAiCompatibleClient) client)::chatCompletionForV1;
        }
        return client;
    }

    @Override
    protected Integer outputLimit(ReviewPromptPayload prompt, Integer modelLimit) {
        return modelLimit;
    }

    @Override
    protected void appendSemanticContext(StringBuilder builder, ReviewPromptPayload.PromptFilePayload file) {
        if (file.getContextStatus() == null && file.getContextSnippets() == null) {
            return;
        }
        builder.append("Context Status: ").append(file.getContextStatus()).append('\n');
        appendContextDetails(builder, file);
        appendCurrentSnippets(builder, file);
    }
}
