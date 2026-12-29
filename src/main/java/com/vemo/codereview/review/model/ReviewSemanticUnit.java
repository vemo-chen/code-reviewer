package com.vemo.codereview.review.model;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class ReviewSemanticUnit {
    private String unitKey;
    private String filePath;
    private String changeType;
    private String diff;
    private List<ReviewCodeSnippet> contextSnippets = new ArrayList<>();
    private List<ReviewCodeSnippet> oldSnippets = new ArrayList<>();
    private List<ReviewCodeSnippet> relatedSnippets = new ArrayList<>();
    private List<String> riskHints;
}
