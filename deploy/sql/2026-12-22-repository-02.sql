-- Only after ALL writers, webhook handlers and workers use repository-aware routing.
ALTER TABLE project_profile DROP INDEX uk_project_profile_gitlab_id,
    ADD KEY idx_project_profile_gitlab_id (source_platform, gitlab_project_id);
