# XH Persistence Contract

> Contract status: `active`; implementation status: `partial`.
> Canonical owner: CP persistence owner.
> Consumers: CP Flyway/runtime, Java/Go/MoonBit conformance runners, review agents.
> Source: task-1758/task-1892; generated against A03 `291e8e7c1`.

本目录把 PostgreSQL 作为 XH 契约的一部分，冻结语言无关的表清单、所有权、workspace 边界、
RLS 目标态、事务边界和 RAG seed 样例。
它不复制生产 schema，也不替代 Flyway。

## 1. 文件

| 文件 | 内容 |
| --- | --- |
| `persistence-manifest.json` | 当前迁移集的表清单、迁移哈希、角色、索引、唯一约束、版本语义、RLS 与事务边界 |
| `persistence-manifest.schema.json` | manifest 的 JSON Schema |
| `generate-manifest.mjs` | 从 `V*.sql` 静态派生 manifest；不连接数据库 |
| `verify.mjs` | 无第三方依赖的 freshness、引用、枚举、哈希与 fixture 自检 |
| `../fixtures/rag/` | RAG canonical IDs、seed SQL、正反例与 fixture schema |

`liveTableCount` 从当前 `V*.sql` 最终存活表推导，以 `verify.mjs` 输出为准。
`flyway_schema_history` 由 Flyway 自建，不计入该数。

## 2. 读取约定

- manifest 是当前事实与目标态的组合；`rls.current` 是迁移事实，`rls.target` 是契约目标。
- `createdIn` 是首次创建该表的迁移；后续列、索引和约束的迁移记在各自条目。
- `renamedFrom`/`renamedIn` 保留改名链；旧表名不得作为新的查询入口。
- `versioning` 记录表内声明的 domain/format/adapter/normalized-schema 版本列，不表示运行时已完成版本切换。
- `ownerRole=xihe_migrator` 是全部契约表的 owner；`runtimeRole=xihe_cp_app` 只有 DML。
- `dataPlane=cp` 表示 CP 是唯一数据面；Agent/Runtime 不持有 PostgreSQL 角色或 DSN。
- `workspaceScope.kind=direct` 表示表上有直接 workspace key。
- `workspaceScope.kind=derived` 表示必须经 `via` 指定的父路径取得 workspace。
- `workspaceScope.kind=owner` 表示按 owner tuple 授权，不得由调用方补一个 workspace 放大。
- `workspaceScope.kind=mixed` 表示同一表内存在多层行，必须按 `keys` 的层字段分支求值。
- `workspaceScope.kind=instance` 表示实例级数据，不是租户私有数据。
- `rls.target=force` 表示目标态必须拥有 `ENABLE`、`FORCE` 与 workspace policy。
- `rls.target=parent` 表示隔离由父表执行；子表不能单独作为跨 workspace 查询入口。
- `rls.target=not-applicable` 不豁免 CP atom 授权、审批和审计。
- `transactionBoundaries` 只引用 `invariants.transactionBoundaries` 中已登记的边界。

任何字段或枚举的语义变化都必须提升 `version`，并同批更新 schema、verify 与下游 runner。
新增表、索引、唯一约束或迁移时，必须重新生成 manifest，不能手写一份派生清单。

## 3. 角色边界

| 角色 | 用途 | 禁止 |
| --- | --- | --- |
| `xihe_bootstrap` | 首次创建数据库、角色与扩展 | 运行期 DML、DDL、superuser |
| `xihe_migrator` | Flyway、schema 与表 owner | 作为 CP 运行期账号 |
| `xihe_cp_app` | CP 运行期 SELECT/INSERT/UPDATE/DELETE | DDL、superuser、BYPASSRLS、表 owner |
| Agent | 无 PostgreSQL 角色 | 接收 DSN、连接 PostgreSQL、读写 `document_chunks` |
| Runtime | 无 PostgreSQL 角色 | 参与 RAG、持有数据库凭据 |

`xihe_migrator` 与 `xihe_cp_app` 都是 `NOSUPERUSER NOBYPASSRLS`。
迁移 owner 与运行账号分离，CP 不靠 owner 身份绕过 RLS。

## 4. RLS 目标态

当前已对 `document_chunks`、V243 的五个 harness 基础表、V255 的 ingress 表、
V256 的 DSH v4 投影表和 V258 的 raw replay 表执行 `ENABLE + FORCE ROW LEVEL SECURITY`。
其他 workspace 表仍主要依赖 CP 应用层过滤；`rls.target=force` 是目标，不是已落地声明。

RLS 不变式：

