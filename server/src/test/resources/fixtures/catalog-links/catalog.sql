-- 仅导入独立验收库。漫画规则源由应用启动时加载。
BEGIN;

INSERT INTO manga_source_rules (id, name, rules)
VALUES ('fixture-catalog-link', '合成漫画源', '{
  "detail": {
    "url": "http://127.0.0.1:28242/detail.html?id={id}",
    "meta": {"title": {"select": "h1"}, "description": {"select": "p"}},
    "chapters": {"list": "[data-chapter]"}
  }
}')
ON CONFLICT (id) DO NOTHING;

INSERT INTO manga_catalog_items (id, source, source_item_id, name)
VALUES
    ('70400000-0000-0000-0000-000000000001', 'fixture-catalog-link', 'fog-train', '雾港列车'),
    ('70400000-0000-0000-0000-000000000002', 'fixture-catalog-link', 'fog-train-unrelated', '雾港列车')
ON CONFLICT (source, source_item_id) DO NOTHING;

INSERT INTO external_sources (id, name, base_url, rules)
VALUES ('70400000-0000-0000-0000-000000000010', '合成番剧源', 'http://127.0.0.1:28242', '{}')
ON CONFLICT (id) DO NOTHING;

INSERT INTO bangumi_subjects (subject_id, name, name_cn)
VALUES (7040001, '雾港列车 第一季', '雾港列车 第一季'),
       (7040002, '雾港列车 第二季', '雾港列车 第二季')
ON CONFLICT (subject_id) DO NOTHING;

INSERT INTO external_catalog_items (id, source_id, vod_id, name, category_id, play_groups, bangumi_subject_id)
VALUES
    ('70400000-0000-0000-0000-000000000011', '70400000-0000-0000-0000-000000000010',
     1, '雾港列车 第一季', 29, '[]', 7040001),
    ('70400000-0000-0000-0000-000000000012', '70400000-0000-0000-0000-000000000010',
     2, '雾港列车 第二季', 29, '[]', 7040002)
ON CONFLICT (source_id, vod_id) DO NOTHING;

COMMIT;
