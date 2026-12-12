---
title: DEV-001 - 羲和系统架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 1
created: 2026-05-28
updated: 2026-12-13
status: active
doc_type: architecture
---

# DEV-001: 羲和系统架构

> 定位：全系统心智模型——四模块边界、两条流、协议共性与跨模块契约。
> 读者：第一次接触 xh 的开发、测试与审查者。
> 不负责：端点字段、错误码与排障步骤；这些以 OpenAPI 与 `spec/` 为准。
> 语言与框架只描述当前参考实现，不是架构约束；跨模块契约的唯一权威是 `spec/`。

## 1. 全景

### 1.1. 四模块与静态边界

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    UI["UI<br/>Vue 3"] -->|"public HTTP + SSE"| CP["Control Plane<br/>Java / Spring Boot"]
    AG["Agent<br/>Python / LangChain"] -->|"internal HTTP + MCP"| CP
    CP -->|"service HTTP /internal/v1/runtime"| RT["Runtime<br/>Rust / Axum"]
    CP -->|"durable records"| PG[("PostgreSQL")]
    CP -->|"/internal/v1/llm/dispatch"| LLM["LLM Provider"]
```

四模块围绕 CP 组织：UI 与 Agent 只与 CP 对话，Runtime 承接执行面，CP 兼作协议与数据中枢。

| 模块 | 拥有 | 禁止 |
|---|---|---|
| UI | 用户动作、可见状态、浏览器连接 | 直连 Agent / Runtime、服务端裁决 |
| CP | 用户 / Workspace / Session 元数据、授权、账本、SSE 中继 | LLM 业务编排、把 Runtime transport 泄漏给 UI |
| Agent | LLM 编排、工具选择、事件、上下文装配 | 宿主文件与 Shell、直连 Runtime、通用授权裁决 |
| Runtime | 文件、命令、进程、Sandbox、MCP 会话执行 | public API、自动 host fallback |

硬约束：CP 先持久化 durable 状态，再向 UI / Agent 广播可恢复事件；领域 owner 不得因方便读取跨过 canonical 边界。

注：`spec/architecture/module-boundaries.md` 的静态图仍画 `Agent → LLM Provider`；实际 wire 是 Agent 渲染 body、CP 代发，以本文与代码为准。

### 1.2. 两条流

| 流 | 入口 | 事实源 | 规则 |
|---|---|---|---|
| 指令流 | REST、MCP、Runtime internal | OpenAPI / inventory | request/response、错误、幂等、超时 |
| 状态流 | Session SSE、Workspace SSE、用户通道 | 事件实现与 durable record | 顺序、重连、重复、终态 |

聊天指令流：

1. UI `POST /api/v1/chat`，`202` 返回 `runId`。
2. CP 过 gate 后落 `ChatRun` 与 user `Message`，以 `(userId, sessionId, Idempotency-Key)` 幂等。
3. CP 转 `POST /internal/v1/agent/chat`；Agent 按 apiType 渲染 body，经 `/internal/v1/llm/dispatch` 由 CP 代发。
4. Agent 流式回传 token；CP 中继到 `GET /api/v1/events?sessionId=` 的会话 SSE。
5. `done` 只结束当前 run；心跳 15 秒一次，不进业务气泡。

工具与文件不走聊天流：Agent 的 `tools/call` 经 CP 反代落到 Runtime 或外部 server。

UI 的文件与上传走 `/api/v1/workspaces/...` 的 REST；文件正文与目录树走 HTTP 或 MCP，不进入事件流。

状态流的链路：Runtime 或 storage watcher 发 `POST /internal/v1/runtime/workspaces/{workspaceId}/events`，CP 定序后再扇出到 UI 的 Workspace SSE。

重连语义按流分开：会话流靠 generation 与快照收敛；工作区 gap 发 `snapshot_required`；用户通道无 replay，丢 hint 只能重读投影。

### 1.3. 协议共性

| 面 | 规则 |
|---|---|
| route | public 用 `/api/v1`，service 用 `/internal/v1` |
| 认证 | `Authorization: Bearer`；用户 token 与服务 token 不混用 |
| JSON | XH 自有 JSON 用 camelCase；MCP 字段遵守 MCP 版本 |
| 错误 | RFC 9457 Problem Details，`code` 与 `requestId` 是跨层定位键 |
| ID | `runId` / `invocationId` + `toolCallId` / `jobId` + `runtimeJobId` 各归其 owner |
| 超时 | 每个跨模块边界显式超时，失败显式返回，不静默降级 |
| 不可信正文 | 用户问答正文不进日志、审计 detail、Problem detail 与 SSE 载荷 |

## 2. 模块边界与数据流

### 2.1. UI

- 只连 CP：`fetch` 加持久 SSE；三条流各管一段。
- 会话流 `GET /api/v1/events?sessionId=`：单活连接，事件按 `runId` 分流。
- 工作区流 `GET /api/v1/workspaces/{id}/events`：按 workspace 订阅文件事件。
- 用户通道 `GET /api/v1/user-events`：首帧 `connected`，无 replay，UI 必须重读投影。
- 零系统调用；只做展示与输入采集，不参与权限裁决。
- 状态归属：Session / Message / Run 权威在 CP；草稿在 UI；选中会话在 URL。
- store：`useSessionStore`、`useChatStore`、`useWorkspaceStore`、`useSettingsStore` 各管一域。
- 跨 store 同步只走显式事件或函数，不互相 import 内部状态。
- 切工作区丢弃旧 workspace 的异步响应，避免晚到响应污染新视图。
- 收到 401 清 token 并跳登录，不在 401 后循环重试。

### 2.2. Control Plane

CP 是唯一公开入口与状态中心：路由、认证、租户、授权、记账、SSE 中继与配置。

- 五类协议入口：聊天、会话 SSE、工作区 SSE、`POST /api/v1/mcp`、用户通道；其余管理面走 `/api/v1` REST。
- 入口顺序固定：认证 → 上下文校验 → 业务处理。
- 聊天前置校验 `hasEmitter`，缺失返回 `409 SSE_SUBSCRIPTION_REQUIRED`。
- 同会话并发 run 上限取 `maxConcurrentRunsPerSession`（默认 2），满才 `409 CHAT_IN_PROGRESS`。
- LLM 出网由 CP 代发：provider 凭据与 endpoint 常驻 CP，Agent 不持有。
- 包结构按能力切片：`chat/`、`mcp/`、`workspace/`、`operation/`、`policy/`、`event/`、`context/`、`provider/`、`oauth/`、`config/`。
- 技术层 `service/`、`entity/`、`repository/` 只收跨能力类型；CP 不做模块专属业务逻辑。
- 请求 ID 与 run ID 由过滤器生成并经响应头显式透传，禁止跨线程继承 MDC。
- 工作区创建：`storageMode` 必填且无默认值，省略返回 `400 INVALID_REQUEST`；direct-attach 落库前必须先经 Runtime probe。
- 执行模式切换只允许 owner 或 admin；运行中 Job 返回 `409 WORKSPACE_BUSY`。
- 删除工作区是能力判定：WS_OWNER 或 `cap:workspace:admin`；内容 `delete` 原子不构成凭据。
- 用户通道事件集封闭为 `connected`、`participant_notified`、`user_question`；每 user 上限 8，无 replay。
- 配置域权威是 `ConfigService.DOMAINS`；`api-request-templates` 无 schema，由 service 整域承载。

### 2.3. Agent

Agent 是 Python / LangChain 服务，只负责「怎么思考」，不负责「怎么出网」。

- 只提供 `/internal/v1/agent/**` 服务面：chat、health、approval、user-question、runs cancel 等。
- 渲染好的 LLM body 发到 CP 的 `/internal/v1/llm/dispatch`；embed 请求同走 CP。
- 上下文按固定槽位装配：`system`、`conversation_history`、`tools`、`rag_context`、`skill_catalog`、`agent_memory`、`env`。
- 合并规则：组件类型取并集、同类型模板优先、输出顺序稳定。
- 上下文变化写成事件，CP 读模型投影成快照；恢复从 durable 事件重建，不靠进程内存。
- L1 规则源 `RuntimeContextSourceClient.readAgents` 三态：`CONTENT` / `ABSENT` / `ERROR`；`ABSENT` 记 `missing`，是合法空。
- 读取失败分 `unavailable`（传输或 5xx）与 `failed`（4xx 或畸形 200）；只对前者重试一次。
- 工具面由 CP 的 `ToolFaceRegistry` 决定；插件目录在 run admission 冻结，运行中增删不影响本轮。
- 主体从 durable session / run / invocation 链派生，缺环或成环都 fail-closed。
- 终裁权在 CP：Agent 可报状态，但不能写 Run 终态。

### 2.4. Runtime

Runtime 是 Rust / Axum 服务，把「操作文件或命令」落成宿主副作用。

- 职责：懒物化 workspace、文件读写、后台 Job、checkpoint 影子 Git、文件事件上报、stdio MCP 会话。
- 全部服务路由在 `/internal/v1/runtime/`：`workspaces`、`files`、`jobs`、`checkpoints`、`mcp`、`events` 回送与 `diagnostics`。
- 路由表以 `packages/runtime/src/main.rs` 的 `build_app_router` 为准，不在文档抄快照。
- `/health` 是 liveness，正文恒为字面量 `OK`；`/ready` 是 readiness。
- workspace 首次操作才懒物化，不在 ready 阶段全量建。
- 路径按 workspace 作用域校验：拒绝逃逸、软链穿越与绝对路径注入。
- 执行后端由 `executionMode` 选择：`docker`、`windows-mxc`、`windows-host`，共用 `WorkspaceExecutionRouter` 与 `SandboxBackend` 接缝。
- 能力缺失显式 `UNSUPPORTED`；未知 workspace 或后端不可用显式失败，不回退宿主。
- `docker` 后端默认冻结：`XIHE_WORKSPACE_DOCKER_BACKEND` 默认 `disabled`，创建与操作返回 `409/503 BACKEND_DISABLED`。
- 因此可用面是 `direct_attach` 加 `windows-mxc` / `windows-host`；`managed_import` 只配 docker，实际不可用。
- stdio MCP 由 Runtime 以宿主子进程运行；docker 模式不启动 stdio MCP。
- 文件事件载荷只带相对路径、类型、来源与 sequence，不带正文。

Job 与 Checkpoint 的边界：

| 阶段 | 规则 |
|---|---|
| start | CP 先建 durable 行再派发；幂等由 CP 唯一索引负责 |
| running | 状态前进写 history；Runtime 回报执行事实 |
| cancel | 四阶段终止；未确认返回 502 |
| settle | 终态一次性，不可回退 |

- checkpoint capture 结果带 `sliceRef`、`changedFiles` 与 `state`；嵌套仓另带 `nestedRepos[]`。
- execute-revert 有三道 409 门：脏仓、未确认、跨根旧切片 `CROSS_ROOT_LEGACY_SLICE`。
- 能力探测失败只降级本块：CP 的 `GET /api/v1/workspaces/{id}/environment` 里 `jobCapability` 每次组装。
- Runtime 不可达记 `available=false + RUNTIME_UNREACHABLE`；docker 后端记 `501 CONTAINER_JOBS_SERVED_BY_DOCKER`。

### 2.5. MCP 通道

Agent 不直连后端，只认 CP 的一个逻辑入口。

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    A["Agent tools/call"] --> CP["CP POST /api/v1/mcp"]
    CP --> OWN["CP 自有工具"]
    CP --> RT["Runtime"]
    RT --> SYS["系统工具"]
    RT --> STD["stdio server（宿主进程）"]
    RT --> REM["remote server"]
```

- CP 解析 JSON-RPC、提取工具名、授权、路由与审计；不依赖 MCP SDK。
- 逻辑入口无协议会话：CP 不签发 `mcp-session-id`；入站带该头时返回 `403 MCP_SESSION_INVALID`。
- `tools/list` 合并系统、CP 自有、stdio 与 remote 工具，并建立 tool 到 server 的映射。
- 每个条目携带 `_meta.xihe/catalog`：`namespace`、`loading`、`alwaysLoad`、`risk` 与中英 `displayName` / `description`。
- 命名：系统工具用原名；冲突的 stdio / remote 工具加 `serverId__tool` 前缀，sticky 永不晋升。
- pre-dispatch 依次过上下文、会话授予、授权与策略闸；拒绝返回 HTTP 200 加 `isError` 信封，码在 `structuredContent.code`。
- 授权拒绝不建 invocation 与 approval；同时向会话 SSE 发 `tool_exec_denied` 或 `tool_exec_approval_required`。
- 稳定桥由单点开关 `XIHE_TOOL_SEARCH_ENABLED` 控制（默认开）：deferred schema 只经 `tool_search` 输出，调用前核对本 Run 的 schema 指纹；搜索不是授权。
- 远程 MCP：UI 发起 Authorization Code + PKCE；CP 存加密 refresh token，按 user / workspace / server 发短期 access token。
- 出网只经 Runtime host-side connector；workspace sandbox 不直接出网。
- 会话授予 PUT 是全量替换，`mcpServers`、`toolNames`、`skillIds`、`credentialIds` 四个键必须都出现，并带当前 revision。
- stdio server 的唯一定义点是实例注册表；工作区只维护启用与关闭集合，`stdio-servers` 投影由 Runtime 拉取，不是用户写 API。
- stdio v1 配置没有 `env` 字段，带 `env` 的写入返回 `400 STDIO_ENV_UNSUPPORTED`。
- plugin runner 的 env 是独立生命周期：先 `env_clear`，只保留 OS 白名单键，再叠加 `PluginRunnerSpec.env`。

### 2.6. Session 与状态归属

Session 是 CP 持有的会话容器，可选绑定 Workspace；Workspace 是独立资源。

- 领域对象：Session、Branch、Message、ChatRun、Participant、Follow-up。
- 每个 Session 恰有一个 root branch；派生会话由 `kind=spawn/fork` 与父 Session / Run 标识确定。
- 消息投递记在 `messages.delivery`（TO / CC）；省略 `toParticipantIds` 用会话默认 TO，显式空数组是 message-only，不创建 Run。
- 每个 AGENT TO 目标各起一个 Run；CC 与 HUMAN TO 只通知，不产生 Agent 回复。
- Follow-up 是 CP-owned durable 队列，每 Session 至多一个 active child；使用队列的部署只运行一个 active CP 实例。
- UI 路由是 `/workbench/:workspaceId/session/:sessionId`，没有独立的 `/chat` 路由。
- 附件持久化到 `{base}/{sessionId}/{fileId}`，刷新后仍可渲染。
- 切 Session 或 Workspace 时，以 CP 快照与投影收敛，不用旧异步响应拼状态。

## 3. 跨模块契约要点

### 3.1. 主体、授权与冻结

- 主体链从 durable session、run、invocation 派生；请求头不能把 User caller 变成 Agent。
- 授权在 capability atom 层求值（`PermissionAtomCatalog`），禁按角色名特判。
- 会话授予五层：实例注册表、工作区可用池、Agent 模板或主体、`session_grants`、`chat_run_grants`。
- 授予唯一读写面是 `GET|PUT /api/v1/sessions/{sessionId}/grant`；PUT 全量替换并带 revision。
- `NULL` 表示继承上层，`[]` 表示显式不给；越界返回 `*_GRANT_OUT_OF_BOUNDS`，不静默截断。
- Run admission 冻结 `chat_run_grants`；绑定 Run 的 `tools/list`、`tools/call`、`skill_read` 只读冻结值，缺冻结返回 `SESSION_GRANT_NOT_FROZEN`。
- Agent 侧 caller gate 核验 Session → ChatRun → invocation 链、owner 与 active lease，不满足即 `TOOL_CONTEXT_MISMATCH`。
- 用户直连 MCP 与 Agent-mediated 是两条独立授权路径，不能复用同一条链。
- 审批面是 tool face、approval-policy 与 grant reuse：在册且 manual 弹审批，在册且 auto 放行并记 `allowed_by`。
- Agent 主体的创建与绑定顺序固定：建主体 → 首绑工作区 → 建会话 → 再用 presets 增删角色。
- 禁授原子门先于 cap 门：前者 `409 AGENT_PRINCIPAL_FORBIDDEN_ATOMS`，后者 `409 ROLE_BINDING_EXCEEDS_CAP`。
- access token 携带 `users.token_version`，每请求按主键读用户行并比对；refresh token 走 `session_version`。
- 禁用、软删或重置密码时 `token_version` 与 `session_version` 必须在同一事务 bump，否则旧令牌仍可用。

### 3.2. 终态、恢复与对账

- Run 终态只有 `success`、`error`、`partial`、`ambiguous`；终态事务统一写 `terminal_at`。
- 取消由 CP 自主收敛：并行转发 Agent 与 Runtime，终态只由 CP 写；崩溃遗留 `cancelling` 收敛为 `cancelled`。
- 没有 lease 且超过宽限的非终态 run 收敛为 `ambiguous(CP_RECONCILED)`。
- 连接断且无法证明 provider 未执行时为 `ambiguous`；禁止自动 retry，确认后用新幂等键。
- Workspace Job 的 canonical state 在 `workspace_jobs`；`runtimeJobId` 只是 backend handle。
- Runtime bootId 变化时跨重启 Job 落 `interrupted`，不自动重放，避免同一副作用执行两次。
- Job output 分页按字节；容器销毁返回 `409 JOB_OUTPUT_LOST`，文件过期返回 `409 JOB_OUTPUT_EXPIRED`。
- Checkpoint 事实分两层：Runtime 管影子 Git，CP 存切片记录；回滚句柄恒为 `sliceRef`。
- 嵌套仓发现读面有 30 秒 TTL；声明、修改或删除根时立即 evict。
- 事件 gap 时发 `snapshot_required`，UI 走 HTTP / MCP 重建。
- UI 只在首个 token / reasoning / artifact 后创建 assistant 气泡，空失败不留 ghost row。

### 3.3. 配置、凭证与出网

- bootstrap / deploy env 与 ConfigService 业务配置是两层；域权威是 `ConfigService.DOMAINS`，不是 schema 文件集合。
- 工作区运行时 env 由 CP 唯一解析，只落 `sandboxSpec.env`；Runtime 不读声明、不读 credential vault。
- `secretRefs` 只允许本工作区 `WORKSPACE` 或 `INSTANCE` 凭证；secret 永不回显。
- 请求只能覆盖已声明的非敏感键；未声明键返回 400，不能放大实例 allowlist。
- `secretRefs` 在 spawn 前解析；授权缺失或凭证不可用 fail-closed，不回退宿主环境。
- 审计与日志只记键名、来源层、值指纹或长度，异常文本也不带值。
- env 与 DB 冲突显式呈现，不静默覆盖：env 锁定键返回 `409 CONFIG_ENV_LOCKED`，管理员锁定键返回 `409 CONFIG_KEY_LOCKED`。
- Provider 凭据与 OAuth token 都在 CP；Runtime 与 Agent 不持有 Provider 凭据。
- 受管 Node 供 stdio MCP 用：实例管理员显式安装固定版本，不改 `PATH`、不写注册表。

### 3.4. 工具面与沙盒

- 工具面由 CP 决定，Agent 不自造词表；外部 MCP 与 Skill 授予为空只表示零个外部工具，不关闭内置文件 / 命令工具面。
- `toolMode` 由 CP 按会话所在工作区推导：无工作区为 `none`，工作区会话恒为 `workspace`，Run 冻结该值。
- 沙盒按后端能力分级：`windows-mxc` 用 policy 路径白名单；`windows-host` 为 `canIsolateFilesystem=false`，只做路径守卫。
- `windows-host` 与 `windows-mxc` 都必须由用户显式选择，不能由后端故障自动触发。
- 后端能力由 Runtime 探测，CP 只透传 `available` 与 `unavailableReason`，不维护第二份能力常量表。
- 工具清单不在文档抄快照：核对时起栈后读真实 `tools/list` 响应。
- 稳定桥首轮 `tools[]` 只含 eager 工具与 `tool_search`、`tool_call`；deferred schema 不进首轮声明。
- `tool_call` 只接受本 Run 已搜索到的 deferred 工具，指纹不符必须重搜。
- 稳定分组是文件读写、目录浏览、命令执行、Job、Checkpoint 与事件。

### 3.5. 已知边界

- 共享工作区 v1 没有文件锁，靠 fork、branch、先声明再改与 checkpoint 协作。
- Runtime 不感知 `docker` 容器内在飞 Job；CP durable 门仍是主防线。
- `windows-host` 通道无 sandbox、无 policy 门；`windows-mxc` 的 stdio MCP 与 host 共用宿主 spawn，不能宣称已隔离。
- Runtime 无 per-request trace，文件读取失败在 Runtime 侧零日志。
- CP 自有网关工具没有 catalog 行，不追加 `mcp:` 通道资源。
- `Fake OAuth` / `Fake MCP` 只是 fixture，不能当真实链路完成。

### 3.6. 分支、模板与上下文

- 每个 Session 恰有一个 root branch；message、run 与 projection 都带 `branch_id`。
- 读快照的 `branchId` 与 `runId` 必须一致，冲突返回 `409 BRANCH_RUN_MISMATCH`。
- 写事件的请求体不得自带 `branch_id`，由 CP 从 `correlation_id` 派生。
- 上下文模板修订 append-only；Session 创建时钉住，Run admission 复制原子快照。
- API Request 模板与会话连接绑定；未绑定会话返回 `409 API_TYPE_REBIND_REQUIRED`。
- 手动 compact 必须带 `branchId`；活跃 run 返回 `409 BRANCH_LOCK`。

## 4. 指针

- 契约入口：`spec/README.md`；HTTP wire 与 schema：`spec/protocol/http/openapi.yaml`（源 `spec/protocol/http/src/`）。
- 事件流：`spec/protocol/event-stream.md`；MCP：`spec/protocol/mcp.md`。
- 模块边界与通信：`spec/architecture/module-boundaries.md`、`spec/architecture/communication.md`；会话：`spec/session/`。
- 接口盘点：`docs/api/inventory.md` 与 `docs/api/mcp-tools.md`。
- 代码锚点：`packages/ui`、`packages/agent`、`packages/control-plane`、`packages/runtime`。
- 相邻专篇：UI 见 DEV-010，沙盒后端见 DEV-031，配置见 DEV-003，认证矩阵见 DEV-024，已知问题见 DEV-018，术语见 DEV-030 §4。
