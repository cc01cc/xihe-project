---
title: DEV-014 - CP 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 14
status: active
created: 2026-09-03
updated: 2026-12-01
doc_type: architecture
---

# DEV-014: CP 架构

Control Plane（CP）是羲和的唯一入口和状态中心。它把 UI、Agent、Runtime 和外部 MCP 组织成一条可授权的请求链，同时保存会话、Run、审批与配置事实。CP 不做某个模块的专属业务逻辑；模块能力通过明确接口暴露，由 CP 负责路由、认证、转发和记账。

读完本文应当能回答四个问题：请求从哪里进入、认哪个主体、哪一层决定放行、失败时状态落在哪里。端点字段以 `spec/protocol/http/openapi.yaml` 与 `docs/api/inventory.md` 为准，本文只保留跨层结论。

```mermaid
flowchart LR
    UI["UI"] -->|"POST /api/v1/chat"| CP["CP"]
    CP -->|"POST /internal/v1/agent/chat"| AG["Agent"]
    AG -->|"SSE"| CP
    CP -->|"REST"| RT["Runtime"]
    CP -->|"MCP"| MCP["外部 MCP"]
```

## 1. 五条对外通道

CP 对外暴露五个入口。它们的共同点是：先认证，再校验上下文，最后才进入业务处理。

| 通道 | 入口 | 用途与关键约束 |
|---|---|---|
| 聊天 | `POST /api/v1/chat` | 必填 session、branch、content；202 返回 runId |
| 会话 SSE | `GET /api/v1/events` | 持久连接；done 只结束当前 run |
| Workspace SSE | `GET /api/v1/workspaces/{id}/events` | 文件事件；不要求 Session |
| MCP | `POST /api/v1/mcp` | JSON-RPC 解析、工具名提取、授权、转发 |
| 用户通知 | `GET /api/v1/user-events` | 按 user 订阅；不需要 workspace 头 |

聊天流量由 CP 中转，LLM 出网也由 CP 代发。Agent 只把按 apiType 渲染好的 body 发到 `/internal/v1/llm/dispatch`，provider 凭据与 endpoint 始终留在 CP。

**Follow-up Queue** 是 per-Session 的 durable FIFO，每个 Session 最多 5 条 outstanding。它要求同一时间只有一个活跃 CP 实例；多实例唤醒与恢复需要独立设计后才能启用。

**Run Guidance** 是 run-scoped durable 记录，与 Message、Follow-up、EventStore 分离。它只允许活跃 run 提交，同键幂等回放，终态收敛为 `terminal_expired`，不会迁移到续跑 run。

## 2. 认证与用户

### 2.1 认证入口

`/api/v1/auth/**` 是 permitAll：register、login、refresh、me。`GET /bootstrap-status` 恒返回 200，只回 `{initialized}`。本地免密模式已经移除，register 的密码必填。

登录按规范化账号加 IP 双维度固定窗口计数；超限返回 429 加 Retry-After。未知账号同样计数并执行 dummy BCrypt，避免通过响应时间探测账号是否存在。失败写 AUDIT JSONL，锁定写 `audit_logs`。

`X-Forwarded-For` 默认忽略，只信 `cp.auth.login.trusted-proxies` 中列出的代理。

### 2.2 实例 owner 与令牌撤销

`instance_owner` 是单例指针，不是第三种角色。只有当前 owner 可以转移它，转移必须口令复核，成功后写 durable 审计。读面不返回账号标识；没有 ADMIN 时 owner 字段为 null，接口仍返回 200。

角色变更按固定锁序：实例锁 → 守卫 → 角色写 → default resync → token_version + 1 → 审计。owner 保护先于 last-admin；角色未变是 200 空操作。

access token 携带 `users.token_version`。每个请求按主键读用户行并比对；`sub` 非法、行不存在、`tv` 缺失或不匹配一律 401，不变成 500。refresh token 走 `session_version`；禁用、软删或重置密码时，两列必须在同一事务 bump。

### 2.3 用户管理面

用户管理面有 6 条 route：列表、详情、建号、改状态、软删、重置密码，全部要求 ADMIN。唯一写者是 `UserAdminService`，单事务固定序为：实例锁 → 目标用户行锁 → 守卫 → 列写 → 双通道撤销 → 审计。

