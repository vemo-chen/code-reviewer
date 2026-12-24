CREATE TABLE IF NOT EXISTS gitlab_repository (
    origin VARCHAR(300) NOT NULL,
    gitlab_project_id BIGINT NOT NULL,
    webhook_hash CHAR(64),
    legacy_webhook_hash CHAR(64),
    PRIMARY KEY (origin, gitlab_project_id)
);

-- Legacy single-project hooks keep authenticating with their original token until rotation.
-- Compatible with MySQL 5.7 (innodb_large_prefix=ON, ROW_FORMAT=DYNAMIC) and MySQL 8.0+.
-- Trim whitespace and default ports to match GitLabProjectResolver.origin.
INSERT INTO gitlab_repository (origin, gitlab_project_id, legacy_webhook_hash)
SELECT CASE
           WHEN base LIKE 'https://%:443' THEN LEFT(base, CHAR_LENGTH(base) - 4)
           WHEN base LIKE 'http://%:80' THEN LEFT(base, CHAR_LENGTH(base) - 3)
           ELSE base
       END,
       gitlab_project_id,
       SHA2(NULLIF(TRIM(BOTH ' ' FROM TRIM(BOTH '\t' FROM TRIM(BOTH '\r' FROM TRIM(BOTH '\n' FROM TRIM(gitlab_webhook_token))))), ''), 256)
FROM (
    SELECT LOWER(SUBSTRING_INDEX(u, '/', 3)) AS base,
           SUBSTRING(LOWER(SUBSTRING_INDEX(u, '/', 3)), LOCATE('://', LOWER(SUBSTRING_INDEX(u, '/', 3))) + 3) AS authority,
           gitlab_project_id,
           gitlab_webhook_token
    FROM (
        SELECT TRIM(BOTH ' ' FROM TRIM(BOTH '\t' FROM TRIM(BOTH '\r' FROM TRIM(BOTH '\n' FROM TRIM(gitlab_project_url))))) AS u,
               gitlab_project_id,
               gitlab_webhook_token
        FROM project_profile
        WHERE source_platform = 'gitlab'
          AND gitlab_project_id > 0
          AND gitlab_project_url IS NOT NULL
    ) AS trimmed_projects
    WHERE LOWER(u) REGEXP '^https?://([a-z0-9]([a-z0-9-]*[a-z0-9])?([.][a-z0-9]([a-z0-9-]*[a-z0-9])?)*|\\[[0-9a-f:.]+\\])(:[1-9][0-9]{0,4})?/[^?#[:space:]]+$'
) AS origins
WHERE CHAR_LENGTH(base) <= 300
  AND (LEFT(authority, 1) <> '[' OR IS_IPV6(SUBSTRING_INDEX(SUBSTRING(authority, 2), ']', 1)))
  AND CASE
          WHEN LEFT(authority, 1) = '[' AND LOCATE(']:', authority) > 0
              THEN CAST(SUBSTRING_INDEX(authority, ']:', -1) AS UNSIGNED)
          WHEN LEFT(authority, 1) <> '[' AND LOCATE(':', authority) > 0
              THEN CAST(SUBSTRING_INDEX(authority, ':', -1) AS UNSIGNED)
          ELSE 1
      END BETWEEN 1 AND 65535
ON DUPLICATE KEY UPDATE webhook_hash = webhook_hash;

-- Ensure code_review_comment deduplicates comment_hash per result_id.
-- Compatible with legacy single-column uk_review_comment_hash as well as pre-scoped uk_review_comment_result_hash.
SET @has_legacy_comment_uk := (
    SELECT COUNT(*)
    FROM (
        SELECT INDEX_NAME,
               GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS cols
        FROM INFORMATION_SCHEMA.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'code_review_comment'
          AND INDEX_NAME = 'uk_review_comment_hash'
          AND NON_UNIQUE = 0
        GROUP BY INDEX_NAME
    ) AS legacy_idx
    WHERE cols = 'comment_hash'
);

SET @has_scoped_comment_uk := (
    SELECT COUNT(*)
    FROM (
        SELECT INDEX_NAME,
               GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS cols
        FROM INFORMATION_SCHEMA.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'code_review_comment'
          AND NON_UNIQUE = 0
        GROUP BY INDEX_NAME
    ) AS scoped_idx
    WHERE cols = 'result_id,comment_hash'
);

SET @comment_idx_sql := CASE
    WHEN @has_legacy_comment_uk > 0 AND @has_scoped_comment_uk = 0
        THEN 'ALTER TABLE code_review_comment DROP INDEX uk_review_comment_hash, ADD UNIQUE KEY uk_review_comment_hash (result_id, comment_hash)'
    WHEN @has_legacy_comment_uk > 0 AND @has_scoped_comment_uk > 0
        THEN 'ALTER TABLE code_review_comment DROP INDEX uk_review_comment_hash'
    WHEN @has_scoped_comment_uk = 0
        THEN 'ALTER TABLE code_review_comment ADD UNIQUE KEY uk_review_comment_hash (result_id, comment_hash)'
    ELSE 'DO 0'
END;
PREPARE stmt_comment_idx FROM @comment_idx_sql;
EXECUTE stmt_comment_idx;
DEALLOCATE PREPARE stmt_comment_idx;

ALTER TABLE code_review_event
    ADD COLUMN mr_superseded_at_ms BIGINT AFTER mr_state,
    ADD KEY idx_event_project_object (project_id, object_type, object_id),
    ADD KEY idx_event_project_branch (project_id, object_type, submit_branch, updated_at);
