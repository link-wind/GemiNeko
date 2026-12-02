## 1. 模型配置化与同模型隔离

- [x] 1.1 在 `MangaShelfProperties.Embedding`、`application.yml`、`compose.yaml`、`deploy/compose.multi.yaml` 中新增 `model-name` 配置并将默认模型切换至 `multilingual-e5-small`（384 维，MIT 协议）
- [x] 1.2 更新 `SearchDocumentSyncService`、`HybridDocumentSearchService`、`IndexBuildHandler`、`SearchService`、`RetrievalRepository` 从配置读取当前模型标识，确保结构化检索与 OCR 语义检索均严格按 `embedding_model` 隔离
- [x] 1.3 更新 `.gitattributes` 与 `docs/deploy-server.md` 的 LFS 模型清单说明，并在完成对比验证后清理旧 `e5-small-v2` 模型文件

## 2. 无答案相关性门限与候选池 IDF 重排

- [x] 2.1 在 `HybridDocumentSearchService` 实现跨语言自适应向量门限 `VectorGate`（绝对余弦底线 + 候选池下四分位峰值突出度），并补充单元测试覆盖正常命中、无答案拦截与小样本保底边界
- [x] 2.2 在 `LightweightReranker` 将词元覆盖率升级为候选池 IDF 加权覆盖率，并补充稀缺词排序与 `VectorGate` 单测

## 3. 真实容器对照评测、文档同步与归档

- [x] 3.1 更新 `HybridSearchBenchmarkIT` 适配新模型与配置，在真实 PostgreSQL 18 容器上运行全量 80 条 test 盲测 + 26 条中文留出集 + 权限/排除回归测试，采集完整指标与错例对比
- [x] 3.2 运行全量后端测试（单测 + IT），更新 `openspec/specs/content-retrieval/spec.md` 的 `Purpose`、追加 `docs/DESIGN.md` 第 25.7 节与 `README.md` 实测数据，写入 `docs/validation/upgrade-multilingual-embedding-and-rerank.md` 并归档变更
