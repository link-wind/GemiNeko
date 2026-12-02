## Context

动机见 `proposal.md`。本变更依据 [DESIGN.md](../../../docs/DESIGN.md) 第 15.3、15.5、21.2 节与 [benchmark-and-optimize-hybrid-search.md](../../../docs/validation/benchmark-and-optimize-hybrid-search.md) 第 6 节的改进路径，解决中文语义召回坍缩、无答案强行返回噪声与重排词频偏差三个已记录短板。

## Goals / Non-Goals

**Goals:**
- 在不改动 `vector(384)` 表结构与 HNSW 索引的前提下，升级为支持中日英 100 种语言的本地 ONNX 384 维模型 `multilingual-e5-small`。
- 让模型名称可配置并在结构化检索与 OCR 语义检索两条路径上严格按模型名隔离。
- 引入跨语言自适应的向量相关性门限，显著降低无答案查询的假阳性返回，同时不误伤中英文正例及小规模受限过滤查询。
- 在 `LightweightReranker` 中用候选池 IDF 覆盖率替换等权覆盖率，零额外 SQL 开销。

**Non-Goals:**
- 不引入外部收费 Embedding API 或独立重排交叉编码器（遵守 DESIGN 15.5）。
- 不为自然语言否定短语（如“不要足球”）编写规则解析器；显式排除继续走 `excludeTerms` 结构化字段（DESIGN 25.5）。
- 不修改现有 120 条 `queries.json` 与 26 条 `chinese-holdout.json` 的标注内容。

## Decisions

### D1：模型选型与配置化隔离（`Xenova/multilingual-e5-small` INT8 量化版）
- **来源与许可**：基于 `intfloat/multilingual-e5-small` 导出的 `Xenova/multilingual-e5-small`（MIT 许可证），使用 `onnx/model_quantized.onnx`（113 MB，SHA-256 `f80102d3...`）与 `tokenizer.json`（16.2 MB，SHA-256 `0b44a9d7...`）。
- **兼容性实测**：Spring AI 2.0.2 `TransformersEmbeddingModel` 可直接离线加载（输入 `input_ids` / `attention_mask` / `token_type_ids`，输出 `last_hidden_state`），输出维度严格为 384，保留 `query: ` / `passage: ` 前缀约定，单文档嵌入耗时约 `7.75 ms`（快于原 FP32 `e5-small-v2` 的约 `11.2 ms`）。
- **配置项**：在 `MangaShelfProperties.Embedding` 新增 `modelName`（环境变量 `MANGASHELF_EMBEDDING_MODEL_NAME`，默认 `multilingual-e5-small`）。`SearchDocumentSyncService`、`HybridDocumentSearchService`、`IndexBuildHandler`、`SearchService` 与 `RetrievalRepository.searchChunksSemantic` 均读取配置模型名，实现模型切换时的严格零混用隔离。
- **Git LFS**：`.gitattributes` 改为追踪 `server/models/*.onnx` 与 `server/models/*-tokenizer.json`，完成新旧模型实测对照后移除旧 `e5-small-v2.onnx` 与 `tokenizer.json`。

### D2：跨语言自适应无答案门限（候选池峰值突出度）
- **实测依据**（在 40 条 `dev` 集 + 8 条独立合成中英文 OOD 查询上采样，未触碰 `test` 与 `chinese-holdout`）：
  - `multilingual-e5-small` 在中文与英文上的无关余弦基线不同（英文无关约 `0.74`，中文无关约 `0.83–0.84`），固定高余弦阈值会误杀英文正例，固定低余弦阈值无法拦截中文 OOD。
  - 在 40 条候选池中，以池内下四分位（`baseline = score[floor(0.75 * N)]`）近似背景余弦基线：8 条独立 OOD 查询的 `top1 - med40` 全落在 `0.0057–0.0162`，而 `dev` 集 39 条命中查询的 `top1 - med40` 介于 `0.0249–0.0833`。
- **过滤规则**（封装为 `HybridDocumentSearchService.VectorGate` 配置记录，便于 `SearchOptions` 注入与单测）：
  1. 绝对底线：剔除 `score < minAbsoluteScore`（默认 `0.72`）的候选。
  2. 分布门限：仅当原始候选池大小 `>= minPoolSize`（默认 `10`，避免小库或过滤后文档稀少时误杀）时计算背景基线 `baseline = raw.get((int) (raw.size() * 0.75))`：
     - 若 `top1 - baseline < minPeakMargin`（默认 `0.022`），判定无显著语义命中，返回空向量候选列表。
     - 否则保留满足 `score >= baseline + minCandidateMargin`（默认 `0.008`）的有效语义候选，滤除尾部背景噪声。
  3. 融合影响：当向量候选为空时，`VECTOR` 返回空列表；`HYBRID_RRF` 与 `HYBRID_RERANK` 仅保留字面候选（字面也为空时整条查询干净返回空列表）。

### D3：候选池 IDF 加权覆盖率与权重校准
- 在 `LightweightReranker.rerank` 中预先统计候选池 $N$ 篇文档上每个 query token 的文档频率 $\text{df}(t)$，按平滑 IDF 公式计算：
  $$\text{idf}(t) = \ln\left(1 + \frac{N + 1}{\text{df}(t) + 1}\right)$$
  将等权覆盖率替换为 $\sum_{t \in q \cap d} \text{idf}(t) / \sum_{t \in q} \text{idf}(t)$，使稀缺区分词（如 `运动`）权重高于高频通用词（如 `校园`/`青春`）。
- 同步在 `dev` 集上复核 `LightweightReranker.Weights.DEFAULT`，结合强化的多语言向量分数微调 `vectorWeight`（默认从 `0.10` 调优至 `0.20`，同时保持 `exactTitleWeight` 与 `tokenCoverageWeight` 确保精确标题与错字不退化）。

## Risks / Trade-offs

- [线上升级后需重建既有向量] → `embedding_model` 过滤会隔离旧的 `e5-small-v2` 向量，部署升级后管理员需调用一次 `POST /api/v1/admin/search-documents/sync?embed=true` 重建；重建前字面检索与站点常规访问完全不受影响。
- [极端大面积主题命中超过候选池 75% 时 `baseline` 可能偏高] → 当 `candidateLimit = 40` 时，只有超过 30 篇高度同质高分文档才会抬高 `p75`；如确有超大同主题库，可通过 `SearchOptions` 调大 `candidateMultiplier` 或微调 `minPeakMargin`。
- [INT8 量化相比 FP32 存在极微小精度差异] → 通过 `HybridSearchBenchmarkIT` 在 80 条 test 集与 26 条中文留出集上做真实指标对比，实测数据决定最终验收结论。
