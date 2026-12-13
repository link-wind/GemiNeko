## ADDED Requirements

### Requirement: 同版本镜像更新与目录兼容

自动更新 MUST 在迁移前确认 API、Worker 和 Web 属于相同 Git 提交。目录升级 SHALL 保留已有来源简介与漫画地区证据。

#### Scenario: 镜像发布不完整

- **WHEN** 任一镜像缺少有效提交号或三者的提交号不一致
- **THEN** 中止本轮更新，数据库迁移和服务切换均未执行

#### Scenario: 目录元数据缺失

- **WHEN** 番剧缺少 Bangumi 简介或漫画缺少可靠地区证据
- **THEN** 番剧详情使用已保存的来源简介，低置信度漫画保留在全部目录和搜索结果中
