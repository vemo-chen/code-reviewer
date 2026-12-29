package com.vemo.codereview.platform.gitlab.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@JsonIgnoreProperties(ignoreUnknown = true)
public class GitLabChangesPayload {

    private Long id;
    private Long iid;
    private String title;
    private String sha;
    @JsonProperty("diff_refs")
    private DiffRefs diffRefs;
    @JsonProperty("target_branch")
    private String targetBranch;
    private Boolean overflow;
    @JsonProperty("changes_count")
    private String changesCount;
    // A missing file list must remain distinguishable from a genuine empty diff.
    private List<Change> changes;

    @Getter
    @Setter
    public static class DiffRefs {
        @JsonProperty("base_sha")
        private String baseSha;
        @JsonProperty("start_sha")
        private String startSha;
        @JsonProperty("head_sha")
        private String headSha;
    }

    @Getter
    @Setter
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Change {
        @JsonProperty("old_path")
        private String oldPath;

        @JsonProperty("new_path")
        private String newPath;

        @JsonProperty("a_mode")
        private String aMode;

        @JsonProperty("b_mode")
        private String bMode;

        private String diff;

        @JsonProperty("new_file")
        private Boolean newFile;

        @JsonProperty("deleted_file")
        private Boolean deletedFile;

        @JsonProperty("renamed_file")
        private Boolean renamedFile;

        @JsonProperty("generated_file")
        private Boolean generatedFile;

        private Boolean collapsed;

        @JsonProperty("too_large")
        private Boolean tooLarge;

        public boolean hasSuppressedDiff() {
            return Boolean.TRUE.equals(collapsed) || Boolean.TRUE.equals(tooLarge);
        }

        public boolean hasRenameOrModeChange() {
            if (Boolean.TRUE.equals(newFile) || Boolean.TRUE.equals(deletedFile)) {
                return false;
            }
            return Boolean.TRUE.equals(renamedFile) || (aMode != null && !aMode.isEmpty()
                && bMode != null && !bMode.isEmpty() && !aMode.equals(bMode));
        }
    }
}
