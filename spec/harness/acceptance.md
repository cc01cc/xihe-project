# Harness 版本化外部历史只读验收

> 契约状态：`proposed`
> 验收状态：`partial`
> 来源：task-1887
> 更新：2026-12-04

本文件定义 task-1887 的独立只读验收边界。验收只证明外部历史导入、版本探测、
版本化投影与 raw replay 不会写入 XH 原生状态，不把最小切片表述为完整历史导入。

## 验收矩阵

| 验收项 | 验收面 | 判据 |
| --- | --- | --- |
| 原生状态零写入 | 真实 PostgreSQL | 导入与 replay 前后 `sessions`、`messages`、`chat_runs`、`session_participants`、`workspace_tasks`、`team_tasks` 行数一致 |
| DSH 会话树 | 真实 PostgreSQL | root + child + depth2；`parent_session_id` 与 `delegation_depth` 与 header 一致 |
| Catalog 交叉校验 | 真实 PostgreSQL | `subagent/catalog` 的 `childId` 只标 `edge_matched`，不替代 header 边 |
| 任务板折叠 | 真实 PostgreSQL | `team/task` 只保留更高 revision；`deleted` 保留 tombstone |
| TODO 快照 | 真实 PostgreSQL | `todo/write` 只保留最高 `seq` 的全量快照，不与任务板合并 |
| 审批与后台任务 | 真实 PostgreSQL | `approval/asked` + `approval/decided`、`job/registered` + `job/settled` 成对保留 |
| 变更语义 | 真实 PostgreSQL | `workspace/changes` 只保留 `turn`；diff 来自工具事件 |
| raw snapshot | 真实 PostgreSQL + BlobStore | raw 字节进入 CP files/blob；多 frame 元数据可查 |
| raw replay | 真实 PostgreSQL + BlobStore | 删除投影后从 raw 重建，计数与 projection hash 与快照一致 |
| raw fail closed | 真实 PostgreSQL + BlobStore | 缺失返回 `HARNESS_RAW_MISSING`；byte/frame/projection hash 或计数不一致返回 `HARNESS_REPLAY_MISMATCH`，且不替换投影 |
| frame 完整性 | 真实 PostgreSQL + BlobStore | 删除或篡改 `harness_raw_frames` 的 frame/hash/size 后 replay fail closed，错误 detail 带 frame 与字段 |
| retention sweep | 真实 PostgreSQL + BlobStore | 到期快照被 tombstone 为 `purged`、清 `storage_file_id`、软删 file；投影缺失时标 `blocked` 且保留 raw |
| 未知主版本 | 真实 PostgreSQL | 返回 `HARNESS_FORMAT_UNSUPPORTED`；只写 ingress，零投影写入 |
| 旧域只读 | 真实 PostgreSQL | 不支持的 v5 探测不修改既有 v4 域 |
| 跨来源搜索 | 真实 PostgreSQL | 搜索返回 `sourceKind`/`formatFamily`/`formatVersion` 与命中计数，不返回正文 |
| 显式读取 | 真实 PostgreSQL | 只有显式 `read` 返回正文；搜索结果不包含正文组件 |

## 测试入口

```text
HarnessReadOnlyAcceptancePostgresTest
HarnessRawSnapshotPostgresTest
HarnessReplayControllerTest
```

在已迁移的冻结 HEAD 上运行：

```powershell
cd H:\zeogit\one\A03-xihe\packages\control-plane
& ../../scripts/cp-mvn.ps1 -TargetDir G:/zeotmp/task-1887 -o -q test "-Dtest=HarnessReadOnlyAcceptancePostgresTest,HarnessRawSnapshotPostgresTest,HarnessReplayControllerTest"
```

Docker 不可用时类会被跳过；跳过不等于通过。真实 PG 读数必须来自
Testcontainers + Flyway 迁移后的数据库，不得用内存 store 冒充。

## 证据边界

- 真实 PG 用例使用 CP `JdbcHarnessHistoryStore`、`JdbcHarnessIngressStore`、
  `JdbcHarnessDomainStore`、`JdbcHarnessRawSnapshotStore` 与 `FileStorageService`。
- DSH fixture 只构造源文件，不写宿主真实 harness 目录。
- raw replay 删除投影后从 CP-owned raw snapshot 重建，不访问源目录。
- 搜索结果无正文组件；正文只能经显式 `read` 获取。
- 当前测试不宣称 Agent 上下文已完成：未发现自动注入 seam，端到端上下文属于
  task-1840。

## 未闭合项

- 同一 harness 的两个格式版本并存尚未可验收：当前 DSH adapter 只声明 v4，
  store 只有 `harness_dsh_v4_*`。v5 探测按契约 fail closed，但“新版本域与旧版本域
  并存且旧域只读”需要先有 v5 域，不能由 v4 测试替代。
- 未显式 search/read 的 Agent 上下文注入无法在 CP 内做端到端断言，因为当前没有
  自动注入 consumer；本卡只证明搜索面无正文、读取必须显式。
