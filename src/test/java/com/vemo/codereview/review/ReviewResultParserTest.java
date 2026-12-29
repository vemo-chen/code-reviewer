package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.llm.model.ChatCompletionResponse;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.service.ReviewResponseParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReviewResultParserTest {

    @Test
    void shouldParseReviewJsonIntoNormalizedSummary() {
        ChatCompletionResponse response = new ChatCompletionResponse();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setRole("assistant");
        message.setContent("{"
            + "\"suggestedScore\":88,"
            + "\"summary\":\"Found 2 issues\","
            + "\"briefSummary\":\"Found 2 issues requiring attention\","
            + "\"riskLevel\":\"high\","
            + "\"advice\":\"Fix before merge\","
            + "\"comments\":[{"
            + "\"filePath\":\"src/main/java/com/example/ReviewService.java\","
            + "\"line\":18,"
            + "\"severity\":\"critical\","
            + "\"category\":\"NULL_POINTER\","
            + "\"message\":\"Potential null dereference\","
            + "\"suggestion\":\"Add null check\""
            + "}]"
            + "}");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setIndex(0);
        choice.setMessage(message);
        response.setChoices(Collections.singletonList(choice));

        ReviewResponseParser parser = new ReviewResponseParser(new ObjectMapper());
        ReviewSummary summary = parser.parse(response);

        assertEquals(Integer.valueOf(88), summary.getSuggestedScore());
        assertEquals("Found 2 issues", summary.getSummary());
        assertEquals("Found 2 issues requiring attention", summary.getBriefSummary());
        assertEquals("HIGH", summary.getRiskLevel());
        assertEquals("Fix before merge", summary.getAdvice());
        assertEquals(1, summary.getComments().size());
        assertEquals("CRITICAL", summary.getComments().get(0).getSeverity());
        assertEquals("src/main/java/com/example/ReviewService.java", summary.getComments().get(0).getFilePath());
        assertNotNull(summary.getComments().get(0).getCommentHash());
    }

    @Test
    void shouldParseJsonWrappedInMarkdownCodeFence() {
        ChatCompletionResponse response = new ChatCompletionResponse();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setRole("assistant");
        message.setContent("```json\n"
            + "{\n"
            + "  \"suggestedScore\": 91,\n"
            + "  \"summary\": \"MonitorConfig has a hard-rule issue\",\n"
            + "  \"briefSummary\": \"MonitorConfig needs changes before merge\",\n"
            + "  \"riskLevel\": \"MEDIUM\",\n"
            + "  \"comments\": [\n"
            + "    {\n"
            + "      \"filePath\": \"code/mas-core/src/main/java/com/vemo/mas/service/aggregate/unified/model/MonitorConfig.java\",\n"
            + "      \"line\": 13,\n"
            + "      \"severity\": \"HIGH\",\n"
            + "      \"category\": \"Project hard rule\",\n"
            + "      \"message\": \"Data classes should use the expected annotations\",\n"
            + "      \"suggestion\": \"Use Getter and Setter\"\n"
            + "    }\n"
            + "  ]\n"
            + "}\n"
            + "```");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setIndex(0);
        choice.setMessage(message);
        response.setChoices(Collections.singletonList(choice));

        ReviewResponseParser parser = new ReviewResponseParser(new ObjectMapper());
        ReviewSummary summary = parser.parse(response);

        assertEquals(Integer.valueOf(91), summary.getSuggestedScore());
        assertEquals("MonitorConfig needs changes before merge", summary.getBriefSummary());
        assertEquals("MEDIUM", summary.getRiskLevel());
        assertEquals(1, summary.getComments().size());
        assertEquals(Integer.valueOf(13), summary.getComments().get(0).getLine());
        assertEquals("HIGH", summary.getComments().get(0).getSeverity());
    }

    @Test
    void shouldThrowTruncatedErrorWhenFinishReasonIsLength() {
        ChatCompletionResponse response = new ChatCompletionResponse();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setRole("assistant");
        message.setContent("{\"suggestedScore\":72,\"summary\":\"truncated\"");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setIndex(0);
        choice.setFinishReason("length");
        choice.setMessage(message);
        response.setChoices(Collections.singletonList(choice));

        ReviewResponseParser parser = new ReviewResponseParser(new ObjectMapper());
        DomainException exception = assertThrows(DomainException.class, () -> parser.parse(response));

        assertEquals("REVIEW_RESULT_TRUNCATED", exception.getCode());
    }

    @Test
    void shouldRepairUnescapedQuotesInsideModelJsonStringValues() {
        ChatCompletionResponse response = new ChatCompletionResponse();
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setRole("assistant");
        message.setContent("{"
            + "\"suggestedScore\":99,"
            + "\"summary\":\"本次提交添加了\"测试push事件\"的描述。\","
            + "\"briefSummary\":\"类注释\"测试push事件\"与类功能不符。\","
            + "\"riskLevel\":\"LOW\","
            + "\"comments\":[{"
            + "\"filePath\":\"src/main/java/com/dxf/generate/utils/GeoUtil.java\","
            + "\"line\":5,"
            + "\"severity\":\"LOW\","
            + "\"category\":\"可维护性\","
            + "\"message\":\"新增的类注释\"测试push事件\"与类的实际功能无关。\","
            + "\"suggestion\":\"修改为描述类功能的注释，例如\"地理坐标计算工具类\"。\","
            + "\"suggestedCode\":\"/**\n * 地理坐标计算工具类\n */\""
            + "}]"
            + "}");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setIndex(0);
        choice.setMessage(message);
        response.setChoices(Collections.singletonList(choice));

        ReviewResponseParser parser = new ReviewResponseParser(new ObjectMapper());
        ReviewSummary summary = parser.parse(response);

        assertEquals(Integer.valueOf(99), summary.getSuggestedScore());
        assertEquals("本次提交添加了\"测试push事件\"的描述。", summary.getSummary());
        assertEquals("类注释\"测试push事件\"与类功能不符。", summary.getBriefSummary());
        assertEquals("LOW", summary.getRiskLevel());
        assertEquals(1, summary.getComments().size());
        assertEquals("新增的类注释\"测试push事件\"与类的实际功能无关。",
            summary.getComments().get(0).getMessage());
        assertEquals("/**\n * 地理坐标计算工具类\n */",
            summary.getComments().get(0).getSuggestedCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"comments\":null}", "{\"comments\":\"[]\"}", "{\"comments\":{}}",
        "{\"comments\":[null]}", "{\"comments\":[\"invalid\"]}"})
    void shouldRejectMissingOrMalformedComments(String json) {
        DomainException failure = assertThrows(DomainException.class, () -> parse(json));

        assertEquals("REVIEW_RESULT_PARSE_ERROR", failure.getCode());
    }

    @Test
    void shouldNotExposeExistingCodeInParseFailures() {
        String invalid = "{\"comments\":[{\"existingCode\":\"privateSourceMarker();\",broken}]}";

        DomainException failure = assertThrows(DomainException.class, () -> parse(invalid));

        assertEquals("REVIEW_RESULT_PARSE_ERROR", failure.getCode());
        assertFalse(failure.getMessage().contains("privateSourceMarker"));
    }

    @Test
    void shouldAcceptExplicitEmptyComments() {
        assertEquals(0, parse("{\"comments\":[]}").getComments().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "0", "-3", "\"3\"", "1.2", "2147483648"})
    void shouldRequireConfirmationWhenLineIsNotAPositiveInteger(String line) {
        ReviewCommentDraft comment = parse("{\"comments\":[{\"filePath\":\"A.java\",\"message\":\"检查位置\","
            + "\"line\":" + line + ",\"codeStartLine\":-1,\"codeEndLine\":0,\"evidenceType\":\"DIFF_WITH_CONTEXT\"}]}")
            .getComments().get(0);

        assertNull(comment.getLine());
        assertNull(comment.getCodeStartLine());
        assertNull(comment.getCodeEndLine());
        assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
    }

    @Test
    void shouldUseOnlyEvidenceTypesFromTheReviewContract() {
        ReviewSummary summary = parse("{\"comments\":["
            + "{\"filePath\":\"A.java\",\"message\":\"旧格式\",\"line\":1},"
            + "{\"filePath\":\"A.java\",\"message\":\"无效依据\",\"line\":2,\"evidenceType\":\"unknown\"},"
            + "{\"filePath\":\"A.java\",\"message\":\"缺少行号\"},"
            + "{\"filePath\":\"A.java\",\"message\":\"上下文\",\"line\":3,\"evidenceType\":\"diff_with_context\"}]}");

        assertEquals("DIFF_ONLY", summary.getComments().get(0).getEvidenceType());
        assertEquals("NEEDS_CONFIRMATION", summary.getComments().get(1).getEvidenceType());
        assertEquals("NEEDS_CONFIRMATION", summary.getComments().get(2).getEvidenceType());
        assertEquals("DIFF_WITH_CONTEXT", summary.getComments().get(3).getEvidenceType());
    }

    private ReviewSummary parse(String json) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent(json);
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setChoices(Collections.singletonList(choice));
        return new ReviewResponseParser(new ObjectMapper()).parse(response);
    }
}
