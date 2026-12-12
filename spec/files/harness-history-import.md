# Harness History Import

> 契约状态：`proposed`
> 实现状态：`partial`
> Profile：`files/harness`
> Owner：CP files / harness history owner
> 消费者：CP importer、历史浏览 UI、Agent 历史检索工具面

## 1. 范围

本契约覆盖 XH 对外部 harness 历史记录的导入、版本化投影与重放：

- 只读扫描源 harness；
- XH 接入层维护 source、import、权限、审计与检索入口；
- 每个 harness 的每个源格式大版本拥有独立投影域；
- 原始源数据保留压缩快照或引用，规范化投影可从快照重放；
- 附件引用 CP `files/blob_objects`，不在 PostgreSQL 复制字节。

外部历史是 XH 的“外部历史库”，不是 XH 自己的会话历史。

## 2. 非目标与硬边界

- MUST NOT 写入 XH 原生 `sessions`、`messages`、`chat_runs`、
  `session_participants`、`workspace_tasks`、`team_tasks`。
- MUST NOT 建立外部历史到 XH 原生会话或原生任务的外键。
- MUST NOT 默认出现在“我的会话”或工作区原生会话列表。
- MUST NOT 默认注入 Agent 上下文；只有显式 search/read/引用才进入上下文。
- 导入内容进入上下文时 MUST 标记为 untrusted，并记录 `is_injected=true`。
- MUST NOT 把不同 harness 或不同格式版本的历史合并成同一个逻辑会话。
- MUST NOT 为外部历史新增第二套工作流引擎或原生任务板。
- 导入内容默认 `private`；工作区分享与 handoff MUST 走独立授权与审计。

## 3. 三层模型

| 层 | Owner | 职责 | 是否事实源 |
| --- | --- | --- | --- |
| XH 接入层 | XH | source 注册、import job、cursor、错误、权限、审计、统一检索入口 | 是 |
| Harness 版本化投影域 | 每个 harness/格式版本 | sessions、events、edges、tasks、todos、subagents、attachments | 可重建投影 |
| Raw snapshot/replay | XH | 源数据压缩副本或引用、版本戳、line range/offset、重放 | 原始事实源 |

跨 harness 检索索引是可重建的只读投影，不是事实源。
删除或重建该索引 MUST NOT 影响导入历史本身。

## 4. 版本轴

四种版本 MUST 分开记录，禁止混用：

| 轴 | 示例 | 作用 |
| --- | --- | --- |
| `harness_kind` | `codex` / `dsh` / `kilo` | 来源产品 |
| `format_family` + `format_version` | `dsh.session` + `v4` | 源存储格式 |
| `adapter_version` | `dsh-adapter/3` | XH parser 版本 |
| `normalized_schema_version` | `harness-dsh-v4/1` | XH 投影 schema 版本 |

兼容规则：

- 纯新增字段：留在同表域，未知字段 MUST NOT 导致导入失败。
- 非破坏性变化：保持同 `format_family`，提升 `format_version`，由 adapter 内兼容。
- 破坏性变化：新建版本化表域；既有域只读保留，不原地改写。
- 未知主版本 MUST 返回 `HARNESS_FORMAT_UNSUPPORTED`，只登记探测结果。
- 探测置信度低 MUST 标 `unverified` 或 `metadata_only`，不得按既有版本猜测导入。

## 5. XH 接入层

接入层维护：

| 对象 | 内容 |
| --- | --- |
| `harness_sources` | `harness_kind`、`format_family`、探测版本、adapter 版本、capabilities、根指纹 |
| `harness_imports` | 导入任务、状态、预算、错误码、检测结果、审计关联 |
| `harness_import_items` | 会话级 cursor、outcome、完成度、重试次数、`last_error` |
| 权限 | `harness_history.import/read/search/share` |
| 检索入口 | 人类 search/read 与 Agent tool face 共用权限与脱敏规则 |

