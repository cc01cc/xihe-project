---
name: xc-cross-cutting-checklist
description: XH跨协议/跨服务变更checklist:API契约,SSE,AgentEvent,durable record,UI store,OpenAPI,Flyway,env,test.涉及ui/cp/agent三层时使用.
---

# XH 跨协议/跨服务一致性 Checklist

XH 单仓库分四包：UI（Vue 3）/ CP（Java 25 Spring Boot 4）/ Agent（Python 3.12 LangGraph）/ Runtime（Rust 1.88）。API/SSE/事件 schema 任何变更都必须同时在四层落地，缺一处就是产品事故（参考 2026-09 Chat Approval 链路 PLAN-271）。

## 触发条件

- 任何新增/修改 SSE 事件类型（`approval_request`、`tool_result`、`token`、`done`、`error`、`heartbeat`…）
- 任何新增/修改 public route（`/api/v1/...`）或 internal route（`/internal/v1/...`）
- 任何新增/修改 AgentEvent（`AgentEvent.type`）或 plan-level type union
- 任何新增/修改 CP durable 持久化（Flyway migration 必须相邻版本号）
- 任何新增/修改 UI store 类型或 store shape（`agent.ts`/`chat.ts`/`workspace.ts`/`session.ts`）
- 任何新增/修改 OpenAPI（`docs/api/openapi.yaml` + `docs/api/inventory.md`）
- 任何新增/修改 dev:host 端口/服务名/环境变量
- 任何 `commit/feature` 中跨 ≥2 个 XH 子目录

不适用：仅修改单包内部、不跨协议/契约的 PR（如单文件 UI 组件样式、CP 仅改日志格式、Agent 仅改 prompt）。

## env 变量登记（task-131）

新增/修改 `packages/*/src/**/resources/*.properties` 里的 `${XIHE_*}` 变量，必须在此登记。

内建白名单（基础设施变量，免登记）：`XIHE_CP_PORT` `XIHE_PG_PORT` `XIHE_LOG_LEVEL` `XIHE_LOG_LEVEL_CP` `XIHE_LOG_DIR` `XIHE_CP_API_TOKEN` `XIHE_ENV`。

### datasource
- `XIHE_CP_DATASOURCE_URL` | JDBC URL，可嵌套 `${XIHE_PG_PORT}` | `jdbc:postgresql://localhost:12634/xihe`
- `XIHE_CP_DATASOURCE_DRIVER` / `XIHE_CP_DATASOURCE_USERNAME` / `XIHE_CP_DATASOURCE_PASSWORD` | 库 driver/账号/密码 | `org.postgresql.Driver` / `xihe` / 空
- `XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK` | dev 栈 PG 免密时的显式豁免；空白口令即危险默认，`XIHE_ENV=prod` 下开关被忽略（task-98 / DSD-1491 ②） | `true`（`.env.dev` 内置）

### jpa / lock
- `XIHE_CP_JPA_DIALECT` | hibernate dialect | `org.hibernate.PostgreSQLDialect`
- `XIHE_CP_LOCK_TIMEOUT_MS` | PLAN-0346 事务行锁上限（超时 503 可重试） | `5000`
- `XIHE_CP_H2_CONSOLE` | dev H2 console | `true`

### jwt
- `XIHE_CP_JWT_SECRET` | JWT 签名密钥（prod 必改） | dev 固定串
- `XIHE_CP_JWT_ACCESS_VALIDITY` / `XIHE_CP_JWT_REFRESH_VALIDITY` | access/refresh TTL（秒） | `900` / `604800`

