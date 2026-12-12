# library-progress Specification

## Purpose
TBD - created by archiving change implement-manga-reading. Update Purpose after archive.

## Requirements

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

### Requirement: 阅读进度以版本号防覆盖

进度写入 MUST 携带 expected_version：匹配时更新位置并递增版本；不匹配时返回
409 PROGRESS_CONFLICT 及当前快照。进度 MUST 允许向前或向后阅读，
MUST NOT 用最大页码代替真实位置。

#### Scenario: 过期客户端写入

- **WHEN** 客户端以过期 expected_version 提交进度
- **THEN** 系统返回 409 与当前快照，已保存进度不被覆盖

#### Scenario: 向回翻阅

- **WHEN** 用户从第 10 页跳回第 3 页并保存进度
- **THEN** 进度记录为第 3 页，刷新后从第 3 页继续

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

### Requirement: 收藏支持「在追 / 已看完（已读完）」状态

`favorites` 表 MUST 以数据库约束支持 `status`（`WATCHING` / `COMPLETED`）及 `completed_at`，并提供统一状态切换端点；标记为 `COMPLETED` 的作品 MUST 移出新集追更提醒，并在个性化推荐画像中获得高于普通收藏的题材权重。

#### Scenario: 标记番剧已看完并联动追更提醒

- **WHEN** 已登录用户在番剧详情页或「我的」点击「标记已看完」
- **THEN** 收藏状态更新为 `COMPLETED`，在「我的 → 收藏」可按「已看完」筛选，且该番不再出现在追更提醒中

### Requirement: 已物化番剧的存量进度兼容

已物化作品能唯一对应目录条目时，旧作品表进度 MUST 可通过目录续播。两侧都有同用户同集进度时，MUST 采用最近一次保存的位置及其关联快照，相同时间采用目录侧进度，归并后的版本 MUST 大于两侧旧版本。历史与继续观看 MUST 按归并后的有效进度展示。

#### Scenario: 只有旧作品观看快照

- **WHEN** 已物化作品只有作品表中的旧观看记录
- **THEN** 从作品深链接和对应目录集打开时能恢复相同位置

#### Scenario: 两侧保存过不同位置

- **WHEN** 同一用户同一剧集在作品和目录侧均有快照，且作品侧较新
- **THEN** 播放和历史展示较新快照，旧设备携带任一侧的旧版本写入均得到 409 与当前快照

### Requirement: 领域事件驱动的持久化站内追更通知

当登录用户收藏且状态为 `WATCHING` 的外部番剧目录条目新增集数，或收藏且有权访问的站内作品发布新章节或公开发布时，系统 MUST 通过事务性领域事件 Outbox 与异步消费者持久化生成站内通知，并在事件中固定触发通知的精确里程碑（集数或章节标识）。同一用户对同一更新里程碑 MUST 仅保留一条通知（由数据库唯一约束保证），重复投递事件、重复同步或不同里程碑乱序到达 MUST NOT 产生重复通知或误丢里程碑；收藏状态为 `COMPLETED` 的条目 MUST NOT 产生新的追更通知。直接收藏公开目录条目与仅收藏物化作品的订阅 MUST 区分权限绑定：仅由物化作品收藏触发的通知 MUST 跟随作品实时可见性，作品撤回或转为私有后对非所有者立即可见性隐藏且不再扇出，同时直接收藏公开目录的用户 MUST 保留其独立订阅。

#### Scenario: 在追番剧连续更新集数保留精确里程碑且幂等去重

- **WHEN** 用户收藏的外部番剧目录处于 `WATCHING` 状态，目录同步连续将集数从 11 更新至 12、13 并发生回落或重复同步/重投同一事件
- **THEN** 系统分别为第 12 集与第 13 集生成一条未读通知，不会因后续集数回落误写标题，且重复同步或重投事件不产生重复通知

#### Scenario: 已看完番剧不再产生追更通知

- **WHEN** 用户将已收藏的番剧目录标记为 `COMPLETED`，随后目录同步更新了新集数
- **THEN** 系统不向该用户生成新的追更通知

#### Scenario: 乱序章节发布与物化作品实时权限隔离

- **WHEN** 某公开已发布作品先发布第 5 章再发布第 3 章，或某物化番剧同时存在直接目录收藏用户与仅收藏作品用户，随后所有者将该作品撤回或设为 `PRIVATE`
- **THEN** 第 5 章与第 3 章均准确生成各自通知；作品撤回或转为私有后，仅收藏作品的非所有者在列表、未读计数与标记已读中均无法再访问该通知且不再收到新扇出，直接收藏公开目录的用户仍保留其通知

### Requirement: 个人站内通知查询与已读管理

系统 MUST 仅允许交互式登录会话访问个人通知端点（`/api/v1/me/notifications`、`/api/v1/me/notifications/unread-count`、`/api/v1/me/notifications/{id}/read`、`/api/v1/me/notifications/read-all`）：未登录访客 MUST 返回 `401`，外部受限 Bearer API Token MUST 返回 `403`，会话写请求 MUST 校验 CSRF。分页参数 `limit` 缺省为 `30`，显式越界（小于 `1` 或大于 `100`）MUST 返回 `400`。用户 MUST 仅能查看与标记自己的通知；尝试标记他人或不存在的通知为已读 MUST 返回 `404` 且不得泄露他人数据。

#### Scenario: 访客 401、Bearer Token 403 与用户隔离标记已读

- **WHEN** 访客访问 `/api/v1/me/notifications`，外部 Bearer API Token 访问通知端点，或用户 B 尝试标记属于用户 A 的通知为已读
- **THEN** 访客收到 `401`，Bearer Token 收到 `403`，用户 B 收到 `404` 且用户 A 的通知未读状态不被修改

#### Scenario: 查询未读通知、越界参数报错与全部已读

- **WHEN** 用户 A 传入越界 `limit` 请求通知列表，随后使用合法参数筛选 `unreadOnly=true` 查询并执行全部已读
- **THEN** 越界 `limit` 返回 `400`；合法查询返回同一快照下一致的未读列表与未读总数；全部已读后未读计数归零，原通知保留已读时间并可在全量列表中查阅