- Source 注册 MUST 记录 `harness_kind` 与检测到的 `format_family`/`format_version`。
- Import MUST 幂等；同一 source session 重跑不得产生重复逻辑记录。
- 每个 source/session 的失败 MUST 隔离，不得回滚其他 source 的成功导入。
- 审计 MUST 记录 source、session、版本、outcome、计数与错误码。
- 审计 MUST NOT 记录消息正文、附件字节、凭据或宿主绝对路径。

接入层不保存完整事件语义；完整语义归对应版本化投影域。

## 6. 版本化投影域

命名规则：

```text
harness_<harnessKind>_<formatMajor>_<object>
```

示例：

| 表 | 职责 |
| --- | --- |
| `harness_dsh_v4_sessions` | 会话头与完整度 |
| `harness_dsh_v4_session_edges` | 父子、子代理、fork、teammate 关系 |
| `harness_dsh_v4_events` | 原始事件与工具/审批/任务事件 |
| `harness_dsh_v4_tasks` | 团队任务板投影 |
| `harness_dsh_v4_todos` | agent 私有 TODO 投影 |
| `harness_dsh_v4_subagents` | 子代理目录与 lineage |
| `harness_dsh_v4_attachments` | 附件引用 CP `files(id)` |

- 每个域 MUST 记录 `format_version`、`adapter_version`、`normalized_schema_version`。
- 每个域 MUST 能单独失败、单独重试、单独重放。
- 不允许用一个永久通用 `harness_events` 承载所有 harness 的完整语义。
- 一个破坏性新版本 MUST 使用新域；既有域保留只读，不得覆盖或迁移写回。
- 同一 source session 的父子关系 MUST 存在同域 `session_edges`，不得平铺丢失树结构。

## 7. Raw snapshot 与 replay

- Raw snapshot MUST 是源会话的原始字节快照，不是归一化正文或文本投影。
- DSH raw snapshot MUST 保留 zstd 多 frame 的原始 frame 序列与 session header。
- Raw snapshot MUST 记录 `harness_kind`、`format_family`、`format_version`、
  `adapter_version`、source session id、字节 hash、压缩格式、frame 数与逐 frame hash。
- 导入 MUST 把 raw snapshot 写入 CP `files/blob_objects` 或保存可校验引用。
- 规范化投影 MUST 可从 raw snapshot 重建，不需要用户重新导入源目录。
- 投影行 MUST 记录来源定位：`seq`、frame 序号与 frame 内 line/record 序号或 byte offset。
- `raw_file_id` 指向归一化正文 blob 时 MUST NOT 被称为会话级 raw snapshot。
- Raw 缺失时 replay MUST 返回 `HARNESS_RAW_MISSING`，不得静默生成部分投影。
- Replay 结果与既有投影不一致时 MUST 返回 `HARNESS_REPLAY_MISMATCH`。
- Raw snapshot 的保留期、配额与 GC MUST 有独立策略；清理前检查投影重建需求。

## 8. DSH session.v4 域

DSH 源格式按 `format_family=dsh.session`、`format_version=v4` 建模。
版本以 session header 的 `version=4` 为准，不以目录名或文件名推断。
破坏性升级才新增 `harness_dsh_v5_*`。

### 8.1 会话身份与树

- 会话身份 MUST 使用 `header.id`。
- 父子关系 MUST 使用 `header.parentSession`；根会话无父。
- 层级 MUST 使用 `header.delegationDepth`；不变量为 `depth = parent.depth + 1`。
- `header.origin` 记录来源；本地子会话为 `subagent`。
- 物理目录 MUST NOT 作为树结构依据；目录布局不表达父子关系。
- `subagent/catalog` 的 `version`、`childId`、`childCreatedAt`、`mode`、`label`、
  `name?` 只作交叉校验，MUST NOT 作为身份键或唯一父子依据。
- `session_edges` MUST 记录关系类型、depth 与来源 `seq`。
- 根会话 + 全部 child 会话 MUST 同批导入，不得只导根或只导主规划。

### 8.2 事件信封

