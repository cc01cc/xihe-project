# Harness 外部历史契约索引

> 契约状态：`proposed`
> 实现状态：`partial`
> Profile：`files/harness`
> Owner：CP files / harness history owner
> 消费者：CP harness importer、历史浏览 UI、Agent 历史检索工具面
> 来源：task-1884 至 task-1887
> 更新：2026-12-04

本目录只做入口与命名索引；规范条款归 `spec/files/harness-history-import.md`，
HTTP delta 归 `spec/harness-history-delta.md`。本文件不复制第二份正文。

## 文档地图

| 文档 | 职责 |
| --- | --- |
| `../files/harness-history-import.md` | 三层模型、版本轴、投影域、raw replay、导入协议 |
| `../harness-history-delta.md` | 已实现最小 HTTP delta 与待实现版本化字段 |
| `history-read-face.md` | task-1840 浏览/搜索/读取契约草稿 |

## 域命名

```text
harness_<harnessKind>_<formatMajor>_<object>
```

| 示例 | 含义 |
| --- | --- |
| `harness_dsh_v4_sessions` | DSH `session.v4` 会话头 |
| `harness_dsh_v4_session_edges` | DSH v4 会话树边 |
| `harness_dsh_v4_tasks` | DSH v4 团队任务板投影 |
| `harness_dsh_v4_todos` | DSH v4 agent 私有 TODO 投影 |

破坏性格式升级 MUST 新建 `<formatMajor+1>` 域；旧域只读保留，不原地改写。

## 四个版本轴

| 轴 | 示例 | 归谁 |
| --- | --- | --- |
| `harness_kind` | `dsh` | 来源产品 |
| `format_family` + `format_version` | `dsh.session` + `v4` | 源存储格式 |
| `adapter_version` | `dsh-adapter/3` | XH parser |
| `normalized_schema_version` | `harness-dsh-v4/1` | XH 投影 schema |

未知主版本 MUST fail closed：`HARNESS_FORMAT_UNSUPPORTED`，零投影写入。

## 三层边界

| 层 | 保存什么 | 是否事实源 |
| --- | --- | --- |
| XH 接入层 | source、import、cursor、错误、权限、审计、检索入口 | 是 |
| 版本化投影域 | sessions、events、edges、tasks、todos、subagents、attachments | 可重建 |
| Raw snapshot/replay | 原始会话压缩副本或引用、版本戳、offset | 原始事实源 |

接入层已落表（V255）：

| 表 | 职责 |
| --- | --- |
| `harness_sources` | 源身份 + 检测到的 family/version/adapter/confidence |
| `harness_imports` | 一次导入任务的预算、计数、状态与版本快照 |
| `harness_import_items` | 会话级 detection、outcome、completeness、错误码 |

`HarnessFormatRegistry` 从 adapter 自声明的支持矩阵构建；DSH 以 session
header `version` 为唯一判定键。未知主版本 fail closed：只写 source 检测与
import item，不写 `harness_sessions`/`harness_events`；低置信度只写
`metadata_only`。V255 的两张 ingress 表同样 ENABLE/FORCE RLS。

外部历史 MUST NOT 写入 XH 原生 `sessions`、`messages`、`chat_runs`、
`workspace_tasks`、`team_tasks`，也 MUST NOT 默认进入 Agent 上下文。

## DSH v4 实测定准

- 版本：739/739 个会话 header `version=4`；root 138，child 601。
- 树：601/601 `parentSession` 可解析；`delegationDepth=parent+1`；
  depth 0/1/2 分别为 138/593/8。
- 身份：`header.id`；父子：`header.parentSession`；物理目录不表达树。
- 审批：`approval/asked` + `approval/decided`；没有 request/response/decision。
- 任务板：`team/task` v2，按 `(teamId, task.id)` 只接受更高 revision；
  `deleted` 保留 tombstone。
- TODO：`todo/write` 是全量快照，按 `seq` 取 latest，不与任务板合并。
- 变更：`workspace/changes` 只有 `turn`，不是 diff；diff 从
  `tool/ptc-dispatch` 的 `meta.diffs/files/paths` 提取。

## DSH v4 投影域（task-1885）

V256 建立独立域，统一前缀 `harness_dsh_v4_`：

| 表 | 内容 |
| --- | --- |
| `harness_dsh_v4_sessions` | header 身份、parent/origin/depth、title/cwd、版本戳 |
| `harness_dsh_v4_session_edges` | header `parentSession` 推导的父子边 |
| `harness_dsh_v4_events` | 全事件：`seq`、frame、line、type、role、tool、正文预览 |
| `harness_dsh_v4_tasks` | `team/task` 按 `(teamId, task.id)` 折叠后的任务板 |
| `harness_dsh_v4_todos` | `todo/write` 最新全量快照 |
| `harness_dsh_v4_subagents` | `subagent/catalog` / `subagent/descriptor` |
| `harness_dsh_v4_attachments` | 附件引用；当前无真实样本字段，保持空表 |

语义约束：

- 树以 header `parentSession` / `origin` / `delegationDepth` 为准；
  `subagent/catalog.childId` 只做 `edge_matched` 交叉校验，不替代边。
- `team/task` 只接受更高 `revision`；`deleted` 保留 tombstone；保留
  `source_seq_first` / `source_seq_last`。
