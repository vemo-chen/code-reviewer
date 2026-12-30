package com.vemo.codereview.llm.client;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.model.ChatCompletionRequest;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class OpenAiCompatibleClient implements ChatModelClient {

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final ObjectMapper objectMapper;

    @Autowired
    public OpenAiCompatibleClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public ChatCompletionResponse chatCompletion(ChatCompletionRequest request, LlmRuntimeConfig runtimeConfig) {
        return send(request, runtimeConfig, false);
    }

    public ChatCompletionResponse chatCompletionForV1(ChatCompletionRequest request, LlmRuntimeConfig runtimeConfig) {
        return send(request, runtimeConfig, true);
    }

    private ChatCompletionResponse send(ChatCompletionRequest request, LlmRuntimeConfig runtimeConfig, boolean formal) {
        try {
            if (log.isDebugEnabled()) {
                log.debug("llm request summary. model={}, maxTokens={}",
                    request == null ? null : request.getModel(),
                    request == null ? null : request.getMaxTokens());
            }
            OkHttpClient okHttpClient = buildClient(runtimeConfig);
            Request httpRequest = new Request.Builder()
                .url(getChatCompletionsUrl(runtimeConfig))
                .header("Authorization", "Bearer " + runtimeConfig.getApiKey())
                .header("Content-Type", "application/json")
                .post(RequestBody.create(objectMapper.writeValueAsString(request), JSON))
                .build();

            try (Response response = okHttpClient.newCall(httpRequest).execute()) {
                if (!response.isSuccessful()) {
                    String code = formal ? formalErrorCode(response)
                        : isInputLimit(response) ? "LLM_INPUT_TOO_LARGE" : "LLM_API_ERROR";
                    throw new DomainException(code, "LLM request failed with status " + response.code());
                }
                if (response.body() == null) {
                    throw new DomainException("LLM_EMPTY_RESPONSE", "LLM response body is empty");
                }
                return objectMapper.readValue(response.body().string(), ChatCompletionResponse.class);
            }
        } catch (IOException ex) {
            throw new DomainException("LLM_IO_ERROR", "Failed to call LLM provider");
        }
    }

    // V1 used the full error text for split and compact decisions. Only the classification leaves this client.
    private String formalErrorCode(Response response) {
        if (response.code() == 413) return "LLM_INPUT_TOO_LARGE";
        try {
            return classifyV1Error(response.body() == null ? null : response.body().string());
        } catch (IOException unreadable) {
            return "LLM_API_ERROR";
        }
    }

    public static String classifyV1Error(String text) {
        String message = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (message.contains("context") || message.contains("prompt") || message.contains("input")
            || message.contains("413") || message.contains("requesttoolarge")
            || message.contains("too large") || message.contains("exceeds maximum")) {
            return "LLM_INPUT_TOO_LARGE";
        }
        return message.contains("token") || message.contains("length") ? "LLM_OUTPUT_TOO_LARGE" : "LLM_API_ERROR";
    }

    private boolean isInputLimit(Response response) {
        if (response.code() == 413) return true;
        if (response.code() != 400 && response.code() != 422) return false;
        // The error body may echo source code. Classify a bounded prefix and never propagate the text.
        try {
            String body = response.peekBody(4096L).string().toLowerCase(Locale.ROOT);
            return body.contains("context_length_exceeded") || body.contains("maximum context length")
                || body.contains("context window exceeded") || body.contains("prompt is too long")
                || body.contains("input is too long") || body.contains("too many input tokens")
                || body.contains("requesttoolarge") || body.contains("request body too large");
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static OkHttpClient buildClient(LlmRuntimeConfig runtimeConfig) {
        int timeoutMs = runtimeConfig.getTimeoutMs() == null ? 30000 : runtimeConfig.getTimeoutMs();
        return new OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build();
    }

    private String getBaseUrl(LlmRuntimeConfig runtimeConfig) {
        String url = runtimeConfig.getBaseUrl();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private String getChatCompletionsUrl(LlmRuntimeConfig runtimeConfig) {
        String baseUrl = getBaseUrl(runtimeConfig);
        if (baseUrl.endsWith("/v1")) {
            return baseUrl + "/chat/completions";
        }
        return baseUrl + "/v1/chat/completions";
    }
}
