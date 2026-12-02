-- 目录中有唯一归属的作品，其旧观看进度沿用目录键。保留原作品行供回滚核对。
WITH work_catalog AS (
    SELECT work_id, (array_agg(id))[1] AS catalog_item_id
    FROM external_catalog_items
    WHERE work_id IS NOT NULL
    GROUP BY work_id
    HAVING count(*) = 1
)
INSERT INTO catalog_watch_progress AS current_progress
    (user_id, catalog_item_id, ordinal, episode_id, position_ms, duration_ms, version, updated_at)
SELECT p.user_id, c.catalog_item_id, p.ordinal, e.id,
       p.position_ms, p.duration_ms, p.version, p.updated_at
FROM external_watch_progress p
JOIN work_catalog c ON c.work_id = p.work_id
LEFT JOIN external_episodes e
       ON e.id = p.episode_id AND e.work_id = p.work_id AND e.ordinal = p.ordinal
ON CONFLICT (user_id, catalog_item_id, ordinal) DO UPDATE
SET episode_id = CASE WHEN EXCLUDED.updated_at > current_progress.updated_at
                      THEN EXCLUDED.episode_id ELSE current_progress.episode_id END,
    position_ms = CASE WHEN EXCLUDED.updated_at > current_progress.updated_at
                       THEN EXCLUDED.position_ms ELSE current_progress.position_ms END,
    duration_ms = CASE WHEN EXCLUDED.updated_at > current_progress.updated_at
                       THEN EXCLUDED.duration_ms ELSE current_progress.duration_ms END,
    version = greatest(current_progress.version, EXCLUDED.version) + 1,
    updated_at = greatest(current_progress.updated_at, EXCLUDED.updated_at);
