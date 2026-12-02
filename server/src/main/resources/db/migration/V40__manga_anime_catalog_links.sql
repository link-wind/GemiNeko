CREATE TABLE manga_anime_catalog_links (
    manga_catalog_item_id uuid NOT NULL REFERENCES manga_catalog_items(id) ON DELETE CASCADE,
    anime_catalog_item_id uuid NOT NULL REFERENCES external_catalog_items(id) ON DELETE CASCADE,
    evidence_note         varchar(500) NOT NULL CHECK (btrim(evidence_note) <> ''),
    created_by            uuid REFERENCES users(id) ON DELETE SET NULL,
    created_at            timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (manga_catalog_item_id, anime_catalog_item_id)
);

CREATE INDEX idx_manga_anime_catalog_links_anime
    ON manga_anime_catalog_links (anime_catalog_item_id, manga_catalog_item_id);