守卫顺序是 `SELF_OPERATION_FORBIDDEN` → `INSTANCE_OWNER_PROTECTED` → `LAST_ADMIN`。软删写 `deleted_at` 加 `DISABLED`，标识继续占用。注册策略为 `open` 或 `closed`；closed 时 register 返回 403 `REGISTRATION_CLOSED`。

## 3. Run 与会话

### 3.1 会话 SSE

`SseEmitterManager` 按 session 加 generation 保存单活连接，新连接会替换旧连接。chat 前先校验 `hasEmitter`；缺失时返回 409 `SSE_SUBSCRIPTION_REQUIRED`。同会话并发 run 默认上限为 2，超限返回 409 `CHAT_IN_PROGRESS`。

requestId 和 runId 由过滤器生成，经响应头显式透传；禁止跨线程继承 MDC。

### 3.2 ChatRun 终态

一次提交、CP 内 spawn、定时唤醒都会落 `chat_runs`；同幂等键不会重复起 Agent。终态是 `success`、`error`、`partial`、`ambiguous`；终态事务统一写 `terminal_at`。

取消由 CP 自主收敛：并行转发 Agent 和 Runtime 的取消请求，但终态只由 CP 写。崩溃遗留的 `cancelling` 在启动时收敛为 `cancelled`。没有 lease 且超过宽限的非终态 run，由 reconciler 收敛为 `ambiguous(CP_RECONCILED)`。

### 3.3 用量与上下文

用量唯一计算点在 run 终态：查 `pricing` 域，注入 cost 后同源落三处。没有 pricing 或 fallback 时 cost 为 null 并 warn，禁止写 0。

溢出恢复最多一次。首次溢出不得转发终态；二次超窗必须给显式文案。手动 compact 必须带 branchId；活跃 run 返回 409 `BRANCH_LOCK`。

### 3.4 Branch 与模板

每个 Session 恰有一个 root branch；message、run、projection 都带 `branch_id`。读快照的 `branchId` 与 `runId` 必须一致，冲突时返回 409 `BRANCH_RUN_MISMATCH`。

写事件可以带 `correlation_id`，由 CP 派生 branch；请求体不得自带 `branch_id`。上下文模板修订 append-only；Session 创建时钉住，Run admission 时复制原子快照。API Request 模板与会话连接绑定；未绑定会话返回 409 `API_TYPE_REBIND_REQUIRED`。

## 4. 审批、Checkpoint 与 Job

### 4.1 审批

审批的策略面是 tool face、approval-policy 与 grant reuse。规则是：在册且 manual 时弹审批；在册且 auto 时放行并记 `allowed_by`；不在册时授权通过后直过。

缺配置时回退代码默认清单；显式空数组表示什么都不问。run-scoped ASK 以 409 加 JSON-RPC `-32003` 返回；没有 run context 时使用 Problem Details。审批随 Run 终态收口：pending 过期，history 追加 expired。

### 4.2 Checkpoint

Runtime 负责影子 Git，CP 保存 workspace 切片记录。每行包含 `sliceRef`、`capturedAt`、`sourceRunId`、`changedFiles`、`state` 和 revert 记账。

`changedFiles` 是相邻链尾差异；前驱缺失时为空，不伪造全量。公共列表排除 expired；清理先删 shadow Git，再删记录行。revert 摘要只含计数、逐路径结果与安全原因，不含原始参数或文件内容。

### 4.3 Workspace Job

`workspace_jobs` 是 canonical state；`runtimeJobId` 只是 backend handle。start 幂等由 domain 唯一索引负责；同键不同 input 返回 409。

run、session、workspace 各自收口自己的 active Job。Runtime bootId 变化时 Job 落 `interrupted`，不自动重放。output 分页按字节 offset；容器销毁返回 409 `JOB_OUTPUT_LOST`，文件过期返回 409 `JOB_OUTPUT_EXPIRED`。

## 5. Workspace 与 Agent 主体

### 5.1 Workspace 创建

`storageMode` 必填且没有默认值；省略返回 400 `INVALID_REQUEST`。v1 矩阵中，`managed_import` 只配 Docker（已冻结）；`direct_attach` 只配 `windows-mxc` 或 `windows-host`。

direct-attach 落库前必须先经 Runtime probe；probe 失败不落库。创建前的能力预检可以返回 200 加 `available:false + reason`；Runtime 不可达返回 502。