### auth-login（PLAN-0558 暴力破解防护；计数进程内；某维 max=0 即关该维）
- `XIHE_CP_AUTH_LOGIN_ACCOUNT_MAX_FAILURES` / `XIHE_CP_AUTH_LOGIN_ACCOUNT_WINDOW_SECONDS` / `XIHE_CP_AUTH_LOGIN_ACCOUNT_LOCK_SECONDS` / `XIHE_CP_AUTH_LOGIN_ACCOUNT_MAX_CONCURRENT` | 账号维阈值 | `5` / `900` / `900` / `2`
- `XIHE_CP_AUTH_LOGIN_IP_MAX_FAILURES` / `XIHE_CP_AUTH_LOGIN_IP_WINDOW_SECONDS` / `XIHE_CP_AUTH_LOGIN_IP_LOCK_SECONDS` | IP 维阈值 | `20` / `900` / `900`
- `XIHE_CP_AUTH_LOGIN_GLOBAL_MAX_CONCURRENT` / `XIHE_CP_AUTH_LOGIN_MAX_TRACKED_KEYS` / `XIHE_CP_AUTH_LOGIN_CLEANUP_INTERVAL_MS` | 全局并发/计数上限/清理间隔 | `4` / `10000` / `60000`
- `XIHE_CP_AUTH_TRUSTED_PROXIES` | 可信代理（逗号分隔 IP/CIDR；空=不信 X-Forwarded-For） | 空
- `XIHE_CP_AUTH_LOGIN_IPV6_PREFIX_LENGTH` | IPv6 归一段长 | `64`
- `XIHE_CP_AUTH_LOGIN_REGISTER_MAX_ATTEMPTS` / `XIHE_CP_AUTH_LOGIN_REGISTER_WINDOW_SECONDS` / `XIHE_CP_AUTH_LOGIN_REGISTER_LOCK_SECONDS` / `XIHE_CP_AUTH_LOGIN_REGISTER_EXEMPT_LOOPBACK` | 注册维阈值 | `30` / `3600` / `1800` / `true`

### runtime / mcp
- `XIHE_RUNTIME_URL` | runtime 服务基地址（PLAN-0627 起 env 解析，供多栈/e2e 车道） | `http://127.0.0.1:${XIHE_RUNTIME_PORT}`
- `XIHE_RUNTIME_PORT` | runtime 端口（可被嵌套引用） | `12633`
- `XIHE_CP_MCP_TOOLMAP_TTL_SECONDS` | PLAN-0583 工具名→serverId 映射 TTL | `300`

### agent
- `XIHE_AGENT_URL` | agent chat 完整端点 | `http://localhost:${XIHE_AGENT_PORT}/internal/v1/agent/chat`
- `XIHE_AGENT_PORT` | agent 端口 | `12632`
- `XIHE_AGENT_BASE_URL` | agent 基地址 | `http://localhost:${XIHE_AGENT_PORT}`
- `XIHE_AGENT_API_TOKEN` | agent 间认证（默认回落 XIHE_CP_API_TOKEN） | `dev-token-not-secure`

### attachments
- `XIHE_ATTACHMENTS_BASE_PATH` | 附件落盘根 | `/data/xihe/attachments`
- `XIHE_ATTACHMENTS_ALLOWED_EXTENSIONS` | 允许扩展名（逗号分隔） | 常见办公/图片清单
- `XIHE_ATTACHMENTS_ORPHAN_RETENTION_HOURS` / `XIHE_ATTACHMENTS_ORPHAN_CLEANUP_INTERVAL_MS` | 孤儿附件保留时长/清理间隔 | `24` / `3600000`

### oauth（Remote MCP OAuth）
- `XIHE_CP_OAUTH_ENCRYPTION_KEY` | AES-256 加密 key（base64，prod 必给） | 空
- `XIHE_CP_OAUTH_ALLOW_DEV_KEY` | dev key 兜底（prod 须 false） | `true`
- `XIHE_CP_OAUTH_ALLOWED_HOSTS` | 允许 host（精确或 `*.suffix`，逗号分隔） | 空

### credentials（PLAN-0495 凭据域）
- `XIHE_CP_CREDENTIALS_KEY` | 单版 AES-256 key（与 key-ring 二选一） | 空
- `XIHE_CP_CREDENTIALS_KEY_RING` | 多版 key ring（JSON `{version: key}`，须含 current-version） | 空
- `XIHE_CP_CREDENTIALS_CURRENT_VERSION` | ring 当前版本指针 | `v1`
- `XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY` | dev key 兜底 | `true`
- `XIHE_CP_CREDENTIALS_FINGERPRINT_KEY` | PLAN-0576 指纹 HMAC key（独立，禁止复用加密 key；dev 用固定常量并 WARN） | 空

### dev launcher（scripts 侧）