- `todo/write` 不与任务板合并；只保留最高 `seq` 的全量快照。
- `workspace/changes` 只存 `data.turn`；diff 来自 `tool/*` 事件的
  `data_json`，不把 `workspace/changes` 当 diff。
- 每条事件保存 `source_seq` / `frame_no` / `line_no`，可回到源帧定位。
- 该域 MUST NOT 写 XH 原生 `sessions`、`messages`、`chat_runs`、
  `workspace_tasks`、`team_tasks`。

大对象边界：

- `content_text` 与 `data_json` 单条上限 32,000 字符；超限写
  `payload_truncated=true`。
- `payload_file_id` 暂为 `NULL`：本卡不伪造 files/blob 引用；完整原文
  外置与回放统一由 task-1886 raw snapshot/replay 接入。
- 最小 generic 事件仍由 `HarnessEventBodyStore` 在超过 inline 阈值时写入
  CP files/blob，并回填 `harness_events.raw_file_id`。

## Raw snapshot 与 replay（task-1886）

V258 新增两张接入层表：

| 表 | 内容 |
| --- | --- |
| `harness_raw_snapshots` | 原始 zstd 字节的 CP file 引用、byte hash、frame 数、header、投影 hash 与计数 |
| `harness_raw_frames` | 每个压缩 frame 的 offset、compressed size/hash、解压大小与 record 数 |

语义约束：

- raw 字节只进 CP `files/blob_objects`；PostgreSQL 只存元数据、逐 frame
  hash 与 `storage_file_id`，不存全文。
- 快照保留原始多 frame 顺序；`byte_hash` 覆盖整个源文件，`frame_hash`
  覆盖单个压缩 frame。
- `harness_raw_snapshots.projection_hash` 是规范化投影的确定性 hash，
  replay 必须与它一致。
- replay 只读 CP raw 快照，不访问用户源目录。
- raw 快照或 blob 缺失：`HARNESS_RAW_MISSING`。
- 整包 byte hash、逐 frame `frame_no`/`byte_offset`/compressed size/hash/
  解压大小/record count、投影 hash 或既有投影计数任一不一致：
  `HARNESS_REPLAY_MISMATCH`，且在任何投影替换前失败；错误 detail 必须带
  出差异 frame 与字段。
- replay 成功后才删除并重建 `harness_dsh_v4_*`；源 `sessions/messages/
  chat_runs/workspace_tasks/team_tasks` 始终零写入。
- 审计记录 source、session、format version、outcome 与计数，不记录正文。
- 仅 `harness_events.raw_file_id`（归一化正文 blob）不构成会话级 raw
  snapshot；replay 必须以 `harness_raw_snapshots` 为准。

HTTP 入口（OpenAPI `replayHarnessSession`）：

```text
POST /api/v1/harness/sessions/{sourceSessionId}/replay
```

- 与导入共用 `action:WRITE_WORKSPACE_CONTENT`，workspace 只从
  TenantContext 推导。
- `200` 返回 `HarnessReplayResult`：`projectionHash`、session/edge/event/
  task/todo/subagent 计数与 `frameCount`。
- `409 HARNESS_RAW_MISSING`：快照或 blob 缺失，不生成部分投影。
- `409 HARNESS_REPLAY_MISMATCH`：字节 hash、frame 元数据、投影 hash 或
  既有计数不一致。

保留与清理（V259）：

- `harness_raw_snapshots` 记录 `owner_user_id`、`retain_until`、
  `deletion_state`、`purged_at`。
- 默认保留 30 天；`HarnessRawRetentionService` 在 `retain_until` 前拒绝
  非 force 清理，返回 `HARNESS_RAW_RETENTION_ACTIVE`。
- 规范化投影不存在时拒绝清理，返回
  `HARNESS_RAW_REQUIRED_FOR_REBUILD`，避免把唯一重建源删掉。
- 定时 sweep 默认开启、10 分钟首次延迟、6 小时间隔、每批 50 条、每次最多
  20 批；
  `cp.harness.raw.retention-sweep-enabled`、`-interval-ms`、
  `-initial-delay-ms`、`-batch` 可调。
- sweep 只处理 `deletion_state='retained'` 且 `retain_until <= now()`
  的快照；投影缺失时标 `blocked`，不删 raw。
- 清理把元数据置为 `purged`、写 `purged_at`、清空 `storage_file_id`，
  删除 `harness_raw_frames`，并软删 CP file；行保留为 tombstone，
  replay 返回 `HARNESS_RAW_MISSING`。重新导入会把同一行恢复为
  `retained`。审计记录 `harness.raw.retention`/`harness.raw.purged`，
  不含正文。

搜索读面：

- `HarnessHistoryReader.SessionSearchHit` 必须同时返回
  `sourceKind`、`formatFamily`、`formatVersion`；搜索结果仍不包含正文，
  正文只能经显式 `read` 获取。

## 相关卡

| 卡 | 范围 |
| --- | --- |
| `task-1819` | 最小 importer 与五表切片，部分交付 |
| `task-1839` | 六个优先 adapter 的最小只读读取，部分交付 |
| `task-1884` | 版本化投影域与 adapter/format registry |
| `task-1885` | DSH `session.v4` 完整域 |
| `task-1886` | raw snapshot 与 replay |
| `task-1887` | 版本化外部历史只读验收 |
| `task-1840` | 历史浏览 UI 与 Agent search/read 工具面 |
| `task-1841` | 其余 adapter、OCR/语义检索与显式分享 |
