---
title: DEV-014 - CP 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 14
status: active
created: 2026-09-03
updated: 2026-11-30
doc_type: architecture
---

# DEV-014: CP 架构

> 定位：Control Plane 的通道、认证、Run、审批、主体边界与配置权威。
> CP 负责路由、认证、MCP 反代、状态广播、会话管理与统一配置；不做模块专属业务逻辑。
> 端点以 `docs/api/openapi.yaml` 与 `docs/api/inventory.md` 为准；本文只留跨层结论。

```mermaid
flowchart LR
    UI["UI"] -->|"POST /api/v1/chat"| CP["CP"]
    CP -->|"POST /internal/v1/agent/chat"| AG["Agent"]
    AG -->|"SSE"| CP
    CP -->|"REST"| RT["Runtime"]
    CP -->|"MCP"| MCP["外部 MCP"]
```

## 1. 通道

| 通道 | 入口 | 要点 |
|---|---|---|
| 聊天 | `POST /api/v1/chat` | 必填 session/branch/content，202 返回 runId |
| 会话 SSE | `GET /api/v1/events` | 持久连接；done 只结束当前 run |
| Workspace SSE | `GET /api/v1/workspaces/{id}/events` | 文件事件；不要求 Session |
| MCP | `POST /api/v1/mcp` | JSON-RPC 解析、工具名提取、授权、转发 |
| 用户通知 | `GET /api/v1/user-events` | 按 user 订阅；不需要 workspace 头 |

聊天流量由 CP 中转；LLM 出网也由 CP 代发。Agent 只把按 apiType 渲染的 body
发到 `/internal/v1/llm/dispatch`，CP 持 provider 凭据与 endpoint。

**Follow-up Queue**：per-Session durable FIFO，每 Session 最多 5 条 outstanding。
要求单个活跃 CP 实例；多实例唤醒与恢复需独立设计后才能启用。

**Run Guidance**：run-scoped durable 记录，与 Message/Follow-up/EventStore 分离。
只允许活跃 run 提交；同键幂等回放；终态收敛为 `terminal_expired`，不迁移到续跑 run。

## 2. 认证与用户

### 2.1 入口

- `/api/v1/auth/**` permitAll：register/login/refresh/me。
- `GET /bootstrap-status` 恒 200，只回 `{initialized}`。
- 本地模式已移除；register 密码必填。
- 登录按规范化账号 + IP 双维度固定窗口计数；超限 429 + Retry-After。
- 未知账号同样计数并执行 dummy BCrypt；失败写 AUDIT JSONL，锁定写 `audit_logs`。
- `X-Forwarded-For` 默认忽略，只信 `cp.auth.login.trusted-proxies`。

### 2.2 实例 owner 与令牌撤销

`instance_owner` 是单例指针，不是第三种角色：

- 只有当前 owner 可转移；必须口令复核；成功写 durable 审计。
- 读面不返回账号标识；无 ADMIN 时 owner 字段为 null 且仍 200。
- 角色变更按固定锁序：实例锁 → 守卫 → 角色写 → default resync → token_version + 1 → 审计。
- owner 保护先于 last-admin；角色未变是 200 空操作。

access token 携带 `users.token_version`。每个请求按主键读用户行并比对；
`sub` 非法、行不存在、`tv` 缺失或不匹配一律 401，不变成 500。
refresh token 走 `session_version`，禁用/软删/重置密码时两列同事务 bump。

### 2.3 用户管理面

6 条 route：列表、详情、建号、改状态、软删、重置密码；全部 ADMIN。
唯一写者 `UserAdminService`，单事务固定序：实例锁 → 目标用户行锁 → 守卫 → 列写 → 双通道撤销 → 审计。

- 守卫顺序：`SELF_OPERATION_FORBIDDEN` → `INSTANCE_OWNER_PROTECTED` → `LAST_ADMIN`。
- 软删写 `deleted_at + DISABLED`；标识继续占用。
- 注册策略 `open/closed`；closed 时 register 403 `REGISTRATION_CLOSED`。

## 3. Run 与会话

### 3.1 会话 SSE

- `SseEmitterManager` 按 session + generation 存单活连接；新连接替换旧连接。
- chat 前先校验 `hasEmitter`；缺失 409 `SSE_SUBSCRIPTION_REQUIRED`。
- 同会话并发 run 默认上限 2；超限 409 `CHAT_IN_PROGRESS`。
- requestId/runId 由过滤器生成，经响应头显式透传；禁止跨线程继承 MDC。

### 3.2 ChatRun 终态

- 一次提交、CP 内 spawn、定时唤醒都落 `chat_runs`；同幂等键不重复起 Agent。
- 终态：`success/error/partial/ambiguous`；终态事务统一写 `terminal_at`。
- 取消由 CP 自主收敛：并行转发 Agent 与 Runtime 取消，终态只写 CP。
- 崩溃遗留的 `cancelling` 启动时收敛为 `cancelled`。
- 无 lease 且超宽限的非终态 run 由 reconciler 收敛为 `ambiguous(CP_RECONCILED)`。

### 3.3 用量与上下文

- 用量唯一计算点：run 终态查 `pricing` 域，注入 cost 后同源落三处。
- 无 pricing 或 fallback ⇒ cost=null 并 warn，禁写 0。
- 溢出恢复最多一次；首次溢出不得转发终态，二次超窗必须给显式文案。
- 手动 compact 必须带 branchId；活跃 run 返回 409 `BRANCH_LOCK`。

