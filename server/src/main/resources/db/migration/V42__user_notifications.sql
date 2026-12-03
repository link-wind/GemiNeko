CREATE TABLE user_notifications (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('CATALOG_EPISODE_UPDATED', 'WORK_CHAPTER_PUBLISHED', 'WORK_PUBLISHED')),
    target_type TEXT NOT NULL CHECK (target_type IN ('WORK', 'ANIME_CATALOG')),
    target_id UUID NOT NULL,
    title TEXT NOT NULL,
    summary TEXT NOT NULL DEFAULT '',
    dedupe_key TEXT NOT NULL,
    source_event_id UUID,
    read_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX uq_user_notifications_user_dedupe ON user_notifications (user_id, dedupe_key);
CREATE INDEX idx_user_notifications_user_created ON user_notifications (user_id, created_at DESC, id DESC);
CREATE INDEX idx_user_notifications_user_unread ON user_notifications (user_id, created_at DESC) WHERE read_at IS NULL;
