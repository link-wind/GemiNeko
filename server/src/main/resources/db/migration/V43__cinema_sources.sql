-- 影视专区 Phase 1：独立 MacCMS V10 / MoonTV 兼容片源配置与测活记录表

CREATE TABLE cinema_sources (
    id              uuid         PRIMARY KEY,
    source_key      varchar(64)  NOT NULL UNIQUE,
    name            varchar(120) NOT NULL,
    api_url         text         NOT NULL,
    detail_url      text         NOT NULL DEFAULT '',
    is_adult        boolean      NOT NULL DEFAULT false,
    enabled         boolean      NOT NULL DEFAULT true,
    priority        integer      NOT NULL DEFAULT 100,
    last_checked_at timestamptz,
    last_status     varchar(16)  NOT NULL DEFAULT 'UNKNOWN',
    last_latency_ms integer,
    last_error      text         NOT NULL DEFAULT '',
    created_at      timestamptz  NOT NULL DEFAULT now(),
    updated_at      timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT chk_cinema_source_key CHECK (source_key ~ '^[a-z0-9][a-z0-9_-]{0,63}$'),
    CONSTRAINT chk_cinema_source_name CHECK (btrim(name) <> ''),
    CONSTRAINT chk_cinema_source_api_url CHECK (api_url ~ '^https?://'),
    CONSTRAINT chk_cinema_source_detail_url CHECK (detail_url = '' OR detail_url ~ '^https?://'),
    CONSTRAINT chk_cinema_source_priority CHECK (priority >= 0 AND priority <= 10000),
    CONSTRAINT chk_cinema_source_last_status CHECK (last_status IN ('UNKNOWN', 'OK', 'FAILED')),
    CONSTRAINT chk_cinema_source_latency CHECK (last_latency_ms IS NULL OR last_latency_ms >= 0)
);

CREATE INDEX idx_cinema_sources_enabled_priority
    ON cinema_sources (enabled, is_adult, priority ASC, created_at ASC);
