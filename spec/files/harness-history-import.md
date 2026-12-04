# Harness History Import

> 契约状态：`proposed`  
> 实现状态：`partial`  
> Profile：`files/harness`  
> Owner：CP files / harness history owner  
> 消费者：CP importer、后续历史浏览 UI、Agent 历史检索工具面  
> 来源：task-1819 HARNESS-001；task-1839 HARNESS-002
> 更新：2026-12-04

## 1. 范围

本契约覆盖 XH 对外部 harness 历史记录的导入：

- 只读扫描源 harness；
- CP-owned 的 source/session/event/chunk/link 持久化；
- 一次性或增量导入；
- 附件引用与 CP `files` 逻辑文件的关系。

导入后的历史不是 XH 原生 Session、Message 或 ChatRun。
它不能伪装成原生会话，也不能由 importer 自动写入 Agent 上下文。

## 2. 五表切片

最小持久化边界为五张表：

| 表 | 身份/职责 |
| --- | --- |
| `harness_sources` | 一个只读源实例；`source_kind + source_id` 唯一 |
| `harness_sessions` | 源会话投影；`source_id + source_session_id` 唯一 |
| `harness_events` | 源事件；`session + source_event_id` 唯一 |
| `harness_event_chunks` | 事件文本 chunk；`event_id + chunk_no` 唯一 |
| `harness_attachment_links` | 附件引用；`event_id + source_kind + source_ref` 语义唯一 |

`harness_attachment_links` 已由 `V239` 建立并引用 CP `files(id)`。
`V243` 新增其余四表，并把 attachment link 收紧为 event 级 typed link。
`V253` 为 `harness_events` 增加 `raw_file_id`，并把大文本/工具输出指向
CP `files/blob_objects`；`content_text` 只保存有界预览。
五表都带 `workspace_id`、RLS 策略和 `xihe_cp_app` 授权；
所有 JDBC 读写都先设置 `app.workspace_id`。
Attachment bytes 仍只引用 `files(id) / blob_objects`，不在 PostgreSQL 复制。

## 3. Importer protocol

### 3.1 源 adapter

源 adapter 只读，不得写源目录、源数据库或源缓存。
adapter 至少提供：

1. `listSessions`：返回源会话描述、增量 cursor 与 source hash；
2. `preview`：返回事件数、附件数和来源摘要；
3. `read`：返回一次完整会话 payload；
4. `sourceKind` / `sourceId` / `label`：标识只读源。

当前 HTTP 入口是 MVC async：请求线程只做参数、权限和租户校验，扫描在线
虚拟线程执行，最多 2 个并发任务；单次 run 有 60s 扫描预算，超时按会话/
事件失败返回。durable job/status 仍为后续项；当前 async 入口只解决阻塞
请求线程，不承诺跨进程恢复。

### 3.2 幂等键

- Source：`source_kind + source_id`。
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
事件内容变更时，chunk 与 attachment link 必须按整个事件替换，
不能只追加；被删除的 chunk/link 必须在同一事务内清理。

### 3.3 增量与大对象

- Session 行保存 `source_hash`、`cursor`、`last_imported_at`。
- Source 行的 `last_import_at` 在成功写入至少一个 source session 后更新；
  失败或只有 dry-run 时不更新。
- source hash 相同仍需检查未导入或失败事件；只有事件全部已落库且
  hash 未变时才跳过整会话。
- source hash 改变时重读 session；内容未变的事件按 content hash 跳过，
  已有事件不因后续新增事件而被删除。
- 单事件失败可通过下一次导入重试；成功事件不重复写入。
- 不把源二进制的完整内容塞入 PostgreSQL；附件只保存 link 和已有 `files.id`。
- 超过 inline 预算的 event/tool body 写入 CP `files/blob_objects`，
  `harness_events.raw_file_id` 指向该逻辑文件；事件行不保存全文。
- 不自动下载远程 URL；远程附件默认 `metadata_only` 或 `missing`。

### 3.4 dry-run 与失败隔离

- `dry-run` 只执行 `listSessions + preview`，不得写 source/session/event/chunk/link。
- 每个 session 独立执行；一个 session 失败不能阻止其他 session 导入。
- 单会话失败只记录该 session 的错误码与摘要，不记录完整正文或密钥。
- 单事件失败只跳过该事件，不阻止同会话其他事件导入。
- 失败事件、附件拒绝和扫描预算通过 `ImportReport.issues` 返回。
- 文件 adapter 对单文件设置行数、事件数和 wall-clock 预算；超预算显式失败。
- JDBC 实现必须把单个 session 的 session/event/chunk/link 写入放在同一事务边界内；
  失败回滚该 session，不留下半套事件。

### 3.5 持久化实现

- `JdbcHarnessHistoryStore` 是生产实现；`InMemoryHarnessHistoryStore` 只用于协议测试。
- source/session/event/chunk/link 的五表查询都要求明确的 `workspaceId`。
- `applySession` 在一个事务内 upsert 该 session 和批次内事件；
  已存在且未变化的事件不删除，变化事件按 event 级替换 chunk/link。
