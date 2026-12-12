-- 影视专区 Phase 2：扩展统一收藏支持第 4 类目标 cinema，并新增服务端影视观看进度表（含版本乐观锁）。

ALTER TABLE favorites
    ADD COLUMN IF NOT EXISTS cinema_source_key text,
    ADD COLUMN IF NOT EXISTS cinema_vod_id     text,
    ADD COLUMN IF NOT EXISTS cinema_title      text,
    ADD COLUMN IF NOT EXISTS cinema_cover_url  text;

-- 动态查找并替换 V24 的匿名三选一 CHECK 约束，升级为命名四选一约束（兼容存量库与全新库）。
DO $$
DECLARE
    con_name text;
BEGIN
    FOR con_name IN
        SELECT c.conname
          FROM pg_constraint c
         WHERE c.conrelid = 'favorites'::regclass
           AND c.contype = 'c'
           AND pg_get_constraintdef(c.oid) LIKE '%work_id%'
           AND pg_get_constraintdef(c.oid) LIKE '%catalog_item_id%'
           AND c.conname <> 'favorites_single_target_chk'
    LOOP
        EXECUTE format('ALTER TABLE favorites DROP CONSTRAINT %I', con_name);
    END LOOP;

    IF NOT EXISTS (
        SELECT 1
          FROM pg_constraint
         WHERE conrelid = 'favorites'::regclass
           AND conname = 'favorites_single_target_chk'
    ) THEN
        ALTER TABLE favorites
            ADD CONSTRAINT favorites_single_target_chk CHECK (
                (work_id IS NOT NULL)::int
                + ((manga_source IS NOT NULL AND manga_source <> ''
                    AND manga_id IS NOT NULL AND manga_id <> ''))::int
                + (catalog_item_id IS NOT NULL)::int
                + ((cinema_source_key IS NOT NULL AND cinema_source_key <> ''
                    AND cinema_vod_id IS NOT NULL AND cinema_vod_id <> ''))::int = 1
            );
    END IF;

    IF NOT EXISTS (
        SELECT 1
          FROM pg_constraint
         WHERE conrelid = 'favorites'::regclass
           AND conname = 'favorites_cinema_meta_chk'
    ) THEN
        ALTER TABLE favorites
            ADD CONSTRAINT favorites_cinema_meta_chk CHECK (
                ((cinema_source_key IS NULL) = (cinema_vod_id IS NULL))
                AND (cinema_source_key IS NULL OR btrim(cinema_source_key) <> '')
                AND (cinema_vod_id IS NULL OR btrim(cinema_vod_id) <> '')
                AND (cinema_title IS NULL OR cinema_vod_id IS NOT NULL)
                AND (cinema_cover_url IS NULL OR cinema_vod_id IS NOT NULL)
            );
    END IF;
END $$;

CREATE UNIQUE INDEX IF NOT EXISTS favorites_cinema_key
    ON favorites (user_id, cinema_source_key, cinema_vod_id)
    WHERE cinema_vod_id IS NOT NULL;

-- 服务端影视观看进度：以 (user_id, source_key, vod_id) 为主键，支持 expectedVersion 乐观锁。
-- 刻意不建对 cinema_sources 的级联删除外键，避免管理员维护或替换片源时误删个人观看历史。
CREATE TABLE IF NOT EXISTS cinema_watch_progress (
    user_id       uuid        NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    source_key    text        NOT NULL CHECK (btrim(source_key) <> ''),
    vod_id        text        NOT NULL CHECK (btrim(vod_id) <> ''),
    title         text        NOT NULL CHECK (btrim(title) <> ''),
    cover_url     text,
    line_index    int         NOT NULL DEFAULT 0 CHECK (line_index >= 0),
    line_name     text,
    ordinal       int         NOT NULL DEFAULT 1 CHECK (ordinal >= 1),
    episode_label text,
    position_ms   bigint      NOT NULL DEFAULT 0 CHECK (position_ms >= 0),
    duration_ms   bigint      CHECK (duration_ms IS NULL OR duration_ms >= 0),
    version       int         NOT NULL DEFAULT 1 CHECK (version >= 1),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, source_key, vod_id)
);

CREATE INDEX IF NOT EXISTS idx_cinema_watch_progress_recent
    ON cinema_watch_progress (user_id, updated_at DESC);
