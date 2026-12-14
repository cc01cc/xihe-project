---
title: DEV-019 - 数据库设计与迁移
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 19
status: active
created: 2026-09-07
updated: 2026-12-13
doc_type: architecture
---

# DEV-019: 数据库设计与迁移

CP 的持久事实全部落在 PostgreSQL。读法只有一条：先按域看关系，再看单表约束，最后按迁移规则改 schema。
逐字段 DDL 以 Flyway SQL 为准，JPA Entity 次之；本文只记跨表结论与查询入口。

## 1. 口径

| 项 | 当前做法 |
|---|---|
| 数据库 | PostgreSQL 17 加 pgvector；镜像 `pgvector/pgvector:pg17` |
| 连接 | 用户 `xihe`；库随 stack 命名 `xihe_<n>`，dev 默认 12634 端口与 trust |
| schema 管理 | Flyway 是唯一 manager；`ddl-auto=validate` |
| 主键 | 原生 `UUID`；Java 侧外键用 `String` 加转换器 |
| 时间 | 一律 `TIMESTAMPTZ`，不存在裸 `TIMESTAMP` |
| 扩展 | `vector` 与 `ltree` 已启用；`document_chunks.embedding` 固定 768 维 |
| 删除 | workspace 软删；session 级联删 message 与 context；附件随 message 级联删 |

关键入口：

- Flyway 链：`packages/control-plane/src/main/resources/db/migration/`，`V1` 基线 schema、`V2` 基线 seed、`V3+` 增量。
- Entity 镜像：`packages/control-plane/src/main/java/.../cp/<capability>/entity/`，按能力切片分布。
- 连接配置：CP `application.properties` 的 datasource / flyway 段。
- pgvector 初始化：`postgres-init/01-enable-pgvector.sql`。
- Seed：`DataSeeder`；默认不建号，见 DEV-002。
- 契约清单：`spec/persistence/persistence-manifest.json`，`flyway_schema_history` 由 Flyway 自建，不计入契约表。

## 2. 按域看关系

| 域 | 关键表 | 关系 |
|---|---|---|
| 身份 | `users`、`instance_owner` | 用户是唯一登录主体；instance owner 是单例指针 |
| 协作 | `workspaces`、`grant_preset_bindings`、`grants`、`sessions`、`messages`、`chat_runs` | 成员来自角色绑定，能力原子落 `grants`；session 下挂 message 与 run |
| 执行 | `workspace_execution_specs`、`workspace_lifecycle_operations`、`run_checkpoints` | workspace 当前执行代数与生命周期操作 |
| 工具与 Provider | `mcp_remote_servers`、`mcp_stdio_servers`、`provider_connections`、`credentials` | 外部工具与模型连接分域存储 |
| 上下文与 RAG | `config`、`context_events`、`context_projections`、`document_chunks` | 配置分层；事件与投影按 session/branch 分键 |
| 审计与文件 | `files`、`audit_logs`、`v_audit_entries` | 文件与审计事实分离；view 只读 |
| 任务 | `task_plans`、`task_items`、`workspace_jobs`、`scheduled_tasks` | 长任务、定时唤醒与 Job 历史 |

跨域关系只在所属域显示；完整基数与字段以迁移 SQL 为准。
基线还含插件、技能、Harness 导入、日历与 Webhook 等域，按同一读法进入。

## 3. 关键约束

- 身份：`users.username` 唯一；`email` 可空但唯一；软删要求 `status=DISABLED`。`instance_owner` 带 `CHECK (id = 1)`，指针用户必须仍是 ADMIN。
- 工作区：`deleted_at` 软删；未删行的 `create_idempotency_key` 唯一；`execution_mode` 只取 `docker`、`windows-mxc`、`windows-host`。
- Session：`kind` 空为根，`spawn`/`fork` 为派生；context template 三元组全空或全非空；派生 provenance 四列同空同非空。
- Run：`chat_runs.idempotency_key` 必填，`(user_id, session_id, idempotency_key)` 唯一；终态含 `terminal_outcome`、`terminal_at`。
- 授权：`grants.permissions` 是 atom array；`agent_default` 每主体一行，`spawn`/`template` 可多行。
- 执行：`workspace_execution_specs` 的 `(workspace_id, generation)` 唯一并附 `sandbox_spec_hash`；`workspace_lifecycle_operations` 的 `accepted`/`running` 部分唯一。
- Provider：一个连接持一个 API Type，`(owner_type, owner_id, provider_id, connection_key)` 唯一；`credentials` 由 `owner_type + owner_id` 定主体，`lease` 与 `reveal` 是两条通道。
- 上下文：`context_events` 按 `session_id + sequence` 追加且唯一；`context_projections` 按 `session + branch + type` 唯一。
- 任务：`scheduled_tasks.trigger_kind` 取 `delay_once`、`cron`、`interval`，firing 用 CAS 认领。
- 删除与脱敏：软删保留行与时间戳；硬删只发生在 session、附件或明确清理路径；审计正文只放脱敏摘要。

## 4. 迁移规则

### 4.1 已合入迁移不可变

已合入的 `V*.sql` 逐字节只读。注释、格式、重命名与删除都算破坏：Flyway checksum 一旦变化，已执行迁移的库会在启动时拒绝起来。

### 4.2 编号登记

`node scripts/gates/check-migration-numbers.mts`（`mise run check:migrations`）核对迁移号与登记册：重号、登记册落后、新号未登记。
退出码 1 表示有 finding，2 表示判不了；2 不是绿。

### 4.3 覆盖与清单

迁移相关 CP 测试随迁移同批补齐。
新增表、索引、唯一约束或迁移后，必须用 `spec/persistence/generate-manifest.mjs` 重新生成 manifest，不能手写派生清单。
`node spec/persistence/verify.mjs` 做 freshness、引用、枚举与哈希自检；两者不一致时以自检为准。

### 4.4 开发期清库重建

开发期没有迁移包袱：schema 变更允许直接清空 dev 库重建，不写回填脚本（DEV-002 §6.3）。
逐版本说明不抄在正文，需要时直接读迁移 SQL。

## 5. 本地查看与排障

| 场景 | 命令 |
|---|---|
| 起 PG | `mise run dev:pg` |
| 直连 | `psql postgresql://xihe@localhost:12634/xihe_1` |
| 迁移水位 | `SELECT version, script, success FROM flyway_schema_history ORDER BY installed_rank;` |
| 最近轮次 | `SELECT id, session_id, status, terminal_outcome, error_code FROM chat_runs ORDER BY created_at DESC LIMIT 20;` |
| 当前执行代数 | `SELECT id, generation, storage_ref, sandbox_spec_hash FROM workspaces;` |
| 重置 admin | `mise run reset-admin` |
| 重建 dev 库 | `mise run dev:reset` |

排障按三步走：

1. 先查 `flyway_schema_history`：失败迁移的 `success=false` 会直接阻断启动。
2. 再查目标表的约束与索引：唯一冲突要看部分唯一索引，不能只看主键。
3. 最后查域服务日志：`chat_runs` 状态、`mcp_invocations` 是否 active、`workspace_jobs` 是否 orphaned。
