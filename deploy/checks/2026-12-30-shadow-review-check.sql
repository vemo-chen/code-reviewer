-- Read only. Run after 2026-12-30-shadow-review.sql in the selected application schema.
SELECT DATABASE() AS schema_name, VERSION() AS mysql_version;
SELECT TABLE_NAME, ENGINE, TABLE_COLLATION
FROM information_schema.TABLES
WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('review_shadow_project','review_shadow_task');
SHOW CREATE TABLE review_shadow_project;
SHOW CREATE TABLE review_shadow_task;

-- On a main schema the next query returns zero rows. Never drop unexpected columns automatically.
SELECT TABLE_NAME, COLUMN_NAME
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('project_profile','code_review_task')
  AND COLUMN_NAME='review_engine';

SELECT g.project_id, g.enabled, g.sample_rate, g.round_no, g.start_result_id,
       g.scan_result_id, g.rescan_floor_id, g.rescan_result_id, g.rescan_at, g.updated_at
FROM review_shadow_project g ORDER BY g.id DESC LIMIT 100;

SELECT project_id, round_no, status, COUNT(*) AS samples, SUM(retry_count) AS retries,
       MIN(created_at) AS oldest, MAX(updated_at) AS newest
FROM review_shadow_task
WHERE created_at >= CURRENT_TIMESTAMP - INTERVAL 1 DAY
GROUP BY project_id, round_no, status ORDER BY newest DESC LIMIT 100;

-- Expect no rows apart from transient expired leases awaiting recovery.
SELECT s.id, s.project_id, s.original_result_id, s.status, s.lease_until, s.retry_count
FROM review_shadow_task s LEFT JOIN review_shadow_project g ON g.id=s.shadow_project_id
WHERE (s.status IN ('PENDING','RUNNING') AND
       (g.id IS NULL OR g.enabled<>1 OR g.project_id<>s.project_id OR g.round_no<>s.round_no
        OR s.original_result_id<=g.start_result_id))
   OR (s.status='RUNNING' AND (s.execution_token IS NULL OR s.lease_until IS NULL OR s.lease_until<=NOW()))
   OR (s.status='SUCCESS' AND (s.shadow_result_json IS NULL OR s.common_count IS NULL OR s.pending_count IS NULL))
ORDER BY s.id DESC LIMIT 100;