删除是能力判定：WS_OWNER 或 `cap:workspace:admin`；内容 `delete` 原子不构成凭据。执行模式切换只允许 owner 或 admin；运行中 Job 返回 409 `WORKSPACE_BUSY`。

### 5.2 Agent principal

创建分两道门：用户级创建看 `CREATE_OWN_AGENT`；工作区档创建看 `MANAGE_WORKSPACE_AGENTS`。两门独立，不合并；旧 `scope` 字段返回 400，没有兼容分支。

正确顺序是：

1. `POST /api/v1/agent-principals` 建主体，instance 面，不绑工作区。
2. `PUT /api/v1/workspaces/{id}/agents/{pid}` 首绑，写 `workspace_agents` 与默认 WS_EDITOR 绑定。
3. `POST /api/v1/workspaces/{id}/sessions` 建会话。
4. 之后才用 presets 增删角色，该端点受 cap 约束。

禁授原子门先于 cap 门。前者返回 409 `AGENT_PRINCIPAL_FORBIDDEN_ATOMS`，后者返回 409 `ROLE_BINDING_EXCEEDS_CAP`。把两者当同一件事会误判成权限 bug。

### 5.3 成员与访问角色

成员事实唯一来源是 `role_bindings`；`workspace_users` 已删除。workspace ownerId 从最早授予的 WS_OWNER 绑定派生，不再存列。

工作区角色变更只做同事务物化与缓存失效，不 bump `token_version`。`PUT /bindings` 不得移除最后一枚可用 WS_OWNER，否则返回 409 `LAST_OWNER`。agent 主体禁授集合以 `PermissionAtomCatalog` 的标记为唯一真相。

### 5.4 运行时 env 注入

工作区运行时 env 不是 `ConfigService` 的 env overlay。CP 是唯一解析者：
工作区声明只落在 `sandboxSpec.env`，Runtime 不读声明、不读 credential vault。

- 写面：`POST /api/v1/workspaces` 与 `PATCH /api/v1/workspaces/{id}` 接收 `runtimeEnv`。
- `vars` 必须落在实例允许键内；`secretRefs` 只允许本工作区 `WORKSPACE` 或 `INSTANCE` 凭证。
- 读面：`GET /api/v1/workspaces/{id}` 默认只回键名、来源与凭证引用标识。
- 只有 owner/admin 显式传 `includeRuntimeEnvValues=true`，才回非敏感 `vars` 值；secret 永不回显。
- Job start：有效 env = 实例默认值 + 工作区 `vars` + 允许的请求覆盖。
- 请求只能覆盖已声明的非敏感键；未声明键返回 400，不能放大实例 allowlist。
- `secretRefs` 在 spawn 前解析；授权缺失或凭证不可用则 fail-closed，不回退宿主环境。
- 幂等：Job 输入摘要覆盖 env 键名与值指纹；同键不同 env 返回 409，不得重放旧 Job。
- 审计与日志只记键名、来源层、值指纹或长度；异常文本也不带值。

会话 v1 不新增独立 env map，执行 Job 时按引用继承工作区声明。
未来覆盖只能取允许键子集，并冻结进会话配置快照。
stdio MCP、plugin 与 HTTP/SSE MCP 的边界见 DEV-016；沙盒执行面见 DEV-031。
五概念对照见 DEV-003 §2.1。

## 6. 用户通知与问答

用户级 SSE 只认 user Bearer；首帧是 `connected`。事件集封闭为 `connected`、`participant_notified`、`user_question`。心跳 15 秒；每 user 上限 8；没有 replay，UI 必须重读投影。

用户问答有 3 条 public 加 1 条 internal。Agent 提问先落 durable 行，再推用户通知。子 run 不得提问；同 run 已有 live approval 或未决问句时拒绝。作答是 claim-then-deliver：只有 Agent 返回 2xx 才提交 answered，失败回滚并留 pending。读面先惰性 settle 超期行；没有调度器，长期不被读的行可能保持 pending。

## 7. 配置权威

合法配置域的唯一权威是 `ConfigService.DOMAINS`；schema 文件集合不是权威。

- 13 个域挂 `config-schemas/*.json`。
- `api-request-templates` 没有 schema，由 service 整域承载。
- 新增域要在 DOMAINS 登记，需要时加 schema，并同批更新机器门。
- 机器门断言 DOMAINS 与 schema 的差集，并钉住例外域不能经通用路径写任意键。

配置层的写权限、默认身份与生效顺序见 DEV-003。
