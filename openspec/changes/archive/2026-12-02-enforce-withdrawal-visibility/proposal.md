## Why

实测站内作品撤回后，结构化搜索仍从旧索引召回该作品。DESIGN 3.3 与 15.3 要求在有权访问的范围内召回。

## What Changes

- 结构化搜索以作品和动画的实时业务状态判断访问权限，覆盖字面、向量及融合策略。
- 在真实 PostgreSQL 中验证陈旧索引、所有者访问与其他公开结果。

## Capabilities

### New Capabilities

### Modified Capabilities

- `content-retrieval` 增加索引陈旧时的权限行为。

## Impact

影响 `retrieval` 的 SQL 查询及检索评测夹具。保持现有结构化搜索接口和索引格式。
