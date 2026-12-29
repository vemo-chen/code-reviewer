package com.vemo.codereview.review.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.util.StringUtils;

/** A batch-local join from each pass's original ordinal to the verifier id. No claim or reason text. */
final class ReviewCandidateTrace {
    private final List<Integer> original = new ArrayList<>();
    private final List<Boolean> pending = new ArrayList<>();
    private final Map<String, Integer> fileIndex = new HashMap<>();
    private final Map<ReviewCommentDraft, String> anchors = new IdentityHashMap<>();

    ReviewCandidateTrace(ReviewSummary source, ReviewPromptPayload prompt) {
        if (!ReviewExperiment.lifecycle() || source.getComments() == null) return;
        if (prompt.getFiles() != null) {
            int index = 0;
            for (ReviewPromptPayload.PromptFilePayload file : prompt.getFiles()) {
                fileIndex.merge(file.getFilePath(), ++index, (first, second) -> 0);
            }
        }
        for (ReviewCommentDraft candidate : source.getComments()) {
            original.add(candidate.getLine());
            pending.add(pending(candidate));
        }
    }

    void anchor(ReviewCommentDraft candidate, String reason, String outcome) {
        if (!original.isEmpty()) anchors.put(candidate, reason + " " + outcome);
    }

    void record(List<String> trace, String phase, ReviewSummary source, ReviewSummary merged, int start) {
        int next = start;
        for (int i = 0; i < original.size(); i++) {
            ReviewCommentDraft candidate = source.getComments().get(i);
            String status;
            // Merge appends the very same objects in pass order, keeping different issues on a shared line.
            if (next < merged.getComments().size() && merged.getComments().get(next) == candidate) {
                candidate.setInvestigationId(++next);
                status = "C" + next;
            } else if (next - start >= ReviewOmissionPass.MAX_ADDITIONS) {
                status = "LIMIT";
            } else {
                status = StringUtils.hasText(candidate.getMessage()) ? "DUPLICATE" : "EMPTY";
            }
            String mapping = candidate.getMappingStatus();
            if (mapping == null) {
                if (candidate.isMalformedLine()) mapping = "INVALID_LINE";
                else if (candidate.getLine() != null) mapping = "LOCATED";
                else mapping = original.get(i) == null ? "MISSING" : "REJECTED";
            }
            trace.add("SOURCE " + phase + " " + (i + 1) + " " + status
                + " OLD " + number(candidate.getOldLine()) + " RAW " + number(original.get(i))
                + " NEW " + number(candidate.getLine()) + " " + mapping
                + (pending.get(i) ? " INPUT_PENDING" : pending(candidate) ? " LOCATION_PENDING" : " READY")
                + " FILE " + fileIndex.getOrDefault(candidate.getFilePath(), 0));
            String detail = anchors.get(candidate);
            if (detail != null) trace.add("ANCHOR " + phase + " " + (i + 1) + " " + status + " " + detail);
        }
    }

    void rejected(List<String> trace, String phase) {
        for (int i = 0; i < original.size(); i++) {
            trace.add("SOURCE " + phase + " " + (i + 1) + " INVALID_BATCH RAW " + number(original.get(i)));
        }
    }

    static void links(List<String> trace, ReviewSummary summary) {
        if (!ReviewExperiment.lifecycle()) return;
        for (ReviewCommentDraft candidate : summary.getComments()) {
            if ("LINKED".equals(candidate.getMappingStatus())) {
                trace.add("DELETION C" + candidate.getInvestigationId()
                    + (pending(candidate) ? " UNVERIFIED" : " CITATION_REQUIRED"));
            }
        }
    }

    static void verdicts(List<String> trace, String phase, JsonNode result) {
        if (!ReviewExperiment.lifecycle() || result == null || !result.path("verdicts").isArray()) return;
        for (JsonNode row : result.path("verdicts")) {
            if (!row.path("id").isInt() || row.get("id").intValue() < 1) {
                trace.add("VERDICT " + phase + " INVALID_ID");
                continue;
            }
            String decision = row.path("decision").asText();
            if (!"CONFIRM".equals(decision) && !"REFUTE".equals(decision) && !"UNCERTAIN".equals(decision)) {
                decision = "INVALID";
            }
            trace.add("VERDICT " + phase + " C" + row.get("id").intValue() + " " + decision);
        }
    }

    private static int number(Integer value) {
        return value == null ? 0 : value;
    }

    private static boolean pending(ReviewCommentDraft candidate) {
        return "NEEDS_CONFIRMATION".equalsIgnoreCase(candidate.getEvidenceType());
    }
}
