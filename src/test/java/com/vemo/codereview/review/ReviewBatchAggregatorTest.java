package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewBatchOutput;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ReviewBatchAggregator;
import com.vemo.codereview.review.service.ReviewScoreService;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class ReviewBatchAggregatorTest {

    @Test
    void shouldAggregateWorstScoreRiskUniqueCommentsAndUsage() throws Exception {
        ReviewBatchAggregator aggregator = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper());

        AggregatedReviewOutput output = aggregator.aggregate(Arrays.asList(
            output(1, 90, "LOW", "hash-a", 10, 2, 5, "a"),
            output(2, 70, "HIGH", "hash-a", 20, 3, 7, "b"),
            output(3, 80, "MEDIUM", "hash-b", 30, 4, 9, "c")));

        assertEquals(Integer.valueOf(70), output.getSummary().getSuggestedScore());
        assertEquals("HIGH", output.getSummary().getRiskLevel());
        assertEquals(2, output.getSummary().getComments().size());
        assertEquals(Integer.valueOf(60), output.getInputTokens());
        assertEquals(Integer.valueOf(9), output.getOutputTokens());
        assertEquals(Long.valueOf(21), output.getLatencyMs());
        assertTrue(new ObjectMapper().readTree(output.getRawResponse()).isArray());
    }

    @Test
    void shouldLimitRawTraceByUtf8BytesWithoutBreakingJson() throws Exception {
        ReviewBatchAggregator aggregator = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper());
        String content = String.join("", Collections.nCopies(30000, "中😀"));

        AggregatedReviewOutput output = aggregator.aggregate(Arrays.asList(
            output(1, 90, "LOW", "a", 1, 1, 1, content),
            output(2, 80, "MEDIUM", "b", 1, 1, 1, content)));

        assertTrue(output.getRawResponse().getBytes(StandardCharsets.UTF_8).length <= 60000);
        assertTrue(new ObjectMapper().readTree(output.getRawResponse()).toString().contains("truncated"));
    }

    @Test
    void limitsDiagnosticsEvenWhenContentIsEmptyWithoutChangingInput() throws Exception {
        ReviewBatchOutput batch = output(1, 92, "LOW", "same", 1, 2, 3, "");
        batch.getInvestigationTrace().addAll(Collections.nCopies(3000, "VERDICT VERIFY C1 CONFIRM"));
        ReviewBatchAggregator aggregator = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper());
        String raw = aggregator.aggregate(Collections.singletonList(batch)).getRawResponse();
        assertTrue(raw.getBytes(StandardCharsets.UTF_8).length <= 60000);
        assertTrue(new ObjectMapper().readTree(raw).get(0).get("truncated").asBoolean());
        assertTrue(raw.contains("TRACE_TRUNCATED"));
        assertEquals(3000, batch.getInvestigationTrace().size());
    }

    @Test
    void attributesCrossBatchDuplicatesAfterChoosingTheFinalWinner() {
        ReviewBatchOutput pending = output(1, 90, "HIGH", "same", 0, 0, 1, "");
        ReviewBatchOutput winner = output(2, 90, "HIGH", "same", 0, 0, 1, "");
        pending.getSummary().getComments().get(0).setEvidenceType("NEEDS_CONFIRMATION");
        pending.getSummary().getComments().get(0).setInvestigationId(3);
        winner.getSummary().getComments().get(0).setInvestigationId(1);
        pending.getInvestigationTrace().add("C3 UNCERTAIN");
        winner.getInvestigationTrace().add("C1 CONFIRM");
        ReviewBatchAggregator aggregator = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper());
        for (AggregatedReviewOutput result : Arrays.asList(aggregator.aggregate(Arrays.asList(pending, winner)),
            aggregator.aggregate(Arrays.asList(winner, pending)))) {
            assertTrue(result.getRawResponse().contains("AGGREGATE C3 DUPLICATE"));
            assertTrue(result.getRawResponse().contains("AGGREGATE C1 RETAINED"));
        }
        assertEquals(1, pending.getInvestigationTrace().size());
    }

    @Test
    void shouldNotTreatUnconfirmedClaimsAsRiskAdviceOrRuleDeductions() {
        ReviewBatchOutput batch = output(1, 87, "CRITICAL", "待确认的风险", 10, 5, 6, "raw");
        ReviewCommentDraft pending = batch.getSummary().getComments().get(0);
        pending.setSeverity("CRITICAL");
        pending.setCategory("项目硬性规范");
        pending.setEvidenceType("NEEDS_CONFIRMATION");

        ReviewSummary summary = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper())
            .aggregate(Collections.singletonList(batch)).getSummary();

        assertEquals(1, summary.getComments().size());
        assertEquals("LOW", summary.getRiskLevel());
        assertEquals(Integer.valueOf(87), summary.getSuggestedScore());
        assertEquals(Integer.valueOf(0), summary.getDeductionScore());
        assertEquals(Integer.valueOf(87), summary.getFinalScore());
        assertTrue(summary.getBriefSummary().contains("待确认"));
        assertFalse(summary.getSummary().contains("summary-1"));
        assertFalse(summary.getAdvice().contains("advice-1"));
    }

    @Test
    void shouldUseOnlyConfirmedEvidenceFromMixedBatchAndKeepScoresAndUsage() {
        ReviewBatchOutput batch = output(1, 91, "CRITICAL", "待确认", 10, 5, 6, "raw");
        ReviewCommentDraft pending = batch.getSummary().getComments().get(0);
        pending.setSeverity("CRITICAL");
        pending.setCategory("项目硬性规范");
        pending.setEvidenceType("NEEDS_CONFIRMATION");
        ReviewCommentDraft confirmed = new ReviewCommentDraft();
        confirmed.setMessage("字段注入违反项目规范");
        confirmed.setSuggestion("改为构造器注入");
        confirmed.setCategory("项目硬性规范");
        confirmed.setSeverity("MEDIUM");
        confirmed.setEvidenceType("DIFF_ONLY");
        batch.getSummary().setComments(Arrays.asList(pending, confirmed));

        AggregatedReviewOutput aggregate = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper())
            .aggregate(Arrays.asList(batch, output(2, 94, "LOW", "另一条", 5, 2, 1, "raw2")));
        ReviewSummary summary = aggregate.getSummary();

        assertEquals(Integer.valueOf(15), aggregate.getInputTokens());
        assertEquals(3, summary.getComments().size());
        assertEquals("MEDIUM", summary.getRiskLevel());
        assertEquals(Integer.valueOf(91), summary.getSuggestedScore());
        assertEquals(Integer.valueOf(4), summary.getDeductionScore());
        assertEquals(Integer.valueOf(87), summary.getFinalScore());
        assertTrue(summary.getBriefSummary().contains("待确认"));
        assertTrue(summary.getSummary().contains(confirmed.getMessage()));
        assertTrue(summary.getAdvice().contains(confirmed.getSuggestion()));
        assertFalse(summary.getSummary().contains("summary-1"));
        assertFalse(summary.getAdvice().contains("advice-1"));
    }

    @Test
    void shouldPreferConfirmedEvidenceForTheSameCommentInEitherBatchOrder() {
        ReviewBatchOutput pending = output(1, 90, "CRITICAL", "same", 1, 2, 3, "a");
        pending.getSummary().getComments().get(0).setEvidenceType("NEEDS_CONFIRMATION");
        ReviewBatchOutput confirmed = output(2, 91, "MEDIUM", "same", 1, 2, 3, "b");
        confirmed.getSummary().getComments().get(0).setEvidenceType("DIFF_ONLY");
        ReviewBatchAggregator aggregator = new ReviewBatchAggregator(new ReviewScoreService(), new ObjectMapper());

        for (AggregatedReviewOutput result : Arrays.asList(aggregator.aggregate(Arrays.asList(pending, confirmed)),
            aggregator.aggregate(Arrays.asList(confirmed, pending)))) {
            assertEquals(1, result.getSummary().getComments().size());
            assertEquals("DIFF_ONLY", result.getSummary().getComments().get(0).getEvidenceType());
            assertEquals("MEDIUM", result.getSummary().getRiskLevel());
            assertEquals("summary-2", result.getSummary().getSummary());
        }
    }

    private ReviewBatchOutput output(int index, int score, String risk, String hash,
                                     int input, int completion, long latency, String content) {
        ReviewCommentDraft comment = new ReviewCommentDraft();
        comment.setFilePath("src/A.java");
        comment.setLine(index);
        comment.setCategory("General");
        comment.setMessage(hash);
        comment.setCommentHash(hash);
        ReviewSummary summary = new ReviewSummary();
        summary.setSuggestedScore(score);
        summary.setRiskLevel(risk);
        summary.setSummary("summary-" + index);
        summary.setBriefSummary("brief-" + index);
        summary.setAdvice("advice-" + index);
        summary.setComments(Collections.singletonList(comment));
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("model");
        ChatCompletionResponse.Usage usage = new ChatCompletionResponse.Usage();
        usage.setPromptTokens(input);
        usage.setCompletionTokens(completion);
        response.setUsage(usage);
        ReviewBatchOutput output = new ReviewBatchOutput();
        output.setBatchIndex(index);
        output.setSummary(summary);
        output.setResponse(response);
        output.setLatencyMs(latency);
        output.setRawContent(content);
        return output;
    }
}
