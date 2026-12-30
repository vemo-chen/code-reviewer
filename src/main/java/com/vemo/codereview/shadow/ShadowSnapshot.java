package com.vemo.codereview.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.AggregatedReviewOutput;
import com.vemo.codereview.review.model.ReviewSummary;
import java.nio.charset.StandardCharsets;

/** Only validated new-side evidence belongs in the stored V2 comparison. */
public final class ShadowSnapshot {
    static final int MAX_BYTES = 2 * 1024 * 1024;

    private ShadowSnapshot() {
    }

    /** Preserve the original report if optional snippets would push it past the queue's snapshot limit. */
    public static void withOptionalCode(ObjectMapper mapper, AggregatedReviewOutput output, Runnable enrich) {
        ReviewSummary summary = output.getSummary();
        if (summary.getComments() == null || summary.getComments().isEmpty()) return;
        ReviewSummary original = mapper.convertValue(summary, ReviewSummary.class);
        enrich.run();
        try {
            if (encode(mapper, summary).getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES) return;
        } catch (JsonProcessingException ignored) {
            // The queue will still validate and serialize the original summary.
        }
        output.setSummary(original);
    }

    public static String encode(ObjectMapper mapper, ReviewSummary summary) throws JsonProcessingException {
        ObjectNode result = mapper.valueToTree(summary);
        for (JsonNode node : result.path("comments")) {
            if (!node.isObject()) continue;
            ObjectNode comment = (ObjectNode) node;
            comment.remove("existingCode");
            comment.remove("commentHash");
            if (!comment.hasNonNull("verifiedCurrentCode")) {
                comment.remove("codeStartLine");
                comment.remove("codeEndLine");
            }
        }
        return mapper.writeValueAsString(result);
    }
}
