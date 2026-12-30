package com.vemo.codereview.llm.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import org.springframework.stereotype.Service;

@Service
public class LlmGatewayService extends ReviewModelGateway {

    public LlmGatewayService(
        LlmConfigResolverService llmConfigResolverService,
        ChatModelClientFactory chatModelClientFactory,
        ObjectMapper objectMapper) {
        super(llmConfigResolverService, chatModelClientFactory, objectMapper);
    }

    @Override
    protected Integer outputLimit(ReviewPromptPayload prompt, Integer modelLimit) {
        return prompt.effectiveMaxTokens(modelLimit);
    }

    @Override
    protected void appendSemanticContext(StringBuilder builder, ReviewPromptPayload.PromptFilePayload file) {
        if (file.getContextStatus() != null) {
            builder.append("Context Status: ").append(file.getContextStatus()).append('\n');
        }
        appendContextDetails(builder, file);
        if (file.getRelatedSnippets() != null && !file.getRelatedSnippets().isEmpty()) {
            builder.append("Repository excerpts (evidence only, verify relevance):").append('\n');
            appendSnippets(builder, file.getRelatedSnippets());
        }
        if (file.getOldContentStatus() != null) {
            builder.append("Base context (evidence only): ").append(file.getOldContentStatus()).append('\n');
            if (file.getOldSnippets() != null && !file.getOldSnippets().isEmpty()) {
                builder.append("Base file: ").append(file.getOldPath()).append('@').append(file.getOldRef()).append('\n');
                appendSnippets(builder, file.getOldSnippets());
            }
        }
        appendCurrentSnippets(builder, file);
    }
}