- `XIHE_WAIT_FOR_CP_TIMEOUT` | `dev:host:wait-for-cp` 的**两路径统一**等待覆盖（秒；语义/名字不变） | 不设 ⇒ 按路径取默认
- `XIHE_WAIT_FOR_CP_REBUILD_TIMEOUT` | 仅**重建路径**（stale/missing/dirty ⇒ 本次会 clean compile）的等待覆盖（秒；task-180） | 不设 ⇒ 重建默认 240

### misc
- `XIHE_CP_LLM_PROFILE_LEGACY_FALLBACK` | PLAN-0552 legacy 连接回退逃生门 | `false`
- `XIHE_CHANNEL_ENABLED` / `XIHE_CHANNEL_HEARTBEAT_TIMEOUT_SECONDS` | PLAN-245 WS channel 开关/心跳超时 | `false` / `90`
- `XIHE_CP_PLUGIN_ENABLED` | PLAN-0691 插件面开关（false ⇒ 路由 404 fail-closed） | `false`
- `XIHE_UI_STATIC_ROOT` | PLAN-0632 SPA 同源目录（空=CP 仅 API） | 空
- `XIHE_SPRINGDOC_ENABLED` | springdoc 调试面开关（task-244 / PLAN-0763 D-800） | `false`
- `XIHE_CP_AUDIT_LOG_TO_CONSOLE` | audit 是否输出 console | `true`

## 工作流

### 1. 范围与契约定稿（先于代码）

- [ ] **批次边界（先于拆分）**：对将改动的符号 / 表名 / 路由跑全模块调用面扫描（`rg` 覆盖 CP/Agent/Runtime/UI/tests），把编译级联影响的文件并入同一原子批；批次范围以扫描结果为准，不按任务编号切。实证（2026-09-11 PLAN-0307 M2-B）：V12 删 `config.mcp_config` 列后，`McpProxyController`（读 `ConfigEntity.mcp_config`）必须与 CP 配置层重构同批，否则产生编译不过的中间态。
- [ ] 字段命名规则：自有 JSON 使用 camelCase（与 OpenAPI `x-xihe-style` 一致）；MCP JSON-RPC 与 OAuth wire 字段保持协议定义。
- [ ] 事件/路由/SSE schema 写在 `.tmp/xh-cross-cutting/<plan>/schema.md` 或 PLAN §3，先审后码。
- [ ] request id/run id/session id/workspace id/user id 五元组命名（reference）保持稳定，禁止单字串带歧义。
- [ ] 公共错误用 RFC 9457 Problem Details（CP `ProblemDetailsHandler`）；UI 通过 `ApiError` 解析；浏览器端不再手写 message。
- [ ] 路由前缀：`/api/v1` 公开、`/internal/v1` 服务间（`InternalTokenFilter`），不要混用。

### 2. UI 层（`A03-xihe/packages/ui/`）

- [ ] `composables/api.ts` 新增 method（路径、参数、返回类型、Auth header 行为）。
- [ ] `composables/useSSE.ts` 处理新 event（payload 解析、`type` 分支、断线重连/重发）。
- [ ] `stores/agent.ts | chat.ts | workspace.ts | session.ts` 新增字段/idempotency 保护，去重 key 必须含 `requestId`/`runId`/`sessionId`。
- [ ] `types/index.ts` 或子模块新增 interface（如 `ApprovalRequest`），保证 SSE payload/store/UI 共享类型。
- [ ] `i18n/index.ts` 双 locale 文案齐备；占位符避免 `{...}`。
- [ ] 关闭/取消/拒绝/弃用 等动作弹窗只隐藏不删除的语义由 `BaseModal`/`ConfirmModal` 统一。
- [ ] mock/real E2E 新增 `data-testid` + 描述（不要拿脆弱坐标/英文文案当 selector）。

### 3. CP 层（`A03-xihe/packages/control-plane/`）

