# content-retrieval Specification

## Purpose
TBD - created by archiving change implement-intelligent-retrieval. Update Purpose after archive.

## Requirements

### Requirement: 页级索引由所有者显式触发并完整激活

所有者 MUST 能对 READY/PUBLISHED 章节版本显式启动索引批次；批次 MUST 以
BUILDING → READY 构建，完整落库后原子 ACTIVE。索引 MUST 记录来源清单摘要与
处理版本。重复触发 MUST NOT 与既有 ACTIVE 批次混用结果。

#### Scenario: 触发索引并完成

- **WHEN** 所有者对已解析版本触发索引并等待完成
- **THEN** 批次 ACTIVE，每页存在页级文本块（无文字页如实为空），批次记录来源摘要

### Requirement: 搜索在授权范围内召回

搜索 MUST 先在授权范围内检索（owner 或 PUBLIC+PUBLISHED），结果 MUST 提供
作品/章节/页级定位。未发布版本的索引块 MUST NOT 出现在结果中。
"有动画"过滤 MUST 按页级关联实时判定。

#### Scenario: 私人素材不被检索

- **WHEN** 用户 A 对私人草稿构建索引后，用户 B 以相同关键词搜索
- **THEN** 结果不含 A 的私人内容

#### Scenario: 页级定位

- **WHEN** 搜索命中某页 OCR 文本
- **THEN** 结果含作品/章节/页序，可跳转到该页阅读

### Requirement: 语义召回与批次模型一致

语义分支 MUST 仅在配置了经验证的 Embedding 模型时可用；查询与索引 MUST 使用
同一模型与维度；不同批次的向量 MUST NOT 混合召回。未配置时入口 MUST 明确标记
不可用（503），字面检索不受影响。

#### Scenario: 模型未配置

- **WHEN** 未配置 Embedding 模型时请求语义检索
- **THEN** 返回 503 并明确说明；字面检索仍可用

### Requirement: 问答只引用服务端证据

问答 MUST 先检索并将证据以服务端证据 ID（S1…Sn）提供给模型；模型输出中引用的
ID MUST 经服务端映射回真实页面，无效 ID MUST 被丢弃。证据不足时 MUST 返回
"当前素材无法确认"并可继续展示搜索结果。素材文本 MUST 作为不可信资料处理，
问答 MUST 没有任何数据库写入权限。

#### Scenario: 无对话模型

- **WHEN** 未配置对话模型时请求问答
- **THEN** 返回 503 QA_NOT_CONFIGURED，搜索不受影响

#### Scenario: 素材中不存在的问题

- **WHEN** 提问内容无法由召回证据支持
- **THEN** 回答明确"当前素材无法确认"，不伪造引用

### Requirement: 搜索模式显式区分

全站搜索 MUST 区分 `title`（默认）与 `semantic` 两种模式。`title` 模式 MUST NOT 计算
查询向量或调用 Embedding 模型；`semantic` 模式 MUST 使用与索引一致的经验证模型。
"有动画"筛选 MUST 在两种模式下按页级关联实时生效，且前端发送的筛选参数与后端契约一致。

#### Scenario: 默认标题检索不跑模型

- **WHEN** 客户端以默认模式搜索标题且未请求语义
- **THEN** 服务端仅执行字面与标题召回，不计算查询向量，响应耗时不受模型影响

#### Scenario: 语义模式未配置模型

- **WHEN** 客户端请求 `semantic` 模式但未配置 Embedding 模型
- **THEN** 返回 503 并明确说明；字面检索仍可用

#### Scenario: 只看有动画

- **WHEN** 客户端携带"有动画"筛选搜索
- **THEN** 结果仅包含存在已发布动画页级关联的作品或页面，筛选在标题与语义模式均可生效

### Requirement: 站内结构化数据统一混合检索（零 OCR）

系统 MUST 支持在无需图片 OCR 的情况下，将站内作品、站内动画、番剧目录（聚合 Bangumi 标题、原名、标签和简介）与漫画目录同步至 `search_documents`，并支持字面（`pg_trgm`）、语义向量（`pgvector`）、RRF 混合召回与轻量重排。各召回分支 MUST 在排序及限制候选数量前，在 SQL 中过滤访问权限。站内作品和动画 MUST 以权威记录的所有者、公开状态和发布状态判断权限，非所有者仅可召回公开且在发布中的内容。外部目录使用既有的索引权限过滤。

#### Scenario: 四组检索策略均严格隔离私人内容

- **WHEN** 用户 A 的私人站内作品进入索引，用户 B 分别使用字面、向量、混合和重排策略搜索
- **THEN** 四组策略均不向用户 B 返回该作品，用户 A 仍可召回

#### Scenario: 下架后陈旧索引不再向读者召回

- **WHEN** 已公开的站内作品或动画下架或改为私有，索引仍保留公开快照
- **THEN** 访客和其他用户均无法召回该条目，其他符合查询的公开条目仍可召回

#### Scenario: 权威记录删除后陈旧索引不再召回

- **WHEN** 站内作品或动画的权威记录已经删除，索引还保留该文档
- **THEN** 所有用户的搜索均无法召回该条目

#### Scenario: 同模型向量一致性过滤

- **WHEN** 语义或混合检索使用模型 M 查询 `search_documents`
- **THEN** 向量分支仅召回 `embedding_model = M` 且 `embedding IS NOT NULL` 的文档，不混用不同模型产出的向量

### Requirement: 可复现混合检索基准评测与观测指标

系统 MUST 提供基于固定标注数据集（区分 `dev` 与 `test` 划分）的可复现离线评测套件，在真实 PostgreSQL（`pgvector` + `pg_trgm`）环境下测量 `LEXICAL`、`VECTOR`、`HYBRID_RRF`、`HYBRID_RERANK` 四组方案的 `Recall@5`、`Recall@10`、`MRR@10`、`nDCG@10`、冷启动与暖缓存查询 p50/p95 时延及索引体积，并输出错例分析；同时 MUST 通过 Micrometer 暴露搜索总耗时与 Embedding 耗时指标。

#### Scenario: 真实容器跑通四组对照评测

- **WHEN** 运行 `HybridSearchBenchmarkIT`
- **THEN** 四组策略在 `test` 集上完成冷/暖两轮评测，产出完整质量/延迟/索引体积报告与错例清单，且权限隔离断言全部通过

### Requirement: 结构化检索支持显式排除词

客户可以在结构化检索请求中给出字面排除词。字面与向量召回 MUST 在排序和候选限额前执行这些排除。未提供条件时使用既有检索语义。

#### Scenario: 正向词匹配且命中排除词

- **WHEN** 可见文档命中正向查询，但索引文本含排除词
- **THEN** 此文档不进入任一策略的召回或融合结果

#### Scenario: 排除词含 SQL 匹配通配符

- **WHEN** 用户提交包含百分号或下划线的排除词
- **THEN** 按字面字符排除
