## MODIFIED Requirements

### Requirement: 资源站目录同步

平台 MUST 能从规则源关联的资源站 API 同步全量/增量目录到资源目录层，目录条目与
个人书库分离。

#### Scenario: 全量同步

- **WHEN** 管理员触发 catalog.sync（full 模式，指定动漫分类）
- **THEN** Worker 逐分类逐页拉取资源站目录并以 (source_id, vod_id) 幂等 upsert，
  页间限速；任务状态与结果可查询

#### Scenario: 增量同步

- **WHEN** 以 incremental 模式触发（h=24）
- **THEN** 仅拉取资源站最近更新窗口内的条目，已有条目集数/备注被更新

### Requirement: 资源目录仅包含动漫分类

资源目录 MUST 只保存动漫分类（国产/日韩/欧美/港台/海外动漫）的条目。

#### Scenario: 增量同步过滤

- **WHEN** 以 incremental 模式同步（携带 categories）
- **THEN** 只入库 type_id 属于给定动漫分类的条目，非动漫条目被忽略