- [ ] `src/main/java/.../entity/` 新增 entity 必须有 PK/duration/lifecycle 字段（`@PrePersist/@PreUpdate`）。
- [ ] `repository/` 新增 repository 必须含锁查询、状态 in 列表、过期时间扫描三件套。
- [ ] `service/` 持久化统一用 `@Transactional`，状态机用条件更新（`@Modifying @Query update ... where status in :expected`），不要先读后写。
- [ ] 条件更新必须消费 affected rows：0 行 → 409/404 等稳定 4xx，禁止落到 500；修完一处竞态后按「每个状态 × 每个动作」逐条跑状态机边表，确认没有误伤其他边（2026-10-23 PLAN-0543 实证）。
- [ ] 公开 route 必须 `@PreAuthorize("hasAnyRole('USER','ADMIN')")` + `TenantContext` 校验；internal route 仅 `InternalTokenFilter` 放行。
- [ ] `ProblemDetailsHandler.problemResponse(status, code, detail)` 替代所有手抛 `ResponseEntity` 错误。
- [ ] SSE relay（`relayAgentStream`）写事件前先 persist durable record（如果是 approval/状态变更），再 dispatch。
- [ ] 新增 Flyway migration 必须相邻版本号（V20 → V21）、命名 `V<seq>__<slug>.sql`、先建后改不破坏既有数据、回滚说明在 §3.9。

### 4. Agent 层（`A03-xihe/packages/agent/`）

- [ ] `interfaces/agent_runner.py::AgentEvent` 新增 type 必须有 `Literal[...]` 化注释和对应 sse mapping。
- [ ] `adapters/sse_adapter.py` 翻译表覆盖新 type；`on_tool_start/on_tool_end/on_chat_model_*` 三种关键事件有独立分支。
- [ ] `adapters/approval_tool.py` reject/expire 必须抛 terminal `ApprovalRejectedError`/`ApprovalExpiredError`，不返回普通 tool text。
- [ ] `main.py` 元数据写入 `context.metadata`（`runId/sessionId/workspaceId`），advisor/sink 通过 `APPROVAL_EVENT_SINK_KEY` 拿到 sink。
- [ ] `toolMode=none` 不注入 approval/MCP；`workspace` 模式按 workspace 隔离（`_get_mcp_tools`），跨 workspace 复用 fail-fast。
- [ ] Supervisor 路径（`USE_SUPERVISOR=true`）当前不支持 approval，要求显式返回 `APPROVAL_EXECUTOR_UNSUPPORTED`，不要静默忽略。

### 5. Runtime 层（`A03-xihe/packages/runtime/`）

- [ ] Workspace 状态变更（create/exec/pause/resume/restart/delete）必经单一持久化状态机（`WorkspaceRegistry` ↔ `WorkspaceManager` 双路径收敛前置）。
- [ ] 写路径 rustix openat2 `BENEATH | NO_SYMLINKS` + 两阶段校验，禁 host fallback。
- [ ] job 升一等公民前维持 `/tmp/xihe-jobs/<jobId>/{meta,pid,stdout,stderr,exit}` 约定，孤儿化是设计；新接口要保留 TTL 15min + 1MB cap。
- [ ] `/internal/v1/runtime/workspaces/{id}/materialize` 202 幂等，已在物化中直接返回当前态。

### 6. 契约/测试/证据

