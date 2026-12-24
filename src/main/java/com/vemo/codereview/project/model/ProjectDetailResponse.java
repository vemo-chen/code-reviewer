package com.vemo.codereview.project.model;

import java.util.Date;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class ProjectDetailResponse {

    private Long id;
    private String projectKey;
    private String projectName;
    private String sourcePlatform;
    private Long gitlabProjectId;
    private String gitlabProjectUrl;
    private boolean apiTokenConfigured;
    private String reviewBranches;
    private String excludedReviewBranches;
    private Long ownerUserId;
    private Long templateId;
    private String templateName;
    private String supportedFileExtensions;
    private Long llmModelId;
    private Boolean aiReviewEnabled;
    private Boolean reviewContextEnabled;
    private Boolean gitlabNoteEnabled;
    private Boolean wecomNotifyEnabled;
    private boolean wecomWebhookConfigured;
    private String promptContent;
    private Boolean active;
    private Date createdAt;
    private Date updatedAt;
}