每条事件 record 至少包含 `type`、`seq`、`time`、`data`。
投影 MUST 保留：

- `seq`：会话内单调序号，作为事件顺序与幂等键的一部分；
- `frame`：zstd 多 frame 的 frame 序号；
- `line`：frame 内 record 行号或等价 byte offset。

不得只保存归一化正文而丢掉 `seq`/`frame`/`line`。

### 8.3 事件类型

至少覆盖以下类型，不得静默丢弃：

| 类别 | 类型 |
| --- | --- |
| 消息 | `user/message`、`assistant/message`、`system/message` |
| 工具 | `tool/call`、`tool/result` |
| 任务 | `team/task`、`todo/write`、`team/member` |
| 子代理 | `subagent/catalog`、`subagent/descriptor` |
| 审批 | `approval/asked`、`approval/decided` |
| 后台任务 | `job/registered`、`job/settled` |
| 变更 | `workspace/changes` |
| 会话 | `session/title`、`compaction/*` |

审批 MUST 以 `approval/asked` + `approval/decided` 成对建模。
MUST NOT 使用或伪造 `approval/request`、`approval/response` 或 `approval/decision`。

`job/registered` 与 `job/settled` MUST 可配对；缺失 settle 的 job 标为未完成。

### 8.4 任务板与 TODO

`team/task` 的 `data.version=2`。任务字段至少包括：

- `id`、`revision`、`subject`、`description`、`status`；
- `status` 取值 `pending|in_progress|completed|deleted`；
- `ownerId?`、`ownerName?`、`blockedBy`、`writeScopes`。

折叠规则：

- 折叠键 MUST 为 `(teamId, task.id)`；
- 只接受更高 `revision`；低 revision 或重复 revision 不得覆盖；
- `deleted` MUST 保留 tombstone，不得物理删除；
- 每条任务投影 MUST 记录来源 `seq` 范围。

`todo/write` 与 `team/task` 是两套模型：

- `todo/write` 没有 `revision`、task id、owner、blockedBy 或 writeScopes；
- 它是全量 todos 数组快照，不是增量 patch；
- 投影 MUST 按 `seq` 保留 latest snapshot，并可追溯 snapshot 的 `seq`；
- MUST NOT 与 `team/task` 合并或互相覆盖。

### 8.5 变更与文件 diff

`workspace/changes` 的 `data` 只有 `turn`，不是文件 diff。
文件变更 MUST 从工具事件提取，例如 `tool/ptc-dispatch` 的
`meta.diffs`、`meta.files`、`meta.paths` 等字段。
MUST NOT 把 `workspace/changes` 标成文件 diff、补丁或变更集。

### 8.6 表与边界

本域表：`harness_dsh_v4_sessions`、`_session_edges`、`_events`、`_tasks`、`_todos`、`_subagents`、`_attachments`。
附件进入 `_attachments`，字节走 CP `files`。

- DSH 团队任务板 MUST NOT 写入 XH `workspace_tasks` 或 `team_tasks`。
- 子会话 MUST NOT 被压成父会话的普通消息。
- 只导入主会话、丢弃子会话或任务板的行为 MUST 判为不完整导入。

## 9. Importer protocol

### 9.1 源 adapter

源 adapter 只读，不得写源目录、源数据库或源缓存。
adapter 至少提供：

1. `detect`：返回 `format_family`、`format_version`、置信度与证据。
2. `listSessions`：返回源会话描述、增量 cursor 与 source hash。
3. `preview`：返回事件数、附件数和来源摘要。
4. `read`：返回一次完整会话 payload。
5. `sourceKind` / `sourceId` / `label` / `adapterVersion`：标识只读源与 parser 版本。

`detect` MUST 读取源格式自身的版本字段；DSH 以 session header 的 `version` 为准，
不得以目录名、文件名或扩展名推断。

当前 HTTP 入口是 MVC async，运行边界如下：

