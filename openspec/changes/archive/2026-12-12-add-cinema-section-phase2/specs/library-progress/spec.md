## MODIFIED Requirements

### Requirement: 收藏与取消收藏

登录用户 MUST 能收藏或取消收藏四类内容：本地作品、外部漫画（按源与作品标识）、外部番剧目录条目与影视条目（按片源标识 `cinema_source_key` 与影视标识 `cinema_vod_id`）。每个收藏 MUST 有且只有一个明确目标，由数据库约束保证；同一用户对同一目标 MUST 唯一，重复加入返回既有收藏。收藏 MUST 独立于阅读与观看记录：浏览、播放或阅读本身 MUST NOT 产生收藏；影视收藏支持 `WATCHING` / `COMPLETED` 状态切换，且不对 `cinema_sources` 施加级联删除外键，防止片源变动误删个人收藏。

#### Scenario: 重复加入收藏

- **WHEN** 用户对已在收藏中的作品或影视条目再次发起收藏
- **THEN** 系统返回既有收藏条目，条目数量不变

#### Scenario: 收藏外部漫画

- **WHEN** 用户在外部漫画详情页收藏一部未收藏的作品
- **THEN** 收藏列表出现该作品，目标为漫画源与作品标识；阅读进度不因此产生

#### Scenario: 收藏外部番剧目录条目

- **WHEN** 用户在目录详情或浏览播放页收藏一部番剧
- **THEN** 收藏列表出现该目录条目；不创建用户作品

#### Scenario: 收藏影视条目并切换已看完状态

- **WHEN** 登录用户在影视播放页收藏某影视条目并随后标记为 `COMPLETED`
- **THEN** 统一收藏列表中出现 `type=cinema` 的对应条目且状态更新为 `COMPLETED`；观看进度表不因此额外新增记录

#### Scenario: 播放不产生收藏

- **WHEN** 用户播放未收藏的目录条目、影视条目或阅读未收藏的外部漫画
- **THEN** 收藏列表不变；该活动只进入历史与继续观看

### Requirement: 进度写入统一版本冲突语义

所有进度写入（本地阅读、本地观看、外部漫画、外部观看、影视观看）MUST 携带 `expectedVersion` 并采用同一冲突语义：版本匹配时更新位置并递增版本，返回新快照；不匹配时 MUST 返回 409 `PROGRESS_CONFLICT`，`details.current` 为服务端当前快照，且 MUST NOT 覆盖已保存位置。首次写入 MUST 以 `expectedVersion = 0` 表示。批量列表响应 MUST 返回每条的 `version`，供客户端续读或续播时携带。

#### Scenario: 外部漫画过期写入

- **WHEN** 两台设备分别以同一 `expectedVersion` 保存同一外部漫画进度
- **THEN** 先到者成功并递增版本，后到者收到 409 与当前快照，已保存进度不被覆盖

#### Scenario: 外部观看过期写入

- **WHEN** 旧请求携带过期 `expectedVersion` 保存外部集观看进度
- **THEN** 返回 409 与当前快照，播放器采纳服务端位置

#### Scenario: 影视观看过期写入

- **WHEN** 两台设备携带同一 `expectedVersion` 保存同一影视条目的播放进度
- **THEN** 先到者成功并递增版本，后到者收到 409 `PROGRESS_CONFLICT` 与服务端当前快照，已保存位置不被覆盖

#### Scenario: 首次写入

- **WHEN** 用户首次保存某作品或影视进度并携带 `expectedVersion = 0`
- **THEN** 创建进度记录，版本为 1

#### Scenario: 缺少版本

- **WHEN** 客户端未携带 `expectedVersion`
- **THEN** 返回 400，不写入进度

### Requirement: 收藏列表统一响应

收藏列表 MUST 以统一响应返回四类目标（`work`、`manga`、`catalog`、`cinema`），包含类型、标题、封面（可得时）、目标标识、收藏状态（`WATCHING` / `COMPLETED`）与收藏时间，并 MUST 支持按类型筛选（`all` / `work` / `manga` / `catalog` / `cinema`）。取消收藏 MUST 仅删除对应关系，MUST NOT 删除目标内容或阅读/观看记录。

#### Scenario: 混合收藏列表

- **WHEN** 用户同时收藏了本地作品、外部漫画、外部番剧与影视条目
- **THEN** 列表按收藏时间倒序返回四类条目，各条目类型与目标标识可区分，支持按 `type=cinema` 等类型精确筛选且均可取消收藏

#### Scenario: 取消收藏

- **WHEN** 用户取消收藏一部外部漫画或影视条目
- **THEN** 收藏关系删除，该条目的阅读或观看进度与历史记录保留

### Requirement: 历史记录与继续观看分离

历史记录 MUST 由阅读或播放产生，按最近活动倒序，覆盖本地作品阅读、外部漫画阅读、本地动画观看、外部番剧观看（含未收藏的浏览态播放）与影视观看（`cinema-watch`）。继续阅读/观看 MUST 按目标聚合：每个作品、目录条目或影视条目只返回最近可恢复位置。历史 MUST NOT 被当作收藏展示；收藏列表 MUST NOT 因浏览而产生条目。

#### Scenario: 浏览态播放进入历史

- **WHEN** 用户直接播放未收藏的目录条目
- **THEN** 该次观看出现在历史记录与继续观看中，收藏列表不增加条目

#### Scenario: 影视播放进入历史与继续观看

- **WHEN** 登录用户播放未收藏的影视条目并保存进度
- **THEN** 该次观看以 `cinema-watch` 出现在 `/api/v1/me/history` 与 `/api/v1/me/continue` 中，收藏列表不增加条目

#### Scenario: 继续观看按作品聚合

- **WHEN** 用户先后观看同一作品的第 1、2 集
- **THEN** 继续观看只返回该作品最近一集的位置，不重复列出多集

#### Scenario: 历史与收藏独立

- **WHEN** 用户取消收藏一部已看的影视或番剧作品
- **THEN** 该作品从收藏列表消失，历史与继续观看仍保留
