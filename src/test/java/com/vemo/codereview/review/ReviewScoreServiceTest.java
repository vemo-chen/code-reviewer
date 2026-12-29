package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ReviewResponseParser;
import com.vemo.codereview.review.service.ReviewScoreService;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewScoreServiceTest {

    @Test
    void shouldApplyHardRuleDeductionOnlyOnceForSameProblemTypeAcrossFiles() {
        ReviewCommentDraft first = new ReviewCommentDraft();
        first.setCategory("Project hard rule");
        first.setSeverity("HIGH");
        first.setMessage("Data class annotation violation");
        first.setFilePath("a.java");

        ReviewCommentDraft second = new ReviewCommentDraft();
        second.setCategory("Project hard rule");
        second.setSeverity("HIGH");
        second.setMessage("Data class annotation violation");
        second.setFilePath("b.java");

        ReviewCommentDraft third = new ReviewCommentDraft();
        third.setCategory("Project hard rule");
        third.setSeverity("MEDIUM");
        third.setMessage("Bean injection convention violation");
        third.setFilePath("c.java");

        ReviewSummary summary = new ReviewSummary();
        summary.setSuggestedScore(90);
        summary.setComments(Arrays.asList(first, second, third));

        ReviewScoreService service = new ReviewScoreService();
        service.applyScores(summary);

        assertEquals(Integer.valueOf(10), summary.getDeductionScore());
        assertEquals(Integer.valueOf(80), summary.getFinalScore());
        assertEquals("模型建议分: 90；命中 1 个高级项目硬性规则问题，扣 6 分；命中 1 个中级项目硬性规则问题，扣 4 分；最终得分: 80",
            summary.getScoreReason());
    }

    @Test
    void shouldScoreParsedChineseAndLegacyCategoriesOncePerProblemWithoutChangingDisplayLabels() {
        ReviewSummary summary = parseAndScore(
            "{\"filePath\":\"a.java\",\"line\":4,\"category\":\"项目硬性规范\",\"severity\":\"high\",\"message\":\"禁止使用 @Data\"},"
            + "{\"filePath\":\"b.java\",\"line\":7,\"category\":\"project_hard_rule\",\"severity\":\"HIGH\",\"message\":\"禁止使用@Data\"},"
            + "{\"filePath\":\"c.java\",\"line\":3,\"category\":\"项目硬性规则\",\"severity\":\"low\",\"message\":\"禁止字段注入\"}");

        assertEquals("项目硬性规范", summary.getComments().get(0).getCategory());
        assertEquals("Project hard rule", summary.getComments().get(1).getCategory());
        assertEquals("项目硬性规则", summary.getComments().get(2).getCategory());
        assertEquals(Integer.valueOf(8), summary.getDeductionScore());
        assertEquals(Integer.valueOf(82), summary.getFinalScore());
        assertEquals("模型建议分: 90；命中 1 个高级项目硬性规则问题，扣 6 分；命中 1 个低级项目硬性规则问题，扣 2 分；最终得分: 82",
            summary.getScoreReason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pRoJect Hard Rule", "Project_Hard_Rule", "hard_rule", "HARD_RULES", "项目硬性规范", "项目硬性规则"})
    void shouldRecognizeExactHardRuleAliases(String category) {
        ReviewSummary summary = parseAndScore("{\"filePath\":\"a.java\",\"line\":1,\"severity\":\"HIGH\","
            + "\"category\":\"" + category + "\",\"message\":\"禁止使用 @Data\"}");

        assertEquals(Integer.valueOf(6), summary.getDeductionScore());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NOT_HARD_RULE", "HARD_RULE_HINT", "Project hard rule suggestion", "非项目硬性规范", "可维护性"})
    void shouldNotDeductForSubstringsOrHardRuleNamesInMessages(String category) {
        ReviewSummary summary = parseAndScore("{\"filePath\":\"a.java\",\"line\":1,\"severity\":\"HIGH\","
            + "\"category\":\"" + category + "\",\"message\":\"建议补充项目硬性规范\"}");

        assertEquals(Integer.valueOf(0), summary.getDeductionScore());
        assertEquals(Integer.valueOf(90), summary.getFinalScore());
    }

    @Test
    void shouldDeductTheHighestConfirmedSeverityOnceRegardlessOfFileOrder() {
        String low = "{\"filePath\":\"a.java\",\"line\":1,\"category\":\"项目硬性规范\","
            + "\"message\":\"禁止使用 @Data\",\"severity\":\"LOW\"}";
        String high = "{\"filePath\":\"b.java\",\"line\":2,\"category\":\"HARD_RULE\","
            + "\"message\":\"禁止使用@Data\",\"severity\":\"HIGH\"}";
        String pending = "{\"filePath\":\"c.java\",\"line\":3,\"category\":\"Project hard rule\","
            + "\"message\":\"禁止使用@Data\",\"severity\":\"CRITICAL\",\"evidenceType\":\"NEEDS_CONFIRMATION\"}";

        ReviewSummary first = parseAndScore(low + "," + high + "," + pending);
        ReviewSummary reversed = parseAndScore(pending + "," + high + "," + low);

        assertEquals(Integer.valueOf(6), first.getDeductionScore());
        assertEquals(Integer.valueOf(84), first.getFinalScore());
        assertEquals("模型建议分: 90；命中 1 个高级项目硬性规则问题，扣 6 分；最终得分: 84", first.getScoreReason());
        assertEquals(first.getFinalScore(), reversed.getFinalScore());
        assertEquals(first.getScoreReason(), reversed.getScoreReason());
    }

    @Test
    void shouldExcludeUnconfirmedHardRulesFromDeductionsAndReason() {
        ReviewSummary summary = parseAndScore(
            "{\"filePath\":\"a.java\",\"line\":2,\"category\":\"HARD_RULE\",\"message\":\"待确认\",\"evidenceType\":\"needs_confirmation\"},"
            + "{\"filePath\":\"b.java\",\"line\":0,\"category\":\"项目硬性规范\",\"message\":\"缺少位置\"}");

        assertEquals(Integer.valueOf(0), summary.getDeductionScore());
        assertEquals("模型建议分: 90；未命中项目硬性规则扣分；最终得分: 90", summary.getScoreReason());
    }

    private ReviewSummary parseAndScore(String comments) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent("{\"suggestedScore\":90,\"comments\":[" + comments + "]}");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setChoices(Collections.singletonList(choice));
        ReviewSummary summary = new ReviewResponseParser(new ObjectMapper()).parse(response);
        new ReviewScoreService().applyScores(summary);
        return summary;
    }
}