- 请求线程只做参数、权限和租户校验。
- 扫描在虚拟线程上在线执行，最多 2 个并发任务。
- 单次 run 有 60s 扫描预算。
- 该入口不提供 durable job/status 或跨进程恢复。

### 9.2 幂等键

- Source：`harness_kind + source_id`。
- Session：`source_id + source_session_id`。
- Event：`session_id + source_event_id`。
- Chunk：`event_id + chunk_no`。
- Attachment：`event_id + source_kind + source_ref`。

源事件没有稳定 ID 时，允许派生：

```text
seq:<sequence>:<content_sha256>
```

派生 ID 必须在同一 session 内稳定。
同一 source event 的 content hash 相同时，重复导入不得产生新的逻辑事件。
事件内容变更时，chunk 与 attachment link MUST 按整个事件替换。

### 9.3 增量与大对象

- Session 行保存 `source_hash`、`cursor`、`last_imported_at`。
- Source 行的 `last_import_at` 在成功写入至少一个 source session 后更新。
- source hash 相同仍需检查未导入或失败事件。
- source hash 改变时重读 session；内容未变的事件按 content hash 跳过。
- 单事件失败可通过下一次导入重试；成功事件不重复写入。
- 不把源二进制完整内容塞入 PostgreSQL；附件只保存 link 与已有 `files.id`。
- 超过 inline 预算的 event/tool body 写入 CP `files/blob_objects`。
- 不自动下载远程 URL；远程附件默认 `metadata_only` 或 `missing`。

### 9.4 dry-run 与失败隔离

- `dry-run` 只执行 `detect + listSessions + preview`，不得写任何 store。
- 每个 session 独立执行；一个 session 失败不能阻止其他 session 导入。
- 单会话失败只记录该 session 的错误码与摘要，不记录正文或密钥。
- 单事件失败只跳过该事件，不阻止同会话其他事件导入。
- 失败事件、附件拒绝和扫描预算通过 `ImportReport.issues` 返回。
- 文件 adapter 对单文件设置行数、事件数和 wall-clock 预算；超预算显式失败。
- JDBC 实现 MUST 把单个 session 的写入放在同一事务边界内；失败回滚该 session。

### 9.5 Adapter registry

已接入的 source kind 与只读能力：

| Source | 读取方式 |
| --- | --- |
| `codex` | JSONL；按 thread `session_id` 聚合 rollout |
| `pi` | JSONL；一会话一文件 |
| `kilo` | SQLite；Kilo-family session/message/part |
| `mimo` | 复用 Kilo-family reader，独立 `mimo` 身份 |
| `opencode` | SQLite；`session_v2/session_message` |
| `dsh` | zstd multi-frame；generic `read` 抽取主消息与工具事件，`readDomain` 投影完整 v4 域 |

不可用 source MUST 返回明确原因；不得以空 adapter 或伪造事件冒充已支持。
文件型 adapter 只遍历配置根下的真实普通文件，拒绝符号链接和路径逃逸。

## 10. 附件语义

| 状态 | 含义 | `file_id` |
| --- | --- | --- |
| `materialized` | 复用 CP 逻辑文件，字节由 Blob/File 层持有 | 必须非空 |
| `metadata_only` | 只保存来源元数据 | 必须为空 |
| `missing` | 源文件或源 blob 不可用 | 必须为空 |
| `rejected` | 超策略、类型不允许或不可信 | 必须为空 |

`file_id` 只在 `materialized` 状态下非空，其余状态 MUST 为空。

`materialized` 只复用已有 `FileStorageService` 逻辑文件，不复制 blob 字节。
写入 link 前 MUST 确认 `fileId` 存在、`files.status=active` 且底层 blob 可用。
Importer 不建立第二套附件存储，也不把宿主绝对路径写入 API 或日志。

## 11. 可见性、权限与上下文