### 3.4 Branch 与模板

- 每 Session 恰一 root branch；message/run/projection 带 branch_id。
- 读快照的 branchId 与 runId 必须一致；冲突 409 `BRANCH_RUN_MISMATCH`。
- 写事件可带 correlation_id，由 CP 派生 branch；请求体不得自带 branch_id。
- 上下文模板修订 append-only；Session 创建时钉住，Run admission 时复制原子快照。
- API Request 模板与会话连接绑定；未绑定会话返回 409 `API_TYPE_REBIND_REQUIRED`。

## 4. 审批、Checkpoint 与 Job

### 4.1 审批

- 策略面 = tool face + approval-policy + grant reuse。
- 在册 + manual ⇒ 弹审批；在册 + auto ⇒ 放行并记 allowed_by；不在册 ⇒ 授权后直过。
- 缺配置回退代码默认清单；显式空数组表示什么都不问。
- run-scoped ASK 以 409 + JSON-RPC `-32003` 返回；无 run context 用 Problem Details。
- 审批随 Run 终态收口：pending 过期，history 追加 expired。

### 4.2 Checkpoint

- Runtime 负责影子 Git；CP 存 workspace 切片记录。
- 每行含 sliceRef、capturedAt、sourceRunId、changedFiles、state、revert bookkeeping。
- `changedFiles` 是相邻链尾差异；前驱缺失时为空，不伪造全量。
- 公共列表排除 expired；清理先删 shadow Git，再删记录行。
- revert 摘要只含计数、逐路径结果与安全原因，不含原始参数或文件内容。

### 4.3 Workspace Job

- `workspace_jobs` 是 canonical state；`runtimeJobId` 是 backend handle。
- start 幂等只由 domain 唯一索引负责；同键不同 input ⇒ 409。
- run/session/workspace scope 收口各自 active Job。
- Runtime bootId 变化 ⇒ Job 落 `interrupted`，不自动重放。
- output 分页按字节 offset；容器销毁 409 `JOB_OUTPUT_LOST`，文件过期 409 `JOB_OUTPUT_EXPIRED`。

## 5. Workspace 与 Agent 主体

### 5.1 Workspace 创建

- `storageMode` 必填、无默认值；省略 400 `INVALID_REQUEST`。
- v1 矩阵：`managed_import` 仅 docker（冻结）；`direct_attach` 仅 windows-mxc/windows-host。
- direct-attach 落库前先经 Runtime probe；probe 失败不落库。
- 创建前能力预检 200 可带 `available:false + reason`；Runtime 不可达 502。
- 删除是能力判定：WS_OWNER 或 `cap:workspace:admin`；内容 `delete` 原子不构成凭据。
- 执行模式切换仅 owner/admin；运行中 Job 返回 409 `WORKSPACE_BUSY`。

### 5.2 Agent principal

创建分两门：用户级创建看 `CREATE_OWN_AGENT`；工作区档创建看 `MANAGE_WORKSPACE_AGENTS`。
两门独立不合并；旧 `scope` 字段返回 400，无兼容分支。

唯一正确顺序：

1. `POST /api/v1/agent-principals` 建主体，instance 面，不绑工作区。
2. `PUT /api/v1/workspaces/{id}/agents/{pid}` 首绑，写 workspace_agents 与默认 WS_EDITOR 绑定。
3. `POST /api/v1/workspaces/{id}/sessions` 建会话。
4. 之后才用 presets 增删角色；该端点受 cap 约束。

两道独立门：先禁授原子门，再 cap 门。前者 409 `AGENT_PRINCIPAL_FORBIDDEN_ATOMS`，
后者 409 `ROLE_BINDING_EXCEEDS_CAP`。把两者当同一件事会误判成权限 bug。

### 5.3 成员与访问角色

- 成员事实唯一来源是 `role_bindings`；`workspace_users` 已删除。
- workspace ownerId 从最早授予的 WS_OWNER 绑定派生，不再存列。
- 工作区角色变更只做同事务物化与缓存失效，不 bump token_version。
- `PUT /bindings` 不得移除最后一枚可用 WS_OWNER，否则 409 `LAST_OWNER`。
- agent 主体禁授集合以 `PermissionAtomCatalog` 的标记为唯一真相。

## 6. 用户通知与问答

**用户级 SSE**：只认 user Bearer；首帧 `connected`；事件集封闭：
`connected`、`participant_notified`、`user_question`。
心跳 15s；每 user 上限 8；无 replay，UI 必须重读投影。

**用户问答**：3 条 public + 1 条 internal；Agent 提问先落 durable 行，再推用户通知。
子 run 不得提问；同 run 已有 live approval 或未决问句时拒绝。
作答是 claim-then-deliver：只有 Agent 2xx 才提交 answered；失败回滚留 pending。
读面先惰性 settle 超期行；无调度器，长期不被读的行可能保持 pending。

## 7. 配置权威

合法配置域的权威是 `ConfigService.DOMAINS`；schema 文件集合不是权威。

- 13 个域挂 `config-schemas/*.json`。
- `api-request-templates` 无 schema，由 service 整域承载。
- 新增域 = 在 DOMAINS 登记 + 需要时加 schema + 同批更新机器门。
- 机器门断言 DOMAINS 与 schema 的差集，并钉住例外域不能经通用路径写任意键。

配置层的写权限、默认身份与生效顺序见 DEV-003。
