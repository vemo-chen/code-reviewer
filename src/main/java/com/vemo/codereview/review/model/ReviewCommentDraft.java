package com.vemo.codereview.review.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;
@Getter
@Setter
public class ReviewCommentDraft {

    private String filePath;
    private Integer line;
    // Review-only coordinates. Publication and snapshots always use the verified new side.
    @JsonIgnore
    private Integer oldLine;
    @JsonIgnore
    private boolean malformedLine;
    @JsonIgnore
    private String mappingStatus;
    @JsonIgnore
    private Integer investigationId;
    private String severity;
    private String category;
    private String message;
    private String suggestion;
    private String existingCode;
    // Only the locator can populate this from a verified quote or a visible new-side snippet.
    private String verifiedCurrentCode;
    private String suggestedCode;
    private Integer codeStartLine;
    private Integer codeEndLine;
    private String evidenceType;
    private String confidence;
    private String commentHash;
}
