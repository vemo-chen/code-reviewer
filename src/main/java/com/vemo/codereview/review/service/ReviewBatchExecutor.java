package com.vemo.codereview.review.service;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptMode;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class ReviewBatchExecutor {
    private final PromptBuilderService promptBuilderService;
    private final LlmGatewayService gatewayService;
    private final ReviewResponseParser responseParser;
    private final ReviewContextBudgetService budgetService;
    private final ReviewCommentLocator commentLocator;

    public ReviewBatchExecutor(PromptBuilderService promptBuilderService, LlmGatewayService gatewayService,
                               ReviewResponseParser responseParser, ReviewContextBudgetService budgetService,
                               ReviewCommentLocator commentLocator) {
        this.promptBuilderService = promptBuilderService;
        this.gatewayService = gatewayService;
        this.responseParser = responseParser;
        this.budgetService = budgetService;
        this.commentLocator = commentLocator;
    }

    public List<ReviewBatchOutput> execute(Long taskId, Long projectId, ReviewExecutionContext context,
                                           List<ReviewExecutionBatch> batches, LlmRuntimeConfig runtimeConfig) {
        return execute(taskId, projectId, context, batches, runtimeConfig, null);
    }

    public List<ReviewBatchOutput> execute(Long taskId, Long projectId, ReviewExecutionContext context,
                                          List<ReviewExecutionBatch> batches, LlmRuntimeConfig runtimeConfig,
                                          ReviewInvestigationService.Session investigation) {
        List<ReviewBatchOutput> result = new ArrayList<ReviewBatchOutput>();
        for (int index = 0; index < batches.size(); index++) {
            result.addAll(executeRecovering(taskId, context, batches.get(index), new BatchCalls(runtimeConfig),
                index + 1, batches.size(), String.valueOf(index + 1), 0, investigation));
        }
        for (int index = 0; index < result.size(); index++) result.get(index).setBatchIndex(index + 1);
        return result;
    }

    private List<ReviewBatchOutput> executeRecovering(Long taskId, ReviewExecutionContext context,
                                                       ReviewExecutionBatch batch, BatchCalls calls,
                                                       int index, int total, String batchPath, int splitDepth,
                                                       ReviewInvestigationService.Session investigation) {
        try {
            return Collections.singletonList(executeOnce(taskId, context, batch, calls,
                ReviewPromptMode.NORMAL, index, total, batchPath, splitDepth, investigation));
        } catch (DomainException ex) {
            if (!isSplittableFailure(ex)) throw ex;
            if (batch.getUnits().size() > 1) {
                ReviewExecutionBatch.Split split = batch.splitHalf();
                List<ReviewBatchOutput> result = new ArrayList<ReviewBatchOutput>();
                result.addAll(executeRecovering(taskId, context, split.getLeft(), calls,
                    index, total, batchPath + ".1", splitDepth + 1, investigation));
                result.addAll(executeRecovering(taskId, context, split.getRight(), calls,
                    index, total, batchPath + ".2", splitDepth + 1, investigation));
                return result;
            }
            if (isInputSizeFailure(ex)) {
                if (!batch.isContextOmitted() && (!batch.getIncludedSnippets().isEmpty() || investigation != null)) {
                    // Retry with the complete hunk. The optional declaration can be much larger than the change.
                    return executeRecovering(taskId, context, batch.withoutContext(), calls,
                        index, total, batchPath + ".diff", splitDepth, investigation);
                }
                throw new DomainException("REVIEW_SINGLE_UNIT_REQUEST_TOO_LARGE",
                    "Single review unit exceeded the configured LLM request body limit");
            }
            try {
                return Collections.singletonList(executeOnce(taskId, context, batch, calls,
                    ReviewPromptMode.COMPACT, index, total, batchPath + ".compact", splitDepth, investigation));
            } catch (DomainException compact) {
                if (isSplittableFailure(compact)) {
                    throw new DomainException("REVIEW_SINGLE_UNIT_OUTPUT_TRUNCATED",
                        "Single review unit exceeded the configured model output limit");
                }
                throw compact;
            }
        }
    }

    private boolean isSplittableFailure(DomainException ex) {
        return "REVIEW_RESULT_TRUNCATED".equals(ex.getCode()) || isInputSizeFailure(ex);
    }

    private boolean isInputSizeFailure(DomainException ex) {
        if ("REVIEW_REQUEST_BODY_TOO_LARGE".equals(ex.getCode()) || "LLM_INPUT_TOO_LARGE".equals(ex.getCode())) {
            return true;
        }
        // Legacy clients report HTTP status in a generic provider error.
        return "LLM_API_ERROR".equals(ex.getCode()) && ex.getMessage() != null
            && ex.getMessage().startsWith("LLM request failed with status 413");
    }

    private ReviewBatchOutput executeOnce(Long taskId, ReviewExecutionContext context, ReviewExecutionBatch batch,
                                          BatchCalls calls, ReviewPromptMode mode,
                                          int index, int total, String batchPath, int splitDepth,
                                          ReviewInvestigationService.Session investigation) {
        ReviewPromptPayload prompt = promptBuilderService.build(context, batch, index, total, mode);
        long started = System.nanoTime();
        ReviewBatchOutput output;
        if (investigation != null) {
            output = investigation.review(prompt, !batch.isContextOmitted() && mode == ReviewPromptMode.NORMAL,
                turn -> complete(taskId, batch, calls, mode, batchPath, splitDepth, turn));
        } else {
            ChatCompletionResponse response = complete(taskId, batch, calls, mode, batchPath, splitDepth, prompt);
            if (ReviewResponseParser.isLengthTruncated(response)) {
                throw new DomainException("REVIEW_RESULT_TRUNCATED", "Model response reached max output tokens");
            }
            output = new ReviewBatchOutput();
            output.setSummary(responseParser.parse(response));
            commentLocator.validate(output.getSummary(), prompt);
            output.setResponse(response);
            output.setRawContent(response == null ? null : response.getFirstContent());
        }
        output.setLatencyMs((System.nanoTime() - started) / 1_000_000L);
        calls.settle(output);
        return output;
    }

    private ChatCompletionResponse complete(Long taskId, ReviewExecutionBatch batch, BatchCalls calls,
                                            ReviewPromptMode mode, String batchPath, int splitDepth,
                                            ReviewPromptPayload prompt) {
        LlmRuntimeConfig config = calls.config;
        long requestBodyBytes = gatewayService.requestBodyBytes(config, prompt);
        int maxRequestBodyBytes = budgetService.maxRequestBodyBytes();
        if (maxRequestBodyBytes > 0 && requestBodyBytes > maxRequestBodyBytes) {
            log.warn("review batch request body exceeds budget. taskId={}, model={}, batchPath={}, unitCount={}, "
                    + "promptMode={}, requestBodyBytes={}, maxRequestBodyBytes={}, splitDepth={}",
                taskId, config.getModelName(), batchPath, batch.getUnits().size(), mode,
                requestBodyBytes, maxRequestBodyBytes, splitDepth);
            throw new DomainException("REVIEW_REQUEST_BODY_TOO_LARGE",
                "Review request body exceeds configured LLM request body limit");
        }
        ChatCompletionResponse response = gatewayService.review(config, prompt);
        calls.record(response);
        String finishReason = finishReason(response);
        log.info("review batch finished. taskId={}, model={}, maxTokens={}, batchPath={}, unitCount={}, "
                + "promptMode={}, finishReason={}, inputTokens={}, outputTokens={}, splitDepth={}",
            taskId, config.getModelName(), prompt.effectiveMaxTokens(config.getMaxTokens()), batchPath, batch.getUnits().size(), mode,
            finishReason, inputTokens(response), outputTokens(response), splitDepth);
        return response;
    }

    // A split discards the parent output, but its model calls have already been billed.
    private static final class BatchCalls {
        private final LlmRuntimeConfig config;
        private int input;
        private int output;

        BatchCalls(LlmRuntimeConfig config) {
            this.config = config;
        }

        void record(ChatCompletionResponse response) {
            input += tokens(inputTokens(response));
            output += tokens(outputTokens(response));
        }

        void settle(ReviewBatchOutput result) {
            // Aggregation counts the primary response separately. Charge overhead once, on the next successful leaf.
            result.setAdditionalInputTokens(input - tokens(inputTokens(result.getResponse())));
            result.setAdditionalOutputTokens(output - tokens(outputTokens(result.getResponse())));
            input = output = 0;
        }

        private int tokens(Integer value) {
            return value == null ? 0 : value;
        }
    }

    private String finishReason(ChatCompletionResponse response) {
        return response == null || response.getChoices() == null || response.getChoices().isEmpty()
            || response.getChoices().get(0) == null ? null : response.getChoices().get(0).getFinishReason();
    }
    private static Integer inputTokens(ChatCompletionResponse response) { return response == null || response.getUsage() == null ? null : response.getUsage().getPromptTokens(); }
    private static Integer outputTokens(ChatCompletionResponse response) { return response == null || response.getUsage() == null ? null : response.getUsage().getCompletionTokens(); }
}
