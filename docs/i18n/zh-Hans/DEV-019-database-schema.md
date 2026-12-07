---
title: DEV-019 - 数据库设计与迁移
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 19
status: active
created: 2026-09-07
updated: 2026-12-08
doc_type: architecture
---

# DEV-019: 数据库设计与迁移

CP 的所有持久事实都落在 PostgreSQL。表很多，但读法只有一条：先按域理解关系，再看单表约束，最后按迁移规则改 schema。逐字段 DDL 以 Flyway SQL 为准，JPA Entity 次之，本文字典只记跨表结论与查询入口。

## 1. 一眼看全

| 项 | 当前做法 |
|---|---|
| 数据库 | PostgreSQL 17 加 pgvector；镜像 `pgvector/pgvector:pg17` |
| 连接 | dev 端口 12634；库和用户都是 `xihe`；密码走 `.env.dev`，默认 trust |
| schema 管理 | Flyway 是唯一 manager；`ddl-auto=validate` |
| 主键 | PostgreSQL 原生 `UUID`；Java 侧外键用 `String` 加转换器 |
| 时间 | 一律 `TIMESTAMPTZ`；不存在裸 `TIMESTAMP` |
| 删除 | workspace 软删；session 级联删 message 和 context；file 的 message 引用置空 |
| 扩展 | V1 启用 `vector`；V163 启用 `ltree`；CP 在 V235 创建 `document_chunks` |
| 表数 | 153 张 Flyway 契约表，加 `flyway_schema_history` 和 1 个 audit view |

关键入口是：

| 入口 | 位置 |
|---|---|
| Flyway 链 | `packages/control-plane/src/main/resources/db/migration/` |
| Entity 镜像 | `packages/control-plane/src/main/java/.../cp/entity/` |
| 连接配置 | CP `application.properties` 的 datasource / flyway 段 |
| pgvector 初始化 | `postgres-init/01-enable-pgvector.sql` |
| Seed | `DataSeeder`；默认不建号，见 DEV-002 §2.1 |

## 2. 按域理解关系

一百五十多张表不能一张总图塞完。先按域建立心智模型，再进入该域的表细节：

| 域 | 关键表 | 关系 |
|---|---|---|
| 身份 | `users`、`instance_owner` | 用户是唯一登录主体；instance owner 是单例指针 |
| 协作 | `workspaces`、`role_bindings`、`sessions`、`messages`、`chat_runs` | workspace 归属由成员绑定派生；session 下挂 message 与 run |
| 执行 | `workspace_execution_specs`、`workspace_lifecycle_operations`、`run_checkpoints` | workspace 的当前执行代数与生命周期操作 |
| 工具与 Provider | `mcp_remote_servers`、`mcp_stdio_servers`、`provider_connections`、`credentials` | 外部工具与模型连接分域存储 |
| 上下文与 RAG | `config`、`context_events`、`context_projections`、`document_chunks` | 配置分层；事件与投影按 session/branch 分键；RAG 表由 CP 持有 |
| 审计与文件 | `files`、`audit_logs`、`v_audit_entries` | 文件与审计事实分离；view 只读 |
| 任务 | `task_plans`、`task_items`、`workspace_jobs`、`scheduled_tasks` | 长任务、定时唤醒与 Job 历史 |
| 账本 | `mcp_invocations`、`mcp_attempts`、`mcp_dispatch_history`、`chat_run_history` | append-only 执行事实 |

跨域关系只在所属域显示。完整基数和字段以各迁移文件为准。下面的总览图只画主链路：

```mermaid
erDiagram
    users ||--o{ workspaces : owns
    workspaces ||--o{ sessions : contains
    sessions ||--o{ messages : has
    sessions ||--o{ chat_runs : runs
    chat_runs ||--o{ run_checkpoints : captures
    chat_runs ||--o{ mcp_invocations : invokes
    workspaces ||--o{ workspace_jobs : runs
    provider_connections ||--o{ sessions : binds
    credentials ||--o{ credential_events : audits
```

## 3. 域表速查

### 3.1 身份

`users` 存 `id`、`email`、`password_hash`、`role`、`name`、`avatar`、`created_at`、`updated_at`。`email` 与 `username` 各有唯一约束，`role` 只允许 `USER` 和 `ADMIN`。

`instance_owner` 是单行表，带 `CHECK (id = 1)`；它指向的用户必须仍是 ADMIN。

### 3.2 协作与运行

| 表 | 关键约束 |
|---|---|
| `workspaces` | `deleted_at` 软删；活跃 owner 部分唯一；storage 由 `storage_ref` 派生 |
| `sessions` | 单父 provenance；`kind` 为 `root/spawn/fork`；context template 三元组全空或全非空 |
| `messages` | `session_id` 级联删；`run_id` 可空 |
| `chat_runs` | 幂等键 `(user_id, session_id, idempotency_key)`；终态含 `terminal_outcome`、`terminal_at` |
| `grants` | `permissions` 是 atom array；default/direct 每主体一份；spawn/template 可多条 |
| `run_checkpoints` | workspace 时间线切片；公共列表排除 `expired` |
| `approval_requests` | 人审工具动作；`origin` 区分 CP gate 与 Agent relay |
| `session_follow_up_items` | 每 Session durable FIFO；未结束项硬上限为 5 |

