package com.vemo.codereview.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.ReviewSummary;

/** Only validated new-side evidence belongs in the stored V2 comparison. */
public final class ShadowSnapshot {
    static final int MAX_BYTES = 2 * 1024 * 1024;

    private ShadowSnapshot() {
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
