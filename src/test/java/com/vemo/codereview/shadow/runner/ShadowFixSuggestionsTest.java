package com.vemo.codereview.shadow.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.llm.model.LlmRuntimeConfig;
import com.vemo.codereview.llm.service.LlmGatewayService;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShadowFixSuggestionsTest {
    private final LlmGatewayService gateway = mock(LlmGatewayService.class);
    private final ReviewContextBudgetService budget = mock(ReviewContextBudgetService.class);
    private final ShadowFixSuggestions service = new ShadowFixSuggestions(gateway, budget, new ObjectMapper());
    private final LlmRuntimeConfig model = new LlmRuntimeConfig();
    private final AggregatedReviewOutput result = new AggregatedReviewOutput();
    private final ReviewCommentDraft finding = finding();
    private final AtomicInteger checks = new AtomicInteger();
    private static final String FIX = "{\"id\":1,\"line\":8,\"suggestion\":\"校验空值\","
        + "\"suggestedCode\":\"if (a != null) a.run();\",\"message\":\"改写问题\",\"score\":0}";

    private ReviewCommentDraft finding() {
        ReviewCommentDraft item = new ReviewCommentDraft();
        item.setFilePath("A.java");
        item.setLine(8);
        item.setEvidenceType("DIFF_ONLY");
        item.setMessage("a 可能为空");
        item.setCodeStartLine(7);
        item.setCodeEndLine(9);
        item.setVerifiedCurrentCode("start();\n  a.run();\nend();");
        return item;
    }

    @BeforeEach
    void init() {
        model.setModelName("fixture");
        model.setMaxTokens(2048);
        result.setSummary(new ReviewSummary());
        result.getSummary().setFinalScore(90);
        result.getSummary().setComments(new ArrayList<>(Collections.singletonList(finding)));
        result.setInputTokens(30);
        result.setOutputTokens(40);
        result.setLatencyMs(50L);
    }

    private ChatCompletionResponse reply(String json) {
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("fixture");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent(json);
        choice.setMessage(message);
        response.setChoices(Collections.singletonList(choice));
        ChatCompletionResponse.Usage usage = new ChatCompletionResponse.Usage();
        usage.setPromptTokens(12);
        usage.setCompletionTokens(6);
        response.setUsage(usage);
        return response;
    }

    @Test
    void fillsOnlyMissingFieldsOfConfirmedFindingsAndAccountsForExtraCost() {
        ReviewCommentDraft pending = finding();
        pending.setEvidenceType("NEEDS_CONFIRMATION");
        pending.setMessage("pending marker");
        ReviewCommentDraft done = finding();
        done.setSuggestion("已有建议");
        done.setSuggestedCode("done();");
        done.setMessage("done marker");
        ReviewCommentDraft missingCode = finding();
        missingCode.setSuggestion("原建议");
        result.getSummary().getComments().addAll(Arrays.asList(pending, done, missingCode));
        when(gateway.review(eq(model), any())).thenAnswer(call -> {
            ReviewPromptPayload payload = call.getArgument(1);
            assertThat(payload.getUserPrompt()).contains("A.java", "a.run();", "原建议")
                .doesNotContain("pending marker", "done marker");
            return reply("{\"fixes\":[" + FIX + "," + FIX.replace("\"id\":1", "\"id\":2") + "]}");
        });
        service.complete(result, () -> model, 1, checks::incrementAndGet);
        assertThat(finding.getSuggestion()).isEqualTo("校验空值");
        assertThat(finding.getSuggestedCode()).isEqualTo("if (a != null) a.run();");
        assertThat(finding.getMessage()).isEqualTo("a 可能为空");
        assertThat(finding.getLine()).isEqualTo(8);
        assertThat(pending.getSuggestion()).isNull();
        assertThat(done.getSuggestedCode()).isEqualTo("done();");
        assertThat(missingCode.getSuggestion()).isEqualTo("原建议");
        assertThat(missingCode.getSuggestedCode()).isEqualTo(finding.getSuggestedCode());
        assertThat(result.getSummary().getFinalScore()).isEqualTo(90);
        assertThat(result.getInputTokens()).isEqualTo(42);
        assertThat(result.getOutputTokens()).isEqualTo(46);
        assertThat(result.getLatencyMs()).isGreaterThanOrEqualTo(50L);
        assertThat(checks.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void ignoresDuplicatesWrongLocationsTruncationAndMalformedOrForeignResponses() {
        ChatCompletionResponse wrong = reply("{\"fixes\":[" + FIX + "]}");
        wrong.setModel("other");
        ChatCompletionResponse partial = reply("{\"fixes\":[" + FIX + "]}");
        partial.getChoices().get(0).setFinishReason("length");
        when(gateway.review(eq(model), any())).thenReturn(wrong, partial, reply("broken"),
            reply("{\"fixes\":[" + FIX + "," + FIX + "]}"),
            reply("{\"fixes\":[" + FIX.replace("\"line\":8", "\"line\":7") + "]}"));
        for (int i = 0; i < 5; i++) {
            service.complete(result, () -> model, 1, () -> {});
            assertThat(finding.getSuggestedCode()).isNull();
            assertThat(finding.getSuggestion()).isNull();
        }
        assertThat(result.getOutputTokens()).isEqualTo(70);
    }

    @Test
    void noExtraCallsWhenNotEligibleOrOverBudget() {
        service.complete(result, () -> model, 0, () -> {});
        when(budget.maxRequestBodyBytes()).thenReturn(100);
        when(gateway.requestBodyBytes(eq(model), any())).thenReturn(101L);
        service.complete(result, () -> model, 1, () -> {});
        when(budget.maxRequestBodyBytes()).thenReturn(0);
        finding.setVerifiedCurrentCode(null);
        service.complete(result, () -> model, 1, () -> {});
        verify(gateway, never()).review(eq(model), any());
    }

    @Test
    void skipsInvalidRowsAndSplitsToFitActualBytesBeforeSpendingBudget() {
        finding.setCodeStartLine(12);
        result.getSummary().setComments(new ArrayList<>(Collections.nCopies(6, finding)));
        ReviewCommentDraft first = finding();
        ReviewCommentDraft second = finding();
        result.getSummary().getComments().addAll(Arrays.asList(first, second, finding()));
        when(budget.maxRequestBodyBytes()).thenReturn(1000);
        when(gateway.requestBodyBytes(eq(model), any())).thenAnswer(call -> {
            ReviewPromptPayload payload = call.getArgument(1);
            return payload.getUserPrompt().contains("\"id\":2") ? 1001L : 900L;
        });
        when(gateway.review(eq(model), any())).thenReturn(reply("{\"fixes\":[" + FIX + "]}"));
        AtomicInteger resolutions = new AtomicInteger();
        service.complete(result, () -> {
            resolutions.incrementAndGet();
            return model;
        }, 2, () -> {});
        assertThat(resolutions.get()).isEqualTo(2);
        verify(gateway, times(2)).review(eq(model), any());
        assertThat(first.getSuggestedCode()).isNotNull();
        assertThat(second.getSuggestedCode()).isNotNull();
        assertThat(result.getSummary().getComments().get(8).getSuggestedCode()).isNull();
    }

    @Test
    void ignoresUnchangedTargetAndUnchangedMultilineSlice() {
        for (String code : Arrays.asList("a.run();", "  a.run();\\nend();")) {
            when(gateway.review(eq(model), any())).thenReturn(
                reply("{\"fixes\":[" + FIX.replace("if (a != null) a.run();", code) + "]}"));
            service.complete(result, () -> model, 1, () -> {});
            assertThat(finding.getSuggestedCode()).isNull();
            assertThat(finding.getSuggestion()).isEqualTo("校验空值");
        }
    }

    @Test
    void revocationStopsOptionalRequestsWithoutLosingExistingResults() {
        service.complete(result, () -> { throw new ShadowSkippedException("revoked"); }, 1, () -> {});
        verifyNoInteractions(gateway);
        assertThat(result.getSummary().getFinalScore()).isEqualTo(90);
    }

    @Test
    void aModelFailureCannotLoseReviewButRevokedClaimMustAbort() {
        when(gateway.review(eq(model), any())).thenThrow(new IllegalStateException("private marker"));
        service.complete(result, () -> model, 1, () -> {});
        assertThat(finding.getMessage()).isEqualTo("a 可能为空");
        assertThat(finding.getSuggestedCode()).isNull();
        assertThatThrownBy(() -> service.complete(result, () -> model, 1, () -> {
            throw new ShadowSkippedException("expired");
        })).isInstanceOf(ShadowSkippedException.class);
        verify(gateway, times(1)).review(eq(model), any());
    }
}