### 3.3 执行、工具与 Provider

| 表 | 关键约束 |
|---|---|
| `workspace_execution_specs` | 每 workspace 按 generation 前进；当前生效 spec 有 hash 快照 |
| `workspace_lifecycle_operations` | 资源释放的 durable 幂等操作；active 部分唯一 |
| `mcp_remote_servers` / `mcp_stdio_servers` | 远程与本地工具分载体 |
| `mcp_tool_aliases` | sticky 别名；冲突只给新者加前缀 |
| `provider_connections` | 一个连接持一个 API Type；`connectionKey` 在 owner+provider 内唯一 |
| `credentials` | 两级 owner；token 或 key_pair；租赁与 reveal 是不同通道 |

### 3.4 上下文、审计与任务

`config` 分 `instance`、`workspace`、`user` 三层；`config_audit` 记录变更。

`context_events` 按 `session_id + sequence` 追加；`context_projections` 按 `session + branch + type` 唯一。

`files` 记录附件和 workspace 文件；orphan 附件按 24 小时定时清理。`audit_logs` 是 durable 审计；`v_audit_entries` 是只读合并视图。

`task_plans` 和 `task_items` 保留任务连续性；`workspace_jobs` 是 Job 的 canonical state。`scheduled_tasks` 支持 delay_once 与 cron；firing 用 CAS 认领。

### 3.5 已退役

V56 删除了 Operation Ledger 的六张表；旧 `workspace_snapshots` 与 `approval_requests.snapshot_id` 在 V28 删除。不要在代码或文档里新增基于旧 Ledger 的读写路径。

## 4. 迁移规则

### 4.1 已合入的迁移不可变

已合入 develop 的 `V*.sql` 逐字节只读。注释、格式、重命名和删除都算破坏；Flyway checksum 会让所有已迁移库在启动时拒绝起来。

```powershell
mise run check:migration-immutability
```

本门默认阻断。逃生口只有成对的 `--allow-published-edit <V> --reason <text>` 与 `--report-only`，命令行和输出双留痕。没有任何环境变量能关掉本门。

### 4.2 编号登记

```powershell
mise run check:migrations
```

这条命令核对迁移号与工作区登记册，检查重号、登记册落后、新号未登记。退出码 1 表示有 finding，2 表示判不了；2 不是绿。

### 4.3 迁移覆盖

```powershell
mise run test:cp:migration
```

只跑“登记迁移与测试类映射”覆盖到的 CP 测试。漏映射时脚本先 exit 1 并点名文件。

### 4.4 当前链的阅读方式

V1 是 rebaseline 基线；当前迁移链到 V288。V56 退役 Ledger；V70、V71 未使用；
V235 建立 CP 持有的 `document_chunks`，V286 引入工作根四轴模型，
V287 补齐 `context-templates` 的 `workspace-default` 层声明；
V288 给 `context_source_hashes` 增加 `root_id`，收口 working root 上下文。
迁移数、最大版本与逐文件哈希以 `spec/persistence/persistence-manifest.json` 和
`node spec/persistence/verify.mjs` 输出为准。

schema 变更允许直接清 dev 库重建，见 DEV-002 §8.3；不写回填脚本。逐版本说明不重复抄在正文；需要时看迁移 SQL 与证据目录。

## 5. 本地查看与排障

| 场景 | 命令 |
|---|---|
| 起 PG | `mise run dev:host` |
| 直连 | `psql postgresql://xihe@localhost:12634/xihe` |
| 迁移水位 | `SELECT version, script, success FROM flyway_schema_history ORDER BY installed_rank;` |
| 向量扩展 | `SELECT * FROM pg_extension WHERE extname='vector';` |
| RAG 维度 | 查 `document_chunks.embedding` 的 `atttypmod`，预期 768 |
| 当前执行代数 | `SELECT id, generation, storage_ref, sandbox_spec_hash FROM workspaces;` |
| 最近轮次 | `SELECT id, session_id, status, terminal_outcome, error_code FROM chat_runs ORDER BY created_at DESC LIMIT 20;` |
| 重置 admin | `mise run reset-admin` |
| 重建 dev 库 | `mise run dev:reset` |

排障按三步走：

1. 先查 `flyway_schema_history`。失败迁移的 `success=false` 会直接阻断启动。
2. 再查目标表的约束与索引。唯一冲突要看部分唯一索引，不能只看主键。
3. 最后查域服务日志：`chat_runs` 状态、`mcp_invocations` 是否 active、`workspace_jobs` 是否 orphaned。

删除与脱敏约定：

- 软删保留行与时间戳；硬删只发生在 session、附件或明确清理路径。
- 审计正文只放脱敏摘要；不把凭据、正文或原始参数写进 `audit_logs`。
