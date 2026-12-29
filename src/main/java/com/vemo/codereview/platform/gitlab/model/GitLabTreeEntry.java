package com.vemo.codereview.platform.gitlab.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class GitLabTreeEntry {
    private String type;
    private String mode;
    private String path;

    public boolean isRegularBlob() {
        return "blob".equals(type) && (mode == null || "100644".equals(mode) || "100755".equals(mode));
    }
}