- `isMaterializedFileUsable` 要求 `files.workspace_id` 与当前 workspace 一致，
  且 `files.status=active`、`blob_objects.status=committed`。

### 3.6 Adapter registry

`HarnessAdapterRegistry` 固定六个首期 source kind：

| Source | 当前能力 |
| --- | --- |
| `codex` | 真实 JSONL adapter；按 thread `session_id` 聚合 rollout |
| `pi` | 真实 JSONL adapter；一会话一文件 |
| `kilo` | 真实 SQLite reader；Kilo-family session/message/part |
| `mimo` | 复用 Kilo-family reader，独立 `mimo` 身份 |
| `opencode` | 真实 SQLite reader；`session_v2/session_message` |
| `dsh` | 真实 zstd multi-frame reader；过滤注入上下文 |

不可用 source 必须返回明确原因；不得以空 adapter 或伪造事件冒充已支持。
文件型 adapter 只遍历配置根下的真实普通文件，拒绝符号链接和路径逃逸。
Codex 支持 `sessions/` 与 `archived_sessions/`；Pi 支持 `sessions/<slug>/`。

## 4. 附件语义

| 状态 | 含义 | `file_id` |
| --- | --- | --- |
| `materialized` | 已有 CP `files.id`，字节由 Blob/File 层持有 | 必须非空 |
| `metadata_only` | 只保存来源元数据，不复制字节 | 必须为空 |
| `missing` | 源文件或源 blob 已不可用 | 必须为空 |
| `rejected` | 超过策略、类型不允许或不可信 | 必须为空 |

`materialized` 只复用已有 `FileStorageService` 逻辑文件，不复制 blob 字节。
在写入 link 前，store 必须确认 `fileId` 存在、`files.status=active` 且底层
blob 已可用；测试 fixture 使用显式注册的可用文件，避免伪造引用通过。
Importer 不建立第二套附件存储，也不把宿主绝对路径写入 API 或日志。

## 5. 可见性与权限

- 导入默认 `private`，owner 为发起导入的 principal。
- 默认不自动注入 Agent 上下文；只有显式检索/引用才进入上下文。
- `Authorizer` 在 source 级别检查导入权限；后续工作区分享需要独立能力。
- `AuditSink` 至少记录 dry-run/import 的 source、session、outcome 和计数。
- 审计不得记录消息正文、附件内容或源凭据。

## 6. 当前实现

已实现：

- `HarnessHistoryStore` 五表持久化接口；
- `HarnessSourceAdapter` 只读 adapter 契约；
- `HarnessImportService` 的 list/preview/dry-run/import、幂等、增量 hash、
  单会话/单事件失败隔离、扫描预算、chunk 切分与附件降级；
- `HarnessAdapterRegistry` 与六个 source kind 的可用性；
- Codex/Pi/Kilo/MiMo/OpenCode/DSH 的真实只读解析；
- read-only fixture、内存 store 与定向测试；
- 默认 private、authorizer/audit seam；
- `V243__task1819_harness_history.sql` 五表、typed link、RLS 和索引；
- `V253__task1839_harness_raw_blob_and_event_upsert.sql` 的 `raw_file_id`；
- `JdbcHarnessHistoryStore` 的 PostgreSQL 持久化；
- `POST /api/v1/harness/imports` 最小入口；没有 adapter 时明确返回
  `HARNESS_ADAPTER_UNAVAILABLE`，不伪造 adapter；
- `HarnessImportController` 使用当前租户 workspace，不接受客户端指定 workspace。
  用户认证后必须同时具备当前 workspace 上下文和 `action:WRITE_WORKSPACE_CONTENT`。
  同一路径的 OpenAPI delta（`sourceKind`、`dryRun` 与 `ImportReport` 响应）由
  task-1819 单独交接给 OpenAPI owner，见 `spec/harness-history-delta.md`；
  当前不修改 `spec/protocol/http/openapi.yaml`。

仍未完成：

- 历史浏览 UI、Agent search/read 工具面；
- 工作区分享、handoff、跨工作区搜索；
- durable audit、配额、GC 和持久 job/status 端点（当前扫描已移出请求线程）。

## 7. 验收

最小验收必须覆盖：

1. dry-run 不写任何 store；
2. 两个源会话中一个失败，另一个成功；
3. 重复导入同一 hash 且无新增事件时为 skipped；
4. 修改 hash 后重读，event/chunk 不重复；
5. 无源事件 ID 时派生键稳定；
6. `metadata_only` / `missing` / `rejected` 的 `file_id` 为空；
7. `materialized` 只引用已有 `files.id`，不复制字节；
8. 导入结果默认 private，审计只含元数据。
9. 大文本/工具输出落 `raw_file_id`，`content_text` 不超过预览预算。
10. 失败事件在下一轮导入可单独重试，成功事件不重复。
