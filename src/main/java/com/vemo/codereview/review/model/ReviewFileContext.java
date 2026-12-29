package com.vemo.codereview.review.model;

import java.util.List;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class ReviewFileContext {

    private String filePath;
    private String ref;
    private String language;
    private String changeType;
    private String contentStatus;
    private String skipReason;
    private List<ReviewCodeSnippet> snippets;
    private String oldRef;
    private String oldPath;
    private String oldContentStatus;
    private List<ReviewCodeSnippet> oldSnippets;
    private List<String> riskHints;
    private Boolean truncated;
}
