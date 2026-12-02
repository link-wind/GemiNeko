## Why

实测（[benchmark-and-optimize-hybrid-search.md](../../../docs/validation/benchmark-and-optimize-hybrid-search.md)、[backend-v2.md](../../../docs/validation/backend-v2.md)）显示现有本地 Embedding 模型 `e5-small-v2`（英文词表）会将大量中文字符退化为 `[UNK]`，导致 26 条中文留出查询中剧情召回仅 `2/6`；同时向量召回无相关性门限，4 条无答案查询在 `VECTOR`/`HYBRID_RRF`/`HYBRID_RERANK` 上全部返回非空噪声；轻量重排器的等权词元覆盖率也会让高频题材词压过稀缺区分词。依据 [DESIGN.md](../../../docs/DESIGN.md) 第 15.3、15.5、21.2 节，有必要在不改变 `vector(384)` 存储结构的前提下升级多语言模型、治理无答案召回并引入稀缺词加权。

## What Changes

- 将默认本地 ONNX Embedding 模型升级为 384 维多语言量化模型 `Xenova/multilingual-e5-small`（MIT 协议，113 MB ONNX + 16.2 MB SentencePiece 词表），新增可配置项 `mangashelf.embedding.model-name`，确保结构化文档与 OCR 索引均严格按当前配置模型名过滤，不混用旧模型向量。
- 为结构化检索的向量召回增加跨语言自适应无答案门限（候选池峰值相对背景基线突出度 + 绝对余弦底线，小候选池退化为保守绝对底线），在无显著语义匹配时过滤向量噪声并允许返回空结果。
- 升级 `LightweightReranker` 的词元覆盖率为候选池 IDF（逆文档频率）加权覆盖率，并基于 `dev` 集校准默认重排权重。
- 更新容器配置、Git LFS 规则、部署文档及 `HybridSearchBenchmarkIT`，完成中英文全量对照实测并产出验收记录。

## Capabilities

### New Capabilities

### Modified Capabilities

- `content-retrieval`: 增加可配置的模型标识隔离、向量召回无答案相关性门限（无显著语义命中时不强行填充无关噪声）与稀缺词加权轻量重排行为要求。

## Impact

- 影响模块：`server/src/main/java/com/mangashelf/retrieval/`、`server/src/main/java/com/mangashelf/config/MangaShelfProperties.java`、`server/src/main/resources/application.yml`、`server/models/`、`compose.yaml`、`deploy/compose.multi.yaml`、`.gitattributes`、`docs/deploy-server.md`、`docs/DESIGN.md`、`server/src/test/java/com/mangashelf/retrieval/`。
- 数据库 `vector(384)` 列与 HNSW 索引结构无需迁移；升级到新模型后，线上需执行一次管理员接口 `POST /api/v1/admin/search-documents/sync?embed=true` 重建向量（未重建前旧模型向量自动被 `embedding_model = M` 隔离，字面检索不受影响）。