- 导入默认 `private`，owner 为发起导入的 principal。
- `Authorizer` 在 source 与 domain 级别检查导入/读取权限。
- 默认不自动注入 Agent 上下文；只有显式检索/引用才进入上下文。
- Agent 只能通过 `harness_history_search` / `harness_history_read` 访问。
- 检索结果 MUST 带 `sourceKind`、`formatVersion`、session、时间与完整度。
- 结果 MUST 做凭据与敏感内容脱敏；原文按 untrusted 数据处理。
- 超级管理员访问私有内容 MUST 走 break-glass、填写原因并写 durable audit。
- 工作区分享、handoff 与跨工作区搜索 MUST 使用独立能力和审计。

## 12. 兼容与迁移

- 破坏性格式版本 MUST 使用新投影域；既有版本域只读保留，不原地改写。
- 新 adapter 升级不得改写既有规范行。
- 新格式版本 MUST 可从 raw snapshot 重放，不要求用户重新导入。

## 13. 实现映射

- 通用域：`HarnessHistoryStore` 维护 `harness_sources`、`harness_imports`、`harness_import_items`、`harness_sessions`、`harness_events` 五表；后两表与 attachment link 含 RLS 与索引。
- 事件正文：`harness_events.raw_file_id` 指向超过 inline 阈值的正文 blob。
- adapter 契约：`HarnessSourceAdapter` 只读；Codex/Pi/Kilo/MiMo/OpenCode/DSH 都有真实解析器。
- DSH v4 域：`DshV4DomainReader` 与 `JdbcHarnessDomainStore` 写入 `harness_dsh_v4_sessions`、`_session_edges`、`_events`、`_tasks`、`_todos`、`_subagents`、`_attachments`。
- raw replay：`HarnessRawSnapshotStore` 保存 `harness_raw_snapshots`/`harness_raw_frames`，`HarnessReplayService` 可从快照重建投影。
- 导入路径：`HarnessImportService` 提供 list/preview/dry-run/import，包含幂等、增量 hash、扫描预算、chunk 切分、附件降级与失败隔离。
- HTTP 入口：`POST /api/v1/harness/imports` 返回 `ImportReport`；默认 `private`，authorizer/audit 已接线。
- 读面：`GET /api/v1/harness/history`、`.../sessions/{sessionId}`、`.../search`、`.../detections` 与 replay 路由已开放；Agent 使用 `harness_history_search` / `harness_history_read`。

当前限制：

- `POST /api/v1/harness/imports` 是 MVC async 入口：请求线程只做参数、权限与租户校验；扫描在虚拟线程上执行，最多 2 个并发任务，单次 run 60s 预算。
- 该入口没有 durable job/status 端点，也不提供跨进程恢复。
- `harness_events.raw_file_id` 是归一化正文 blob，不是会话级 raw snapshot；会话级原始字节以 `harness_raw_snapshots` 为准。
- DSH generic `read` 只抽取 `user/message`、`assistant/message`、`tool/call`、`tool/result`；完整 v4 事件与树走 `readDomain`。

通用五表不是完整历史导入；完整语义以对应格式域（当前为 DSH v4）为准。

## 14. 验收

验收必须覆盖：

- 导入不写 XH 原生会话、消息、run、成员或任务表；SQL 审计为 0 行。
- dry-run 不写任何 store；任何失败源或会话不影响其他 source。
- 同一源重复导入不产生重复事件；失败事件可单独重试。
- 未知主版本返回 `HARNESS_FORMAT_UNSUPPORTED`，且零投影写入。
- 低置信度探测进入 `unverified` 或 `metadata_only`，不按既有版本猜测。
- 同一 harness 的不同格式版本并存；既有域只读，不被覆盖。
- raw snapshot 存在时可重建投影；raw 缺失返回 `HARNESS_RAW_MISSING`。
- DSH 根/子会话树、任务板、TODO、subagent 可检索且不串源。
- 跨 harness 搜索标注 `sourceKind`/`formatVersion`，不合并成同一会话。
- 附件字节只走 BlobStore；导入者之外不可读；审计不含正文或密钥。
- 未显式 search/read 时 Agent 上下文不含导入正文；显式读取可审计。
