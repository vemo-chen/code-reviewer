package com.vemo.codereview.review.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.With;

import java.util.List;

@Getter
@Setter
public class ReviewPromptPayload {

    private String systemPrompt;
    private String userPrompt;
    private String reviewBackground;
    private List<PromptFilePayload> files;
    @JsonIgnore
    private Integer outputTokenLimit;

    public Integer effectiveMaxTokens(Integer modelLimit) {
        if (outputTokenLimit == null || outputTokenLimit <= 0) return modelLimit;
        if (modelLimit == null || modelLimit <= 0) return outputTokenLimit;
        return Math.min(modelLimit, outputTokenLimit);
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    public static class PromptFilePayload {
        private String filePath;
        private String changeType;
        @With
        private List<String> diffChunks;
        private String contextStatus;
        private String skipReason;
        private List<String> riskHints;
        private List<ReviewCodeSnippet> contextSnippets;
        private String oldPath;
        private String oldRef;
        private String oldContentStatus;
        private List<ReviewCodeSnippet> oldSnippets;
        private List<ReviewCodeSnippet> relatedSnippets;
        private Boolean contextTruncated;
    }
}
