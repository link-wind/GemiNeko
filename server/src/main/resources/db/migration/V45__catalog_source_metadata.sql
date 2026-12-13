-- 兼容已经保存来源简介和地区约束的早期部署。
ALTER TABLE external_catalog_items
    ADD COLUMN IF NOT EXISTS source_summary text NOT NULL DEFAULT '';
ALTER TABLE manga_catalog_items
    ADD COLUMN IF NOT EXISTS source_summary text NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS summary_bangumi_subject_id bigint;

UPDATE manga_catalog_items
   SET region = 'UNKNOWN', region_rank = 5, region_confidence = 0
 WHERE region <> 'UNKNOWN' AND region_confidence < 20;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'manga_catalog_items'::regclass
                   AND conname = 'chk_manga_catalog_region_evidence') THEN
        ALTER TABLE manga_catalog_items ADD CONSTRAINT chk_manga_catalog_region_evidence
            CHECK (region = 'UNKNOWN' OR region_confidence >= 20);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = 'manga_catalog_items'::regclass
                   AND conname = 'manga_catalog_summary_bangumi_check') THEN
        ALTER TABLE manga_catalog_items ADD CONSTRAINT manga_catalog_summary_bangumi_check
            CHECK (summary_bangumi_subject_id IS NULL OR
                   (summary_bangumi_subject_id > 0 AND btrim(source_summary) <> ''));
    END IF;
END $$;