1. 每次 RAG 事务先执行 `set_config('app.workspace_id', <uuid>, true)`。
2. 缺失或空 workspace 设置时，policy 必须 fail closed：可见 0 行、写入拒绝。
3. `document_chunks` 的 policy 必须同时覆盖 `USING` 与 `WITH CHECK`。
4. 跨 workspace 查询返回空集合；跨 workspace 删除返回 `RAG_DOCUMENT_NOT_FOUND`。
5. 表 owner 是 `xihe_migrator`；`FORCE RLS` 不能靠 owner 豁免。
6. CP 运行账号必须是 `xihe_cp_app`，不能是 superuser 或 `BYPASSRLS`。

### 主体数据分区目标（task-1908）

每实例数据库是持久化隔离边界，沿用 D-1999/D-2000。实例内按资源的权威 owner
执行行级授权；Agent Owner 只表达问责，不作为读取用户正文的替代授权。

Agent 数据分区目标为 `principal | acting_user | workspace`：

- `principal` 行只属于指定 Agent principal。
- `acting_user` 行必须绑定认证上下文派生的用户身份。
- `workspace` 行必须绑定当前 Workspace 并校验成员和 grant。
- 请求体不得自报 `acting_for_user_id`。
- 用户分区正文需用户授权或 break-glass。

统一记忆目标归属为 `user | agent | agent_user`。其身份键、生命周期和 refs
由 [Agent Context 与 Tool 边界](../agent/context-tool.md) 定义；本文件只约束
持久化隔离，不复制记忆业务 schema。上述 RLS/所有权规则仍是目标态；
除 manifest 已列明的表外，不代表当前已对所有表启用 FORCE RLS。

不要用 `scheduled_tasks`、`calendar_events` 或任何业务表充当通用事件总线。
`trigger_events` 是事件 outbox；`trigger_deliveries` 是投递账本；业务状态仍留在各自权威表。

## 5. 事务边界

| id | 原子边界 |
| --- | --- |
| `rag-workspace-write` | `document_chunks` 写入与成功 audit 行同事务；失败 audit 用 `REQUIRES_NEW` |
| `trigger-event-fanout` | 事件 fact、订阅快照、delivery 与 `fanout_at` 同事务 |
| `trigger-delivery-action` | delivery lease CAS 与动作落库；`delivery_id` 是下游幂等键 |
| `schedule-occurrence` | 认领 `scheduled_tasks`、写 occurrence、发布 `schedule.due`、推进 `next_fire_at` |
| `workspace-task-completion` | CAS `in_progress -> completed`、audit、route 投影与事件 fact 同事务 |
| `calendar-reminder-projection` | 日历权威行、提醒投影、时间源与订阅；改期/取消必须收口旧投影 |
| `harness-session-import` | source/session/event/chunk/attachment 投影按 workspace 事务替换 |

`workspace_task.completed` 的 `event_key` 必须包含 task id 与 CAS 后 revision。
`calendar.event.starting_soon` 的 `occurrence_key` 必须包含日历 occurrence 与 offset。
不要用 event id 或日历业务 id 单独做重复日历事件的去重键。

## 6. RAG fixtures

`spec/fixtures/rag/rag-seed.json` 提供：

- 两个 workspace、两个 user、两个 embedding profile 的 canonical IDs；
- 两个 provider connection 与两条 partition tuple；
- 两个 document、四个 chunk 与 one-hot 768 维 recipe；
- 同 workspace 搜索、跨 workspace 搜索、跨 workspace 删除、RLS、维度与 audit 正反例。

`spec/fixtures/rag/seed.sql` 只插入 `document_chunks`，不建表、不建角色、不写真实凭据。
它必须在隔离 PostgreSQL 17 + pgvector 中、V235 之后重放；不得对开发库或安装器库执行。

## 7. 自检

只读自检：

```powershell
node spec/persistence/verify.mjs
```

重新生成 manifest：

```powershell
node spec/persistence/generate-manifest.mjs
node spec/persistence/verify.mjs
```

生成器只读 `V*.sql` 与 fixture 文件，不连接 PostgreSQL，不执行迁移。
`verify.mjs` 会重算迁移哈希、fixture 哈希、表集合、索引、RLS 与枚举。

## 8. 已知差集

`persistence-manifest.json#knownGaps` 是机器可读的差集清单。

- `DEV-019` 仍写 53 张表、Agent 自建 `document_chunks` 与 1536 维；当前事实以
  `persistence-manifest.json` 与 `verify.mjs` 的迁移集读数、CP 建表与 768 维为准。
- `V201` 的 `embedding.profile` 只允许 instance/user 层；embedding 契约描述了 workspace 层，
  但本轮 fixture 固定使用 user 层，不把未落地层写成事实。
- 除 `document_chunks` 与 V243/V255/V256/V258 的 harness 表外，其他 workspace 表的
  `FORCE RLS` 仍是目标态；在后续迁移与双 workspace 探针落地前，不得宣称表级 RLS 已全覆盖。

这些差集不阻塞 manifest/fixture 作为跨语言基线，但改变任一条都属于契约变更。