- [ ] `docs/api/openapi.yaml` 与 `docs/api/inventory.md` 同步更新；新增 schema 用 camelCase + `code/requestId` 字段。
- [ ] **契约文件机器校验**：`openapi.yaml` 必须能被 YAML 解析器解析（`yaml.safe_load`），且 route ↔ `inventory.md` 行双向对账无缺行。2026-09-18 PLAN-0346 实证：HEAD 上 `openapi.yaml` 长期非法（`#` 注释吞行 + 缩进错位）无人发现，`late-termination` 路由缺 inventory 行；修复与补登随当批完成。
- [ ] `e2e/evidence/PLAN-NNN-evidence.{json,schema.json}` 与 PLAN §5.3 命名一致；real run 必含 `requestId/runId/sessionId/state/decision`。
- [ ] 真实 host E2E（`node packages/xhkit/src/cli.mts e2e host`）覆盖：成功、Provider 错误、UI action 触发、断线/重连、409、duplicate。
- [ ] `mock E2E 覆盖确定性错误分支，**不可替代** real。
- [ ] **跨层契约消费者枚举按「全部调用点」grep，禁止带语言 glob 过滤（2026-10-28 PLAN-0565 实证）**：改共享 wire 字段（如 login body 键名）时，首轮 sweep 用 `-g "*.mjs" -g "*.py" -g "*.rs" -g "*.ts"` 漏掉 `*.java`——MockMvc 共享登录 helper 7 处与迁移测试裸 SQL fixture 5 处拖到全量 L2 才暴露（23F+42E）。修正：以端点字符串（如 `auth/login`）+ 实体/表名（如 `INSERT INTO users`）为锚，**不带 `-g` 语言过滤**扫全仓 src/test；迁移类测试的裸 SQL 还须按各方法的 Flyway 目标态甄别（钉版目标态尚无新列，不能盲加）。
- [ ] **跨进程内部链路「两半闭环」**：链路两端无法轻量真跑时，生产端用真实上下文（real 服务 + DB 行）断言 wire payload，消费端用单测断言合并/生效语义；**完整浏览器端到端显式登记到 UI/验收批次**，不得以 mock 绿当作链路完成（2026-09-12 PLAN-0307 T2.7 实证：CP 跨模块 WireMock payload + Agent 单测闭环，V17 浏览器验收延至 T2.17）。
- [ ] 计划级复核（plan-mode 开工审查）必须含 §1-§10 全维度：API/路径/字段、依赖/状态机/跨服务冲突、测试真实性、文档/边界/兼容性。

### 7. 提交与收尾

- [ ] 跨包 PR 分仓库提交（XH CP/Agent/UI 各自一个 commit 或明确合并序列）。
- [ ] 状态回写免审批：`status`/`completed_at` 与代码同步，PLAN §6 决策日志逐条保留。
- [ ] 完成门（plan-mode 审计分册）逐任务 spot-check，不以 mock 绿代替真实链路。
- [ ] 工件清理走 Windows 回收站（统一 `trash-cli` 标准调用，见 `windows/` skill），禁止 `Remove-Item -Force` 永久删除。
- [ ] 失败/中断路径反向确认无残留：PostgreSQL/Sandbox/host root/端口/浏览器 context。

## 反模式（Do NOT）

- 仅 mock 绿就标完成。
- 用 direct `request` 冒充真实 E2E。
- 让 Agent 重新发已 reject 的 approval（一次性终止）。
- 让 CP/UI 在 Agent 返回 canonical 字段同时使用 `id/name/arguments` 旧别名。
- 让 UI `pendingApprovals` 跨 session 混合（按 sessionId 隔离）。
- 让 review 后未补行号/未带 evidence 就批准。
- 用 `--update-snapshots` 覆盖 baseline 而不读 diff。
- 按 PLAN 任务编号切批、不做调用面扫描——编译级联会把未扫描文件拉进同一原子批，切出编译不过的中间态。

## 证据要求

每条变更必须能回答：

1. SSE 事件类型/路由/字段在哪些文件落地（`file:line` 引用）？
2. 谁是上游、谁是下游、谁阻塞谁（read 链路与 write 链路分别列）？
3. 测试证据：mock step / real run / unit assertion 各自的 pass 编号？
4. 失败/中断反向确认：哪个回收站/卷/端口/IPC/连接需要查？
5. 文档/契约/类型是否同时更新（OpenAPI、inventory、types、AGENTS、CHANGELOG、PLAN）？

## 持久化格式建议

- 跨包契约变更 → OpenAPI + inventory + types + i18n（`e2e/evidence/PLAN-NNN-evidence.*` 收口）
- CP 持久化 → Flyway migration + repository + service + integration test
- Agent 状态机 → interface 类型 + sse_adapter 分支 + unit test + 真实 LLM/受控 fixture 验证
- Runtime 状态机 → registry 收敛 + executor + lib test + 真实 process restart test
- 浏览器视觉 → Playwright action-after 截图 + DOM/computed style/overflow/console/network
- 一行可拍错的硬约束 → 项目级 AGENTS.md 条款（必要时跨项目放根 AGENTS.md）

## References

- `command-execution-strategies` skill：超时策略与日志轮询
- `playwright` skill：真实 E2E 与并发协议
- `plan-mode` 开工审查分册：10 轮计划级复核
- `plan-mode` 审计分册：完成度审计
- `git-commit-guard` skill：跨仓提交
- `host-e2e` skill：e2e-host 中断恢复
- AGENTS.md §Local File Operations Safety：回收站删除
- AGENTS.md §PLAN Document Sync Rule：状态回写

## 响应合成点核对（2026-09-13 PLAN-0308 实证）

代理/适配层**自行合成**（而非透传）JSON-RPC/HTTP 响应时的必查项：

1. **id 必须回显调用方**：无会话世代（如 MCP 2026-07-28）客户端在同一连接内逐请求递增 id；合成端硬编码 id（如 `"id": 1`）会让响应被按"未知 id"丢弃、等待者永久挂起（实测：CP 合并 `tools/list` 硬编码 id，被 1.x"每请求 id 恒为 1"模型掩盖，客户端换代后暴露）。
2. **协议必填字段**：按协商版本补齐（modern 结果需 `resultType`/`cacheScope`/`ttlMs`），否则严格校验的客户端拒收。
3. **别只测第一跳**：第二跳/校验补发请求（如成功结果的输出 schema 校验会补发 `tools/list`）同样是契约面，验收必须覆盖。
4. 客户端换代（SDK/框架大版本）时，把"响应合成点"列为一级核对对象；不以源码阅读替代真实链路实测。

## 跨跳关联键与终态所有权（2026-09-13 PLAN-0317 实证）

链路跨 ≥3 跳（UI → CP → Runtime → 容器）时的两条硬检查——PLAN-0317 取消链路 5 轮宿主 E2E 中各踩中一次：

1. **关联键单一权威源**：跨跳关联键（`operationItemId` / `tool_call_id` 类）的唯一权威源 = **durable 账本行**（如 `operation_items.tool_call_id`）。每一跳命中既有条目时必须**复用该条目键**，禁止按各自输入重新派生——派生函数相同（UUID 原样 / `nameUUIDFromBytes`）也挡不住输入源不同（SSE 事件 id / MCP 头 / 框架 run_id）导致的三源分叉。核对式（四值同源，以日志实测为准）：CP 出站头 = 账本条目键 = 下游注册表 key = 取消/追偿定位键。
2. **终态所有权**：一次操作的终态只能由结算路径（取消/超时收口）落定；**副作用事件在结算窗口内必须让位**——run 进入 `cancelling/cancelled` 后，晚到的 `tool_result`/Tool error 不得回写 item 终态（它是取消的后果，不是执行事实），否则与结算竞态、item 被抢写成 `failed`。配套两条：结算后扫描该 operation 其余非终态 item/attempt 一并收口（"四层终态一次落定"作为验收断言）；状态机为取消路径补齐合法边（如 `resolving → cancelled`），避免"确认终止却无合法落点"。

## 新增路由/端点的最低测试线（2026-10-31 PLAN-0580 / 0581 / 0608 三次实证）

**规则**：新增 HTTP 路由（**尤其**带路径参数、或与既有路由语义重叠的）至少要有 **1 条装配级用例**——真实 interceptor/filter + 真实 controller + 真实 service，只 mock 持久层。纯单元测试（resolver 测 resolver、interceptor 测 source、provider 测 provider）**不能**覆盖「角色在一处读、归属在另一处定」这类跨层错配：各自都绿，装配起来才红。

**判据（写用例前先答这一句）**：这条路由的**权限 / 归属 / 租户上下文**，是不是**在读它的那一刻由另一层决定的**？是 → 必须有装配级用例，不接受「各自的单测都过了」。

三次同类漏检（症状都不是「函数写错」，而是「拼接处没人测」）：

1. **0608 `POST /api/v1/workspaces/{wsId}/sessions`（越权）**：`WorkspaceWriteGuard` 用 `TenantContext.getWorkspaceRole()`（拦截器解析的 ws）给「路径归属另一个 ws」的 POST 判 WRITE ⇒ `VIEWER@回退ws` 可写 / `EDITOR@回退ws` 被误拒；`629dc180` 只有 resolver + interceptor 两个纯单测，装配级用例一上就红。**修法还必须两处一起改**（guard 降为 READ 底线 + service 按 path ws 判角色）——只改 service 治不了误拒：拦截器在 controller 之前就 403 了。
2. **S3a `resetWorkspaceScoped`（跨实体残留）**：函数本身对，但**调用点**被 `if (props.isMobile) return;` 短路；单测直调 store 方法 ⇒ 测的是函数，不是调用点。
3. **0580 `DataSeeder` 锁序（死锁对）**：`changeRole` 正向取锁、seeder 反向取锁，两处各自看都「对」，合起来是死锁。

**最小做法**：装配级用例只断言**一个请求的终态**（状态码 + 落库字段 + 一条审计行），不铺全矩阵；矩阵留给集成测试，别让门槛变成负担。
