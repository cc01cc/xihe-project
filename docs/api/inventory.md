# Xihe API Inventory

This inventory is the implementation baseline for PLAN-222 + PLAN-230. It records the current canonical routes after the targeted WorkspaceExecutionSpec migration and the PLAN-230 Chat SSE lifecycle
freeze.

Terminology (PLAN-0674): one execution is a `ChatRun` (machine-readable run; code/API/DB keep `run`). The UI calls it a turn (zh「回合」/ en `turn`); continuation / wake / follow-up / retry may make
one turn span several runs.

## Workspace context (PLAN-0559)

- Workspace-scoped user requests carry `X-Workspace-Id: <uuid>`. The header is authoritative; a missing header falls back to the legacy access-token claim, then the caller's default workspace.
- New access tokens are user-level (no `workspace_id` claim). `POST /api/v1/auth/refresh` accepts an optional `X-Workspace-Id` only to echo `workspaceId`; it never rebinds the token.
- Error contract: `400 INVALID_WORKSPACE_ID`, `403 WORKSPACE_FORBIDDEN` (non-member/deleted workspace or non-OWNER lifecycle), `403 WORKSPACE_READ_ONLY` (VIEWER write).
- Roles: OWNER (read/write/manage), EDITOR (read/write), VIEWER (read-only); legacy `ADMIN`/`MEMBER` rows project as EDITOR.
- `/api/v1/auth/**`, `/api/v1/health`, `/actuator/**`, `/internal/v1/**` do not use the header for tenant resolution.

## HTTP Routes

分组规则（按主路由判定，跨面行按主路由归属）：

- Auth：认证、首启引导、OAuth 与用户身份撤销面
- Workspace：工作区、成员与主体、技能/绑定/预设、作业与定时任务、导入/环境/检查点，以及实例观测面
- Chat：会话、Run、事件流、审批与策略、上下文、审计与命令
- Provider：提供方连接、模型、配置、凭据与插件目录
- Internal：`/internal/v1` 服务间面（CP 提供 / Runtime / Agent）

### Auth

| Source route | Target route | Auth | Caller/consumer | 备注 |
| --- | --- | --- | --- | --- |
| `POST /auth/register` | `POST /api/v1/auth/register` | public | UI, integration tests | — |
| `POST /auth/login` | `POST /api/v1/auth/login` | public | UI, integration tests | — |
| `POST /auth/refresh` | `POST /api/v1/auth/refresh` | public | UI | — |
| `GET /auth/me` | `GET /api/v1/auth/me` | user Bearer | UI | — |
| 自我能力摘要（**new**, PLAN-0610 W3-2b） | `GET /api/v1/me/permissions` | user Bearer | UI/CLI 自查 | — |
| `GET /auth/bootstrap-status` | `GET /api/v1/auth/bootstrap-status` | public | UI (onboarding 判据) | — |
| — | `POST /api/v1/bootstrap/first-run-account`, `POST /api/v1/bootstrap/first-run-account/rewrite` | public（**本地门禁**：TCP peer 回环… | UI 首启完成页（结构随… | 一次性载体… |
| — | `POST /api/v1/bootstrap/first-run-provider/bind-agents` | user Bearer + 首装 owner | UI 首装 provider 向导 | 只收 `providerId` |
| `POST /oauth/sessions` | `POST /api/v1/oauth/sessions` | user Bearer | UI | — |
| `GET /oauth/callback` | `GET /api/v1/oauth/callback` | public | OAuth provider | — |
| `POST /oauth/revoke` | `POST /api/v1/oauth/revoke` | user Bearer | UI | — |
| — | `PATCH /api/v1/users/{userId}/role` | — | — | — |
| 注册策略（**new**, PLAN-0581） | `POST /api/v1/auth/register`, `POST /api/v1/users` | public（受策略） / ADMIN（建号出口） | UI 注册页；部署期开关 | — |

#### Auth 路由详细说明

- `GET /api/v1/me/permissions`
  - 来源：自我能力摘要（**new**, PLAN-0610 W3-2b）
  - 说明：instance 作用域物化原子 + 每个 workspace 的有效能力（`workspaceAdmin`/`workspaceRole`/原子集）。数据源 = 角色绑定 + 物化 grants，不读 `users.role`

- `POST /api/v1/bootstrap/first-run-account`, `POST /api/v1/bootstrap/first-run-account/rewrite`
- 来源：首超管一次性披露（**new**, 该裁定） <!-- D-1535 task-5 -->
  - 说明：（**禁 GET**：披露带消费副作用，非 POST 一律 405）
  - 权限：public（**本地门禁**：TCP peer 回环 + `Host` 回环名 + 存在 `Origin` 时须为回环同源 + 单账号计数；`XIHE_ENV=prod` 无条件关闭 ⇒ 403 `FIRST_RUN_ACCOUNT_NOT_AVAILABLE`）
- 调用方：UI 首启完成页（结构随该任务的 onboarding 完成页同轮落地） <!-- task-18 -->
  - 备注：一次性载体 = CP 进程内存（不落库、不写文件）；路径 B（生成口令）200 返回 `{state:generated-secret, account, secret:{value, issuedAt}}` 后二次调用 **410 `FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED`
    **；路径 C（`XIHE_DEV_ADMIN_PASSWORD`）返回 `state=operator-provided` + `secret:null`，**不回显操作员 secret**，恢复/轮换走既有 `POST /api/v1/users/{userId}/password-reset`；生成值先与库中 hash 比
    对，重启后不回显不可用的旧值；改写只收 `username?`+`password`（**传 `email` ⇒ 400**），落 hash + 双 epoch bump（旧口令与旧 token 同时失效），二次改写 409 `FIRST_RUN_ACCOUNT_ALREADY_REWRITTEN`；任
    何分支日志不含口令

- `POST /api/v1/bootstrap/first-run-provider/bind-agents`
  - 来源：首装 provider 验证后的 Agent 模型绑定（task-1727）
  - 说明：请求体只收 `providerId`；只更新 seed owner 创建的首装 Agent 主体。
    已有 `defaultModelProvider` + `defaultModelName` 的主体不覆盖；新绑定使用 provider catalog 默认模型。
    全部已绑定时可重复调用并返回 `updated=0`。
  - 权限：user Bearer + CP 首装 owner 判定（当前 instance owner pointer，或最早创建账号的 onboarding fallback）；
    其他调用者 `403 NOT_INSTANCE_OWNER`，不使用 ADMIN/角色特判。
  - 错误：非法 body 或未知 provider `400 INVALID_REQUEST`；seed 主体无法形成可解析模型意图
    `409 FIRST_RUN_AGENT_BINDING_FAILED`。

- `PATCH /api/v1/users/{userId}/role`
  - 来源：用户角色写面（**已退役**, PLAN-0610 W3-2b）
  - 说明：已删除（无路由 → 404）：提升/降级改为访问角色绑定写；`users.role` 在 W4a 后既不读也不写（实体已不映射该列），仅剩迁移期 legacy 列（V89 删）

- `POST /api/v1/auth/register`, `POST /api/v1/users`
  - 来源：注册策略（**new**, PLAN-0581）
  - 说明：bootstrap env `XIHE_AUTH_REGISTRATION_POLICY ∈ {open(默认), closed}`，非法值启动 fail-fast（日志含键名）。
    `closed` 时 → 403 `REGISTRATION_CLOSED`，判定位于 0558 IP 限流**之后**、建号**之前**，
    不泄露账号是否存在；closed 的建号出口 =

### Workspace

| Source route | Target route | Auth | Caller/consumer | 备注 |
| --- | --- | --- | --- | --- |
| `/mcp` | `/api/v1/mcp` | user Bearer | Agent, UI; Agent `spawn_agent` is a CP-owned MCP… | — |
| — | `POST /api/v1/skills/import`, `GET /api/v1/skills`, `GET\|DELETE /api/v1/skills/{skillId}`, `GET /api/v1/skills/{skillId}/bindings`, `POST /api/v1/skill-bindings` | — | — | — |
| `/workspaces/{id}/mcp-config` | `/api/v1/workspaces/{workspaceId}/mcp-config`, `/api/v1/workspaces/{workspaceId}/stdio-servers` | user Bearer | UI | — |
| Runtime stdio session snapshots | `GET /api/v1/workspaces/{workspaceId}/mcp/servers` | user Bearer（成员可见） | UI 设置页 stdio 服务器状态徽章（PLAN-0366；CP 显… | — |
| — | `POST /api/v1/workspaces/{workspaceId}/roots`, `PATCH/DELETE /api/v1/workspaces/{workspaceId}/roots/{rootId}` | user Bearer + workspace owner… | UI 根列表编辑器、文件… | — |
| — | `GET/POST /api/v1/instance/mcp`、`PATCH/DELETE .../{name}`、`POST .../{name}/probe` | user Bearer + `cap:instance:admin` | UI MCP 面板、资源页 MCP 面 | 5 操作 = 3 shape；task-1493 |
| — | `GET/PUT /api/v1/workspaces/{workspaceId}/mcp-settings` | user Bearer + `cap:workspace:admin`（写/读关闭清单） | UI 工作区 MCP 开关（task-1505） | 实例默认全开、工作区只存关闭清单（1504） |
| — | `GET /api/v1/workspaces/{workspaceId}/mcp-effective` | user Bearer（成员可读） | UI 工作区 MCP 开关（task-1505） | 有效清单由关闭清单求值；task-1504 |
| — | `GET /api/v1/workspaces/{workspaceId}/nested-repos` | user Bearer + Workspace membership | UI「未声明嵌套仓」区（PLAN-0641 T2.5） | — |
| `/workspaces/current`, `/workspaces`, `/workspaces/{workspaceId}` | `/api/v1/workspaces/...`, `GET /api/v1/workspaces`, `DELETE /api/v1/workspaces/{workspaceId}` | user… | UI… | — |
| Workspace Agent bindings | `GET /api/v1/workspaces/{workspaceId}/agents`, `PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}` | user Bearer… | UI Workspace… | — |
| — | `GET /api/v1/agent-principals/{principalId}/memories?workspaceId={workspaceId}&status=active\|retired\|all` | — | — | — |
| — | `GET/POST /api/v1/agent-principals/{principalId}/presets` | user Bearer + `MANAGE_AGENT_PRINCIPALS`… | UI 0667 角色区块（isSystem 🔒 + scopeName… | — |
| — | `GET/POST /api/v1/agent-principals/{principalId}/skills`, `/api/v1/skill-bindings` | 同角色面授权… | UI 0667 技能区块（PLAN-0680 加档位… | — |
| — | `GET /api/v1/presets?workspaceId=` | user Bearer + 上述三原子之一 | PLAN-0667 UI 绑定候选下拉（lane-0659 实测 OWNER… | — |
| Workspace members（**new**, PLAN-0565） | `GET/POST /api/v1/workspaces/{workspaceId}/members`, `PATCH/DELETE /api/v1/workspaces/{workspaceId}/members/{userId}` | user… | UI… | — |
| — | `GET /api/v1/workspaces/{workspaceId}/member-candidates?q=` | user Bearer + workspace OWNER | UI 添加成员实时搜索（task-1562） | ACTIVE 未删非成员，username 升序，≤20 |
| — | `POST /api/v1/agent-principals`, `GET /api/v1/agent-principals?workspaceId=`, `POST /api/v1/agent-principals/{principalId}/disable` | user Bearer + 创建门… | Principal… | — |
| — | `GET /api/v1/agent-principals/{principalId}`, `GET /api/v1/agent-principals`, `/api/v1/instance/agent-principals` | 同列表（不引入新原子） | — | — |
| — | `PATCH /api/v1/agent-principals/{principalId}`, `/hooks` | user Bearer + owner-or-N1（该裁定） | UI 只读订阅行（`成员页行内操作`… | — <!-- D-174 --> |
| — | `PATCH /api/v1/agent-principals/{principalId}` | user Bearer + owner-or-N1（该裁定） | UI（编辑面待 M1 后续步骤）/ CLI | — <!-- D-174 --> |
| — | — | service/user Bearer（租约路径为服务间） | Agent 运行期抗压 | — |
| Agent template layer read | `GET /api/v1/agent-templates?layer=instance\|user\|workspace[&workspaceId=…]` | user Bearer + layer ACL (T3.1a read… | 未来 T3.1b 模板表单（模… | — |
| — | `GET/PATCH /api/v1/principal-grants/{username}`, `/api/v1/presets`, `/api/v1/bindings`, `/settings/principal-grants` | user Bearer（仍由类级 ADMIN… | 无（管理员授权面改… | — |
| — | `GET/PUT /api/v1/instance/owner`, `/api/v1/users*` | user Bearer（GET 任意；PUT 必须当前… | 实例所有权 UI 与 PLAN-0581 用户管理面 | — |
| — | `GET /api/v1/instance/identity`, `GET /api/v1/version`, `/api/v1/instance/owner` | user Bearer + `READ_INSTANCE_CONTENT` | UI 身份卡（M1-6，与 `/version` 组合） | — |
| 用户管理面（**new**, PLAN-0581，6 条） | `GET /api/v1/users`, `GET /api/v1/users/{userId}`, `POST /api/v1/users`, `PATCH /api/v1/users/{userId}/status`, `DELETE /api/v1/users/{userId}` | — | — | — |
| 双通道撤销语义（**new**, PLAN-0581） | — | 由上述管理面与 `/auth/refresh` 承载 | 被停用用户下一请求 401 → 刷新失败 → 登出（0546 自… | — |
| Workspace execution-mode switch | `PATCH /api/v1/workspaces/{workspaceId}/execution-mode` | Workspace owner/admin Bearer | UI Environment view; rejects active jobs… | — |
| — | `POST /api/v1/workspaces` | user Bearer + Workspace 成员身份（创建… | UI 新建工作区对话框（UI 波次：隐藏… | — |
| Workspace durable Job 响应 | `GET /api/v1/workspaces/{workspaceId}/jobs` | Workspace access Bearer | `jobId` is `workspace_jobs.id`; `runtimeJobId` is… | — |
| Workspace Job start | `POST /api/v1/workspaces/{workspaceId}/jobs` | Workspace access Bearer | UI/Agent Workspace Job start | — |
| `/workspaces/{workspaceId}/imports` | `POST/GET /api/v1/workspaces/{workspaceId}/imports`, `GET/POST /api/v1/workspace-imports/{importId}[/cancel]` | user Bearer… | UI/Runtime… | — |
| `/workspaces/import-sources` | `GET /api/v1/workspaces/import-sources?path=...` | user Bearer + Runtime service token | PLAN-0376 source browser | — |
| `/files/**`, `/rag/**` | `/api/v1/...` | user Bearer | UI | — |
| `GET /api/v1/status`, `GET /api/v1/health` | `/api/v1/status`, `/api/v1/health` | public/user Bearer | UI/status | — |
| `GET /api/v1/version` | — | USER/ADMIN Bearer (same as `/status`) | UI Settings → Monitoring | — |
| Workspace Job 输出续看（canonical） | `GET /api/v1/workspaces/{workspaceId}/jobs/{jobId}/output` | **new** (PLAN-0465 T2.1): durable job… | Workspace access Bearer | UI job 卡片续看… |
| Workspace Job 取消 | `POST /api/v1/workspaces/{workspaceId}/jobs/{jobId}/cancel` | Cancels one durable Workspace Job by… | Workspace access Bearer | UI Job card cancel action |
| Workspace scheduled tasks（列表/创建） | `GET/POST /api/v1/workspaces/{workspaceId}/scheduled-tasks` | Workspace access Bearer + 独立 action… | UI 任务列表/创建… | — |
| Workspace scheduled task 详情 | `GET /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}` | full-prompt 读 DTO；外属/不存在归并… | Workspace access Bearer | UI 任务详情 |
| Workspace scheduled task 处置 | — | 处置权（0486 #10）= 创建者对自己的任务… | Workspace access Bearer + creator 或 action grant | UI 处置交互（补跑/推迟/移除） |
| — | `GET /api/v1/scheduled-tasks` | user Bearer（无 Workspace 路径参数，凭… | UI 全局页 automation 标签（多工作区一屏） | — |
| `/api/v1/files/{fileId}`, `/api/v1/workspaces/{workspaceId}/files/upload` | `/api/v1/...`, `GET /files/{fileId}` | user Bearer | UI；`fileId` = CP-hosted `files.id`，工作区上传走路径作用域 | — |
| `/api/v1/rag/stats`, `/api/v1/rag/ingest`, `/api/v1/rag/search`, `/api/v1/rag/documents/{docId}` | `/api/v1/...` | user Bearer | UI；CP 在 RLS 事务内读写 `document_chunks`… | — |
| `POST /api/v1/mcp` | — | 用户 Bearer + workspace MCP 门禁… | Agent（MCP 工具面）。数据面复用上两行 Runtime 内… | 失败面：Runtime 不可达/超时 →… |
| `/workspaces/{workspaceId}/environment` | `/api/v1/workspaces/{workspaceId}/environment` | user Bearer | UI environment status view；`hostPath` 仅… | — |
| `/workspaces/{workspaceId}/materialize` | `/api/v1/workspaces/{workspaceId}/materialize` | user Bearer | UI Prepare button (PLAN-262 M4) | — |
| `/workspaces/{workspaceId}/runtime/release` | `/api/v1/workspaces/{workspaceId}/runtime/release` | user Bearer（成员+ADMIN；非成员 404） | UI release button… | — |
| Workspace capability preflight | `POST /api/v1/workspaces/capabilities/preflight` | user Bearer | UI 创建/导入前预检真实执行后端（不落… | — |
| — | `GET /api/v1/presets/catalog?locale=zh-CN\|en-US`, `GET/POST /api/v1/presets`, `PATCH/DELETE /api/v1/presets/{presetId}` | **MANAGE_ROLES**（动作原子… | 系统角色… | — |
| 角色绑定（**new**, PLAN-0610 W3-2a） | `GET/PUT /api/v1/bindings?scope=instance\|workspace&scopeId=…` | MANAGE_ROLES… | 作用域校验 400… | — |

#### Workspace 路由详细说明

- `/api/v1/mcp`
  - 调用方：Agent, UI; `spawn_agent` is a CP-owned MCP tool behind the normal grant/approval gate
    and local CP dispatch (PLAN-0407 T2.10); `acquire_credential` (PLAN-0497 T2.1) returns a
    run-bound `xhcred_` token; face `credential_use`, resource `credential:<uuid>`,
    same grant/approval gate (SPEC `spec/security/credential-management.md` §7);
    PLAN-0557 error contract: 400 `UNKNOWN_TOOL` only after a successful catalog fetch, 503 `RUNTIME_UNAVAILABLE` for unreachable/timeout/auth_failed/upstream_error with `dependency`/`reason`/
    `retryable`; **PLAN-0628 M2b** adds the third CP-owned tool, Agent `skill_read` — face `read`/`STRUCTURED`, resource `skill:<uuid>`, **no new atom** and no approval by default; the read credential
    is the Run's frozen `skills_snapshot` (readable iff the Run was admitted with that entry, D28-39), the body always comes from the live row, and "deleted after your listing" / "updated since your
    listing (listed v2, now v3)" / an oversize context-budget warning are carried in **model-visible** text; "invisible to this caller", "visible but not bound to this Run" and "does not exist" answer
    with one byte-identical `SKILL_NOT_FOUND` (code + detail + model-visible text) so the tool is not an existence oracle (D28-33); a Run without a snapshot falls back to live resolution marked
    `snapshot_absent` and is never written back (D28-40); the `skill` argument accepts only the listing's `skillId` uuid (qualified names, bare names and the `skill:<uuid>` spelling are
    `INVALID_ARGUMENTS`, refused before any dispatch, so a second address form cannot bypass a rule written against `skill:<uuid>`); the durable event payload keeps hash + length + a ≤256-char
    preview, never the body; **PLAN-0691 T2.1**：`tools/list` item 可带可选插件 provenance 三键 `pluginId`/`version`/`digest`（既有工具形状不变）；带 `X-Chat-Run-Id` 时 CP 只返回该 Run 冻结快照（T1.6b
`chat_runs.plugin_snapshot`）许可的插件工具、无 run 身份时不过滤；`cp.plugin.enabled=false`（该裁定默认）下为 no-op <!-- D-66 -->

- `POST /api/v1/skills/import`, `GET /api/v1/skills`, `GET|DELETE /api/v1/skills/{skillId}`, `GET /api/v1/skills/{skillId}/bindings`, `POST /api/v1/skill-bindings`,
  `DELETE /api/v1/skill-bindings/{bindingId}`
  - 来源：Skills library + bindings
  - 权限：user Bearer + scope ACL（instance 档需 instance 管理；workspace 档需该 workspace 管理权；给**他人**建 user 档绑定需 instance 管理）
  - 调用方：PLAN-0628 M1（V101）：定义库 `skills` + 两轴绑定 `skill_bindings`（`subject_type ∈ user|agent_principal` × `scope_type ∈ instance|workspace`，两个 `UNIQUE NULLS NOT DISTINCT` 让 instance
    档的 NULL 槽必须相撞）；同名可在不同 definition scope 双存（README #4）；导入是唯一写者，`contentHash`/`bodyTokensEst`/`oversize`/`version` **全部服务端算**（DTO 不含这些字段）；单批 >64 或超 8MiB
    整体 400，条目级问题进 `rejected[]` 且批次继续；绑定校验顺序固定 `存在→形状→定义可见性→授权→主体→重复`（**授权在主体之前**，否则错误码成为主体存在性探针）

- `/api/v1/workspaces/{workspaceId}/mcp-config`, `/api/v1/workspaces/{workspaceId}/stdio-servers`
  - 说明：（混合 JSON，字段拆分；PLAN-0759 起 remote 条目往返 server 级 `oauth` 块）与 （结构化）

- `GET /api/v1/workspaces/{workspaceId}/mcp/servers`
  - 来源：Runtime stdio session snapshots
  - 调用方：UI 设置页 stdio 服务器状态徽章（PLAN-0366；CP 显式映射 camelCase `serverId/state/attempt/lastError/sinceMs/epoch`，state 保持 Runtime 小写字面量；错误表：404 `WORKSPACE_NOT_FOUND`、409
    `WORKSPACE_DESTROYING/BUSY`、503 `WORKSPACE_MATERIALIZATION_FAILED`、其余 502 `RUNTIME_UNAVAILABLE`）

- `POST /api/v1/workspaces/{workspaceId}/roots`, `PATCH/DELETE /api/v1/workspaces/{workspaceId}/roots/{rootId}`
  - 来源：Workspace roots CRUD（**new**, PLAN-0639 M1 / D39-3；**PLAN-0641 B12 加投影 `path` + M2 声明守卫/审计**）
  - 说明：。`POST` body `{path, alias?}` → 201（投影追加 position；影子库惰性创建）。`PATCH` body `{alias?, position?}`（position 调整触发兄弟根顺移；软删行不参与）。`DELETE` 软删（`deleted_at`）；影
    子库原地保留归档；旧切片冻结可读、execute-revert 409 `ROOT_DELETED`；重加同路径 = 新 rootId 不复用旧史；在飞 run 409 `ROOT_IN_USE`（含 run id 列表原因）。**PLAN-0641 M2 T3.2**：`POST` 同样拒绝在飞
    run（保守裁定：workspace 有非终态 run ⇒ 409 `ROOT_IN_USE`，新根会改变后续 capture 的根集合）。**M2 T3.3**：声明/去声明写 `audit_logs`（`workspace_root_declared` / `workspace_root_deleted`
    ，resource=workspace_root+rootId，detail 带 **workspace 相对 path**，绝不写宿主绝对路径）。嵌套根（完整包含）允许；部分重叠 400 `INVALID_ROOT_OVERLAP`。**投影**：`{id, alias, position, path}`，
    `path` = workspace 相对 POSIX 路径（**可空**：主根 / 越树 / 无 hostPath 可见权的调用方为 null，可见性规则同 `Workspace.hostPath`）——供 UI 区分同末段名根（B12），rootId 仍是键
  - 权限：user Bearer + workspace owner / `cap:workspace:admin`
  - 调用方：UI 根列表编辑器、文件树分组根

- `GET/POST /api/v1/instance/mcp`, `PATCH/DELETE /api/v1/instance/mcp/{name}`,
  `POST /api/v1/instance/mcp/{name}/probe`
  - 来源：instance MCP registry（**已实现**，task-1493 / tool-and-mcp-design §7；表 `mcp_instance_servers`，V197）
  - 说明：列表 `{servers, count}`（按 name 升序）；create 201、update 200、delete 204、probe 200。
  - 行字段：`id/name/transport/url/enabled/toolAllowlist/credentialId/credentialScope/createdAt/updatedAt`。
  - `url` 即表列 `endpoint`（与工作区 MCP wire 同名）；`transport` ∈ `http|sse|stdio`。
  - 凭据：`credentialId` 只引用既有 `credentials` 的 INSTANCE 行。
  - `credentialScope` MVP 只写 `instance`（列已允许 workspace/user）。
  - 鉴权：五个操作同一门 `cap:instance:admin`（注册表带出口地址与凭据引用，读面不例外）。
  - probe 三态：`ready`（2xx 且 JSON-RPC）/ `credential_required`（401/403）/
    `unreachable`（DNS/TLS/连接/超时、其它非 2xx、空体或非 JSON-RPC；stdio 无网络端点同归此态）。
  - 出口：仅 https（http 只限 loopback / `host.docker.internal`）、禁私网地址、https 限 443。

- `GET/PUT /api/v1/workspaces/{workspaceId}/mcp-settings`,
  `GET /api/v1/workspaces/{workspaceId}/mcp-effective`
  - 来源：工作区 MCP 关闭清单（**已实现**，task-1504 / tool-and-mcp-design §7；表
    `workspace_mcp_disabled`，V198）
  - 语义：实例注册表默认全开；工作区只存「关」的 name，新建实例服务器无需回填。
    `mcp-settings` 的 GET/PUT 都是全量关闭清单（`{disabled, count}`），PUT 空数组 = 全开；
    `mcp-effective` 返回「实例 enabled ∩ 未被工作区关闭」，只含
    `name/transport/label/enabled`。
  - 鉴权：`mcp-settings` 走 `cap:workspace:admin`（WS_OWNER 原子集含它）；
    `mcp-effective` 成员可读，非成员按成员读语义 404 `WORKSPACE_NOT_FOUND`。
  - 不外泄：有效清单不含 `credentialId`/`credentialScope`/`url`(endpoint)/`toolAllowlist`；
    `label` 暂回落为注册表 name（MVP 注册表无 provider 列）。
  - 收敛：实例服务器删除时 `workspace_mcp_disabled.server_name` 级联删除；停用时
    被 `enabled` 过滤，不留悬空条目。
  - 出口白名单：`cp.mcp.allowed-hosts`（env `CP_MCP_ALLOWED_HOSTS`，回退 `cp.oauth.allowed-hosts` /
    `XIHE_CP_OAUTH_ALLOWED_HOSTS`）配置后只允许声明主机与 `*.suffix` 通配。
  - 出口默认：未配置时沿用 OAuth 同语义（不限制主机，结构检查仍生效）。
  - 调用方：UI：`InstanceMcpPanel`（实例设置 MCP 面板）、`ResourceDetailView.vue:loadMcp()` 的 INSTANCE 层

- `GET /api/v1/workspaces/{workspaceId}/nested-repos`
  - 来源：Workspace nested-repos discovery（**new**, PLAN-0641 M1 T2.3 / contract F2）
  - 说明：→ `{workspaceId, cachedAt, items:[{path,type,declared}]}`（深度升序；`type` ∈ `nested|gitdir|submodule|bare|symlink`）。CP 侧 30s TTL 缓存（命中零 Runtime 调用；classify-only 预热 + 声明/改/
    删根即 evict 使 `declared` 立即重投影）；未知/无权限工作区 404/403 在触 Runtime 前判定；Runtime 不可达 503 `RUNTIME_UNAVAILABLE`

- `/api/v1/workspaces/...`, `GET /api/v1/workspaces`, `DELETE /api/v1/workspaces/{workspaceId}`
  - 说明：unchanged under ; lists all active Workspace memberships, `POST` creates another active Workspace with optional `storageMode/hostPath/executionMode` and `Idempotency-Key`; response
    `hostPath` is canonical and returned only to owner/admin, otherwise null. `ownerId` is derived from the workspace's earliest-granted `WS_OWNER` role binding since PLAN-0610 W4b/V89 (
    `workspaces.owner_id` no longer exists; null when a workspace has no owner binding). PLAN-0614 blank start: register/login/refresh never create a workspace, so a fresh account sees `[]` here and
`AuthResponse.workspaceId` is `null` until the user creates the first workspace. （**该缺陷**）：授权 = 调用者是该工作区 `WS_OWNER` ∪ `cap:workspace:admin`（owner 原子集本含该能力原子；
    自定义角色 <!-- BL-174 -->
    需删工作区授 `workspace:admin`，**不接受**内容原子 `delete`——EDITOR 可删文件但不可删工作区）；拒绝 `403 WORKSPACE_FORBIDDEN`，工作区不存在仍是 `404 WORKSPACE_NOT_FOUND`；软删 `deleted_at`
    （WorkspaceStorage 不动，Runtime 通知 after-commit best-effort）；审计 `workspace_deleted` 记 `actor=<uuid> owner=<uuid|none> crossOwner=<true|false>`（跨归属删除可辨识）
  - 权限：user Bearer
  - 调用方：UI Workspace selector, Runtime lifecycle

- `GET /api/v1/workspaces/{workspaceId}/agents`, `PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}`
  - 来源：Workspace Agent bindings
- 说明：（Workspace member；**该裁定起**返回 `{agents:[…]}` = 真实绑定主体（`workspace_agents` 行 ∪ 该 ws agent role binding）∪ 调用者本人 owner 行（未绑定显示 `bound:false`），每项 <!-- D-174 -->
    `{principalId,name,templateId,templateName,createdAt,bound,disabled,permissionsSnapshot,roleIds}`（**无 `scope`/`source` 字段**；**D26**：`bound` = 是否存在该 ws 的 cap 绑定行；`false` = 尚未设
    cap，role 绑定仍可提供可达性。**D27**：`disabled` = 主体已禁用，UI 必须禁选并显示禁用标记），非成员 403，prompt/secret 永不返回）；每项另带 `hooks` = PLAN-0625 订阅文档
    `{advisors:[{kind,on:[actionClass]}]}`（`null`=无订阅；**恒为对象，不再是 `[]`** —— Gap I 修复前该字段复用 permissions 数组投影恒空）； sets only this Workspace cap and requires
    `MANAGE_WORKSPACE_AGENTS`; `DELETE` removes only this Workspace binding. Write audit actions: `workspace_agent_bound`, `workspace_agent_cap_updated`, `workspace_agent_unbound`; cap must be within
operator and principal grants（**该裁定：双侧按目标 workspace 作用域求值，instance 持有覆盖所有 ws**）。**会话权限快照不回溯**：`sessions.agent_permissions_snapshot` 在建会话时冻结（ <!-- D-180 -->
    `SessionService.createAgentSession` → `resolveCapFor`），改 cap 只对**之后新建**的会话生效，既有会话继续按旧快照授权（诊断"cap 已改仍 403"先查该会话快照）
  - 权限：user Bearer + Workspace membership; writes require independent action grant
  - 调用方：UI Workspace Agent settings

- `GET /api/v1/agent-principals/{principalId}/memories?workspaceId={workspaceId}&status=active|retired|all`,
  `POST /api/v1/agent-principals/{principalId}/memories?workspaceId={workspaceId}`,
  `PATCH /api/v1/agent-principals/{principalId}/memories/{memoryId}?workspaceId={workspaceId}`, `DELETE /api/v1/agent-principals/{principalId}/memories/{memoryId}?workspaceId={workspaceId}`
  - 来源：Agent memory（读 + 写，PLAN-0629 M1-4 / **M1-5 写面 + V106 去分类**）
  - 说明：读（**V107 主体级**）：主体级路由的 `workspaceId` 必填、只作授权上下文，缺参 400 `INVALID_REQUEST`（默认 `active`；复用 workspace agents 列
    表的可见性门；`{memories:[…]}` 冻结信封，行含 `id/pinned/createdAt/updatedAt/origin/archived/deletedAt/content`（**V107 起无 workspace 字段**）；**V106 起无 `type` 分类**；`origin` 是 UI 口径
    `manual`(ui/cli)/`run`(tool/passive.*)；candidate 任何模式都不列；不可见与不存在同为 404 `AGENT_PRINCIPAL_NOT_FOUND`；非法 `status` 400 `INVALID_REQUEST` 不静默回落）。写（**V107 主体级**）： （旧
    （`{content, pinned?}`，201 `{memory:{…}}`；`origin=ui`/`sourceRef=userId` 由 CP 注入、`content_sha256` 服务端计算；同规范化内容重复写返回既有行并刷新 `updatedAt`，去重键
    `(principal, content_sha256)`（V107 去掉 workspace 维度，同一主体跨工作区共享一份记忆））、 （`{content?, pinned?}` 至少一项，200 `{memory:{…}}`；改内容重算 hash，撞另一条存量断言 409
    `MEMORY_DUPLICATE`；只对 `status=active` 行可达）、 （**归档**=V99 软删 `deleted_at`，不新增状态值；204，审计 `memory_deleted`，去重键释放后可再写；用 `status=retired|all` 读回）。内容 1..8000 字
    符（规范化后），超限 400 `MEMORY_CONTENT_TOO_LONG`
  - 权限：user Bearer + Workspace membership（可见性门）+ **`MEMORY_WRITE` 能力原子**（`RequesterAuthority.holdsActionAtom`，按 workspace 求值；V99 不授任何默认角色，`SUPER_ADMIN` 按定义持有 ⇒ 缺原子
    403 `FORBIDDEN`，且在可见性查询之前判定，无存在性预言机）
  - 调用方：UI Workspace Agent 对话框「记忆」tab（读 + 增/改/归档 + 归档视图，PLAN-0629 M1-5；「启用记忆」开关走 `PATCH /agent-principals/{id}` 的 `contextPolicy`，CP 已支持且可 `null` 清空）

- `GET/POST /api/v1/agent-principals/{principalId}/presets`
  - 来源：Agent principal 角色绑定面（**new**, PLAN-0667 M1 / design D1(b)）
  - 说明：`DELETE …/presets/{bindingId}`：GET 返回 `{items:[{bindingId,principalId,roleId,name,displayName,description,scopeType,scopeId,scopeName,isSystem,atomCount,atoms,grantedBy,grantedAt}]}`（
    `atoms` 为 `PermissionAtomLabels` 本地化短标签、≤12，`atomCount` 为真实去重数；locale 取 `?locale=zh-CN|en-US`，缺省 Accept-Language→zh-CN）；POST body 仅 `{roleId}`（201；**scope 由服务端从
    `?workspaceId=` 授权上下文推导**：有上下文⇒workspace、无⇒instance 且需 N1；客户端传 scopeType/scopeId ⇒ 400）；DELETE 204。拒因：禁授原子 409 `AGENT_PRINCIPAL_FORBIDDEN_ATOMS`（detail 只列原子名
    ）、**seed 绑定**（`is_seed=true`，seeding/创建默认值写入）409 `ROLE_BINDING_IMMUTABLE`；用户经 API 绑定的系统角色绑定 `isSystem=false`、可解绑 204、重复 409 `ROLE_BINDING_EXISTS`、不可见/不存在
    404（`AGENT_PRINCIPAL_NOT_FOUND`/`ROLE_NOT_FOUND`/`ROLE_BINDING_NOT_FOUND`）。绑定/解绑**同事务** `materializeSubject` ⇒ 新会话即时生效。审计 `agent_principal_role_bind|unbind`
  - 权限：user Bearer + `MANAGE_AGENT_PRINCIPALS`(N1, instance) 或 `MANAGE_WORKSPACE_AGENTS`（可选 `?workspaceId=` **仅授权上下文**、不参与绑定键）；actor≠subject；与 user-only `BindingController` 分
    离
  - 调用方：UI 0667 角色区块（isSystem 🔒 + scopeName + atoms.slice(0,3)/atomCount）

- `GET/POST /api/v1/agent-principals/{principalId}/skills`, `/api/v1/skill-bindings`
  - 来源：Agent principal 技能绑定面（PLAN-0667 M2 → **PLAN-0680 双轴**）
  - 说明：`DELETE …/skills/{bindingId}`：GET 返回 `{items:[{bindingId,principalId,skillId,name,description,sourceType,sourceName,scopeType,scopeId,scopeName,tokenEstimate,createdBy,createdAt}]}`（**两
    轴独立**：`scopeType=instance|workspace`+`scopeId`/`scopeName`=绑定档位，服务端按授权上下文定档；`sourceType=workspace|personal`+`sourceName`=技能定义归属）；POST body 仅 `{skillId}`（201），
    `workspaceId` 上下文 ⇒ 写 `scope_type='workspace'`/`scope_id=该 ws`，无上下文 ⇒ instance/NULL；工作区私有定义仅本工作区可绑（他工作区/不可见 ⇒ 404 `SKILL_NOT_FOUND`，不泄露存在性），instance 库定
    义两轴均可绑（workspace 轴行仍落本 ws），`400 SKILL_DEFINITION_OUT_OF_SCOPE` **仅本面退役**（用户面 保留，不标全局 deprecated）；重复按 (skill,subject,scopeType,scopeId) ⇒ 409
    `SKILL_BINDING_EXISTS`（跨档可并存）；DELETE 204（按行档位授权：workspace 行需该 ws、instance 行需 instance tier，否则 404 `SKILL_BINDING_NOT_FOUND`）。复用既有 `skill_bindings`
    （subject_type='agent_principal'），审计 `agent_principal_skill_bind|unbind` detail 带 `scopeType/scopeId`
  - 权限：同角色面授权（`AgentPrincipalBindingAuthority`）；技能可见性用 `SkillAccessGuard.canSeeWorkspace`
  - 调用方：UI 0667 技能区块（PLAN-0680 加档位徽标）

- `GET /api/v1/presets?workspaceId=`
  - 来源：角色候选读面（**PLAN-0667 gap-1 修订**, 2026-11-05）
  - 说明：持 `MANAGE_ROLES` 返回全量（PLAN-0610 管理员视图不变）；持 `MANAGE_WORKSPACE_AGENTS`（该 workspace）或 `MANAGE_AGENT_PRINCIPALS`（instance）返回**可绑定子集**（含任一
    `agentPrincipalForbidden` 原子的角色不列）。角色定义 instance 级、不带 workspace 归属，故不存在跨工作区泄露面；workspace 层调用者缺 `workspaceId` ⇒ 403
  - 调用方：PLAN-0667 UI 绑定候选下拉（lane-0659 实测 OWNER 原 403 已修复）

- `GET/POST /api/v1/workspaces/{workspaceId}/members`, `PATCH/DELETE /api/v1/workspaces/{workspaceId}/members/{userId}`
  - 来源：Workspace members（**new**, PLAN-0565）
  - 说明：契约 = `plans/PLAN-0565-XH-workspace-member-management/spec/api-members-contract.md`。矩阵：OWNER 全功能；EDITOR 列表只读可见（裁定 #2）；VIEWER 不可见（GET 403 `WORKSPACE_FORBIDDEN`，带
    `X-Workspace-Id` 的写被拦截器 403 `WORKSPACE_READ_ONLY`）；非成员 403；instance ADMIN（ruling #3，JWT `role=ADMIN`）可读列表 + 紧急移除（DELETE）、不可添加/改角色；无 `X-Workspace-Id` 头的 ADMIN
    调用走 service 自持授权（兜底仅 API 消费）。POST insert-only 按 **username** 唯一查找（ruling #7），`400 INVALID_REQUEST`（role ∉ EDITOR|VIEWER）、`404 USER_NOT_FOUND`（未注册）、
    `409 MEMBER_ALREADY_EXISTS`；唯一 OWNER 移除/降级 409 `LAST_OWNER`（服务端强制，无角色例外，写事务先 `findByIdForUpdate` 锁工作区行）；响应 `MemberView`（canonical role，legacy ADMIN/MEMBER 投影
    EDITOR）。审计动作：`workspace_member_added` / `workspace_member_role_changed` / `workspace_member_removed`（durable，resourceType `workspace_member`）；**PLAN-0610 W3-3**：成员事实改读
    `role_bindings(scope=workspace)`（`WS_OWNER`/`WS_EDITOR`/`WS_VIEWER`），响应字段与上述矩阵不变，`workspace_users` 行在 V89 前仅作过渡镜像
  - 权限：user Bearer + Workspace 成员身份（矩阵见上）；写仅 OWNER / ADMIN 紧急移除
  - 调用方：UI Workspace Settings 成员 tab（PLAN-0565 M2）

- `GET /api/v1/workspaces/{workspaceId}/member-candidates?q=`
  - 来源：添加成员实时搜索（**new**, task-1562；Lead 裁定路线甲）
  - 说明：只给工作区 OWNER，实例 ADMIN 无 OWNER 角色同样 403（与 addMember 的 PLAN-0565 ruling #3 对齐，否则展示不可执行的操作）。
    候选 = `status=ACTIVE`、未软删、且不是本工作区当前成员；`q` 对 username/email/name 做大小写不敏感 contains，空或省略返回全部。
    按 username 升序，固定上限 20；响应 `MemberCandidateView` 只含 `{userId, username, email, name}`，不携带角色或成员事实。只读，无 durable write。
  - 权限：user Bearer + workspace OWNER
  - 调用方：UI 添加成员输入框实时候选（task-1562 第二刀）

- `POST /api/v1/agent-principals`, `GET /api/v1/agent-principals?workspaceId=`, `POST /api/v1/agent-principals/{principalId}/disable`
- 来源：Agent principal creation（**改写**, PLAN-0622 M1；**PLAN-0629 该任务加 `roleIds`**；**该裁定 tier 移除 2026-11-05**） <!-- task-12 D-174 -->
- 说明：body `{name, templateId?, defaultModelProvider?, defaultModelName?, allowedModels?, hooks?, roleIds?}`（`roleIds` 缺省/null ⇒ 默认实例种子角色 `AGENT_USER`（V127 引入；该缺陷
  2026-11-09 移除 <!-- BL-312 -->
    `CREATE_OWN_AGENT`、**PLAN-0750 M1（V148，2026-11-10）又以用户级语义恢复**，故人侧基础注册集重新含该原子），绑定到工作区时另加 `WS_EDITOR`；每个 id 一次性校验：不存在 / instance 管理员角色（
    `PermissionAtomCatalog.agentPrincipalForbiddenAtoms`，如 ADMIN、SUPER_ADMIN）/ 比调用者自身权限更宽 ⇒ `403 ROLE_NOT_GRANTABLE`，授予子集另过 `GrantabilityGuard` ⇒ `403 PRIVILEGE_ESCALATION` 点名原
    子，绑定经 `role_bindings` + `RoleGrantMaterializer` 物化为 `source=role` 的 grants）（`allowedModels=null` 表示不限；**`hooks` 见下一行**——创建面接受订阅文档，模板自带的 `hooks` 是缺省值，调用方
给出即覆盖）；**创建两扇门（PLAN-0750 M1，2026-11-10 用户裁定；取代该裁定的单一路径）**：① **用户级创建** = 无显式 workspace 上下文（`source=default` 视为无上下文，G3）⇒ 由 instance 原子
    <!-- D-174 -->
`CREATE_OWN_AGENT` 授权（缺 ⇒ 403），**不再返回 409**、不需要任何工作区；② **工作区档创建** = 显式 workspace 上下文（G3=(b)：只走 header，不加 body 字段）⇒ 维持该裁定原文：该 ws <!-- D-174 -->
    `MANAGE_WORKSPACE_AGENTS`（缺 ⇒ 403）。两门独立、永不别名合并；两条路径都：body 带旧 `scope` 字段 ⇒ `400 INVALID_REQUEST`（无兼容分支）、**不写 owner（`owner_user_id` 保持 NULL，G2=(b)）**、**不自
    动绑工作区**（可达性走既有 bind 面）、审计 `detail.authorizationAction` 记录**实际授权原子**（`CREATE_OWN_AGENT` 或 `MANAGE_WORKSPACE_AGENTS`）。响应
    `{principalId, templateId, templateName, ownerUserId, defaultModelProvider, defaultModelName, allowedModels, createdAt}`（**无 `scope`**）；`ownerUserId` 为遗留 owner 列（创建不自动写；V126 已删
    tier CHECK）。**agent 不持有 connection**：只表达 provider+model 意图，凭证运行期按 `(user, workspace)` + principal `credential_use` grant 解析。 → `{principals:[…]}`（**无 wsId**：持 N1 看全量、
    其他按 `created_by_user_id=自己` 的个人视图可见（PLAN-0750 M2 / G13=(a)，2026-11-10 用户裁定；user 级行 `owner_user_id` 恒 NULL，G2=(b)）；**带 wsId**：该 ws 真实绑定 ∪ 本人 owner 行（遗留行
    ——PLAN-0629 reach-only 契约与 unbind 撤销语义保留，M2/G13 只改无 wsId 个人视图，不放宽工作区并集；未绑定行 `bound=false` 可发现），需成员资格；**可见性 ≠ 授权**——授权面仍是原子 + 绑定，
    `created_by` 不作授权源）； → 204（**owner 或 N1**，收紧：单 ws 管理权不再覆盖跨 ws 共享主体；不硬删，审计 `agent_principal_disabled`）
  - 权限：user Bearer + 创建门 `CREATE_OWN_AGENT`（用户级，无上下文）或 `MANAGE_WORKSPACE_AGENTS`（显式 ws 上下文）；绑定 = `MANAGE_WORKSPACE_AGENTS`；disable/PATCH = owner-or-N1
  - 调用方：Principal management UI / `xihe agent *` CLI

- `GET /api/v1/agent-principals/{principalId}`, `GET /api/v1/agent-principals`, `/api/v1/instance/agent-principals`
- 来源：Agent principal 单条读面（**new**, 该任务） <!-- task-195 D-1540 -->
  - 说明：返回列表项**同一个扁平 `AgentPrincipalView`**（13 键、无 envelope、无第二套投影；operationId `getAgentPrincipal`）。可见性照抄 ：持实例级 `MANAGE_AGENT_PRINCIPALS`（N1）可读任意行，其余人只
    读自己 `created_by_user_id` 的行；`ownership=INSTANCE` 行在本前缀一律不可读（走）
  - 备注：**未知 id 与不可见行同 `404 AGENT_PRINCIPAL_NOT_FOUND`，绝不 403**——否则读面就是廉价的存在性预言机（列表已用「省略该行」回答同一问题）；instance-owned 并入同一 404，写面保留各自 403
    `AGENT_PRINCIPAL_INSTANCE_OWNED`

- `PATCH /api/v1/agent-principals/{principalId}`, `/hooks`
  - 来源：Agent principal hook subscriptions（**new**, PLAN-0625 M2 / D25-09/14）
  - 说明：同一条 （body 取 `{hooks?, contextPolicy?}`，记忆策略见下一行）写 hooks：`hooks = {advisors:[{kind, on:[actionClass]}]}`，`hooks:null` = 清空全部订阅。`kind` 是开放串（D25-10 只留接口缝，不
做插件加载），`on` 必须命中冻结事件名单（D25-12，当前仅 `approval.requested`），否则 400 而不是存下一个永不触发的订阅。授权复用 principal 生命周期面（**owner 本人或 N1**；<!-- D-174 BL-331 -->
（2026-11-05 用户裁定方案 A）：再加上「绑定该 principal 的 workspace 里持 `MANAGE_WORKSPACE_AGENTS` 的管理员」——与 cap `PUT`/`DELETE` 同族，workspace 拥有 binding 即拥有其生命周期写权；
    实例级 <!-- D-206 -->
`MANAGE_AGENT_PRINCIPALS` 保留为越级通道，两者是并集不是替换，非授权者得 `403 AGENT_PRINCIPAL_OWNER_MISMATCH`；**该缺陷（2026-11-05）→ 由该裁定（2026-11-06）修正为「按主体 scope <!--
    BL-326 D-196 BL-336 -->
    求值」**：门序 = 存在性 `404` → **仅当主体是 workspace 作用域**且无显式 workspace 上下文时 `409 WORKSPACE_CONTEXT_REQUIRED` → 授权 `403`。**个人主体（instance 作用域，含预设守卫）不需要 workspace
    上下文**——它天生没有 workspace，D22 的无条件前置会把个人 agent 的 disable/PATCH 变成 API 上不可达（产品回归，已修）。**残余 oracle 如实登记**：判 scope 必须先读行，所以无上下文的调用者仍能用 404（
    不存在）vs 409（存在且 workspace 作用域）区分；
    可接受（UUIDv4 不可猜，且改前 403/404 的区分泄露更多）。
    同一门序同样适用于 `POST …/disable`；
    **预设守卫（`origin=SYSTEM_PRESET`）的订阅来自模板，API**
    拒改 → `403 GUARD_HOOKS_IMMUTABLE`（与 `GUARD_CAP_IMMUTABLE` 分码，D25-14）；写成功 durable 审计 `agent_principal_hooks_updated`；响应 `{principalId, hooks, contextPolicy}` 回显**已落库**的两份
    文档（未出现的键保持原值，不会回显伪造的 null）。模板（config 域 `agent-templates` 的 `hooks`）只在创建时提供缺省订阅，之后由本面维护；无 子资源端点
  - 调用方：UI 只读订阅行（`成员页行内操作`）；编辑面待 M3 之后

- `PATCH /api/v1/agent-principals/{principalId}`
  - 来源：Agent principal memory policy（**new**, PLAN-0629 M1 / D29-21/D29-25）
  - 说明：落 `agent_principals.context_policy`（jsonb，V92 建列；D23-20：**不属于** `context-policy` 配置域，是主体上的一列）。文档为
    `{"memory":{"enabled":false,"writeMode":"off","passive":"off","types":["profile","fact"]}}`：`enabled` bool 默认 false（新主体默认无记忆，用户显式开启）；`writeMode` ∈ `off|tool`，**`judge` 是 M2
    预留值**，出现即 `400 INVALID_REQUEST`（detail = "writeMode judge is not implemented in v1 (planned for M2)"）；`passive` ∈ `off|summary|judge`（默认 `off`，M1-6/D29-26）= 系统侧写路径，**只能落
    `status=candidate`**（`summary` 由既有压缩摘要派生、`judge` 再经既有 judge 缝判定；候选不进注入、不进 listing，必须由显式通道 promote 才生效；具体实现还需 `types` 含 `fact`）；`types` ⊆
    `profile|fact`，**空数组 = 无类型（等同关闭）**；两层 `additionalProperties:false`（未知键 400）；`contextPolicy:null` = 清空（写 SQL NULL）。写面与 hooks 共用同一条 （至少一个键；多余键 400），授
权复用 principal 生命周期面（**该裁定：owner-or-N1**）；**预设守卫的订阅与记忆策略都锁**：hooks 得 `403 GUARD_HOOKS_IMMUTABLE`（订阅来自模板），contextPolicy 得**新码 <!-- D-174 -->
    `403 GUARD_CONTEXT_POLICY_IMMUTABLE`**（守卫是系统资产、D25-03 同源，记忆会污染其裁决独立性；两个码语义不同故不复用）。校验单一写点 `policy.ContextPolicyValidator.validate`；审计
    `agent_principal_context_policy_updated`；读面三处都带 `contextPolicy`（对象或 null）：`AgentPrincipalView`、`AgentPrincipalCreateView`（新建即 `null`=关闭，调用方立刻知道记忆状态）、
    `WorkspaceAgentView`（工作区 agents 列表，UI 需要显示/管理）。**无自动生效**：D29-24 否决"直接生效的自动摘要写"，显式写入通道只有 agent 工具（`MEMORY_WRITE` + 审批门）/UI/CLI，durable `origin` 枚
    举 `tool|ui|cli` 无 auto 值；M1-6 的被动写（D29-26/27）追加 `passive.summary|passive.judge` 两个**只能 candidate** 的值（DB 双向 CHECK 兜底）；记忆表、去重键 `(type, sha256(normalized content))`
    与"`pinned` 只能由 UI/CLI 设置"随 V99 落地

- Resource governor 准入（**new**, PLAN-0622 M1.5）
  - 来源：Resource governor 准入（**new**, PLAN-0622 M1.5）
  - 说明：统一 `ResourceGovernor.tryAcquire/release`（`ResourceKey(kind, scope)`，`kind ∈ CONNECTION|MODEL|FILE_WRITE|PROCESS|JOB|MCP`），准入点在 `ProviderCredentialLeaseService.issue(...)`
    （CONNECTION/MODEL 本期接线，其余四类留接口）；connection 级 `maxInflight/maxQueue/windowTokenBudget/windowSeconds` + 模型级 `modelLimits[]`（新表 `provider_connection_model_limits`），未配置=不限
    ；超限 **429 `RESOURCE_EXHAUSTED` + `Retry-After` + `Cache-Control: no-store`**（复用 PLAN-0558 形状，与 `AUTH_RATE_LIMITED`、503 语义区分）；`release` 幂等且挂在全部终态（成功/失败/超时/取消/进程
    被杀）；限额变更不追溯在途租约

- `GET /api/v1/agent-templates?layer=instance|user|workspace[&workspaceId=…]`
  - 来源：Agent template layer read
  - 说明：returns exactly the raw `agent-templates.templates[]` entries of one layer (instance=ADMIN only, user=caller only, workspace=Workspace member only, fail-closed `resolveForCreation`
    semantics); explicit `workspaceId` wins, otherwise tenant workspace context; `400 INVALID_REQUEST` for missing/unknown layer, malformed or absent workspace context, `403` for
    cross-layer/non-member reads with no template content, `404 WORKSPACE_NOT_FOUND`; never merged-effective, never `roles[]`/secret fields；**与 config 的 workspace 层不是同一轴**：这里的 `workspace`
    指 Agent 模板的可见范围（工作区成员可读），与「全局配置 API 是否提供 workspace 层」无关；config 的 workspace 层已标废弃，本条保留
  - 权限：user Bearer + layer ACL (T3.1a read route)
  - 调用方：未来 T3.1b 模板表单（模板选择/编辑预览）

- `GET/PATCH /api/v1/principal-grants/{username}`, `/api/v1/presets`, `/api/v1/bindings`, `/settings/principal-grants`
  - 来源：Principal grants admin（**已退役**, PLAN-0585 → PLAN-0610 W2 决策 #28）
  - 说明：V88 收窄 `ck_grants_source` 为五值后，原 `source='direct'` 写面已无合法载体，服务层两个入口统一返回 `410 PRINCIPAL_GRANTS_RETIRED`（先于目标解析与校验，不写 grant/audit 行）。能力改由访问角
色绑定授予（W3 API： ）；**controller 路由保留为 410 tombstone**（该缺陷第 2 批 / 2026-11-05：`PrincipalGrantAdminService` 两入口统一返回退役错误；删除会同时打破 4 个回归锁 —— <!-- BL-320 -->
    `PrincipalGrantAdminControllerContractTest`、`PrincipalGrantAuthorizationIntegrationTest`、`PrincipalGrantLockTimeoutContractTest` + real E2E `plan-0585-principal-grants.spec.ts`，故显式
    `deprecated: true` 而非移除；契约条目见 `spec/protocol/http/openapi.yaml`），UI 页 在 W5 删除（过渡态已登记 evidence）
  - 权限：user Bearer（仍由类级 ADMIN 守卫拦截非管理员 403）
  - 调用方：无（管理员授权面改走绑定 API）

- `GET/PUT /api/v1/instance/owner`, `/api/v1/users*`
  - 来源：Instance ownership（**new**, PLAN-0580；transfer 原子化 PLAN-0610 T4.3）
  - 说明：。GET = 任意已认证用户：`{ownerUserId, assignedAt, isCurrentUser}`；无 ADMIN 时两个 owner 字段为 null 且 **HTTP 200**（非 404），**响应不含 `username`/`email`/`name`**（ 是 ADMIN 面，此处暴
    露 owner 账号名即账号枚举旁路）。PUT = **仅当前 owner**（非 owner 的 ADMIN 仍 403 `NOT_INSTANCE_OWNER`），body `{targetUserId, password}`；口令复核复用 0558 失败计数与 BCrypt 并发槽（不新增计数器
    ），失败 401 `INVALID_CREDENTIALS` 且 owner 与审计零变化；target 不存在 404 `USER_NOT_FOUND`、已软删 409 `USER_DELETED`、非 ACTIVE 409 `OWNER_TARGET_UNAVAILABLE`、不持实例 ADMIN 能力（实例作用域
    `ADMIN`/`SUPER_ADMIN` 绑定，**不再读 `users.role`**）409 `OWNER_TARGET_NOT_ADMIN`；成功 = **同一事务**内完成 `SUPER_ADMIN` 绑定交接（新 owner 得 `SUPER_ADMIN`、旧 owner 落 `ADMIN`）+ 两主体物化原
    子重算 + 两主体 `token_version+1` + 单行 UPDATE + durable 审计 `instance_owner_transferred`（`resource_type=instance_owner`、`resource_id=<新 owner>`、detail `from=… to=…`，不含口令）与
    `authorization_instance_super_admin_transferred`；任一步失败四者零变化，且 post-state 必须仍有 ≥1 个 ACTIVE 超管（否则 409 `LAST_SUPER_ADMIN` 回滚）；锁序 `instance_owner → users`；旧 owner 保持
    ADMIN；锁等待超 `cp.lock-timeout-ms` → 503 `OPERATION_LOCK_TIMEOUT`
  - 权限：user Bearer（GET 任意；PUT 必须当前 owner + 口令复核）

- `GET /api/v1/instance/identity`, `GET /api/v1/version`, `/api/v1/instance/owner`
  - 来源：Instance identity（**new**, PLAN-0767 M1-2 契约先行）
  - 说明：admin 面，响应 `{instanceId(uuid), createdAt(date-time), schemaVersion(string|null)}`（`additionalProperties:false`）；`instanceId` 是实例层资源的不可变归属锚（DB 权威；`XIHE_DEPLOYMENT_ID`
    只在首启播种、冲突 fail-start 不改写）；`schemaVersion` M1 恒 null（M2 起填），null 不是错误；**不重复模块版本**（走 组合，M1-6 身份卡口径）、**不含 ownerPrincipalId**（归属走 且换绑有审计）、**不
含 env override 状态**（启动方式不泄漏给 `READ_INSTANCE_CONTENT` 持有人）；无 `READ_INSTANCE_CONTENT` 403、未认证 401（JWT filter，无新错误码）；**该裁定契约先行**：CP 实现前在 <!-- D-932 -->
    `RouteContractParityTest.PLANNED_APIS` 登记 reason `PLAN-0767-M1`，M1-3 落地后删除该条

- `GET /api/v1/users`, `GET /api/v1/users/{userId}`, `POST /api/v1/users`, `PATCH /api/v1/users/{userId}/status`, `DELETE /api/v1/users/{userId}`, `POST /api/v1/users/{userId}/password-reset`
  - 来源：用户管理面（**new**, PLAN-0581，6 条）
  - 说明：（ADMIN；`q`/`role`/`status`/`includeDeleted`/`page`/`size≤100`，createdAt 倒序，返回 `{items,total,page,size}`）、 （404 `USER_NOT_FOUND`）、 （ADMIN 建号；409 `EMAIL_TAKEN`/
    `USERNAME_TAKEN`、400 `USERNAME_INVALID`；未给 password 时返回一次性 `temporaryPassword`）、 （`ACTIVE`|`DISABLED`，400 `INVALID_STATUS`）、 （软删，204，v1 不可逆）、 （一次性临时密码）。管理视图
    `{id,email,username,name,role,status,deletedAt,createdAt}`，**不含** `password_hash`/`token_version`/`session_version`。目标为**已软删行** → 409 `USER_DELETED`（status/password-reset/role 三条写路
    径一致；v1 删除不可逆，DB CHECK 只作安全网）；守卫优先级冻结：409 `SELF_OPERATION_FORBIDDEN` → 409 `INSTANCE_OWNER_PROTECTED` → 409 `LAST_ADMIN`（last-admin 只数**可用** ADMIN，阈值随目标是否可用
    而变）；无变更请求 = 200 空操作（不 bump、不审计）；锁超时 503 `OPERATION_LOCK_TIMEOUT`。审计：`user_created`/`user_status_changed`/`user_soft_deleted`/`user_password_reset`/
    `user_admin_action_denied`（`resource_type=user`，不含口令/哈希/token）
  - 权限：user Bearer + JWT `role=ADMIN`
  - 调用方：UI 管理员用户面

- 双通道撤销语义（**new**, PLAN-0581）
  - 来源：双通道撤销语义（**new**, PLAN-0581）
  - 说明：access = `users.token_version` + claim `tv`（PLAN-0580 交付，判定在认证入口，拒绝 → 401 `AUTHORIZATION_REQUIRED`）；refresh = `users.session_version` + claim `sv`（本计划新增，判定在
    `AuthService.verifyRefresh`，拒绝 → 既有 401 形态）。**动作×通道**：禁用/软删/管理员重置密码 → 两列同事务 +1（立即失效，不等 TTL）；启用 → 不 bump（旧凭据不复活，需重新登录）；**角色变更 → 只 bump
    `token_version`，refresh 仍可用并按新 role 重签**；0558 登录锁定 → 两者都不 bump
  - 调用方：被停用用户下一请求 401 → 刷新失败 → 登出（0546 自愈链）

- `PATCH /api/v1/workspaces/{workspaceId}/execution-mode`
  - 来源：Workspace execution-mode switch
  - 调用方：UI Environment view; rejects active jobs and never changes storageMode; **not** gated by the docker-backend freeze (migration exit)

- `POST /api/v1/workspaces`
  - 来源：Workspace 创建 / docker 后端冻结门（**new**, PLAN-0612 M4）
  - 说明：有效 `storageMode=managed_import`（含缺省）且 `XIHE_WORKSPACE_DOCKER_BACKEND=disabled`（默认）→ `409 BACKEND_DISABLED`（detail 指向 `direct_attach` +
    [DEV-031](../i18n/zh-Hans/DEV-031-sandbox-backend-contract.md)），先于任何行/execution spec 写入；`direct_attach` 创建不受影响。相关既有 docker 工作区操作 → `503 BACKEND_DISABLED`（见 Job start /
    imports / files upload / materialize 行）；读面与 cancel/release 保持可用
  - 权限：user Bearer + Workspace 成员身份（创建为登录用户）
  - 调用方：UI 新建工作区对话框（UI 波次：隐藏 managed_import）、CLI 预检（`xihe dev check` / `xihe verify`）

- `GET /api/v1/workspaces/{workspaceId}/jobs`
  - 来源：Workspace durable Job 响应
  - 调用方：`jobId` is `workspace_jobs.id`; `runtimeJobId` is the Runtime handle. Items carry the full Job response (`scope`/`status`/`backendKind`/`executionMode`/`cleanupStatus`/`cancelReason`/…)

- `POST /api/v1/workspaces/{workspaceId}/jobs`
  - 来源：Workspace Job start
  - 说明：（**new**, PLAN-0390）requires `Idempotency-Key`; `202` new Job / `200` same-key replay (no second process); `400 IDEMPOTENCY_KEY_REQUIRED`, `409 JOB_IDEMPOTENCY_CONFLICT`,
    `404 WORKSPACE_NOT_FOUND`; Windows Host/MXC dispatch through Runtime Job engine; Runtime probe/launcher `501 JOB_BACKEND_LAUNCH_PENDING` fails closed; `502 RUNTIME_UNAVAILABLE` leaves the archive
    `interrupted` and does not replay. **PLAN-0612 M4**：既有 docker 工作区且后端冻结 → `503 BACKEND_DISABLED`（fail-closed，不回退宿主）。Response `jobId` is domain identity and `runtimeJobId` is the
    Runtime handle. **source enum（PLAN-0489 T1.3/T1.4 同批）**：`WorkspaceJob.source` 与 `WorkspaceJobStartRequest.source` 增补 `scheduled`（定时任务 job_dispatch 落库值，不回落 ui）

- `POST/GET /api/v1/workspaces/{workspaceId}/imports`, `GET/POST /api/v1/workspace-imports/{importId}[/cancel]`
  - 路由（来源）：`/workspaces/{workspaceId}/imports`, `/workspace-imports/{importId}`
  - 说明：(PLAN-0376 durable import record; Runtime copy worker pending). **PLAN-0612 M4**：`POST` 到既有 docker 工作区（后端冻结）→ `503 BACKEND_DISABLED`；查询/cancel 保持可用
  - 权限：user Bearer + Workspace membership
  - 调用方：UI/Runtime import flow

- `GET/POST /api/v1/workspaces/import-sources`
  - `GET ?path=...`：lists Runtime-visible source directory entries for the UI picker
  - `POST` (task-2198/WUI-028)：creates one directory from `{parentPath,name}` and returns `201 {path}` under `WRITE_INSTANCE_CONTENT`

- `/api/v1/...`
  - 说明：equivalent

- `/api/v1/status`, `/api/v1/health`
  - 说明：unchanged

- `GET /api/v1/version`
  - 说明：**new (PLAN-0534)**: identity snapshot `{stackId,releaseChannel,startedAt,commit,modules{cp,agent,runtime}}`; `stackId` reads `XIHE_STACK_ID` (default `stack-1`), `releaseChannel` reads
    `XIHE_RELEASE_CHANNEL` (default `dev`), `startedAt` is CP process start; `commit` is `XIHE_BUILD_COMMIT` or null; Agent/Runtime versions come from the HealthMonitor cache and are null when
    unreachable (still 200); **no `modules.ui`**

- `GET /api/v1/workspaces/{workspaceId}/jobs/{jobId}/output`
  - 来源：Workspace Job 输出续看（canonical）
  - 权限：**new** (PLAN-0465 T2.1): durable job 输出续看，路径键 = domain `jobId`（decision #7）；字节游标分页，`nextOffset` 恒为 UTF-8 rune 边界；409 `JOB_OUTPUT_LOST` / `JOB_OUTPUT_EXPIRED`，502
    `RUNTIME_UNAVAILABLE`；归属按 `(jobId, workspaceId)` 双键校验
  - 备注：UI job 卡片续看（0465 起唯一消费面）

- `POST /api/v1/workspaces/{workspaceId}/jobs/{jobId}/cancel`
  - 来源：Workspace Job 取消
  - 权限：Cancels one durable Workspace Job by domain `jobId`; foreign/missing collapses to 404 `WORKSPACE_NOT_FOUND`; terminal jobs return idempotent 200 + `changed:false`; unconfirmed termination
    returns 502 `JOB_CANCEL_UNCONFIRMED` without changing the archive; Runtime 404 archives `orphaned`; state transitions are recorded only in `workspace_job_history`

- `GET/POST /api/v1/workspaces/{workspaceId}/scheduled-tasks`
  - 来源：Workspace scheduled tasks（列表/创建）
  - 说明：（**new**, PLAN-0489 T1.4；契约 PLAN-0486 spec §1/§4）。列表 `page`/`size`(≤200) 按 created_at 倒序，17 字段读 DTO（列表 prompt 截断 120、detail 全文、`createdBy` 投影创建 principal：V60
    `agent_principal_id` 非空 → `agent`（`agent_principals.name`），否则 `human`（users name/email；principal 删除 SET NULL 后降级 human））。创建：`triggerKind=delay_once|cron`；
    `400 INVALID_CRON_EXPR`（5 段/语法/无未来触发）、`400 INVALID_TIMEZONE`、`400 INVALID_REQUEST`（delay `at` 非未来/超 7d TTL）；`409 SCHEDULED_TASK_LIMIT`(50/Workspace 活跃态)、
    `409 SCHEDULED_TASK_PRINCIPAL_LIMIT`(10/principal 按 user_id)；`403 FORBIDDEN` 缺 `CREATE_SCHEDULED_TASK` grant（human=user grants、agent=agent_principal grants + workspace 绑定；agent
    `session_wakeup` 目标限本 principal 会话，越权 403/404 归并）；`404 WORKSPACE_NOT_FOUND`/`SESSION_NOT_FOUND`。创建入 audit `scheduled_task_created`
  - 权限：Workspace access Bearer + 独立 action grant
  - 调用方：UI 任务列表/创建（PLAN-0489 M2）；agent 经同一 API（MCP 工具面后置）

- `GET /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}`
  - 来源：Workspace scheduled task 详情
  - 权限：full-prompt 读 DTO；外属/不存在归并 `404 SCHEDULED_TASK_NOT_FOUND`

- Workspace scheduled task 处置
  - 来源：Workspace scheduled task 处置
  - 说明：`DELETE .../scheduled-tasks/{taskId}`（scheduled→cancelled；missed/expired 走 remove，409 指引）；`POST .../rerun`（missed/expired 一次性补跑，retry 键
    `sched:{task_id}:{fire_at_ms}:retry:{uuid}` + CAS 双击防护；cron 成功→scheduled 重算、delay→completed）；`POST .../remove`（missed/expired→cancelled，幂等 `200 {changed:false}`，missed_count 清零
    ）；`POST .../postpone` body `{at}` ISO-8601 UTC（missed/expired/scheduled→scheduled；非未来/超 delay expires_at → 400；cron 只重设 next 不改相位）
  - 权限：处置权（0486 #10）= 创建者对自己的任务全权；非创建者需 `MANAGE_SCHEDULED_TASK` 否则 `403 FORBIDDEN`；非法状态转移 `409 SCHEDULED_TASK_STATE`；外属/不存在 `404 SCHEDULED_TASK_NOT_FOUND`。处置
    入 audit（`scheduled_task_cancelled/removed/rerun/postponed`，执行 principal + 动作，agent 移除显式标记）

- `GET /api/v1/scheduled-tasks`
  - 来源：Global automation read face（跨工作区聚合）
- 说明：**new (该任务)**：只读聚合，可见集 = **调用者自己的 Workspace membership bindings**（`WorkspaceMembershipService.workspaceRolesOf`，服务端求值；客户端不得传 scope，`instance:admin`
  不例外 <!-- task-163 -->
    ）；行按 keyset `created_at DESC, id DESC` 倒序，仅 `origin='user'`（V94:13-14：系统投影行归会话面）——不复用 `ScheduledTaskListPage`（那里的 workspaceId 在外壳、行内没有，聚合必须逐行带
    `workspaceId`+`origin`）。列表 `prompt` 摘要 80 字符（workspace 面 120、detail 全文）、17 字段读 DTO 不变。`size`≤200（默认 100）+ 不透明 `cursor`；跨面或篡改游标 `400 INVALID_CURSOR`
  - 权限：user Bearer（无 Workspace 路径参数，凭 membership 定可见集）

- `/api/v1/files/{fileId}`, `/api/v1/workspaces/{workspaceId}/files/upload`
  - 说明：`fileId` 是 CP-hosted `files.id` UUID，绝不是 Runtime 工作区路径或文件名。
    工作区上传只走 `/api/v1/workspaces/{workspaceId}/files/upload`（最大 64 MiB）；
    Chat 附件走 `/api/v1/sessions/{sessionId}/attachments` 的独立路由/限额。
    **PLAN-0612 M4**：`upload` 到既有 docker 工作区（后端冻结）→ `503 BACKEND_DISABLED`；
    附件下载（CP 本地存储）不受影响。
    **PLAN-0683 / 该缺陷**： 支持单段 `Range: bytes=…` → 206
    （body ≤ 8 MiB 预览预算，`Content-Range` total 为真实文件长度）；
    多段/非 bytes/畸形 → `400 INVALID_RANGE`；不可满足 →
    <!-- BL-381 -->
    `416 RANGE_NOT_SATISFIABLE`（两者都带 `Content-Range: bytes */total`）；无 Range 保持 200 全文

- `/api/v1/...`
  - 说明：unchanged
  - 调用方：UI；CP 从认证上下文解析 owner/profile 并按 `(workspaceId, owner, connection, apiType, model, dimension)` 分区代理到 Agent 内部路由，客户端不传 profile/凭据

- `POST /api/v1/mcp`
  - 来源：`MCP tools/call`：`git_status`/`git_diff`/`git_log`（**CP 自有只读工具**，PLAN-0686 G8；不新增 HTTP 路由，入口仍是）
  - 说明：同左：CP 本地派发（`McpProxyController.java:1536-1590`），三工具登记 `ToolFaceRegistry.READ_TOOLS`（`read`/`STRUCTURED`，`ToolFaceRegistry.java:91-104`）
  - 权限：用户 Bearer + workspace MCP 门禁（`loadContext → allowsByGrant`）；未授权 = `TOOL_GRANT_DENIED` tool-result + AUDIT `authorization_grant_denied`，非裸 403
  - 调用方：Agent（MCP 工具面）。数据面复用上两行 Runtime 内部端点：`git_status` → `git-status`（`RuntimeCheckpointClient.workspaceGitStatus`）、`git_diff` → `git-diff`、`git_log` → `git-log`；CP 不复
    制 git 逻辑、不调 `ShadowGit`
  - 备注：失败面：Runtime 不可达/超时 → 503 `RUNTIME_UNAVAILABLE`（不降级为空 diff/log）；Runtime 拒绝 → `isError` tool-result 带 `reason`；参数非法 → `INVALID_ARGUMENTS`。写型（commit/branch）不在
    v1，真链路证据归 0686 T2.3

- `/api/v1/workspaces/{workspaceId}/environment`
  - 调用方：UI environment status view；`hostPath` 仅 owner/admin，普通 member 为 null；`jobCapability` required（Runtime `jobs/capabilities` 三态响应：200 直传 / 501 `CONTAINER_JOBS_SERVED_BY_DOCKER`
    / 不可达 `RUNTIME_UNREACHABLE`，含 `canIsolateFilesystem` 与 `checkedAt`；探测失败只降级本块）

- `/api/v1/workspaces/{workspaceId}/materialize`
  - 来源：(proxy, 202)

- `/api/v1/workspaces/{workspaceId}/runtime/release`
  - 来源：(202/200)
  - 调用方：UI release button (PLAN-0391)；`Idempotency-Key` 必填（≤128），同键重放 200；active Job/在飞 → 409 `WORKSPACE_BUSY`；durable `workspace_lifecycle_operations`；释放原因经 environment
    `runtime.reason` = `USER_RELEASED`/`AUTO_EVICT`/`DESTROYED`

- `POST /api/v1/workspaces/capabilities/preflight`
  - 来源：Workspace capability preflight
  - 说明：（**new**, PLAN-0384 T1.3）
  - 调用方：UI 创建/导入前预检真实执行后端（不落 Workspace）；body `{storageMode?, hostPath, executionMode}`，`storageMode` 缺省/仅 `direct_attach`（否则 400 `INVALID_STORAGE_MODE`/
    `INVALID_EXECUTION_MODE`；缺 hostPath 400 `INVALID_REQUEST`）；Runtime 可达恒 200（`available:false` 原样带 `reason`）+ `checkedAt`；Runtime 不可达/非法 JSON → 502 `RUNTIME_UNAVAILABLE`

- `GET /api/v1/presets/catalog?locale=zh-CN|en-US`, `GET/POST /api/v1/presets`, `PATCH/DELETE /api/v1/presets/{presetId}`
  - 来源：访问角色目录 / CRUD（**new**, PLAN-0610 W3-2a）
  - 说明：（**31 原子 = 28 动作 + 3 能力**：PLAN-0651 增 N1–N10，**PLAN-0673 M2 增 `GRANT_ANY_ATOM`（instance-only，默认仅 SUPER_ADMIN）**；M2 增 `READ_INSTANCE_CONTENT`/`WRITE_INSTANCE_CONTENT`/
    `VIEW_SECRET_CONTENT`/`MANAGE_SKILL_LIBRARY`/`MANAGE_PROVIDER_CONNECTIONS`/`USE_WORKSPACE_RUNTIME`/`MANAGE_WORKSPACE_RUNTIME`/`MANAGE_WORKSPACE_POLICY`；每原子带服务端解析的 `displayName`，缺省
    zh-CN、未知 locale 回退 zh-CN，UI 不自建词表）
  - 权限：**MANAGE_ROLES**（动作原子，从 grants 评估；不是 authority——决策 #23 只有能力原子进 `cap:*`）
  - 调用方：系统角色（`is_system`，**7 个**）**仅可改 `displayName`**，其余字段 409 `SYSTEM_ROLE_IMMUTABLE`；自定义角色 `name` 唯一（409 `ROLE_NAME_EXISTS`）、`atoms` 非空且必须在目录内（400
    `INVALID_ROLE_ATOMS`/`UNKNOWN_ACTION_CLASS`）；有绑定删除 409 `ROLE_IN_USE`；改原子=同事务重算所有持有者 `source=role` 行 + 能力缓存双失效 + 受影响主体 `token_version+1`；审计
    `access_role_created/updated/deleted`
- 备注：**2026-11-04 裁定（该任务）**：新增内置角色 AGENT_DELEGATOR（V109，workspace 作用域，单原子 SPAWN_AGENT，给 agent 主体显式授予用）；SPAWN_AGENT 的 scopeClass 由 instance 改
  oth（原归 <!-- task-25 -->
    instance-only 属过度收紧，且 gentPrincipalForbiddenAtoms() 因此无条件拦掉 agent）；原子总数不变（18）。**2026-11-04 PLAN-0651 M1**：原子总数 18→19（D51-26），`RoleAtomView` 增 `displayName`
（D51-37）。**2026-11-05 PLAN-0673 M2/M3（V125）**：动作原子 27→28（`GRANT_ANY_ATOM`），ADMIN seed 增 `MANAGE_ROLES`（该裁定）； <!-- D-168 -->
`RoleAdminApiIntegrationTest#theGateIsTheManageRolesAtomWhichAdminNowHoldsBoundedByTheSubset`。**2026-11-20 该任务（DSD-1485）**：`POST/PATCH /api/v1/presets` 的 `atoms` 兼容对象形态 <!-- task-81 -->
    `{actionClass|name, resource}`，用于把 workspace 域原子收窄到路径前缀 `fs:<workspaceId>[/<rel>]`（写面校验：非法/能力或实例域原子被收窄 400 `INVALID_GRANT_RESOURCE`、fs: 根工作区不存在 404
    `WORKSPACE_NOT_FOUND`、调用者对该工作区无绑定管理权 403；存库值与请求侧声明键同一归一形态）；裸字符串形态（`atoms:["read"]`）行为逐字不变，缺省仍写 canonical `*`。

- `GET/PUT /api/v1/bindings?scope=instance|workspace&scopeId=…`
  - 来源：角色绑定（**new**, PLAN-0610 W3-2a）
  - 说明：（**PUT = 全量替换**，同 body 重发为真 no-op：无 bump/无审计/无重物化）
- 权限：MANAGE_ROLES（**该裁定起 ADMIN 也持有**）；工作区作用域**额外**要求该工作区 `MANAGE_WORKSPACE_AGENTS`（403 `FORBIDDEN`） <!-- D-168 -->
  - 调用方：作用域校验 400 `INVALID_SCOPE`、未知/已删工作区 404 `WORKSPACE_NOT_FOUND`；主体 404 `USER_NOT_FOUND`/软删 409 `USER_DELETED`；角色 404 `ROLE_NOT_FOUND`；作用域不兼容 400
    `ROLE_SCOPE_MISMATCH`；提权 403 `PRIVILEGE_ESCALATION`（**按新增对**校验，重述既有绑定不算授予；PLAN-0673 M1 起按**目标 scope** 判：instance 持有覆盖所有 workspace，workspace 持有不覆盖 instance；
    `GRANT_ANY_ATOM` 旁路且审计含 skipped 清单；**不是** cap 的 409）；移除最后一个可用 `SUPER_ADMIN` 实例绑定 409 `LAST_SUPER_ADMIN`（整体回滚）；移除工作区最后一枚可用 `WS_OWNER` 409 `LAST_OWNER`
    （W3-3，整体回滚）；工作区作用域变更只失效能力缓存、不动 `token_version`（令牌不承载工作区角色，W3-3）；并发死锁/序列化失败 409 `CONCURRENT_MODIFICATION`（可重试）；锁序 `instance_owner → users`；
    审计 `role_bindings_replaced`（scope/added/removed/subjects）
  - 备注：**PLAN-0651 M5（2026-11-05）**：UI 入口 —— `RoleBindingsPanel.vue` 增主体类型切换，agent 主体的绑定/解绑在独立子组件 `AgentRoleBindingsSection.vue`（≤300 行）内；V17 真栈已验证 201 落库 /
    204 解绑 / 超 cap 409 且 DB 零写入。

### Chat

| Source route | Target route | Auth | Caller/consumer | 备注 |
| --- | --- | --- | --- | --- |
| — | `GET /api/v1/workspaces/{workspaceId}/agents/{principalId}/spawn-sessions?depth=all\|direct&includeArchived=false&limit=100` | user Bearer + Workspace… | UI 成员页「智能… | 文案口… |
| — | `POST /api/v1/sessions`, `POST /api/v1/workspaces/{workspaceId}/sessions`, `POST /api/v1/chat` | user Bearer（`SecurityConfig.java:100`… | UI chat/session 入口… | — |
| Workspace-addressed session creation | `POST /api/v1/workspaces/{workspaceId}/sessions`, `POST /api/v1/sessions` | user Bearer + workspace… | UI session creation… | — |
| `/sessions`, `/sessions/{sessionId}` | `POST /api/v1/sessions` | user Bearer + current workspace… | UI Agent selector / fork source management | — |
| — | `GET /api/v1/sessions` | user Bearer + current workspace | UI session sidebar (tree indent + badge + budget… | — |
| — | `POST /api/v1/conversation-threads`, `GET /api/v1/conversation-threads/{threadId}`, `POST /api/v1/conversation-threads/{threadId}/sessions` | user Bearer；读… | — | MVP 只解析… |
| `/sessions/{sessionId}/bind-defaults` | `POST /api/v1/sessions/{sessionId}/bind-defaults` | user Bearer + Session owner/current… | 老会话重绑（UI 提示后续接入）；新… | — |
| `/sessions/{sessionId}/fork` | `POST /api/v1/sessions/{sessionId}/fork` | user Bearer + source Session… | UI fork action; PLAN-0409 owns… | — |
| `/sessions/{sessionId}/branches` | — | user Bearer + Session owner/current… | UI branch tree and branch-from-message action | — |
| `/sessions/{sessionId}/follow-ups`, `/sessions/{sessionId}/follow-ups/{itemId}`, `/sessions/{sessionId}/follow-ups/continue` | — | user Bearer + Session… | UI Follow-up… | — |
| `/sessions/{sessionId}/team-tasks`, `/sessions/{sessionId}/team-tasks/{taskId}` | — | user Bearer + root-session owner | UI TeamBoardPanel 读口（ui-1 api.ts… | — |
| `/sessions/{childSessionId}/steers` | `POST /api/v1/sessions/{childSessionId}/steers` | user Bearer + 树根会话 owner | UI ChatPanel composer 插话入口（ui-1 api.ts… | — |
| `/sessions/{sessionId}/derived-state` | `GET /api/v1/sessions/{sessionId}/derived-state` | user Bearer + current workspace… | UI derived-state panel; SSE… | — |
| `/sessions/{sessionId}/compact` | `POST /api/v1/sessions/{sessionId}/compact` | user Bearer + Session owner/current… | No production UI compact caller found… | — |
| `POST /api/v1/chat` | — | user Bearer + current workspace | UI — selected-branch Chat enqueues async Agent… | — |
| `POST /api/v1/chat/runs/{sourceRunId}/continue` | — | user Bearer + current workspace | UI/consumer can follow the child through existing… | — |
| `/chat/runs/{runId}/guidance` | — | user Bearer + Session owner/current… | UI Guidance action/status list (PLAN-0530); Agent… | — |
| `GET /api/v1/chat/sessions/{sessionId}/runs` | — | user Bearer + current workspace… | UI ChatPanel refresh-recovery builds waiting… | — |
| `GET /api/v1/chat/sessions/{sessionId}/dispatch-queue` | — | user Bearer + current workspace… | UI ChatPanel 显示「排队中，前面还有 N 个」并按… | — |
| `GET /api/v1/chat/sessions/{sessionId}/monitor` | — | user Bearer + current workspace… | UI Monitor panel (right auxiliary panel… | — |
| `GET /api/v1/chat/runs/{runId}` | `/api/v1/chat/runs/{runId}` | user Bearer + current workspace/run… | UI — reconnect/reload recovery; returns origin… | — |
| `GET /api/v1/chat/runs/{runId}/context-fingerprint` | — | user Bearer + current workspace + Run… | Read-only observability API; UI panel… | — |
| `GET /api/v1/chat/runs/{runId}/attempts` | — | user Bearer + current workspace + Run… | UI Monitor transport diagnostics (PLAN-0508 T4.1) | — |
| `GET /api/v1/chat/runs/{runId}/trace` | — | user Bearer + current workspace + Run… | — | — |
| `POST /api/v1/chat/runs/{runId}/cancel` | — | user Bearer + 当前 workspace… | UI Run 取消按钮；CLI `xihe chat cancel <runId>`… | — |
| `POST /api/v1/chat/approvals/{requestId}/decision` | `/api/v1/chat/approvals/{requestId}/decision` | user Bearer + authoritative… | UI approval modal — CP… | — |
| `GET /api/v1/approvals/pending` | `/api/v1/approvals/pending` | user Bearer + current workspace/user | UI cross-session indicator for live actionable… | — |
| `GET /api/v1/policy/mode?sessionId=` | `/api/v1/policy/mode?sessionId=` | user Bearer + current workspace/user… | UI session approval control — reads the explicit `manual`/`auto` override only | — |
| `POST /api/v1/policy/mode` | `/api/v1/policy/mode` | user Bearer + current workspace/user + session owner | UI session approval control — writes the explicit `manual`/`auto` override only | — |
| — | `GET/POST /api/v1/sessions/{sessionId}/temporary-grants` | 写：会话创建者（`sessions.user_id`）∧… | UI：暂无消费者（该任务只落 CP 面 + 契约），审… | DSD-1500 R4… <!-- task-124 --> |
| `GET /api/v1/policy/tool-faces?scope=instance\|workspace` | `/api/v1/policy/tool-faces` | user/admin Bearer + server-side… | UI tool registry — returns… | — |
| `POST /api/v1/policy/tool-faces` | `/api/v1/policy/tool-faces` | user/admin Bearer + server-side… | UI tool classification — accepts only… | — |
| `GET /api/v1/policy/domains` | `/api/v1/policy/domains` | user/admin Bearer + current… | domain dictionary — per-`actionClass` effective… | — |
| `POST /api/v1/authorization/explain` | `/api/v1/authorization/explain` | user Bearer + 已解析 workspace 成员（面… | 回答「为什么这次被拒」：与真实放行… | — |
| `GET /api/v1/events?sessionId=` | `GET /api/v1/events?sessionId=[&asParticipantId=]` | user Bearer + current workspace | UI treats it only as a refresh hint and… | — |
| `GET /api/v1/user-events` | `GET /api/v1/user-questions` | user Bearer（无工作区上下文） | UI 徽标/未读投递面；durable 事实源仍是… | — |
| Workspace event stream | `GET /api/v1/workspaces/{workspaceId}/events` | user Bearer + Workspace membership | UI — works without Session; compact… | — |
| `POST /api/v1/logs` | `/api/v1/logs` | user Bearer (`/api/v1/**` role gate) | UI log sink (`LogController`; distinct from the… | — |
| `POST /api/v1/telemetry/logs` | `POST /api/v1/telemetry/logs` | user/admin Bearer (`@PreAuthorize`) | UI telemetry batch → local… | — |
| `GET /api/v1/sessions/{sessionId}/commands` | `/compact`, `POST /sessions/{id}/compact` | user Bearer + current workspace… | UI 命令菜单（本地 `/clear`… | — |
| `GET /api/v1/sessions/{sessionId}/export?branchId=` | `/export` | user Bearer + Session owner/current… | UI `/export` 命令（下载 .md） | — |
| `/api/v1/sessions/{sessionId}/messages[/{messageId}]` | `GET /messages?branchId=`, `DELETE /messages/{messageId}` | user Bearer + Session… | UI branch/path and… | — |
| `GET /api/v1/audit/entries` | — | user Bearer | UI audit view（0466 起唯一读面） | — |
| `GET /api/v1/audit/entries/{type}/{id}` | — | user Bearer | UI audit 详情 + PLAN-0453 历史读取候选输入 | — |
| `GET /api/v1/audit/instance` | — | `cap:instance:admin` | 实例操作审计；仅 `scope=instance` | task-2248 |
| Session automation read face（会话面） | `GET /api/v1/sessions/{sessionId}/scheduled-tasks`, `GET /api/v1/sessions/{sessionId}/team-tasks` | user Bearer… | UI 会话详情… | — |
| `/api/v1/sessions/{sessionId}/attachments[/{fileId}]` | `/api/v1/...` | user Bearer | UI | — |
| `/context/{sessionId}/sources` | `GET /api/v1/context/{sessionId}/sources` | user Bearer | UI `ContextSourcesU1` U1 元信息（无正文… | — |

#### Chat 路由详细说明

- `GET /api/v1/workspaces/{workspaceId}/agents/{principalId}/spawn-sessions?depth=all|direct&includeArchived=false&limit=100`
- 来源：Workspace Agent 委派子会话（**new**, 该任务） <!-- task-134 D-1785 -->
  - 说明：按 **workspace 维度**（不走调用者可见集）枚举该 principal 名下的 SPAWN 子会话，返回冻结信封 `{workspaceId,principalId,depth,includeArchived,counts:{all,direct},sessions:[…],truncated,limit}`
    ；行 = `{id,parentSessionId,depth,direct,readable,title,archived,runStatus,active,spawnedAt}`。归属 = 子会话 default TO 集合的首个 enabled AGENT principal
    （`SpawnChildSessionFactory` 复用校验）；孙辈同落同一 principal ⇒ 默认 `depth=all` 是**整棵后代锥拍平**，
    `depth=1` 才是直接子会话，`counts` 恒带两者且**永不按分页截断**（同一 cohort、同一次遍历，见
    `DelegateSpawnSessionsResponse.counts`）。archived 默认不计（`includeArchived=true` 才含，行带 `archived`）。**两条独立不变量**：计数面不看可读性（否则多成员工作区静默偏低）；内容面 `title` 仅在调
    用者可读该会话时返回（PLAN-0668 D1b：manager 无内容读），不可读行 `title:null, readable:false` 但仍计数。`runStatus/active` = 该子会话最新非终态 Run（服务端按
    `ChatRunRepository.NON_TERMINAL_STATUSES` 计算）。门 = members 列表同门：**(OWNER ∨ EDITOR) 或实例 `MANAGE_WORKSPACE_MEMBERS`**，VIEWER/非成员 403 `WORKSPACE_FORBIDDEN`；未知/未绑定 principal ⇒
    **200 空 cohorts + 0 计数**（不是存在性预言机，也不把「这个主体从没委派过」变成 UI 错误）。只读面：无 durable 写、无 SSE、无 Flyway
  - 权限：user Bearer + Workspace 角色（OWNER/EDITOR）
  - 调用方：UI 成员页「智能体」tab → 主体卡片第四小节（`WorkspaceAgentsPanel`）；`readable:false` 行显示「N 个委派的子会话（无权查看）」占位，403 显式「无权查看」、**绝不渲染成 0**
- 备注：文案口径「委派的子会话」，禁写「分身/实例」（该裁定） <!-- D-1780 -->

- `POST /api/v1/sessions`, `POST /api/v1/workspaces/{workspaceId}/sessions`, `POST /api/v1/chat`
- 来源：chat/session 后端冻结门（**new**, PLAN-0618 M1 / 该缺陷） <!-- BL-178 -->
  - 说明：目标工作区跑在已冻结的 docker 后端（`execution_mode=docker`/`storage_mode=managed_import`）时在写行/转发前返回 `503 BACKEND_DISABLED`（复用既有码，detail 指向 `direct_attach`）；
    `direct_attach` 工作区不受影响。实现：`SessionService.requireBackendUsableWorkspace`（`SessionCreationService.create` + `ChatController.chat` 各调一处）。
  - 权限：user Bearer（`SecurityConfig.java:100` `.anyRequest().authenticated()`；`SessionController.java:192-193` `@PostMapping` + `@PreAuthorize("isAuthenticated()")`；`ChatController.java:451-452`
    ；`WorkspaceSessionController.java:36-37`）
  - 调用方：UI chat/session 入口（`packages/ui/src/composables/api.ts:2840` `createSession`；`packages/ui/src/features/workspace/chat/composables/useSSE.ts:899` `apiRaw("/chat")`）；agent 侧不直连（走
    `/internal/v1/agent/chat`，`CpApplication.java:40`）

- `POST /api/v1/workspaces/{workspaceId}/sessions`, `POST /api/v1/sessions`
  - 来源：Workspace-addressed session creation
  - 说明：ownership from the path (PLAN-0608 C′). `X-Workspace-Id` equal to the path is accepted, a different one is `400 WORKSPACE_CONTEXT_CONFLICT`; the legacy keeps the fallback but returns
    `409 WORKSPACE_CONTEXT_REQUIRED` when the caller belongs to more than one workspace and gives no explicit workspace
  - 权限：user Bearer + workspace membership (`requireContextWorkspace`)
  - 调用方：UI session creation (`api.createSession` now uses the path form when a tab workspace is selected); PLAN-0608 owns UI picker
- 备注：**该缺陷**：缺工作区上下文在**所有** workspace 作用域端点统一为 `409 WORKSPACE_CONTEXT_REQUIRED`（含 `GET /api/v1/sessions`、`POST /api/v1/chat` <!-- BL-181 -->
    、messages/approvals/policy/config/files/context 等，共 35 处原 `401 AUTHORIZATION_REQUIRED` 已收敛）；`401` 只留给凭据缺失/失效。UI 侧 409 不登出、不清 token，回到 `/workspace` 选择面
**该缺陷**：主体缺失守卫（`)ConfigController`×5 / `PolicyRuleService`、`WorkspaceJobController`×4 / `ScheduledTaskController`×7 / `McpSessionStatusController` 共 12 处，`@PreAuthorize`
    之后正常 <!-- BL-182 -->
    不可达）统一为 `403 FORBIDDEN` + `event=context_guard_without_principal` warn（含 detail/path/requestId），detail 文案保留；401 只留给凭据缺失/失效。

- `POST /api/v1/sessions`
- 说明：**PLAN-0647 该裁定**: body gains optional `workspaceId` — omitted/null with no `X-Workspace-Id` creates a **workspace-less** (pure-chat) session; explicit UUID is an explicit
  workspace <!-- D-678 -->
    surface (membership + write-role gate)，无「首个活跃工作区」fallback。 now requires explicit `agentPrincipalId`, validates active Workspace binding and snapshots principal-grants ∩ Workspace cap;
    **2026-12-09 WUI-037**：缺绑定三件套时仍尝试默认绑定
    （agent 主体 `defaultModel*` → 生效 `llm-provider` profile）。
    补不到时创建仍成功并保持未绑定态。
    连接解析与 `PROVIDER_REQUIRED` 延迟到目标 Agent 的发送/运行 admission。
    显式传入的连接仍先校验。
    Session/list/detail views return `agentPrincipalId`;
    principal-null attachment/import/MCP placeholder Sessions remain possible only through
    their existing producer paths;
    `DELETE` returns `409 FORK_REQUEST_IN_PROGRESS` while source snapshot copy is active;
    `DELETE` records a durable delete intent (V47 `sessions.delete_requested_at`)
    inside its short
    precheck lock, after which fork claims and mutation guards return `409 SESSION_DELETING` until the row is removed (re-entrant resume, no undo)
  - 权限：user Bearer + current workspace; Session create requires Workspace binding

- `GET /api/v1/sessions`
  - 来源：Session list delegation projection (**new**, PLAN-0655 T1.5)
  - 说明：summary adds `kind` (``SPAWN`` = delegated child), `spawnedFromSessionId`, `spawnedAt` — the detail view already carried them; the list now does too so the sidebar draws the delegation tree
    without N+1 GETs. Additive, nullable, `kind` stays `null` for ordinary sessions.
  - 调用方：UI session sidebar (tree indent + badge + budget chip)

- `POST /api/v1/conversation-threads`, `GET /api/v1/conversation-threads/{threadId}`, `POST /api/v1/conversation-threads/{threadId}/sessions`
- 来源：Conversation threads (MVP, PLAN-0646 / 该裁定) <!-- D-671 -->
  - 说明：（body `{scopeType, scopeId, title?}`；`scopeType ∈ user|agent|workspace`）→ `201`； → `200` + `sessions[]`； （body `{sessionId}`）→ `200` + `{attachedSessionId, changed}`
  - 权限：user Bearer；读 = user 档 creator / agent 档主体 owner；写 attach = session owner
  - 备注：MVP 只解析 user/agent 两档，workspace 档 `403 THREAD_SCOPE_UNRESOLVED`（V4 延后）；错误码：`400 THREAD_SCOPE_INVALID` / `403 THREAD_WRITE_FORBIDDEN` / `404 THREAD_NOT_FOUND`、
    `SESSION_NOT_FOUND`；attach 同线重复 = 200 幂等（`changed=false`），换线 = 覆盖不级联；不改 `SessionCreateRequest`/`POST /api/v1/sessions`；契约 `spec/session/conversation-thread.md`

- `POST /api/v1/sessions/{sessionId}/bind-defaults`
  - 说明：**new (2026-11-04 P0)**: 老数据补救—— 对**裸会话**按默认绑定重绑：agent 主体 `defaultModel*` 优先，否则生效 `llm-provider` profile；写 `providerConnectionId` + `connectionRevision` + model +
    `context_template_*` 快照；已完整绑定 ⇒ 原样返回（幂等）；解析不到 ⇒ `400 PROVIDER_REQUIRED`，profile 存在但无可用连接 ⇒ `409 LLM_PROFILE_CONFLICT`，多候选连接 ⇒
    `400 PROVIDER_CONNECTION_AMBIGUOUS`。**不放宽** Chat `admissionSnapshot` gate，也不改 `ChatSubmissionService` 用 Session 行覆盖 body 的语义
  - 权限：user Bearer + Session owner/current Workspace
  - 调用方：老会话重绑（UI 提示后续接入）；新建会话已由 CP 自动补齐，无需调用

- `POST /api/v1/sessions/{sessionId}/fork`
  - 说明：required `Idempotency-Key` + `{sourceBranchId,anchorMessageId}`; `201` new child / `200` same-key replay, both return required `Location` and child `kind`/`spawnedFromSessionId`/
    `spawnedFromRunId`/`spawnedAt`; same key/different hash `409 IDEMPOTENCY_KEY_CONFLICT`; same key while copying `409 IDEMPOTENCY_REQUEST_IN_PROGRESS`; source deletion while copying
    `409 FORK_REQUEST_IN_PROGRESS`; source delete intent recorded (V47) `409 SESSION_DELETING`; missing anchors `404 BRANCH_ANCHOR_NOT_FOUND`/`RUN_NOT_FOUND`; invalid, nonterminal or unsupported
    anchors `409 BRANCH_ANCHOR_INVALID`/`BRANCH_ANCHOR_UNAVAILABLE`/`BRANCH_ANCHOR_RUN_ACTIVE`/`BRANCH_ANCHOR_ROLE_UNSUPPORTED`; cleanup unavailable `503 FORK_CLEANUP_PENDING` without child ID;
    unexpected publication failure `500 INTERNAL_ERROR`
  - 权限：user Bearer + source Session owner/current Workspace
  - 调用方：UI fork action; PLAN-0409 owns producer/browser journey; PLAN-0410 owns child seed read-model consumer

- `/sessions/{sessionId}/branches`
  - 说明：`GET` returns Session branches; `POST` requires `Idempotency-Key` + `{sourceBranchId,anchorMessageId}` and returns `201` for create/replay; `409 IDEMPOTENCY_KEY_CONFLICT` for same
    key/different request and `409 BRANCH_LOCK` while a ChatRun is active; missing anchors return `404 BRANCH_ANCHOR_NOT_FOUND`/`RUN_NOT_FOUND`; invalid, nonterminal or unsupported anchors return
    `409 BRANCH_ANCHOR_INVALID`/`BRANCH_ANCHOR_UNAVAILABLE`/`BRANCH_ANCHOR_RUN_ACTIVE`/`BRANCH_ANCHOR_ROLE_UNSUPPORTED`; `parentBranchId` is the branch owning the anchor Message/Run per V43, which can
    be an ancestor of the requested visible path
  - 权限：user Bearer + Session owner/current Workspace

- `/sessions/{sessionId}/follow-ups`, `/sessions/{sessionId}/follow-ups/{itemId}`, `/sessions/{sessionId}/follow-ups/continue`
  - 说明：`POST` requires `Idempotency-Key` and Chat request fields; queue is CP-owned durable per-Session FIFO, max 5 outstanding; `202` enqueue, `200` same-key/hash replay,
    `409 IDEMPOTENCY_KEY_REUSED` for key/body mismatch, `FOLLOW_UP_QUEUE_FULL` at capacity, and `FOLLOW_UP_NOT_AVAILABLE` when no active Run/queue; `GET` returns ordered snapshot; `DELETE` withdraws
    queued/paused items only (`409 FOLLOW_UP_ALREADY_ADMITTED` after claim); `POST .../continue` resumes paused FIFO without replaying an admitted child; queue admission does not require browser SSE
  - 权限：user Bearer + Session owner/current Workspace
  - 调用方：UI Follow-up queue; PLAN-0442

- `/sessions/{sessionId}/team-tasks`, `/sessions/{sessionId}/team-tasks/{taskId}`
- 来源：（**new**, 该任务 MVP⑤ S2；面板只读） <!-- task-188 D-1821 -->
  - 说明：`GET` only — zero write routes. Board = the tree（key = root session，DelegationChainWalker 每次读都重解）; envelope {sessionId, teamRootSessionId, tasks[]}; row = 15-field ApiTeamTask 契约
    （taskId/teamRootSessionId/taskNo/revision/subject/description/status/ready/ownerSessionId/ownerName/blockedBy/writeScopeWarnings/createdBySessionId/createdAt/updatedAt —— ready 与
    writeScopeWarnings 服务端派生）, deleted 墓碑随行（UI 再挡一层，layer-filter 纪律）; 可读者 = root 会话的人类 owner（树成员是 agent principal，走工具面不走这张 HTTP 口）; TEAM_TASK_MANAGE 原子
    （V172）门四个 agent 工具面 team_task_create/list/get/update —— 八动作 advisory CAS（claim/complete/reopen/move/reassign/update_details + create/list/get），expectedRevision
    CAS、owner/creator-lineage 行本地规则、blockedBy 成环检查；码：403 TEAM_TASK_FORBIDDEN、404 TEAM_TASK_NOT_FOUND、409 TEAM_TASK_CONFLICT / TEAM_TASK_TREE_BROKEN / TEAM_TASK_CYCLE /
    TEAM_TASK_INVALID_TARGET。Promptless：投影不含 question/approval 正文（spec §5.2 不变）
  - 调用方：UI TeamBoardPanel 读口（ui-1 api.ts ApiTeamTask wire 为准）

- `POST /api/v1/sessions/{childSessionId}/steers`
- 来源：（**new**, 该任务 MVP⑤ S3；默认③） <!-- task-188 D-1821 -->
  - 说明：required `Idempotency-Key` (1..128) + `{text (1..8192), expectedRevision?}`; `202` enqueue / `200` same-key replay, both returning the EXISTING `FollowUpQueueSnapshot` (item view gains
    `sourceKind`/`fromSessionId` via V173). 语义：steer 复用 V49 durable FIFO 落在 **child 会话**队列，归因列 `source_kind='agent_steer'` + `from_session_id` = 树根会话；**非抢占**（在途 child run 让
队首 ineligible ⇒ 下一个 admission 边界送达，不是中断信号）。授权 = 关系判定（调用者须拥树根会话），非角色特判；不可达会话回 404（不做存在性探针）。`expectedRevision` =
    **advisory-only**（该裁定： <!-- D-1830 -->
    随 item 持久化并回显，不作闸门）。排队/容量/键冲突照既有码透传：409 `FOLLOW_UP_NOT_AVAILABLE` / `FOLLOW_UP_QUEUE_FULL` / `IDEMPOTENCY_KEY_REUSED` / `SESSION_DELETING`；403 `STEER_FORBIDDEN`；不新
    增 SSE（默认⑧）
  - 调用方：UI ChatPanel composer 插话入口（ui-1 api.ts steerSession）

- `GET /api/v1/sessions/{sessionId}/derived-state`
  - 说明：projects only `sessionId`, spawn `activeChildren[]` and `terminalNotices[]`; child name is null unless child Session user/workspace visibility matches the authorized parent; no Inbox
    internals, payload pointers, content, grant data or pagination
  - 权限：user Bearer + current workspace + parent Session ownership/visibility
  - 调用方：UI derived-state panel; SSE `derived_state_changed` is only a refresh hint

- `POST /api/v1/sessions/{sessionId}/compact`
  - 说明：requires `{branchId,upToSequence?}`; appends manual compaction on the selected branch with no ChatRun correlation; active run returns `409 BRANCH_LOCK`
  - 权限：user Bearer + Session owner/current Workspace
  - 调用方：No production UI compact caller found; direct real-E2E coverage is separate from UI branch actions

- `POST /api/v1/chat`
  - 说明：Requires `sessionId`, explicit `branchId`, and `content`; selected branch is part of the idempotency request hash and persists on the Run/user Message before enqueue; requires active SSE and
    run-level active Agent principal + Workspace binding, up to `maxConcurrentRunsPerSession` (default 2) concurrent runs per session (PLAN-0645 M0/M1; cap full ⇒ `409 CHAT_IN_PROGRESS`; rollback =
    set the key back to `1`, restoring frozen single-flight), `202` + `origin=user_submission` + `runId`; admission conflicts are owned by `chat_runs` unique indexes as `409 CHAT_IN_PROGRESS`/
`IDEMPOTENCY_KEY_CONFLICT`; Chat request no longer defines per-run `agentPrincipalId`（wire field removed；stray field 忽略）；回应者只从 `toParticipantIds` 或会话 default TO 集合解析，不按角色回落；
    session-not-found does not lazy-create a
    <!-- BL-444 -->
    Session. **PLAN-0630 M5b (D30-14)** accepts optional `cc: string[]` (participantId UUIDs) = 旁听名单: non-UUID entries → `400 INVALID_REQUEST`; non-participant/disabled ids ignored fail-closed;
    each resolved observer gets a `wake_dispatch` outcome=`notify` event on the same wake round (it is the only source of the derived `readCursor.mentionCount`; there is no `mention_count` column —
    V112 dropped it) but **no Run** (an agent observer still answers only when actually `@`-mentioned). cc is notify-only and not part of the idempotency request hash
  - 调用方：UI — selected-branch Chat enqueues async Agent relay by durable `runId`; streams `token` → `done` on persistent SSE; UI composer to/cc bars send `cc` (PLAN-0630 M5b)

- `POST /api/v1/chat/runs/{sourceRunId}/continue`
  - 说明：PLAN-0510: required `Idempotency-Key`; strict body is `{mode: resume_pending}` or `{mode: append_user_turn, message:{content}}`; only `ambiguous/CP_RESTARTED` source Runs are eligible. CP
    rechecks TenantContext, source/Session owner, exact checkpoint cursor = current visible branch head, V74 invocation ledger, and Runtime job state under the Session lock; same key/hash returns the
    same child, differing hash is `409 IDEMPOTENCY_KEY_REUSED`; creates a new `origin=user_submission` child with separate continuation provenance and leaves the source terminal. `202` response
    contains only `{runId,mode}`; no checkpoint IDs or completed tool-call IDs
  - 调用方：UI/consumer can follow the child through existing ChatRun status/SSE surfaces

- `/chat/runs/{runId}/guidance`
  - 说明：**new, PLAN-0528**: `POST` requires `Idempotency-Key` + `{content}` (≤8000 chars); Run-scoped in-run Steering, separate from Message/Follow-up/EventStore; author derived from TenantContext
    (body never carries `sourceKind`; server pins `user`, DB `CHECK source_kind='user'` fail-closed); only active Runs accept (`running|streaming|awaiting_approval` → `201`, else
    `409 GUIDANCE_RUN_NOT_ACTIVE`); same key replays `200` **owner-only** (non-owner `403` before any record field; replay returns the stored status `pending|consumed|terminal_expired`); `GET` returns
    `sequence`-ordered snapshot (items with `id,sequence,sourceKind,status pending|consumed|terminal_expired,createdAt,consumedAt,terminalExpiredAt,authorPrincipalId,content`). No Guidance SSE events
    by ruling: UI refetches after submit and on run terminal events
  - 权限：user Bearer + Session owner/current Workspace
  - 调用方：UI Guidance action/status list (PLAN-0530); Agent consumes via internal read/consume

- `GET /api/v1/chat/sessions/{sessionId}/runs`
  - 说明：**new, PLAN-0464 T2.1**; newest-first page (`page`/`size` ≤200) of Session ChatRun rows with `status`/`terminalOutcome`/`errorCode`/`createdAt`/`terminalAt` plus spawn waiting link
`waitingOnRunId`/`waitingToolCallId` on the child run; no historical Ledger backfill; **该缺陷（2026-11-05）读面放开到 Session owner 或 enabled invited HUMAN participant（manager 不含，其余
    <!-- BL-299 -->
    404）**，只读 run 元数据、与 `messages` 已暴露的 run 字段同域
  - 权限：user Bearer + current workspace + Session owner **或 invited HUMAN participant**
  - 调用方：UI ChatPanel refresh-recovery builds waiting projection from child ChatRun rows

- `GET /api/v1/chat/sessions/{sessionId}/dispatch-queue`
- 说明：**new, 该任务（面 B）**; 恢复投放队列的位置读面：FIFO 顺序的 `{runId, position}`（position 0 起 = 「前面还有 N 个」），空队列返回 200 + 空数组（调用方据此撤标记，不靠 404 <!--
  task-161 D-1786 D-1785 -->
    推断）；队列为 CP 实例内存态（无 durable 行、无 Flyway），单实例 dev 栈下即事实；只暴露排队事实，不含任何正文
  - 权限：user Bearer + current workspace + Session owner **或 invited HUMAN participant**（同 runs 读面）
- 调用方：UI ChatPanel 显示「排队中，前面还有 N 个」并按 runId 跳到对应等待卡（该裁定最低形态：事实标记 + 跳转，无实时推送） <!-- D-1785 -->

- `GET /api/v1/chat/sessions/{sessionId}/monitor`
  - 说明：**new, PLAN-0507**; read-only monitor aggregate: `session` (session view subset), `activity` (non-terminal runs with effective status incl. synthesized `awaiting_approval` and `leaseExpired`
    ), `history` (newest 20 terminal runs, `terminalAt` desc, outcome counts), `readiness` (explicit connection verify fact / agent-scoped readiness snapshot / last observed terminal run; `null` =
    unavailable), `transport` (**PLAN-0508**: attempt counts over all retained `chat_run_transport_attempts` rows incl. running; independent of the 20-run window); aggregate itself adds no durable
    state, no caching
  - 权限：user Bearer + current workspace + Session ownership
  - 调用方：UI Monitor panel (right auxiliary panel, PLAN-0507 P1 + PLAN-0508 T4.1)

- `/api/v1/chat/runs/{runId}`
  - 说明：unchanged under ; **PLAN-0628 M2a-③ (D28-42)** adds the replay-only `skillsSnapshot` — a typed projection of `chat_runs.skills_snapshot` (
    `version, status, source, capturedAt, snapshotSource, maxSkills, truncated, diagnostics, items[skillId, qualifiedName, name, description, version, contentHash, oversize, tier]`), never the skill
    body; **来源（skill-wiring 裁定 2026-11-04）**：`skill_bindings` 按会话主 agent principal 解析（含其 owner 的 USER 层），模板的 `skill_catalog` component 只提供
    `maxSkills/includeDescriptions/sort`，无 component 时用冻结默认值 —— 因此「模板无 component」是常态而非「无 listing」；`null` = 该 Run 未捕获（pre-M2a 行 / 无主体 / 主体在 admission 时无 live
binding，列保持 `{}`，不伪造 empty capture），其 listing 按 D28-40 实时解析且不回写；`status: empty` = 捕获到且为空；该值不参与任何决策（dispatch 从同一文档渲染，D28-39）；
    **该任务（该裁定①）预 <!-- task-105 D-1869 -->
    算可见**：同响应再带两个数 `tokenCount`（= `chat_runs.token_count`，provider 真实累计，语义不变）与 `budgetConsumed`（= `chat_runs.budget_consumed`，记账值；`null` = 未记录，绝不返回 0 —— 0 是「确
    实没消耗」），外加让「可调」成立的三项 `runMaxTokens` / `runMaxTokensCeiling` / `budgetAccounting`（按该 Run 的 `(workspace, user)` 作用域实时解析 `agent-runtime`；`chat_runs` 不存 per-run 配置快
    照 ⇒ 读时生效值，契约里已写明）
  - 权限：user Bearer + current workspace/run ownership
  - 调用方：UI — reconnect/reload recovery; returns origin, run status, lease expiry, and pending approvals; 预算卡（另卡）读 tokenCount/budgetConsumed 两个数

- `GET /api/v1/chat/runs/{runId}/context-fingerprint`
- 说明：**new, PLAN-0666 M1b (该缺陷)**; returns the per-run layered context fingerprint recorded at the **first dispatch** (`chat_runs.context_fingerprint`, V113), or, with `?against=`, the
  <!-- BL-269 -->
    per-layer diff between two runs of the same Session (`409 DIFF_SESSION_MISMATCH` otherwise). Layers: template/skills/history/memory/userInput/attachments/config/outbound; `tools` is
    `unavailable: agent_side` (v2: Agent-reported). Read-side envelope expresses absence explicitly (`available=false + reason ∈ {pre_plan, not_dispatched}`); stored document status is exactly
    `ok|disabled|error` (two-level model; absence never mapped to disabled/error). v1 records first dispatch only — an overflow re-dispatch does not overwrite (write-once SQL guard). No prompt/body
    content is returned: only sha256 hashes, counts and byte sizes
  - 权限：user Bearer + current workspace + Run ownership + current Session (same path as Run Trace: 401/403/404/409)
  - 调用方：Read-only observability API; UI panel intentionally out of scope for v1 (design D4)

- `GET /api/v1/chat/runs/{runId}/attempts`
  - 说明：**new, PLAN-0508**; per-Run durable provider HTTP transport attempts (`chat_run_transport_attempts`, V68) in `seq` order + same-count aggregate; terminal metrics from the Agent summary only
    (null when absent — never cross-process wall-clock math), bounded `lastProgressStage`/`lastProgressElapsedMs` static sample, `uploadBytes`/`downloadBytes` fixed null (v1 unknown), single
    `errorCode` slot = safe string code or provider HTTP status
  - 权限：user Bearer + current workspace + Run ownership（401/403/404 同 `GET /chat/runs/{id}`）

- `GET /api/v1/chat/runs/{runId}/trace`
  - 说明：**new, PLAN-0509**; bounded ascending cursor pages over existing ChatRun terminal, ContextEvent, provider-attempt, MCP-invocation and Runtime-job facts; fixed `asOf` in cursor; safe
    event/source fields only, including toolCallId/name/status/time/duration for custom Agent tools (MCP-correlated tool events are suppressed); `prompt.admitted` is an independent content-free
    `input.admitted` event; safe provenance is limited to provider connection/API type/context-template identity and revisions, read from direct columns plus allowlisted JSONB scalar paths (template
    body is never selected); same-Session unlinked Runtime-job candidates only mark `runtime_job` coverage and overall completeness `unknown`, never become Run events; no prompt/body, credential, raw
    ContextEvent payload, tool arguments/results, Provider wire body, or Runtime state
  - 权限：user Bearer + current workspace + Run owner and current Session check (401/403/404/503)
  - 调用方：`packages/ui/src/features/workspace/monitor/SessionMonitorPanel.vue` selects a Run from Monitor history and loads this independent cursor-paged Trace timeline; it does not reuse the
    Monitor session-summary aggregate (PLAN-0509 T3.1)

- `POST /api/v1/chat/runs/{runId}/cancel`
  - 说明：**契约补齐（PLAN-0643 T0.1，实现为既有 `ChatController.java:874`，此前未入 OpenAPI）**；条件更新认领取消（与 spawn 的 parent Run 行锁同一行）→ 收口根 Run → 沿 `kind=spawn` 停止传播（有界等待
    ）；body 可选 `{reason}`（缺省 `user_requested`）；已 `cancelling` 幂等返回 `{status: cancel_accepted}`，终态 Run → `409 RUN_NOT_CANCELLABLE`，无 workspace 上下文 →
    `409 WORKSPACE_CONTEXT_REQUIRED`，未知/非本人 Run → `404 RUN_NOT_FOUND`
  - 权限：user Bearer + 当前 workspace（`X-Workspace-Id` 或单一成员回退）+ Run 所有权
  - 调用方：UI Run 取消按钮；CLI `xihe chat cancel <runId>`（PLAN-0643 T3.2）

- `/api/v1/chat/approvals/{requestId}/decision`
  - 说明：仅接受结构化 `{decision}`；`approved` 布尔旧请求返回 `400 INVALID_REQUEST`
  - 权限：user Bearer + authoritative request/session/run/workspace ownership
  - 调用方：UI approval modal — CP persists/locks decision then forwards Agent service Bearer; same decision is idempotent

- `/api/v1/approvals/pending`
  - 说明：unchanged under
  - 调用方：UI cross-session indicator for live actionable approval/retry states (`pending` and `dispatch_unknown`) — counts and oldest timestamps only; no tool arguments, details or rule text

- `/api/v1/policy/mode?sessionId=`
- 说明：整会话 permission tier 已退役；本面只返回显式 `manual`/`auto` 审批覆盖与会话规则数（V221 删除旧档位列）。
  <!-- task-1697 -->
  - 权限：user Bearer + current workspace/user + Session owner 或 enabled invited HUMAN participant。
  - 调用方：UI 会话审批控制；只读 `sessions.approval_mode`，不从成员权限或旧档位推导。

- `/api/v1/policy/mode`
- 说明：写面保持 owner-only；只接受 `{sessionId, mode}`，旧 `tier` 字段为 400。
  - 权限：user Bearer + current workspace/user + workspace write role + session ownership。
  - 调用方：UI 会话审批控制；写 `sessions.approval_mode` 并返回 `scope: session`。

- `GET/PATCH /api/v1/sessions/{sessionId}/tier`
- 说明：**已退役**；不保留双活，调用应得到 404。整会话权限没有 UI/API 读面。

- `GET/PUT /api/v1/sessions/{sessionId}/grant` <!-- task-2207 -->
  - 说明：会话授予层（工具 / Skill / 凭据）的唯一读写面。
  - `GET` 返回生效值、`sources`（`session` / `workspace` / `binding` / `permission`）、`available`（工作区池与主体绑定池）、`fileRoot`、`toolMode`。
  - `fileRoot` 只回显 `sessions.working_root_id`；未设置时为 `workspace_default`。
  - `PUT` 是全量替换：`mcpServers` / `toolNames` / `skillIds` / `credentialIds` 四个键必须都出现。
  - 值语义：`null` = 继承上一层，`[]` = 显式不给，数组 = 具体选择。
  - 前置条件：`If-Match`（或 body `revision`）= 当前 revision；缺失 400，过期 409 `SESSION_GRANT_STALE`。
  - 边界：服务器必须属于工作区有效池（403 `TOOL_GRANT_OUT_OF_BOUNDS`）。
  - 边界：Skill 必须属于该主体的绑定集（403 `SKILL_GRANT_OUT_OF_BOUNDS`）。
  - 边界：凭据必须可用（403 `CREDENTIAL_GRANT_OUT_OF_BOUNDS`）。
  - 边界：Agent 模板 `allowedTools` / `allowedSkills` 是硬上限（403 `AGENT_TEMPLATE_*_BOUND_EXCEEDED`）。
  - 运行：admission 冻结到 `chat_run_grants`；`tools/list` / `tools/call` / `skill_read` / `acquire_credential` 只读冻结结果。
  - `toolMode` 由会话所在 workspace 推导（无 workspace ⇒ `none`；有 workspace 恒为
    `workspace`，外部授予可为空），不再采信请求体。
  - 权限：读 = 会话可读者；写 = `SessionConfigWriteGuard`（owner 或 `MANAGE_SESSION_CONFIG`）。
  - 文件根：MVP 只有一个 `workingRoot`（`sessions.working_root_id` 覆盖 → 工作区默认根），不提供 per-root 多选。

- `GET/POST /api/v1/sessions/{sessionId}/temporary-grants`
- 来源：会话级临时能力令牌（**new**, 该任务 / DSD-1509 ②） <!-- task-124 -->
  - 说明：`DELETE …/temporary-grants/{grantId}`。行 = `{id,sessionId,principalId,atoms, grantedBy,grantedAt,expiresAt,revokedAt}`（列表只回 live 行、最新在前）。POST body
    `{atoms:[{actionClass,resource?}], ttlSeconds?}`（atoms 1–20 且字段闭集，能力原子一律 400；ttl `[60,28800]` 默认 900，越界 400 不截断）⇒ 201。**语义 = 交集授权的唯一显式例外**：live 行里列出的
    `(actionClass,resource)` 在**该 leaf 会话内**替代「各级都要持有该原子」的判断；未列出的动作类仍逐级求交，资源前缀（含 `fs:` 声明键）照常匹配。live = `revoked_at IS NULL AND expires_at > now `（SQL
谓词，无定时任务、无缓存 ⇒ 撤销/过期下一次判定即生效）。read = owner 或 invited HUMAN participant（该缺陷口径，否则 404 `SESSION_NOT_FOUND`）；DELETE = 任一可读者，打 `revoked_at` 不删行，
    absent/ <!-- BL-299 -->
    已撤销/过期/他会话 id 全返 404 `TEMPORARY_GRANT_NOT_FOUND`（不做存在性预言）；409 `WORKSPACE_CONTEXT_REQUIRED`
  - 权限：写：会话创建者（`sessions.user_id`）∧ 工作区持有 `session:permission:configure` ∧ 子集门（`fs:` 按根内前缀、能力原子拒绝，越界 403 `PRIVILEGE_ESCALATION`）；
    主体恒为该会话 default TO 集合的首个 AGENT principal，跨会话不继承；随 `sessions` 级联清理
- 调用方：UI：暂无消费者（该任务只落 CP 面 + 契约），审计 `session.temporary_grant.granted|revoked` <!-- task-124 -->
  - 备注：DSD-1500 R4 / DSD-1509；DEV-037 §11

- `/api/v1/policy/tool-faces`
  - 说明：unchanged under
  - 权限：user/admin Bearer + server-side TenantContext scope
  - 调用方：UI tool registry — returns built-in (`id: null`, `scope: builtin`) and effective persisted faces; workspace rows override instance rows; unknown third-party tools are absent until first
    ask

- `/api/v1/policy/tool-faces`
  - 说明：unchanged under
  - 权限：user/admin Bearer + server-side instance ADMIN or workspace OWNER/ADMIN guard
  - 调用方：UI tool classification — accepts only `scope: instance|workspace`; explicit classification unlocks normal policy resolution, while unclassified tools remain `ask` + `opaque`

- `/api/v1/policy/domains`
  - 说明：unchanged under
  - 权限：user/admin Bearer + current workspace/user
  - 调用方：domain dictionary — per-`actionClass` effective layer (`builtin` when unconfigured) and per-layer rule counts (PLAN-0407 T2.8: the permission-rules page consumer retires with PLAN-0374
    T3.4)

- `/api/v1/authorization/explain`
- 来源：（**new**, 该任务 / DSD-1497 机制①） <!-- task-125 -->
  - 说明：unchanged under ；body `{actionClass, resource?, sessionId?}`
  - 权限：user Bearer + 已解析 workspace 成员（面是非 GET 但写门分类器不把该前缀当工作区写面 ⇒ 任何角色可过；无 workspace 上下文 403 `WORKSPACE_FORBIDDEN`）
  - 调用方：回答「为什么这次被拒」：与真实放行**共用同一内核**（`allows` ≡ `decide(record=false).allowed()`，`explain` ≡ `decide(record=true)`），返回 `allowed` / `deepestMissingLevel`（-1 = 放行或求
    值前被拒）/ `missingAtom`（带 reason：`level-without-grants` vs `no-matching-atom`）/ `missingLevels[]` / `matchedGrantRefs[]`（grantId + source）/ `evaluatedLevels[]`（含 atomCount）；主体固定为
    当前用户、不是请求字段 ⇒ 结构上无法解释他人；能力原子（如 `instance:admin`）在任何级之前以 `unknown-action-class` 被拒；不落行、不缓存、响应体不进审计；被拒也是 HTTP 200；判据见 DEV-037 §10

- `GET /api/v1/events?sessionId=[&asParticipantId=]`
  - 说明：**session-scoped persistent SSE**; PLAN-0623 M1b-3: every event payload carries `participantId` (producer row, `null` = producer-less system event); optional `asParticipantId` declares a
    participant view (producer filter + system events, D23-08 gate), undeclared = observer full stream; **PLAN-0645 M2 T0.2**: every **run 级** event（`token`/`status`/`tool_call`/`tool_result`/
    `usage`/`done`/`error`/`approval_request`/`run_checkpoint`/`transport_*`/`context_overflow_retry`/`derived_state_changed`）**必带 `runId`**（CP 在 `dispatchRelayedEvent` 出口对缺失值补戳，producer
    显式值优先）；同一连接可承载 `maxConcurrentRunsPerSession`（默认 2）条 run，客户端必须按 `runId` 分流实时气泡，会话级事件（`heartbeat`/`context_sources_changed`/`context_compaction_circuit`）不带
    run 语义；child terminal sends best-effort `derived_state_changed` on the parent Session channel with exact `{sessionId,runId,state,at}` (IDs/state identify the child, `at=terminal_at`
)；**PLAN-0676 T3 (该缺陷)：审批决定成功后在同一会话频道再发一条 `approval_decided {approvalId,approved,decision,decidedBy,decidedAt}`（不带工具参数与反馈正文）——
    多标签页/多浏览器据此撤掉待办卡（ <!-- BL-333 -->
有草稿时保留卡片并禁用提交），避免二次作答拿到幂等 200 或 409 冲突**；**该缺陷（A′）：会话多连接**——注册表键 `(sessionId, viewerKey, connectionInstance)`，可选请求头 `X-XH-SSE-Connection-Id`
    <!-- BL-306 -->
    （per-tab 实例；缺失/非法 ⇒ server 生成 UUID，旧客户端仍兼容）；事件 fan-out 到全部存活连接，坏连接只移除自己、不中断广播；同 id 重连只替换该 entry；每 session 存活上限默认 8（
    `sse.multiConnection.maxPerSession`），超限的**新**连接 `409 SSE_CONNECTION_LIMIT`（不踢已有连接，同键替换豁免）；服务端回退开关 `sse.multiConnection.enabled=false` 恢复单 entry（仅客户端停发
    header 不构成回退）
  - 调用方：UI treats it only as a refresh hint and refetches the parent derived-state API; `done` ends run, not SSE; `heartbeat` (15s) is transport-only

- `GET /api/v1/user-questions`
- 说明：**该缺陷第 1 批（补录，PLAN-0660 T5.4）** — **user-level persistent SSE**（`text/event-stream`）；只认 user Bearer，**不需要 `X-Workspace-Id`**（通道按用户、跨工作区切换保持）；
  首帧恒为 <!-- BL-320 -->
    `connected` `{serverTime}`，**无 replay**；事件名是**封闭公开集** `connected` / `participant_notified`（`{sessionId,participantId}`，纯通知、不起 Run）/ `user_question`（
    `{questionId,sessionId,state}`，与 同 addressee-only 过滤）；内部 `wake_*` 名永不过此通道；`user_question` **只在提问落库后推一次**（`state=pending`），`answered`/`expired`/`cancelled` **不重推**
    （T5.25 对账：结算靠作答响应与读面收敛，见 `spec/protocol/event-stream.md` §4）。缺失/失效凭据 → `401 AUTHORIZATION_REQUIRED`（开流之前）
  - 调用方：UI 徽标/未读投递面；durable 事实源仍是 user-questions 列表与派生未读

- `GET /api/v1/workspaces/{workspaceId}/events`
  - 来源：Workspace event stream
  - 说明：**Workspace-scoped SSE**; PLAN-0489 T1.5 adds coarse `kind: scheduled_tasks_changed` (no per-row payload; UI refetches the scheduled-tasks list)
  - 调用方：UI — works without Session; compact `file_changed`/refresh hints, Workspace-local sequence, reconnect/gap uses existing HTTP/MCP refresh, no replay log

- `/api/v1/logs`
  - 说明：unchanged
  - 调用方：UI log sink (`LogController`; distinct from the telemetry route)

- `POST /api/v1/telemetry/logs`
  - 说明：unchanged ; PLAN-0522 adds camelCase `batchId`/`deviceId`, structured entry fields (`eventId`/`eventType`/`errorCode`/`appVersion`), server-side caps, and an instance-gated best-effort TLM
    relay (`logging.centralTelemetryEnabled` + `XIHE_TLM_URL`/`XIHE_TLM_INGEST_TOKEN`); **PLAN-0527** replaces `appVersion` with dimensions `serviceVersion`/`releaseChannel`/`osFamily`/`browserFamily`
    /`lang`/`screenBucket`/`anonSessionId` (plus instance-owned `deploymentId` added server-side on relay)
  - 调用方：UI telemetry batch → local `{XIHE_LOG_DIR}/telemetry.log`; `200 {status:ok}` acknowledges the local sink only

- `/compact`, `POST /sessions/{id}/compact`
  - 说明：**new (PLAN-0635 M3, D35-02 裁定 A)**: 会话命令注册表，服务端判可用性（**UI 不得自行过滤**）。响应纯标量 `{commands:[{name,source,available,reason}]}`，`source` 目前仅 `builtin`，
    `reason ∈ {approval_required, denied, policy_unavailable, branch_locked}`（可用时为 null）；判定复用既有 policy（以既有工具面名作**载具**，`ToolFaceRegistry.builtinActionClasses ` 仍是唯一词表），
    载具名**不出现在响应**，仅落 `event=command_availability sessionId/command/policyTool/verdict` 结构化日志； 的可用性镜像 的前置条件（活动 run ⇒ `branch_locked`，避免 UI 提供必然 409 的命令）；
`sessionId` 非 UUID → 400，非当前会话 → 404；**该缺陷（2026-11-05）读面放开到 Session owner 或 enabled invited HUMAN participant（manager 不含，其余 404）** <!-- BL-299 -->
  - 权限：user Bearer + current workspace + Session owner **或 invited HUMAN participant**
  - 调用方：UI 命令菜单（本地 `/clear`、`/help` 与注册表合并渲染）

- `/export`
  - 说明：**new (PLAN-0635 M3)**: 真实现——CP 侧由既有消息读面（`MessageReadService.streamSessionMessages` → `SessionExportStreamRenderer`）游标流式生成 Markdown（**不经 Agent / 不调模型 / 不产生
    run**），`text/markdown` + `Content-Disposition: attachment`；有界导出：≤2000 条可见消息、单条 ≤20000 字符、整篇 ≤2000000 字符，截断在文档头以 `messagesTruncated`/`contentTruncated` 披露
；**该缺陷（2026-11-05）**：413 `EXPORT_TOO_LARGE` 预检已移除（它按 **session 全量行数**判断、不分 branch/可见性，会误挡"20k 会话里只有 50 条可见"的合法导出）；导出对已授权 session/branch
    **恒 <!-- BL-295 -->
    200**，唯一上限表达是 renderer 的 2000 条 + 文档头披露；流式读取使内存与会话总条数解耦；`branchId` 必填且为 UUID（缺/非法 → 400），可见性走既有 branch 解析
  - 权限：user Bearer + Session owner/current Workspace

- `GET /messages?branchId=`, `DELETE /messages/{messageId}`
  - 说明：is required and returns only messages visible on the server-resolved path; **new (PLAN-0670 M2)**: `?limit=&before=` cursor pagination — no params keeps the legacy full ascending array; with
    either param the response is `{messages, limit, truncated, nextCursor}` (limit default 50 when only `before` is given, >200 truncated to 200 and echoed; `before` is an opaque `(createdAt,id)`
    cursor, invalid ⇒ 400 `INVALID_CURSOR`; `nextCursor` omitted on the last page); remains Session-scoped and returns `409 FORK_REQUEST_IN_PROGRESS` while a fork snapshot is copying or
    `409 SESSION_DELETING` while a delete intent (V47) is recorded; assistant Messages may carry `toolCalls` (PLAN-0572 V83 bounded snapshot; result bodies stay the CP-sanitized placeholder;
    **PLAN-0649 M2** adds optional `toolCalls[].refusalCode` — the CP-decided refusal code, shape-checked `^[A-Z][A-Z0-9_]{0,63}$`, absent when the call was not refused; the vocabulary is an **open
    set of known codes** (not a whitelist — unknown codes are rendered verbatim, never dropped) owned by `cp/chat/ToolRefusalCodes.java` = `DELEGATION_LIMIT_EXCEEDED` / `DELEGATION_POLICY_INVALID` /
    `SPAWN_ARGUMENTS_INVALID` / `SPAWN_EXECUTION_FAILED` / `ACQUIRE_EXECUTION_FAILED` / `TOOL_GRANT_DENIED` / `TOOL_CONTEXT_MISMATCH`（pre-dispatch 的三类拒绝——上下文不匹配 / 无授权 / 策略
    DENY——2026-11-04 起都改回工具结果信封而不再裸 403；前两者码不同：`TOOL_CONTEXT_MISMATCH` = 重试无用需先修上下文，`TOOL_GRANT_DENIED` = 找管理员要授权）)
  - 权限：user Bearer + Session owner/current Workspace
  - 调用方：UI branch/path and fork flow

- `GET /api/v1/audit/entries`
  - 说明：**new (PLAN-0466 T1.2)**: `?sessionId&workspaceId&type&status&page&size` 分页读 `v_audit_entries`（chat_run / workspace_job / mcp_invocation / approval 四域 UNION + type tag）；单一 SQL 分页
    （`created_at DESC, entry_id DESC`），owner 由 TenantContext 强制；`workspaceId` 须可访问否则 404 `WORKSPACE_NOT_FOUND`；未知 `status` → 空集，未知 `type` → 400 `INVALID_REQUEST`；user 列集（无
    userId/idempotencyKey/requestId/runtimeJobId、无 prompt/原始 arguments）

- `GET /api/v1/audit/entries/{type}/{id}`
  - 说明：**new (PLAN-0466 T1.2)**: type 下钻（chat_run | workspace_job | mcp_invocation | approval）→ `v_audit_entries` 行 + 该域 append-only history 时间线（`chat_run_history` /
    `workspace_job_history` / `mcp_dispatch_history` / `approval_history`），mcp_invocation 另带 attempts；无 history 的行时间线为空并展示当前状态 + 终态；归属不符与不存在同为 404
    `AUDIT_ENTRY_NOT_FOUND`（不泄露存在性）；`policy` 只给解析后的安全摘要（读不出即省略，不猜）

- `GET /api/v1/sessions/{sessionId}/scheduled-tasks`, `GET /api/v1/sessions/{sessionId}/team-tasks`
  - 来源：Session automation read face（会话面）
- 说明：**new (该任务)**：谓词 `target_session_id = 该会话`，**两个 origin 都列**（用户手建 `session_wakeup` 行 + 系统 participant-wake 投影行都是该会话的自动化）； <!-- task-163 -->
    镜像 的形态但**带 principal 判空**
    （`403 FORBIDDEN` + `Authentication context is required`）。读门 = `SessionReadAccess.requireReadable`（owner 或受邀 enabled 人类参与者），非读者与不存在/已归档归并 `404 SESSION_NOT_FOUND`（不做
    存在性预言机）；`sessionId` 非 UUID 先于可见性判 `400 INVALID_REQUEST`。`prompt` 摘要 80；`size`≤200 + 会话面作用域 `cursor`，聚合面游标喂进来 `400 INVALID_CURSOR`
  - 权限：user Bearer + Session 读权
  - 调用方：UI 会话详情 automation 标签

- `/api/v1/...`
  - 说明：unchanged

- `GET /api/v1/context/{sessionId}/sources`
  - 调用方：UI `ContextSourcesU1` U1 元信息（无正文，PLAN-0340）

### Provider

| Source route | Target route | Auth | Caller/consumer | 备注 |
| --- | --- | --- | --- | --- |
| `/config/**` | `/api/v1/config/**`, `/api/v1/providers`, `PUT /api/v1/workspaces/{workspaceId}/config/{domain}`, `PUT /api/v1/config/workspace-default/{domain}` | user/admin… | UI | — |
| Config bundle（zip 导入导出） | `GET /api/v1/config/bundle/export`, `POST /api/v1/config/bundle/import` | user Bearer（导出… | DSD-1480 / 该任务最小竖… | — <!-- task-84 --> |
| Provider catalog | `GET /api/v1/provider-catalog` | user/admin Bearer | PLAN-0591：`catalogRevision` bump `v2`… | — |
| API Type registry/validator | `GET /api/v1/api-input-types`, `POST /api/v1/api-input-types/{apiTypeId}/versions/{version}/validate` | user/admin Bearer | Immutable Type… | — |
| API request templates | `GET /api/v1/config/api-request-templates`, `PUT /api/v1/config/{layer}/api-request-templates`, `GET /api/v1/config/{domain}` | user/admin… | — | — |
| Provider connection create | `POST /api/v1/provider-connections` | user/admin + owner/workspace ACL | PLAN-0555/0563: label is trimmed, 1-40 code… | — |
| Provider connection update | `PATCH /api/v1/provider-connections/{connectionId}` | user/admin + owner ACL | PLAN-0555: same label rules on rename… | — |
| Type impact and binding | `GET /api/v1/provider-connections/{connectionId}/api-type-change-impact`, `PATCH /api/v1/sessions/{sessionId}/api-request-template` | — | Impact… | — |
| Delete impact and cascade | `GET /api/v1/provider-connections/{connectionId}/delete-impact`, `DELETE /api/v1/provider-connections/{connectionId}` | user/admin… | PLAN-0505… | — |
| Embedding profile | `GET /api/v1/config/embedding/effective`, `POST /api/v1/config/embedding/test`, `PUT /api/v1/config/{layer}/embedding` | user/admin… | Whole-unit… | — |
| `/models` | `/api/v1/models` | user/admin Bearer | UI model selector; CP-owned catalog over visible connections… | — |
| — | `GET/POST /api/v1/plugin-bindings`, `GET/PATCH/DELETE /api/v1/plugin-bindings/{bindingId}`, `GET /api/v1/plugin-bindings/{bindingId}/authorization` | — | — | — |
| `GET /api/v1/chat/runs/{runId}/provider-request-fingerprint` | — | user Bearer + current workspace + Run… | UI SessionMonitorPanel provider fingerprint block… | — |
| `GET/POST /api/v1/credentials`, `POST /api/v1/credentials/precheck`, `POST /api/v1/credentials/{id}/replace`, `DELETE /api/v1/credentials/{id}` | — | 用户 Bearer | 0498 UI（凭据… | — |
| `POST /api/v1/credentials/{id}/reveal`, `GET /api/v1/credentials/{id}/events` | — | 用户 Bearer | 0498 UI（reveal 对话框/审计轨迹） | — |

#### Provider 路由详细说明

- `/api/v1/config/**`, `/api/v1/providers`, `PUT /api/v1/workspaces/{workspaceId}/config/{domain}`,
  `PUT /api/v1/config/workspace-default/{domain}`, `DELETE /api/v1/config/workspace-default/{domain}/{key}`,
  `GET /config/{domain}?layer=workspace-default`, `GET /config/{domain}/meta`, `/api/v1/config-locks`, `DELETE /config/instance/{domain}/{key}`
  - 说明：（`instance` / `user` 两层 + **PLAN-0766 共享 `workspace-default` 层**； 已删除 → `provider-connections` + `provider-catalog`）。workspace 级配置走
    `PUT /api/v1/workspaces/{workspaceId}/config/{domain}`，全局配置 API 不再接受 `workspace` 层。**PLAN-0766（该裁定）**：`workspace-default` 是部署级共享默认层（wire 值 <!-- task-253
    task-247 D-928 D-931 -->
    `workspace-default`，每键一行、适用于所有工作区）；数据库优先级 `workspace > workspace-default > user > instance`，env overlay 与管理员 lock pin 仍在所有数据库层之上，code default 最后；恰好八个可
    写域 = `WORKSPACE_WRITABLE ∩ UI_DOMAINS`（llm-provider/context-policy/embedding/rag/agent-runtime/approval-policy/agent-templates/job-policy；`context-templates` 是 service-only 内部层，只有自己的
模板 API、没有通用配置读面，该任务起明确排除），写入路由 、 ，动作原子 `MANAGE_WORKSPACE_DEFAULT_CONFIG`（默认授予集 = 实例管理员，SUPER_ADMIN + ADMIN，V153 种子）；非该八域写入（含 <!-- task-183 -->
    `context-templates`）400 `DOMAIN_NOT_WORKSPACE_WRITABLE`，无原子 403；EXPLICIT_ONLY 域保持整层写语义； 与 meta 可用。PLAN-0554： 返回逐键来源/锁定/可写性（无值）+ PLAN-0556 `adminLocked`/
    `lockReason`； （GET/PUT/DELETE，全 ADMIN）为锁定键唯一写入口，锁定键各层写入 409 CONFIG_KEY_LOCKED； 清除实例默认。非 ADMIN `layer=instance` 403（explicit-only 模板域保留只读 builtin），effective
    read 过滤 instance-only 键/域
  - 权限：user/admin Bearer

- `GET /api/v1/config/bundle/export`, `POST /api/v1/config/bundle/import`
  - 来源：Config bundle（zip 导入导出）
  - 权限：user Bearer（导出 `cap:instance:admin`、导入 `WRITE_INSTANCE_CONTENT`）
- 调用方：DSD-1480 / 该任务最小竖切：bundle = `manifest.json`（`formatVersion` / `layer` / `createdAt` / `files[path,sha256,bytes]`）+ `config/instance.jsonc`（与 `GET /api/v1/config/export`
  同字 <!-- task-84 -->
    节，manifest 记其 sha256 与字节数）；导入先全量核验再写，`MANIFEST_MISMATCH` / `INVALID_BUNDLE_ENTRY` / `UNSUPPORTED_BUNDLE_VERSION` 一律零写入，未知/缺失/绝对路径/`..`/symlink 条目拒绝；只做
    config 段（其它段 `UNSUPPORTED_BUNDLE_SECTION`），provider-connections 永不从 bundle 恢复且列入 `skipped`；单请求上限 1 MiB，超限 413

- `GET /api/v1/provider-catalog`
  - 来源：Provider catalog
  - 调用方：PLAN-0591：`catalogRevision` bump `v2`；`supportedApiTypes[]` 改用独立 `SupportedApiTypeEntry`（可选 `capability.tools` 为唯一判定源，缺失按 false fail-closed）；provider 级
    `supports.tools` 为 any-route 汇总 + 新增 `supports.toolsPartial`；内部 lease grant 增 `toolsSupported`（缺失=不支持）

- `GET /api/v1/api-input-types`, `POST /api/v1/api-input-types/{apiTypeId}/versions/{version}/validate`
  - 来源：API Type registry/validator
  - 调用方：Immutable Type registry and non-persistent bodySource validation
  - 校验：按 API Type 的 `operation` 分派。
  - `chat` 沿用请求形状与变量位置规则；`embedding` 要求严格 JSON 对象。
  - 未知 operation 返回 `valid=false` 与 `API_TYPE_OPERATION_UNSUPPORTED`。

- `GET /api/v1/config/api-request-templates`, `PUT /api/v1/config/{layer}/api-request-templates`, `GET /api/v1/config/{domain}`, `PUT /api/v1/config/{instance|user}/{domain}`, `/config/**`
  - 来源：API request templates
- 说明：（**该缺陷第 3 批 / 2026-11-05 Lead 裁定**：这两条是 与 在 `domain=api-request-templates` 的**具体示例写法（intentionally kept-by-design）**，控制器并不单独注册它们；
  保留是为了把本域的专属 <!-- BL-320 -->
    query / 不可变修订语义写清楚，删除反而是把"契约更详细"当缺陷）；PLAN-0766 的共享默认层对
    `api-request-templates` 不可写（不在八域内，400 `DOMAIN_NOT_WORKSPACE_WRITABLE`），该域保持 instance-only
  - 权限：user/admin + owner/workspace ACL
  - 调用方：JSON-string config envelope; immutable published versions, raw drafts, defaults and user Model overrides. `${xh.*}` slot set is machine-pinned by `spec/fixtures/xh-variables.json` (both
    sides test against it); **PLAN-0632 G-0** adds `skill_catalog`/`agent_memory`; built-in seeds ship two immutable revisions per chat apiType (v1 pre-G-0, frozen; v2 carries the new slots) so an
    existing pin never gains a slot on upgrade

- `POST /api/v1/provider-connections`
  - 来源：Provider connection create
  - 调用方：PLAN-0555/0563: label is trimmed, 1-40 code points with control characters rejected, unique per `(owner scope, provider)` case-insensitively (V79
    `uq_provider_connections_owner_provider_label`); conflict returns 409 `PROVIDER_CONNECTION_LABEL_CONFLICT` with `field=label`

- `PATCH /api/v1/provider-connections/{connectionId}`
  - 来源：Provider connection update
  - 调用方：PLAN-0555: same label rules on rename; `connectionKey` immutable (409 `PROVIDER_CONNECTION_KEY_IMMUTABLE`); PLAN-0553 `credentialId` link; **PLAN-0622 M1.5**: 增
    `maxInflight/maxQueue/windowTokenBudget/windowSeconds/modelLimits[{provider,model,maxInflight,windowTokenBudget,windowSeconds}]`（`modelLimits` 全量替换语义，空数组清零；模型级省略项继承连接级；
    `null`=清除限额），读面 `ProviderConnection` 同批返回

- `GET /api/v1/provider-connections/{connectionId}/api-type-change-impact`, `PATCH /api/v1/sessions/{sessionId}/api-request-template`
  - 来源：Type impact and binding
  - 权限：user/admin + resource ACL
  - 调用方：Impact aggregate counts and revision CAS; Session explicit published template pin; PLAN-0553: connection create/update accept `credentialId` (mutually exclusive with `apiKey`) and views
    expose `credentialId`; a credential referenced by a connection cannot be deleted (409 `CREDENTIAL_IN_USE`)

- `GET /api/v1/provider-connections/{connectionId}/delete-impact`, `DELETE /api/v1/provider-connections/{connectionId}`
  - 来源：Delete impact and cascade
  - 权限：user/admin + owner ACL
  - 调用方：PLAN-0505: delete-impact counts (bindings across user-layer rows, default template ref, profile rows, session references, blocked flag); DELETE runs the single-transaction cascade and
    rejects `CONNECTION_IN_USE` 409 with `sessionCount` while sessions reference the connection

- `GET /api/v1/config/embedding/effective`, `POST /api/v1/config/embedding/test`, `PUT /api/v1/config/{layer}/embedding`
  - 来源：Embedding profile
  - 权限：user/admin + workspace ACL（客户端 workspace 先经授权校验）
  - 调用方：Whole-unit layer profile（providerId+connectionKey+model）+ 固定 768 contract；effective 只读不因缺失失败，test 经 Agent 一次性租约探测且响应脱敏

- `/api/v1/models`
  - 调用方：UI model selector; proxies provider status/capability without secrets

- `GET/POST /api/v1/plugin-bindings`, `GET/PATCH/DELETE /api/v1/plugin-bindings/{bindingId}`, `GET /api/v1/plugin-bindings/{bindingId}/authorization`, `GET/POST /api/v1/sessions/{sessionId}/plugins`,
  `DELETE /api/v1/sessions/{sessionId}/plugins/{bindingId}`, `DELETE /api/v1/plugins/{pluginId}`
  - 来源：插件绑定面（**new**, PLAN-0691 T1.2）
  - 说明：workspace 作用域（`X-Workspace-Id`）。视图 `PluginBindingView{bindingId,pluginId,workspaceId,source,state,version,digest,grantedAtoms,effectiveAtoms,createdAt,updatedAt}`，`state` ∈
    pending|enabled|degraded|suspended|disabled；创建时 builtin 插件默认授 `plugin:invoke`（`grantSource=default`），第三方插件必须显式传 `grantedAtoms`（否则 403 `PLUGIN_GRANT_DENIED`），超出
    manifest `requestedAtoms` ⇒ 422 `PLUGIN_MANIFEST_INVALID`；重复绑定 409 `PLUGIN_CONFLICT`、他工作区 403 `PLUGIN_GRANT_DENIED`（不泄露存在性）、未知/非法 id 404 `PLUGIN_NOT_FOUND`。PATCH 只写
    operator 半区（`enabled`|`disabled`；`pending`/`degraded`/`suspended` 直写 ⇒ 400 `INVALID_REQUEST`；插件未启用时 enable ⇒ 409）。attach 幂等（同 pair 重复 attach 不涨 revision；detach 后 re-attach
⇒ revision+1；`pending`/`disabled` ⇒ 409），detach 204 且幂等。绑定删净后 才可卸载（**该裁定③**：仍有绑定 ⇒ 409 `PLUGIN_CONFLICT`，物理删除靠复合 FK `RESTRICT` 兜底）。**该裁定**：
    全部插件路由 <!-- D-65 D-66 -->
    `@ConditionalOnProperty(cp.plugin.enabled=true)`，flag 关 ⇒ 404
  - 权限：user Bearer（当前仅 `isAuthenticated()`；T1.3 接入 `plugin:*` 原子前不额外鉴权）
  - 调用方：UI 插件页（T1.5）；lane C 消费 `plugin_binding` grant source 串
  - 备注：**生效原子 = granted ∩ manifest.requestedAtoms**（真实授权表 T1.3）；`catalogVersion` 当前 = 会话内 revision 高水位（T1.6 换真序列）

- `GET /api/v1/chat/runs/{runId}/provider-request-fingerprint`
- 说明：**new, PLAN-0679 T2.3**; returns the provider-layer fingerprint of the run's provider steps (`chat_run_provider_requests`; **该任务 (该裁定①)** 改为一 (run, provider step) 一行、主键
  <!-- task-103 D-1869 -->
    `(run_id, provider_step)`，重发次数 = 行数−1，`steps[]` 按 provider 顺序给出每步的 request 元数据与 audit 事实：
    `tier/httpStatus/streamed/finishReason/ttftMs/totalMs/requestSha256+requestBytes/responseSha256+responseBytes/errorSha256+errorBytes/cacheReadInputTokens/cacheWriteInputTokens/requestParams/`
    `toolSurface`；顶层 `fingerprint`/`request` 仍是第一步的 v1 形状), or, with `?against=`, the per-layer diff between two runs of the same Session (`409 DIFF_SESSION_MISMATCH` otherwise). Layers:
    systemTemplate/history/userInput/toolSchema/config + outbound calibration; layer verdicts `unchanged / changed(sameShape|grew|shrank) / added / removed / unavailable`. Read-side envelope expresses
    absence explicitly (`available=false + reason=not_captured`); the only stored non-diagnostic shape is the Agent fail-open marker `{status:"error", reasonCode:"FINGERPRINT_TOO_LARGE"}`, reported
    `unavailable`, never `unchanged` (two-level model, D5). Zero prompt content: only sha256 hash/count/bytes per layer plus request metadata (apiType/model/counts/role histogram/source summary)
    measured by the Agent
  - 权限：user Bearer + current workspace + Run ownership + current Session (same path as Run Trace: 401/403/404/409)
  - 调用方：UI SessionMonitorPanel provider fingerprint block + two-run diff (PLAN-0679 M3, D7)

- `GET/POST /api/v1/credentials`, `POST /api/v1/credentials/precheck`, `POST /api/v1/credentials/{id}/replace`, `DELETE /api/v1/credentials/{id}`, `GET /api/v1/credentials/{id}/references`,
  `POST/DELETE /api/v1/credentials/{id}/bindings`
  - 路由（来源）：`GET/POST /api/v1/credentials`, `POST /api/v1/credentials/precheck`, `POST /api/v1/credentials/{id}/replace`, `DELETE /api/v1/credentials/{id}`,
    `GET /api/v1/credentials/{id}/references`, `POST/DELETE /api/v1/credentials/{id}/bindings`
  - 说明：**new (PLAN-0496 M3)**: 凭据管理 API——list/create/replace/delete（引用报告）/precheck（候选原子未覆盖清单）/bindings（批量全有全无、新会话生效）/references（精确 id 引用反查）；写操作经
    credential_manage（登记需 `credential:*` 宽天花板，单凭据操作需具体 id）；所有 2xx 响应带 `Cache-Control: no-store`；响应永不含密文与后缀；replace 并发 fence 409、悬空引用 422
  - 调用方：0498 UI（凭据页/角色区块）

- `POST /api/v1/credentials/{id}/reveal`, `GET /api/v1/credentials/{id}/events`
  - 说明：**new (PLAN-0497 M3)**: 人工 reveal 强动作——用户路径 `credential_reveal@credential:<id>` 求交 + step-up（重输登录密码；失败 5 次/15 分钟进程内限流 429）+ reveal 档门（非 reveal 档 422）；响
    应仅本次明文且 `Cache-Control: no-store`，审计 `credential_revealed`（失败 `credential_reveal_failed`）不含值、v1 不建 pending approval；events 为 owner 可见的凭据事件轨迹
    （created/replaced/deleted/lease_issued/lease_redeemed/revealed + actor，无值），供 0498 审计视图

### Internal

| Source route | Target route | Auth | Caller/consumer | 备注 |
| --- | --- | --- | --- | --- |
| `POST /oauth/token` | `POST /internal/v1/oauth/token` | service Bearer | Runtime | — |
| `/internal/config/**` | `/internal/v1/config/effective/{domain}?userId&workspaceId` | service Bearer | Agent（PLAN-0590：按 run 的… | — |
| `/workspaces/{id}/mcp-config` | `/internal/v1/workspaces/{workspaceId}/stdio-servers`, `/internal/v1/config/workspaces/{id}/mcp-config` | service Bearer | Runtime stdio 声明… | — |
| — | `GET /internal/v1/config/effective/{domain}?userId=&workspaceId=` | service Bearer（`ROLE_INTERNAL_SERVICE`… | Agent 读 user 层配置 | — |
| `/internal/v1/chat/runs/{runId}/guidance/pending`, `/internal/v1/chat/runs/{runId}/guidance/{guidanceId}/consume` | — | service Bearer | Agent runner (PLAN-0529)… | — |
| — | `POST /internal/v1/chat/runs/{runId}/to` | 服务 Bearer… | Agent 服务端（TO 发起方） | 必须带 `Idempotency-Key`… |
| `POST /internal/v1/mcp/invocations/{invocationId}/late-termination` | — | service Bearer | Runtime (PLAN-0463) | — |
| `GET /internal/v1/audit/entries/{type}/{id}` | — | service Bearer | Agent、Runtime、admin 诊断面 | — |
| `POST /internal/v1/agents/spawn` | — | service Bearer | CP internal services only | — |
| `GET /internal/v1/queries/tier1/status?requesterSessionId&targetSessionId` | — | service Bearer | 0408 query tools (Tier-1 kernel) | — |
| `GET /internal/v1/queries/tier2/access?requesterSessionId&targetSessionId` | — | service Bearer | 0408 query tools (per-dataRef Tier-2 grant) | — |
| `GET /internal/v1/credentials/rotation/status`, `POST /internal/v1/credentials/rotation/runs` | — | service Bearer | `xihe-cli credential rotate`（运维） | — |
| internal attachment bytes (PLAN-0605) | `GET /internal/v1/attachments/{attachmentId}/content?runId=` | service Bearer | Agent（图像内容渲染） | — |
| `/internal/v1/agent/checkpoints/**` | `POST /lineages`, `GET /lineages/{threadId}`, `PUT /{threadId}/checkpoints`, `GET /{threadId}/checkpoints` | service… | Agent… | — |
| `/internal/v1/context/**` | `/internal/v1/context/**` | service Bearer | Agent context… | — |
| `GET /internal/v1/context/{sessionId}/events?afterSequence=` | — | service Bearer（原 internal chain） | Agent `CPEventStoreClient.read` 与恢复读取；不含… | — |
| `POST /internal/v1/context/{sessionId}/replay` | — | service Bearer（原 internal chain） | replay API；同一 events read contract，实际客户端… | — |
| `POST /internal/v1/context/{sessionId}/agents-md/resolve` | — | service Bearer（`ROLE_INTERNAL_SERVICE`… | Agent `NestedAgentsInjector`（工具结果尾部注入… | — |
| `/workspace/**` | `/internal/v1/runtime/workspaces/**` | service Bearer | CP, UI through CP | — |
| workspace file read | `POST /internal/v1/runtime/workspaces/{workspaceId}/files/read` | service Bearer | CP `RuntimeContextSourceClient.readAgents`… | — |
| Workspace filesystem event ingress | `POST /internal/v1/runtime/workspaces/{workspaceId}/events` | service Bearer | Runtime notify watcher → CP Workspace SSE… | — |
| git porcelain status | `/internal/v1/runtime/workspaces/{workspaceId}/git-status` | service Bearer | CP dual-diff 待提交侧 | — |
| git working-tree diff | `/internal/v1/runtime/workspaces/{workspaceId}/git-diff` | service Bearer | CP `git_diff` MCP 工具（CP-owned →… | — |
| git bounded commit log | `/internal/v1/runtime/workspaces/{workspaceId}/git-log` | service Bearer | CP `git_log` MCP 工具（CP-owned →… | — |
| workspace facts（历史路径名 git-facts） | `/internal/v1/runtime/workspaces/{workspaceId}/git-facts` | service Bearer | git half `isRepository/branch/head`… | — |
| targeted execution spec lookup | `/internal/v1/runtime/workspaces/{workspaceId}/execution-spec` | service Bearer | Runtime lazy materialization | — |
| direct-attach capability probe | `POST /internal/v1/runtime/capabilities/direct-attach/probe` | service Bearer | CP create/switch preflight; returns… | — |
| per-workspace materialization status | `/internal/v1/runtime/workspaces/{workspaceId}/status` | service Bearer | CP environment view/diagnostics | — |
| — | `/internal/v1/runtime/workspaces/{workspaceId}/materialize` | service Bearer | CP materialize proxy (PLAN-262 M4) | — |
| — | `/internal/v1/runtime/workspaces/{workspaceId}/release` | service Bearer | CP release proxy (PLAN-0391)；回收 watcher + 内存… | — |
| job start (internal) | `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/start` | service Bearer | CP `POST /api/v1/workspaces/{workspaceId}/jobs` | — |
| job status (internal) | `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/status` | service Bearer | CP running 对账（404 `JOB_NOT_FOUND`; reachable… | — |
| job output read (internal) | `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/output` | service Bearer | CP job 续看端点（字节游标 + UTF-8 边界由 Runtime… | — |
| job cancel (internal) | `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cancel` | service Bearer | CP… | — |
| job cleanup (internal) | `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cleanup` | service Bearer | PLAN-0393：`{jobId}` → 200… | — |
| job capabilities (internal) | `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/capabilities` | service Bearer | PLAN-0393：非 Docker 模式返回 0390… | — |
| `/runtime/heartbeat` | `/internal/v1/runtime/heartbeat` | service Bearer | Runtime heartbeat | — |
| `/remote-mcp/{workspaceId}/{serverId}/call` | `/internal/v1/runtime/remote-mcp/{workspaceId}/{serverId}/call` | service Bearer | CP | — |
| stdio MCP session call | `POST /internal/v1/runtime/workspaces/{workspaceId}/mcp/stdio/{serverId}` | service Bearer | CP MCP 代理（PLAN-0347：exec attach 直连会话… | — |
| stdio MCP session snapshots | `GET /internal/v1/runtime/workspaces/{workspaceId}/mcp/servers` | service Bearer | 运维/测试与后续 CP/UI 状态面（PLAN-0347；spawn… | — |
| `/chat`, `/approval/**`, `/mcp/reinit`, `/registry/**` | `/internal/v1/agent/...` | service Bearer | CP/admin service; approval response/status are… | — |
| `/internal/v1/agent/health`, `/internal/v1/agent/tools` | `/internal/v1/agent/...` | health public/tools service Bearer | probes/admin | — |
| `/summarize` | `/internal/v1/agent/summarize` | service Bearer | CP `LlmSummaryProvider`（PLAN-0354）：CP 签发 2… | — |
| —（**new**, PLAN-0660 T5.12） | `POST /internal/v1/agent/user-question/respond` | service Bearer（与其它… | CP `UserQuestionAgentClient`… | — |
| — | `POST /internal/v1/agent/judge/decide` | service Bearer | CP 主干 judge 判定（PLAN-0624 M1）：CP 装配… | yaml 与 inventory 此前均无该… |
| — | `POST /internal/v1/agent/runs/{runId}/cancel` | service Bearer | CP 取消端点与会话删除路径共用（PLAN-290… | 实现… |

#### Internal 路由详细说明

- `/internal/v1/config/effective/{domain}?userId&workspaceId`
  - 说明：（层端点已废弃，决策 #19）
  - 调用方：Agent（PLAN-0590：按 run 的 `(workspaceId,userId)` 拉 5 域 run 快照 + 进程级 readiness/日志/worker 目录；`userId` 消费方见 DEV-003）+ Runtime 按需

- `/internal/v1/workspaces/{workspaceId}/stdio-servers`, `/internal/v1/config/workspaces/{id}/mcp-config`
  - 说明：（原 改名）
  - 调用方：Runtime stdio 声明同步

- `GET /internal/v1/config/effective/{domain}?userId=&workspaceId=`
  - 来源：D9 内部 effective 成员校验（**new**, PLAN-0581）
  - 说明：在**两参数都非空**时校验成员关系（复用 `WorkspaceService.isWorkspaceMember`），不满足 → 403 `WORKSPACE_FORBIDDEN`（复用既有码、不泄露存在性）；校验置于 domain 合法性之后、effective 合并之前
    ；任一参数为空维持现状；非法 domain 仍 400 `INVALID_DOMAIN`
  - 权限：service Bearer（`ROLE_INTERNAL_SERVICE`）

- `/internal/v1/chat/runs/{runId}/guidance/pending`, `/internal/v1/chat/runs/{runId}/guidance/{guidanceId}/consume`
  - 说明：**new, PLAN-0528**: service-to-service pending read (sequence order, `{runId,items[{id,sequence,sourceKind,content}]}`) and consume ack (`pending→consumed`; `200` returns `firstConsumption`
    — `true` only for the transition winner, repeat consume idempotent `200` with `false`; consuming a terminal-expired item is `409 GUIDANCE_ALREADY_TERMINAL_EXPIRED` — agent stops retrying and does
    not inject). Run terminal settlement expires pending guidance in the same terminal transaction; startup sweep converges stale rows; continuation Runs never see the source Run's guidance
  - 调用方：Agent runner (PLAN-0529) tool-batch-boundary consumption

- `POST /internal/v1/chat/runs/{runId}/to`
- 来源：内部 TO 面（**new**, agent 发起的 TO, 该任务 §3 / 该裁定） <!-- task-40 D-1884 D-1885 -->
  - 权限：服务 Bearer，**调用者 = 路径里的 run**（session/workspace/owner/回复主体全部从 `chat_runs` 行派生，body 不带身份字段，所以机器永远只能以自己的名义说话，Q2 因此不需新能力原子）
  - 备注：必须带 `Idempotency-Key`（1..128）+ `{content (≤8000), toParticipantIds[], ccParticipantIds[]}`，两个受众数组至少一个非空。**受众语义与人发起 TO 完全一致**：TO 里的 AGENT 用自己的 run 接手
    、HUMAN 只收通知，CC 一律只收通知（永远不开 run）；+
    响应落 `to` 六桶：`runIds/failedTargets/deferredTargets/notifiedTargets/suppressedTargets/alreadyTargeted`。+
    守恒式同 `TargetedWake.accounted()`。+
    `alreadyTargeted` 是本提交投递的只读事实。+
    来源是 `messages.delivery.to` 已覆盖该成员，或父 run 已唤醒同一主体。+
    它不是失败、不是免打扰；`runIds=0` 时模型只能说“平台已投递”，不得说“没启动”。+
    `cc.notified/ignored`。**发起方辨识在审计面，不在 run 行（Q1，零迁移）**：被开的 run 是 `trigger_source="chain"`，人发起的仍是 `user`；「人发起 vs agent 发起靠审计面区分、不靠 run 行」，origin 侧
    wake run 一律 `scheduled` 那条限制用 `wake_dispatch` 审计行的 `triggerSource="to"` 补齐 —— 三件套 `parentRunId != null` + 审计 label `to` + 轮次前缀 `wake:to:agent:`。**告知落成消息（Q3）**：成功
    时 content 作为一条 ASSISTANT `messages` 落在**调用方 run**名下（走唯一 assistant 写入点 + `AssistantWriteKind.AGENT_HANDOFF`，**不移动** `chat_runs.assistant_message_id`、**不二次开链**）；一个受
    众都没被动时 `messageId=null`，会话里不出现声明性文字。错误面：400 `HANDOFF_IDEMPOTENCY_KEY_REQUIRED`/`HANDOFF_IDEMPOTENCY_KEY_TOO_LONG`/`PARTICIPANT_SELF_TARGET`、404 `HANDOFF_RUN_NOT_FOUND`、409
    `HANDOFF_RUN_NOT_ACTIVE`/`HANDOFF_RUN_HAS_NO_RESPONDER`、422 `HANDOFF_CONTENT_REQUIRED`/`HANDOFF_CONTENT_TOO_LONG`/`HANDOFF_TARGETS_REQUIRED`；**跨会话目标不是错误**（durable
    `wake_dispatch{outcome=refused, reason="cross_session: …"}`，响应桶 `detail=cross_session`；CC 侧日志 `reason=not_in_roster`）。幂等：重复不会重复 wake（唯一性锚点 = durable 唤醒边
    `(parentRunId, 回复主体)`，见 `refuseBrokenChain`），但**本面尚未存请求哈希**，故同 key 异内容会再落一条告知（N8 未关，见
    `internal/A03-xihe/evidence/2026-11-19-agent-initiated-to/CONTRACT-DRAFT-3.md` §9.1）。

- `POST /internal/v1/mcp/invocations/{invocationId}/late-termination`
  - 说明：**new (PLAN-0463 T2.2)**: late termination on the MCP execution domain — appends `mcp_dispatch_history` (`attempt.late_confirmed`, actor `runtime`) and only then settles an `unknown` attempt
    → `late_confirmed` and its `unknown` invocation → `completed`; an already settled invocation is never rewritten. Body `{confirmed, attemptId?}`; 404 `MCP_INVOCATION_NOT_FOUND`, 400 on a non-UUID
    path/attempt id, 503 `OPERATION_LOCK_TIMEOUT`

- `GET /internal/v1/audit/entries/{type}/{id}`
  - 说明：**new (PLAN-0466 T1.2)**: service Bearer 下钻 — user 列集 + internal 扩展列（`userId` / `idempotencyKey` / `requestId` / `runtimeJobId`，attempt 另带 `httpStatus` / `resultRef`）；本层仍不含
    prompt / 凭据 / 原始 arguments（internal 扩的是引用，不是数据）

- `POST /internal/v1/agents/spawn`
  - 说明：CP-internal service surface, not the Agent tool caller; body strictly `{parentRunId, toolCallId}` (extra fields → 400 `INVALID_REQUEST`); CP derives principal/owner/workspace/chain from the
    parent ChatRun and MCP invocation; one transaction creates the child Session (`kind=spawn`, same stable principal, effective cap = parent snapshot ∩ current principal/binding cap) + spawn ChatRun;
    200 `{sessionId, runId, principalId, workspaceId}` (identical replay); Agent production caller uses CP-owned logical MCP tool `spawn_agent` (PLAN-0407 T2.10)

- `GET /internal/v1/queries/tier1/status?requesterSessionId&targetSessionId`
  - 说明：**new** (PLAN-0407 T3.1): Tier-1 provenance-chain status metadata `{sessionId, runId, state, at}` only — no content fields, no grant check; strictly downward (requester is target or an
    ancestor) + same workspace; reverse/out-of-chain/cross-workspace/dangling/cyclic → 403 `FORBIDDEN`, no run → 404, bad/missing bearer → 401

- `GET /internal/v1/queries/tier2/access?requesterSessionId&targetSessionId`
  - 说明：**new** (PLAN-0407 T3.1): Tier-2 content access decision through the single kernel `GrantAuthorizationService.allows` (principal grants ∩ binding cap ∩ session caps, `read` on the target
    session); same downward chain rules first; 200 `{allowed: true}` only with an explicit grant, otherwise 403 `FORBIDDEN`; decision only — content and workspace-file reads keep their existing
    channels

- `GET /internal/v1/credentials/rotation/status`, `POST /internal/v1/credentials/rotation/runs`
  - 说明：**new (PLAN-0495 M3)**: 凭据域主密钥轮换运维面——status 返回环版本/current/分版本计数（退役校验证据）；runs 执行一批解密-重加密（CAS 写回、可续跑，并发 replace 不被覆盖），响应只含计数、不含
    值与密文；用户 API 面不暴露轮换

- `GET /internal/v1/attachments/{attachmentId}/content?runId=`
  - 来源：internal attachment bytes (PLAN-0605)
  - 说明：**new**: — service Bearer + run/workspace/attachment 三元归属（run 存在、workspace 匹配、附件 session 与该 run 一致）+ 该 run 的 `credentialLease` 已 redeem 且未过期；响应实际 mime +
    `Cache-Control: no-store`，单图 ≤10 MB；负例 `CHAT_RUN_NOT_FOUND`(404)/`ATTACHMENT_FORBIDDEN`(403)/`ATTACHMENT_LEASE_REQUIRED`(403)/`ATTACHMENT_LEASE_EXPIRED`(403)/
    `LLM_VISION_ATTACHMENT_UNSUPPORTED`(400)/`LLM_VISION_ATTACHMENT_TOO_LARGE`(413)

- `POST /lineages`, `GET /lineages/{threadId}`, `PUT /{threadId}/checkpoints`, `GET /{threadId}/checkpoints`, `GET /{threadId}/checkpoints/{checkpointId}`, `POST /{threadId}/writes`,
  `DELETE /{threadId}`
  - 来源：(CP 提供服务端)
- 说明：**该缺陷第 1 批（补录）** — CP 拥有的 LangGraph checkpoint 存储面，6 条 path / 7 个 operation： （建或返回既有 lineage，幂等）、 、 （按 checkpointId 幂等 upsert：同键同值跳过，
  同键异值 → <!-- BL-320 -->
    `409 CHECKPOINT_KEY_CONFLICT` `CHECKPOINT_KEY_BOUND_TO_OTHER_DATA`；存储 read-back 缺失 → `404 CHECKPOINT_TARGET_NOT_FOUND` `CONFLICTED_CHECKPOINT_ROW_MISSING`）、 （分页：`beforeCheckpointId`/
`limit`/`filterSource`/`filterStep`）、 （**两种 404 不同义**，该任务起读 `branch` 区分：checkpoint 本身缺失 → `404 CHECKPOINT_NOT_FOUND`（空结果、无 `branch`）；外层 lineage/scope 不可用 →
    <!-- task-142 -->
    `CHECKPOINT_LINEAGE_NOT_FOUND` `THREAD_NOT_BOUND_TO_OWNER`、`CHECKPOINT_SCOPE_MISMATCH` `SESSION_OWNER_TRIPLE_UNMATCHED`、`CHECKPOINT_TARGET_NOT_FOUND` `BRANCH_MISSING_FOR_SESSION`）、 （幂等键 =
    V72 saver key `uq_agent_graph_checkpoint_writes_saver_key (thread_id, checkpoint_ns, checkpoint_id, task_id, write_index)`；`channel` 是**比对字段、不在键里**（`taskPath` 同理），`writeIndex` 省略
    时取 `writes[]` 下标。语义是**同键同值幂等跳过 / 同键异值 409 拒绝**，不是覆盖：同键上 `taskPath`/`channel`/`payloadType`/字节任一不同 → `409 CHECKPOINT_WRITE_CONFLICT`
    `PENDING_WRITE_KEY_BOUND_TO_OTHER_DATA`（同载荷重试无用，须换新 `taskId`/`writeIndex` 或提交同值）；checkpoint 行尚未可见的两种存储分支按设计保持 `404 CHECKPOINT_TARGET_NOT_FOUND`（
    `CHECKPOINT_ROW_MISSING` / `PENDING_WRITE_ROW_MISSING_AFTER_CONFLICT`），Agent 只重试 404 族）、 （无 409：命中即级联删 checkpoints 与 pending writes，未命中 404，没存过仍幂等 204）。全部 service
    Bearer + **owner 三元组** `{sessionId,userId,workspaceId}`（写入体或 query），越界 thread 与不存在的 thread 归并同一 404（`CHECKPOINT_LINEAGE_NOT_FOUND` `THREAD_NOT_BOUND_TO_OWNER`，不做存在性预言
机）；`payloadBase64` 是不透明图状态，CP 只存不解析（该缺陷） <!-- BL-263 -->
  - 权限：service Bearer（Agent）
  - 调用方：Agent `checkpoint_saver`；durable 表见 DEV-019

- `/internal/v1/context/**`
  - 调用方：Agent context client（events/snapshot/refresh-sources/compact/fork）

- `GET /internal/v1/context/{sessionId}/events?afterSequence=`
  - 说明：同路径；七字段 `ContextEventReadView`，对象 payload、显式可空关联键；整批映射失败为 500 `INTERNAL_ERROR`
  - 调用方：Agent `CPEventStoreClient.read` 与恢复读取；不含 Entity id/tenant/branch 内部字段

- `POST /internal/v1/context/{sessionId}/replay`
  - 说明：同路径；仅 events 使用上述 read view，snapshot/原用例事务不改；提交后响应映射失败不回滚 projection
  - 调用方：replay API；同一 events read contract，实际客户端/DB 失败断言

- `POST /internal/v1/context/{sessionId}/agents-md/resolve`
  - 说明：**new (PLAN-0627 M1)**: 嵌套 AGENTS.md 祖先链解析（唯一内部面，Agent-only，公共面无新增）。body `{path,tool}`：`path` 为 workspace 相对触碰路径（绝对路径/`..`/盘符/NUL → `failed` +
    `nested_agents_md_unsafe_path`），`tool=list_directory` 取该目录本身、其余按文件取 dirname；链 = 上溯至 **workspace root 且不含根**（根级由 `root_agents_md` eager 注入，D27-21），最多 32 层（保留
    最近）。逐层过 `read_file` 策略：grant 拒 / ASK / DENY **只跳过该文件且不发起审批**（D27-10，`nested_agents_md_policy_ask_skipped` / `_policy_denied` / `_grant_denied`）；Runtime 缺失文件静默跳过
    ，传输/契约失败整链 fail-closed 返回空 entries（`_runtime_unavailable|failed`）。响应 `{status: ready|truncated|failed|unavailable, entries:[{path,content,truncated}], diagnostics[]}`，单文件原始
    读取 ≤64KiB
  - 权限：service Bearer（`ROLE_INTERNAL_SERVICE`）
  - 调用方：Agent `NestedAgentsInjector`（工具结果尾部注入 + run 级预算账本）

- `POST /internal/v1/runtime/workspaces/{workspaceId}/files/read`
  - 来源：workspace file read
  - 说明：（PLAN-0427）：`{path,max_bytes?}` → `200 {found,content,truncated}`；**缺文件/根未物化 = `200 found:false`**（ENOENT 在 `fs::resolve_canonical` 归类为 `FileNotFound`，非错误通道）；未注册
    /Spec 缺失 workspace 仍 404（`ensure_workspace` 先拦）、真越界仍 403 `FORBIDDEN`、状态冲突 409；CP `readAgents` 对 `found:false` 行为与旧 403 等价（`Optional.empty` 路径），消费 `found` 三态归
    PLAN-0382
  - 调用方：CP `RuntimeContextSourceClient.readAgents` / `RuntimeWorkspaceFileClient.readText`；UI e2e 直连

- `POST /internal/v1/runtime/workspaces/{workspaceId}/events`
  - 来源：Workspace filesystem event ingress
  - 调用方：Runtime notify watcher → CP Workspace SSE fan-out; path is Workspace-relative and never host-absolute

- `/internal/v1/runtime/workspaces/{workspaceId}/git-status`
  - 来源：git porcelain status

- `/internal/v1/runtime/workspaces/{workspaceId}/git-diff`
  - 来源：git working-tree diff
  - 说明：（PLAN-0686 G8）：`GET`，可选重复 `?path=`（逐项 workspace 相对路径；不支持逗号拼接；越界路径 400）→ 200 `{isRepository,patch,truncated,patchBytes}`；patch 上限 256 KiB 且按 UTF-8 边界截断（
    `truncated=true` 只表示被截断，不代表 diff 完整）；非 Git workspace `isRepository=false`；git 缺失/过旧/失败 503
  - 调用方：CP `git_diff` MCP 工具（CP-owned → `RuntimeCheckpointClient.workspaceGitDiff`，PLAN-0686 T2.2 A）

- `/internal/v1/runtime/workspaces/{workspaceId}/git-log`
  - 来源：git bounded commit log
  - 说明：（PLAN-0686 G8）：`GET`，可选 `?limit=`（1..=200，默认 20）、`?range=A..B`（双点区间）、可重复 `?path=`；未知/重复非 path 参数与非法 limit → 400 → 200
    `{isRepository,entries:[{hash,shortHash,author,committedAt,subject}],truncated}`；`truncated=true` 只表示命中数超过 limit，绝不表示“全部历史”；非 Git workspace `isRepository=false`；git 缺失/过旧/
    失败 503
  - 调用方：CP `git_log` MCP 工具（CP-owned → `RuntimeCheckpointClient.workspaceGitLog`，PLAN-0686 T2.2 B）

- `/internal/v1/runtime/workspaces/{workspaceId}/git-facts`
  - 来源：workspace facts（历史路径名 git-facts）
  - 调用方：git half `isRepository/branch/head`（PLAN-0340）+ env half **`cwd/platform/shell/observedAt`**（PLAN-0382 就地扩展，additive）；docker=`/workspace`/`linux`/`xihe-shell`，host/mxc `cwd`/
    `shell` 为 `null`（禁宿主路径）；CP → `env_status` 四值；`observedAt` 不作幂等键

- `/internal/v1/runtime/workspaces/{workspaceId}/execution-spec`
  - 来源：targeted execution spec lookup

- `POST /internal/v1/runtime/capabilities/direct-attach/probe`
  - 来源：direct-attach capability probe
  - 调用方：CP create/switch preflight; returns `contractVersion: v1`, backend identity, maturity, available/reason

- `/internal/v1/runtime/workspaces/{workspaceId}/status`
  - 来源：per-workspace materialization status

- `/internal/v1/runtime/workspaces/{workspaceId}/materialize`
  - 来源：explicit materialization trigger (202, poll status)

- `/internal/v1/runtime/workspaces/{workspaceId}/release`
  - 来源：release workspace execution resources (200)
  - 调用方：CP release proxy (PLAN-0391)；回收 watcher + 内存实例 + Job 进程树；操作锁忙 → 409 `WORKSPACE_BUSY`；不删容器

- `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/start`
  - 来源：job start (internal)
  - 说明：`{jobId,command,args,timeoutSecs,cwd,env}` → `202 {jobId,runtimeJobId,status:"running",bootId}`. `jobId` is the canonical Workspace Job identity echoed by Runtime; `runtimeJobId` is the
    Runtime backend handle for status/output/cancel. Windows Host/MXC use the process engine; MXC probes before launch; unavailable probe/launcher → `501 JOB_BACKEND_LAUNCH_PENDING` (no fallback); CP
    preserves Runtime Problem Details code/reason/requestId. CP remains the only durable Job writer

- `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/status`
  - 来源：job status (internal)
  - 调用方：CP running 对账（404 `JOB_NOT_FOUND`; reachable Problem Details code/reason/requestId preserved; transport failure only becomes `RUNTIME_UNAVAILABLE`）

- `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/output`
  - 来源：job output read (internal)
  - 调用方：CP job 续看端点（字节游标 + UTF-8 边界由 Runtime 保证，`available=false` 表示 job/输出缺失；reachable Problem Details code/reason/requestId preserved）

- `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cancel`
  - 来源：job cancel (internal)
  - 调用方：CP `POST /api/v1/workspaces/{workspaceId}/jobs/{jobId}/cancel`; CP sends `runtimeJobId` and preserves public domain `jobId`

- `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cleanup`
  - 来源：job cleanup (internal)
  - 调用方：PLAN-0393：`{jobId}` → 200 `{jobId,outcome:completed|failed,reason,processes}`（回收进程树与有界输出目录）；未知 handle → 404 `JOB_NOT_FOUND`（Runtime 重启后不持久）

- `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/capabilities`
  - 来源：job capabilities (internal)
  - 调用方：PLAN-0393：非 Docker 模式返回 0390 `BackendCapability` 形（`canStart/canCancel/canStreamOutput/canIsolateFilesystem/available/unavailableReason`，保留 probe 旧键 `reason`）；Docker → 501
    `CONTAINER_JOBS_SERVED_BY_DOCKER`

- `/internal/v1/runtime/remote-mcp/{workspaceId}/{serverId}/call`
  - 说明：（PLAN-0654：非 2xx 的 Problem body 细分 `code`（`REMOTE_MCP_PROTOCOL_NOT_ACCEPTABLE`/`_UPSTREAM_NOT_FOUND`/`_UPSTREAM_STATUS_ERROR`/`_INVALID_RESPONSE`/`_DNS_FAILED`/`_CONNECT_REFUSED`/
    `_TLS_FAILED`/`_TRANSPORT_FAILED`）+ `category` + `upstreamStatus`；**对外 HTTP status 一律 502**（401/408 除外），`detail` 恒为常量、**不透上游 body**）

- `POST /internal/v1/runtime/workspaces/{workspaceId}/mcp/stdio/{serverId}`
  - 来源：stdio MCP session call
  - 调用方：CP MCP 代理（PLAN-0347：exec attach 直连会话；错误码 `MCP_SESSION_UNAVAILABLE/FAILED/BUSY`）

- `GET /internal/v1/runtime/workspaces/{workspaceId}/mcp/servers`
  - 来源：stdio MCP session snapshots
  - 说明：`DELETE .../servers/{serverId}`
  - 调用方：运维/测试与后续 CP/UI 状态面（PLAN-0347；spawn 端点已退役 410）

- `/internal/v1/agent/...`
  - 说明：equivalent
  - 调用方：CP/admin service; approval response/status are never browser routes; chat payload carries CP-resolved `userOverrides`/`workspaceOverrides` (PLAN-0307 T2.7, env-locked keys excluded, merged
    per run without side effects); PLAN-0415 additively carries admission `contextTemplateSnapshot`, bounded path-only `componentSources`, and optional CP-selected instructions text; principal
    IDs/permission snapshots are forbidden. task-1736 moved RAG embedding dispatch into CP:
    CP builds the pinned request and calls the provider through its own `LlmDispatcher`;
    Chat sends only the rendered `rag_context` string; the Agent consumes it and never queries vectors or the provider.
    文档、向量与审计都由 CP 在 `app.workspace_id` + RLS 事务内读写。
    **PLAN-0635 M2（加法、可选、无破坏性）**：chat payload 可增带 `pathMentions:[{path,kind,content?,truncated?}]`——
    CP 解析消息里 `@文件/目录` 令牌（**参与者优先**：roster 已解析的令牌不当
    路径；路径规则复用 PLAN-0627 normalizer、读取复用 `read_file`/`list_directory` 策略，单文件 ≤64KiB 并回 `truncated`）；**token 计数与 run 级预算账本归 Agent**（`source="nested"` + 路径为 key，与
    0627 nested AGENTS.md 天然互斥去重），字段缺失即无路径提及；**PLAN-0628 M1（加法、无破坏性）**：`componentSources` 可再带 `skill_catalog` 组件（
    `{status, source:"skill_bindings", items:[已渲染单行], truncated, diagnostics}`，`items` 只有字符串），CP 只给**计数**上限（`maxSkills`）与排序（`sort` 仅 `binding`，预留 `usage` 显式
    400），**token 预算仍归 Agent**（复用 `charge_assembly`，与 0627/0629 共用同一账本）；Agent 渲染进 `${xh.skill_catalog}` 槽（**不进 `messages`**），无绑定为空串而非 `MISSING_VARIABLE`，截断同时给
    结构化诊断与模型可见提示

- `/internal/v1/agent/...`
  - 说明：unchanged

- `/internal/v1/agent/summarize`
  - 调用方：CP `LlmSummaryProvider`（PLAN-0354）：CP 签发 2 分钟短租约，Agent 经既有 `/internal/v1/provider-leases/redeem` 兑换后单次调用 provider；`credentialLease`/`text` 必填（缺 → 400
    `INVALID_REQUEST`）；`workspaceId`/`userId` 为 PLAN-0590 新增的可选身份键（Agent 据此解析请求级配置快照取 `modelParams` 的 timeout/maxTokens；缺失时用代码默认 timeout 60s / maxTokens 2048 并记
    WARN，不读进程 workspace 快照），兑换失败 → 503 `PROVIDER_CONNECTION_UNAVAILABLE`，provider 调用失败 → 502 + `_classify_llm_exception` 细分码；200 `{summary, usage}`（六节摘要不含 `[Constraints]`
    ，0343 同名 usage）；无事件/无持久化；CP 对任何非 2xx 一律记回退原因 `agent_error`

- `POST /internal/v1/agent/user-question/respond`
  - 来源：（**new**, PLAN-0660 T5.12）
  - 说明：CP 把用户作答回传给阻塞中的 `ask_user`。体 `{questionId, sessionId, runId, answer}`；200 = `accepted`/`already_delivered`（重投幂等）；**非 2xx 或传输失败在 CP 侧一律 fail-closed** ——
    durable 问答行保持 `pending`、绝不伪造 `answered`（`UserQuestionAgentClient` → 502 `AGENT_QUESTION_DELIVERY_FAILED`），用户可重试；正文只走这条 internal wire，不进日志/审计/problem detail/SSE
  - 权限：service Bearer（与其它 `/internal/v1/agent/*` 同一 token）
  - 调用方：CP `UserQuestionAgentClient`（`UserQuestionService.answer` 的 claim-then-deliver 半段）；**不是 public 路由，浏览器不得直连**

- `POST /internal/v1/agent/judge/decide`
  - 来源：（**new**, PLAN-0763 M-agent 契约补齐 / 真实漂移）
  - 说明：CP 装配 Q1 输入窗口 + 一次性 `judgeCredentialLease`，Agent 兑换租约后调一次 provider（凭证不入请求体）。体 `{modelProvider?, modelName, prompt, judgeCredentialLease}`（camelCase wire）；200
    = `{status:"ok", verdictText, promptTokens, completionTokens, latencyMs, requestId}`（provider 未报的计量为 null，不合成 0）；400 `INVALID_REQUEST` / `API_TYPE_OPERATION_MISMATCH`、401、409
    `PROVIDER_CREDENTIAL_LEASE_INVALID`、502 `JUDGE_PROVIDER_FAILED`（含 `LLM_PROVIDER_INVALID_RESPONSE`）
  - 调用方：CP 主干 judge 判定（PLAN-0624 M1）：CP 装配 prompt + 铸租约，Agent 只做一次 completion
  - 备注：yaml 与 inventory 此前均无该 path；实现 `packages/agent/src/xihe_agent/api/judge.py:190`（`verify_api_token`），调用方 CP `service/AgentJudgeModelClient.java:50`

- `POST /internal/v1/agent/runs/{runId}/cancel`
  - 来源：（**new**, PLAN-0763 M-agent 契约补齐 / 真实漂移）
  - 说明：CP 在结算 durable 行前把用户取消转发到 Agent（fire-and-forget：转发失败只记 `cancel_forward_failed` 日志，不改端点结果）。体可选 `{reason, workspaceId}`；202 = `{status:"accepted", runId}`
    已挂到 registry 条目；404 = `{status:"unknown", runId}` 本进程不认该 run 或已结束；500 = `{status:"failed", runId, code:"CANCEL_FAILED"}`
  - 调用方：CP 取消端点与会话删除路径共用（PLAN-290 M0.3）；Agent 侧只看 run registry，不读 durable 行
  - 备注：实现 `packages/agent/src/xihe_agent/api/misc.py:57`，调用方 CP `chat/ChatRunCancellationService.java:117`

### 变更记录

按日期升序；每条来自原表单元格内的原文片段，完整上下文见上表路由详细说明。

- 2026-11-05 — 该缺陷第 3 批 / Lead 裁定（`GET /api/v1/config/api-request-templates`, `PUT /api/v1/config/{layer}/api-request-templates`, `GET /api/v1/config/{domain}`, <!-- BL-320 -->
  `PUT /api/v1/config/{instance|user|workspace}/{domain}`, `/config/**`, `PUT /config/workspace/{domain}`）
- 2026-11-05 — 该裁定 tier 移除（`POST /api/v1/agent-principals`, `GET /api/v1/agent-principals?workspaceId=`, `POST /api/v1/agent-principals/{principalId}/disable`） <!-- D-174 -->
- 2026-11-05 — 该缺陷（用户裁定方案 A）：再加上「绑定该 principal 的 workspace 里持 `MANAGE_WORKSPACE_AGENTS` 的管理员」——与 cap `PUT`/`DELETE` 同族，workspace 拥有 binding 即 <!-- BL-331 D-206 -->
  拥有其生命周期写权；实例级 `MANAGE_AGENT_PRINCIPALS` 保留为越级通道，两者是并集不是替换（`PATCH /api/v1/agent-principals/{principalId}`, `/hooks`）
- 2026-11-05 — 该缺陷 / D22 → 由该裁定（2026-11-06）修正为「按主体 scope 求值」（`PATCH /api/v1/agent-principals/{principalId}`, `/hooks`） <!-- BL-326 D-196 BL-336 -->
- 2026-11-05 — 该缺陷读面放开到 Session owner 或 enabled invited HUMAN participant（manager 不含，其余 404）（`GET /api/v1/chat/sessions/{sessionId}/runs`） <!-- BL-299 -->
- 2026-11-05 · PLAN-0651 — PLAN-0651 M5（`GET/PUT /api/v1/bindings?scope=instance|workspace&scopeId=…`）
- 2026-11-10 · PLAN-0750 — PLAN-0750 M1（V148）又以用户级语义恢复（`POST /api/v1/agent-principals`, `GET /api/v1/agent-principals?workspaceId=`, `POST /api/v1/agent-principals/{principalId}/disable`）

## MCP Tool Surface

- Gateway-public built-ins are the 23 tools exposed by Runtime `#[tool_router]` and merged by CP `tools/list`; `apply_patch` is exposed to the Agent as an atomic multi-file mutation and is classified
  as `actionClass: write`, `shape: structured`, `REQUIRE_APPROVAL`.
- **Agent-local `ask_user`（PLAN-0660 M5-B T5.14/T5.15）——不在 MCP 工具面上**：它是 Agent 进程内工具（不是 Runtime `#[tool_router]` 工具、不占 `tools/list` 条目、无 MCP 工具元数据、不经 Gateway），因
  此本清单的「23 built-ins」不变。输入 `{question, timeoutSeconds?}`：`question` ≤2000 字符（超过是模型可读的 `error` 而非被 CP 拒）；`timeoutSeconds` 夹到 ≤3600s，非法值 → `error` `INVALID_TIMEOUT`。
  结果三态：`answered`（带 `answer`）/ `no_answer`（到点未答，模型必须显式"没有答案"，不得编造）/ `error`（含 CP 拒绝码）。同一 run 只允许一个未决问句（本地再问 → `error` `QUESTION_ALREADY_PENDING`
  ）；事件类型 `session_question_asked` 经 CP relay 落 durable 行。**只有 root run 可问**（见下条 root-run gate）。已投递的 `questionId` 保留 1h 供 `respond` 幂等重放。契约：
  `spec/session/user-channel.md` §6a、`spec/protocol/event-stream.md` §4。

## Contract Rules

- Public HTTP routes use `/api/v1`; service routes use `/internal/v1`.
- Service authentication is `Authorization: Bearer <token>` only.
- Xihe-owned JSON uses camelCase. MCP JSON-RPC fields and headers remain as defined by MCP `2026-07-28`.
- Cross-module execution correlation uses `X-Chat-Run-Id` + `X-Tool-Call-Id`, with `X-Mcp-Invocation-Id` for Runtime-reported late termination and `X-Job-Id` for optional Job-scoped routes. All
  correlation uses domain-owned IDs. ChatRun responses expose server-set `origin` (`user_submission` or `spawn`); public `POST /chat` cannot choose the origin.
- Spawn creation is a CP-owned MCP tool path: it validates the parent ChatRun and MCP invocation plus child Session provenance, uses the canonical toolCallId for idempotency, and skips only the
  browser SSE gate.
- Errors use `application/problem+json` with `type`, `title`, `status`, `code`, `detail`, and `requestId`.
- Login throttling (PLAN-0558): `POST /auth/login` and `POST /auth/register` return 429 `AUTH_RATE_LIMITED` with an integer `Retry-After` header and `Cache-Control: no-store`. Unknown accounts share
  the same response shape; counters are per CP process (single-instance v1).
- No query-string tokens, `X-Api-Token`, old path aliases, or field fallbacks.

## Policy Tool-Face Contract (PLAN-0328)

- `GET /api/v1/policy/tool-faces?scope=instance|workspace` returns a deterministic effective catalog sorted by `tool`.
- Built-in catalog entries use `scope: builtin`, `id: null`, and `ownerId: null`; persisted instance/workspace entries retain their UUID and owner identity and override entries for the same tool at
  lower precedence.
- `scope=builtin` is response metadata only and is not accepted by the write route. Role and tenant authorization remain server-side through `TenantContext`.
- Unknown third-party tools are absent from the catalog until their first approval request. Before explicit owner/admin classification, their policy face is `actionClass: unclassified`,
  `shape: opaque`, and the verdict is `ask` even under automatic modes; one-shot approval remains available while session/saved rule grants are rejected.

## Policy Rules Contract (PLAN-0328; rules CRUD retired by PLAN-0407 T2.8)

- `GET /api/v1/policy/domains` returns `actionClass`, `effectiveLayer` (`builtin` when no persisted layer configures the domain), `configuredLayers`, and `ruleCounts` (only layers holding at least one
  rule). This is the domain dictionary source; clients never infer the effective layer locally.
- The `/api/v1/policy/rules` routes (GET list / POST create / DELETE by id / GET conflicts) are **retired** by PLAN-0407 T2.8 together with rule adjudication: authorization is the grant lookup, the
  approval trigger is the `approval-policy.askActionClasses` list, and the permission-rules UI page retires with PLAN-0374 T3.4. Approval storage still writes rule rows internally (saved/reject tiers)
  but exposes no route.
- Remaining policy responses are camelCase with RFC 9457 Problem Details (`401`/`403`/`404`).

## Approval Grant Reuse Contract (PLAN-0328 T1.7)

- **Durable binding (V20/V21)**: `approval_requests` carries `policy_revision` (the durable monotonic `policy_revision.seq` counter, incremented for every policy/tool-face change, including deletion),
  `sandbox_generation` (`Workspace.generation` at decision time) and `reuse_scope` (`once|session|saved`; legacy NULL rows are treated as `once`, fail-closed). A plain
  `(session_id, tool, arguments_hash)` index backs the gate's idempotent lookup.
- **Consume checks (all fail-closed)**: a grant is consumed once and only while unexpired, with `rank(modeAtGrant) >= rank(currentMode)` (`manual > auto`; NULL mode ranks as `manual`), an unchanged
  durable `policy_revision`, and a matching `sandbox_generation`. Legacy rows without the V20 columns are rejected. The `approval_grant_consumed` audit record is emitted inside the consume transaction
  (R7).
- **Session tier = exact fingerprint**: a `session` decision records `{tool, arguments_hash, modeAtGrant, policyRevision, sandboxGeneration}` in memory (12h TTL, ≤64 entries/session, cleared on
  session delete) instead of a coarse L4 rule; the MCP gate dispatches the same invocation without a new pending approval and audits `grant_reused scope=session`. `saved`/`reject_always` keep writing
  persistent rules and now also record the new columns.
- **Gate idempotency + shape ceiling**: before creating a pending row the gate returns the live non-terminal row for the same `(sessionId, tool, arguments_hash)`. Allowed reuse tiers are shape-gated
  (structured → once/session/saved; structured+delete → once; interpreter → once/session; opaque/unclassified → once) and violations return `400 REUSE_NOT_ALLOWED_FOR_SHAPE`; unclassified tools keep
  their existing `409 TOOL_UNCLASSIFIED` path first.
- **409 APPROVAL_REQUIRED extension**: run-scoped ASK responses carry a JSON-RPC error frame (`error.code: -32003`, `error.message: APPROVAL_REQUIRED`) whose `error.data` holds
  `{status, code, approvalRequestId, tool, expiresAt, retryHeader, statusUrl?, policy?}`; MCP transports discard `application/problem+json` bodies, so the extension must travel in the JSON-RPC frame.
  Without a run context the gate keeps the legacy problem+json 409 (no extension; the Agent fails closed with no waiter).

## Chat SSE Contract (PLAN-230)

- **Workspace SSE 上限与断连（该缺陷, PLAN-0676）**：workspace 事件流为 `GET /api/v1/workspaces/{id}/events`。连接上限按 **workspace** 计数（非按用户），触顶/断连时 CP 以 429 或中断告知；
  **UI <!-- BL-332 BL-335 -->
  不再静默**——`SseSubscriberLimitNotice` 渲染三态（`limit`/`disconnected`/`reconnecting`）并给重试入口，解析逻辑在 `features/workspace/composables/sseSubscriberLimit`。多标签页共用一条上游连接（
  `useSharedEventLeader`，Web Locks 主路径 + `storage-leader` 降级）。契约（路径/结构）不变，本条仅说明既有行为。
- **Persistence**: `GET /api/v1/events?sessionId=` is a session-scoped long-lived SSE. `done` terminates a *run*, not the SSE. Only client disconnect, session deletion, or explicit server termination
  closes it. Heartbeat `event: heartbeat` every 15s; never enters UI `MessagePart`.
- **Identity (该缺陷 A′)**: multiple connections per `sessionId`. `SseEmitterManager` stores a nested map `sessionId → connectionKey → entry`, where <!-- BL-306 -->
  `connectionKey = viewerKey + "\0" + connectionInstance`; `viewerKey` is derived from the authenticated caller (`owner:<userId>` / `participant:<callerUserId>:<asParticipantId>`),
  `connectionInstance` from the optional `X-XH-SSE-Connection-Id` header (missing/invalid ⇒ server-generated UUID). Same-key reconnect replaces only that entry (`chat_sse_replaced`); stale
  `onCompletion`/`onTimeout`/`onError` callbacks are identity-checked and logged as `chat_sse_stale_cleanup_ignored`. `send` fans out to every live entry; a broken connection removes only itself.
  Per-session live cap default 8 (`sse.multiConnection.maxPerSession`) ⇒ `409 SSE_CONNECTION_LIMIT` for new connections beyond it; `sse.multiConnection.enabled=false` rolls back to the legacy
  single-entry path server-side. `hasEmitter` = any live entry; `complete(sessionId)` closes all; heartbeat is per-entry (15s) carrying that entry's `connectionGeneration`.
- **Gate**: `POST /api/v1/chat` checks `hasEmitter(sessionId)` *before* persisting the user message. On miss: `409 SSE_SUBSCRIPTION_REQUIRED`; when the session is already at
  `maxConcurrentRunsPerSession` (default 2, PLAN-0645 M0/M1): `409 CHAT_IN_PROGRESS` — below the cap the submissions are admitted concurrently; Agent circuit open returns `503 AGENT_CIRCUIT_OPEN`.
- **Events per run**: `connected` (SSE open) → optional `status`/`thinking` → optional `tool_call`/`tool_result` → `token` (≥1) → `done` (exactly one; `error` + `done(error)` on failure). Real MiMo
  long replies produce ≥2 `token` events; `on_chat_model_end` fallback fires only when no `on_chat_model_stream` was emitted (`LangGraphEventAdapter` per `run_id`).
- **Diagnostics (PLAN-0342)**: a failed, parseable command result may add an optional `diagnostics` bundle (`{items, total, confidence}`; `items` is the Top-N slice of `total`) to the `tool_result`
  data — copied from the Agent tool-message artifact channel and relayed unchanged by CP; the model-visible `<diagnostics>` block stays inside the untrusted envelope.
- **Transport telemetry (PLAN-0508)**: bounded provider-attempt telemetry rides the session channel as `transport_progress` (`{requestId,runId,attemptId,seq,stage,startedAt,elapsedMs}`; stages
  `attempt_started|first_chunk|streaming|attempt_finished`, at most four per attempt, never per chunk) and `transport_attempt` (
  `{requestId,runId,attemptId,seq,startedAt,endedAt,durationMs,outcome,errorCode,firstChunkMs,chunkCount,uploadBytes,downloadBytes}`; outcome `success|error|timeout|aborted`, exactly once). CP
  persists the durable `chat_run_transport_attempts` row before relaying (`GET /api/v1/chat/runs/{runId}/attempts` is the authoritative read surface; ordering vs other events is not guaranteed).
  Elapsed/duration come from the Agent's single-process monotonic clock only — `startedAt/endedAt` are display facts and never subtracted cross-process; running/partial rows without summary keep
  `durationMs` null. Wire bytes are fixed null in v1.
- **Provider-request fingerprint (PLAN-0679 + 该任务)**: the Agent emits `provider_request_fingerprint` **once per dispatched provider step, after the attempt** (success, provider error or
  <!-- task-103 -->
  cancellation) on the same transport sink as the telemetry events, carrying `{"document": <six-layer hash/count/bytes diagnostic>, "request": <apiType/model/counts/role histogram/source summary>,`
  `"audit": <tier/httpStatus/streamed/finishReason/ttftMs/totalMs/cacheRead/cacheWrite/requestParams/toolSurface + verbatim body bytes>}`；六层 document 仍只含 hash/count/bytes（零提示词内容），an
  over-cap document fails open with `document={"status":"error","reasonCode":"FINGERPRINT_TOO_LARGE"}`（audit 块不参与该上限）。**正文口径（用户裁定 2026-11-19 10:5x，DEV-004
  6.5b）**：request/response/error 正文逐字入存（`chat_run_provider_requests.request_body/response_body/error_body` bytea），不脱敏不改写，随行 `sha256 + bytes` 供逐字节核对；`providerAudit` tier =
  `full`（默认，留正文）/ `metadata`（只留 sha+字节数）/ `off`（正文列 NULL，绝不写 0 或空串）。CP persists `chat_run_provider_requests` per step (
  `INSERT … ON CONFLICT (run_id, provider_step) DO NOTHING`) in `dispatchRelayedEvent` under the same durable-before-forward best-effort contract as the transport rows, then relays the event
  unchanged. Read surface: `GET /api/v1/chat/runs/{runId}/provider-request-fingerprint` (`?against=` two-run diff, same-Session only, `409 DIFF_SESSION_MISMATCH`; absence =
  `available=false + reason=not_captured`, never re-encoded as disabled/error, D5; `steps[]` lists every step, retries = 行数−1; 正文本身不回显，只回 sha256/字节数).
- **Approval**: `approval_request` is persisted by CP before dispatch to the UI and its live/replay envelope contains canonical
  `requestId/runId/sessionId/workspaceId/tool/action/details/expiresAt/replayed` (`requestId` is a UUID), with optional legacy-preserved `argumentsHash/state`, the durable creation `origin` (`cp_gate`
  for CP-gate rows, `agent_relay` for model-initiated `request_approval`; null for pre-V25 rows), plus an optional safe `policy` summary (
  `effect/sourceLayer/matchedRule/reason/mode/actionClass/shape/reused`, with `modeAtGrant` when emitted); it never includes raw tool arguments. Browser decisions use
  `POST /api/v1/chat/approvals/{requestId}/decision`, while CP alone calls Agent `/internal/v1/agent/approval/respond`. The Agent `/internal/v1/agent/approval/{requestId}` status is a separate raw
  coordinator response and does not carry the CP policy summary or replay/state fields. Reconnect replays live approval/retry requests for the same authorized session only; `dispatching` is in-flight
  and not actionable in the UI. Post-gate (T1.7/T1.9): a run-scoped ASK without a valid consume or session grant creates/reuses the durable pending row and answers `409` with a JSON-RPC error frame
  whose `error.data` carries `approvalRequestId/tool/expiresAt/retryHeader/statusUrl/policy`; without a run context the gate keeps the legacy problem+json 409 without extension.
- **Observability**: CP logs `chat_sse_registered` / `replaced` / `stale_cleanup_ignored` / `client_closed` / `send_failed` with `sessionId` + `connectionGeneration`; `chat_run_started` / `forwarded`
  / `finished` / `failed` with `requestId` + `runId`; `chat_stream_event_received` / `relay_finished` with `eventIndex` + `tokenCount` (never token content). `requestId` from `RequestIdFilter` is
  explicitly propagated to `execAsync` via `X-Request-Id`/`X-Chat-Run-Id` (not thread-local).
- **UI**: `chatTransport` enforces single flight per session (`connectionGeneration` + `intentionalStops`), `fetch-event-source` retry is *solely* in transport (`onerror` returns explicit backoff
  250ms→5s, `onclose` schedules at most one reconnect; no second retry loop). `useSSE.ensureConnected()` + one-shot `409` recovery, `SSEStream` replaces streaming parts on every `token` (
  `replaceStreamingParts`).

## ChatRun Contract (PLAN-247)

- Public CP `POST /api/v1/chat` creates only `origin=user_submission`, after readiness, SSE subscription, authorization, and the per-session run-cap gate (`maxConcurrentRunsPerSession`, default 2;
  PLAN-0645) pass. User submission idempotency is `(userId, sessionId, Idempotency-Key)` with request-hash comparison; any client-supplied `origin` is ignored and never controls persistence.
- CP-owned `spawn_agent` accepts only an MCP invocation belonging to the parent ChatRun, validates the parent and child Session provenance, and bypasses only the browser SSE subscription gate. The
  canonical toolCallId is the child ChatRun idempotency key; V39 enforces `(user_id, idempotency_key) WHERE origin='spawn'`. Same toolCallId/hash replays the existing run; a different hash returns
  `409 IDEMPOTENCY_KEY_CONFLICT`.
- PLAN-0630 M1: the delegation budget gate sits **after** the same-`toolCallId` idempotency replay and **before** the one-shot approval is consumed. Do not move it earlier (a retry would be refused
  because its own child fills the last slot) or later (a refusal would burn the user's approval).
- Spawn accepts attachment IDs only; CP reconstructs summary/hash from child-owned File rows. Parent Session files and caller-supplied attachment JSON are not implicitly shared.
- Public `POST /api/v1/chat` cannot replay or return a spawn run, even if the caller reuses the same key; it returns `409 IDEMPOTENCY_KEY_CONFLICT`. Agent production caller is the CP-owned logical MCP
  tool `spawn_agent` after the existing grant/approval gate; the direct internal route remains a CP service surface, not an Agent caller (PLAN-0407 T2.10).
- PLAN-0510 continuation uses a new child ChatRun with `origin=user_submission` plus private continuation provenance; `resume_pending` appends no message and `append_user_turn` persists exactly one.
  The public response contains only child `runId` and accepted `mode`; CP sends checkpoint coordinates and the bounded `completedToolCallIds` projection only in its authenticated internal Agent
  request, where Agent preflight must prove safe checkpoint ToolMessages before resuming.
- Terminal outcomes are `success`, `error`, `partial`, and `ambiguous`. A provider disconnect with uncertain execution is `ambiguous` and must not be automatically retried. Manual retry uses a new
  key.
- `/api/v1/exec` is intentionally absent; callers use `/api/v1/chat`.

## Checkpoint Slice Contract (PLAN-0338 + PLAN-0339)

- **Runtime routes (internal, CP is the caller)**: `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/capture` (`{runId, actor, callId, abnormal}` →
  `{runId, noChange, sliceRef, commit, capturedAt, state, changedFiles, opaqueNestedRepos, predecessor}`), `POST .../checkpoints/gc` (slice retention counts), `POST .../checkpoints/cleanup` (
  `{removed}`; idempotent, `409 CHECKPOINT_BUSY` while capture/restore is active), `POST .../checkpoints/revert/preview` (`{sliceRef, pathPrefix?, paths?}` →
  `{sliceRef, counts:{restore,delete,typeConflict}, entries, truncated, nestedRepoAffected[]}`), `POST .../checkpoints/revert` (
  `{sliceRef, acknowledgeTypeChanges, force?, acknowledgeNestedRepos?, pathPrefix?, paths?}` → `{sliceRef, counts:{restored,deleted,failed}, entries, durationMs, suspects, nestedRepoAffected[]}`;
  PLAN-0641 M3 risk grading over undeclared nested repos: dirty ⇒ 409 `NESTED_REPO_DIRTY` unless `force`, head-drifted ⇒ 409 `NESTED_REPO_UNCONFIRMED` unless the repo root is listed in
  `acknowledgeNestedRepos`, and both 409 bodies add `nestedRepos[]` with the affected repo roots), `GET .../checkpoints/blob?sliceRef=&path=` (plain text ≤ 1 MiB), and
  `GET /internal/v1/runtime/workspaces/{workspaceId}/git-status` (`{isRepository, entries}`; non-Git workspaces answer `false`), `GET .../nested-repos` (PLAN-0641 T2.3 cold probe: one throwaway-shadow
  staging pass + one-level bare readdir + five-kind classification → `{items:[{path,type,declared}]}`; TTL cache lives CP-side), `POST .../nested-repos/classify` (PLAN-0641 F1 warm: `{paths:[...]}` →
  classify-only, no staging). All service errors use RFC 9457 Problem Details.
- **P2.4 self（D53-31，dev/灰度）**: `XIHE_CHECKPOINT_STORAGE=self` is explicit-only (`XIHE_ENV=dev|staging` + `XIHE_CHECKPOINT_SELF_ACK=1`); startup runs store VERSION + preflight (refs
  backfill/fsck/unmapped/symlink) and fails closed without ever falling back to git. No new CP routes are introduced: list/diff/fsck remain store-internal; existing preview/restore/blob endpoints use
  the store adapter in self mode (preview/restore accept an optional self-only `pathPrefix`, or a self-only `paths` batch chunked at `RESTORE_CHECKOUT_CHUNK=64`; `pathPrefix` and `paths` are mutually
  exclusive and git keeps legacy full-tree behavior). `sliceRef` stays a git ref; an unmapped ref returns `STORE_SLICE_UNMAPPED` (503) and must not fall back to git. Error `reason` is an open set (
  `Cow<'static, str>`): unknown values pass through unchanged and CP must use its default branch (never normalize to `GIT_FAILED`). Busy uses `STORE_BUSY` + `operation=capture|restore|gc|cleanup` (no
  separate `STORE_GC_BUSY`). Self read-path integrity → `SELF_STORE_CORRUPT`; non-self store-layer integrity → `STORE_CORRUPT`; missing ACK → `SELF_ACK_REQUIRED`; environment/install prohibition →
  `SELF_MODE_FORBIDDEN`. `XIHE_CHECKPOINT_GC=off` disables all GC deletion and explicit GC returns 409 `STORE_GC_DISABLED`. Diagnostics adds fsck/incompleteRestore/unmappedSlices/lastGc;
  `switch_ms≈1.5s` is a process restart + readiness, not a hot switch.
- **P3 store-primary self（D53-37，T2.5/T3.x）**: no new CP routes. With the default `Flatten` policy, self-mode capture writes the store FIRST (changed set from the store manifest diff) and mints
  `sliceRef = refs/xihe/slices/<epoch>-<sha256(sliceId)[..40]>` (frozen 40-hex leaf), then attempts a **best-effort shadow backup under the same sliceRef**; a backup failure is visible (`WARN` +
  diagnostics `shadowBackupFailures`) with sidecar `gitTree=""` (preflight skips the git cross-check) and never rolls back the capture. The service capture gate no longer probes git in self mode, and
  startup preflight degrades the shadow requirement with a WARN when git is absent. Self `POST .../checkpoints/gc` runs the store blob/stat-cache sweep with **no git spawn** (slices are never deleted:
  `counts.deleted=0`, `kept`=store slice count; blob numbers land in `lastGc`); `STORE_BUSY` maps to 409 here. `Opaque`/`Reject` policies keep the legacy git path; self `cleanup` still removes only
  the shadow (store slices remain — DEV-018 known limitation). Migration of legacy shadow history uses `migrate_shadow_slices_to_store` (idempotent, resumable) + per-slice byte verification; execution
  on real data is approval-gated (read-only inventory evidence under `.local/evidence/plan-0653/p3/`).
- **CP checkpoint 切片记录 (`run_checkpoints`, rebuilt by PLAN-0339 V27)**: workspace slice rows, with no Run-scoped compatibility row. Each row exposes `id`, `sliceRef`, `capturedAt`, `sourceRunId`,
  `sourceSessionId`, `actorPrincipalId` (PLAN-0640 T2: the source run's responder principal from `chat_runs.agent_principal_id`, nullable on legacy rows, no migration), `predecessorRef`,
  `changedFiles`, `changedCount`, `opaqueNestedRepos`, `state`, `unrollableReason`, and `revert`. `changedFiles` is the diff against the preceding chain slice; if the predecessor is absent it is empty
  rather than a fabricated full-tree list. States are `captured | abnormal-captured | degraded | expired`; expired rows are not returned by the public list. `unrollableReason` is `UNAVAILABLE`,
  `INVALID_REQUEST`, `GIT_UNAVAILABLE`, `GIT_TOO_OLD`, `GIT_FAILED`, `WORKSPACE_UNKNOWN`, `NESTED_REPO_LIMIT`, or null; `EXPIRED`/`TOO_LARGE`/`MISSING`/`DEGRADED` are gate-only and are not
  capture-durable values. PLAN-0502 seam A adds a durable `root_id` column (V76) attributing each slice to a root — it equals the workspace identity in the single-root model and is **not** exposed in
  the API.
- **Revert bookkeeping**: `revert` contains `state` (`none | rolled_back | partial | failed`), `at`, `counts`, `ref` (the restored slice ref), and `attemptCount`, persisted directly on the
  `run_checkpoints` row. The summary is bounded and never contains raw arguments or file content.
- **Public workspace routes**: `GET /api/v1/workspaces/{workspaceId}/checkpoints` returns the direct JSON slice array; `POST .../checkpoints/revert/preview` accepts `{sliceRef}`;
  `POST .../checkpoints/revert` accepts `{sliceRef, acknowledgeTypeChanges, force?, acknowledgeNestedRepos?}` (both refuse with `409 RUN_ACTIVE` while a ChatRun is active in the workspace, checked
  before slice resolution); both OK responses carry `descendantsAffected: [{sessionId, overlappingPaths}]` (PLAN-0640 T1: spawn-descendant sessions whose post-target work overlaps the rollback paths,
  BFS over the durable `sessions.spawned_from_session_id` edge — informational only, never blocks the restore); both also carry `nestedRepoAffected: [{repoPath, kind, dirty, headMoved}]` (PLAN-0641 M3
  T4.3: undeclared nested repositories the plan touches — `kind` from the five-kind classifier; the preview face is informational, the execute face enforces `409 NESTED_REPO_DIRTY` /
  `409 NESTED_REPO_UNCONFIRMED` as described in the Runtime paragraph above, and a forced revert that actually covers dirty repos writes one `nested_repo_force_revert` audit row with the repo roots
  only); PLAN-0641 M4 adds the **legacy-slice boundary**: a slice captured before a child root was declared still carries that child path flat inside the parent shadow slice, so execute-revert answers
  `409 CROSS_ROOT_LEGACY_SLICE` (body adds `sliceCapturedAt` + `legacyRoots:[{rootId, path, declaredAt}]`, path relative to the slice's root) instead of writing into another root — the boundary is
  **derived** from `workspace_roots.created_at` (declaration instant) vs `run_checkpoints.captured_at` (no new column; equal instants fail closed as legacy), list/diff/preview stay readable, and the
  manual rescue path is documented in `plans/PLAN-0641-*/evidence/legacy-slice-rescue.md`; `GET .../checkpoints/blob?sliceRef=&path=` reads a slice file; `POST .../checkpoints/cleanup` requires
  `{acknowledge:true}` and clears CP rows only after Runtime cleanup succeeds. All are owned by `requireAccessibleWorkspace` (404 `WORKSPACE_NOT_FOUND`), and the Agent has no restore route.
- **Nested/exclusion semantics (PLAN-0641)**: 发现面 `GET .../nested-repos`（TTL 30 s、声明/改/删根即 evict）与 capture `nestedRepos[]`（本次 staging 清单，不落 durable）见上方路由表；execute-revert
  三个 409 门与字段见公共路由段（`NESTED_REPO_DIRTY` / `NESTED_REPO_UNCONFIRMED` / `CROSS_ROOT_LEGACY_SLICE` + `nestedRepoAffected[]` / `legacyRoots[]`）；静态排除按**根级 profile**分级（B3=(a)，默认
  且唯一、无 env/配置开关）：安全类（凭据与 `.xihe-*`/shadow/store 基建）恒生效，噪声类（`node_modules/`/`dist/`/`build/`/`.cache/`/`.tmp/`）仅主根生效、声明根交由其自身 `.gitignore`，capture 与
  restore planning 同 profile；storage/self walk 仍用主根表（self 为 explicit-only dev/灰度，D53-31）。
- **Retained workspace routes**: `GET /api/v1/workspaces/{workspaceId}/git-status` remains the user-repository side of the dual diff; `GET .../checkpoints/retention` keeps the fixed newest-50/30-day
  policy; `POST .../checkpoints/gc` returns Runtime sweep counts.
- **Trigger and safety**: capture occurs once at Run termination, during abnormal recovery, or for C0 materialization; unchanged trees do not create a slice. Restore previews list all paths that will
  be restored or deleted, mark `truncated` when bounded, require explicit type-change acknowledgement, and report concurrent-write `suspects`. Capture/restore use short locks; a restore does not block
  concurrent writes, so the risk remains visible in the preview/result.

## Tool Timeout Budget (PLAN-0308 M1)

- **per-call request**: `POST /api/v1/chat` accepts an optional `toolTimeouts` object (`{toolName: seconds}`) — the highest-priority input to the tool budget. Values are positive integer seconds, max
  600 (code constant); invalid or oversized values return `400 INVALID_REQUEST` naming the offending key (never silently clamped). The map participates in the idempotency request hash, so replaying a
  key with different timeouts is `409 IDEMPOTENCY_KEY_CONFLICT`, not a silent reuse.
- **CP → Agent delivery**: CP is the only timeout calculator; the run payload carries `toolWaits` (final per-tool Agent wait = budget + 4s), `toolWaitOrigins` (`per-call | config`), `systemToolWait`
  (single value covering all system tools), raw `toolTimeouts`, and `budgetCoverage` (`partial` when the tool→server cache was cold). The Agent only consumes these values (three judgments, no
  arithmetic).
- **CP → Runtime delivery**: `X-Xihe-Tool-Timeout-S` (Runtime budget) and `X-Xihe-Tool-Timeout-Origin` are set by CP alone; upstream same-name headers are stripped at ingress, and a validated inbound
  per-call header is stripped before forwarding. The same headers ride both the system/stdio and remote forward paths.
- **Agent → CP (per-call carrier)**: when the run payload has a per-call entry for the tool being called, the Agent attaches it as the inbound header `X-Xihe-Tool-Timeout-Per-Call`; CP validates it
  (positive integer ≤ 600, else `400`) and forwards with `valueOrigin=per-call`, which overrides each hop's own ENV.

## Agent Run Budget (PLAN-0492)

- **Config surface**: the `agent-runtime` domain carries `runMaxTurns` (one turn = one completed LLM call), `runMaxElapsedSeconds` (cumulative wall clock, paused during approval/human waits), and
  `runMaxTokens`, all writable at user/workspace scope; `runMaxTurnsCeiling` / `runMaxElapsedSecondsCeiling` / `runMaxTokensCeiling` are instance-only (`0` = no clamp) and the effective value is
  `ceiling > 0 ? min(value, ceiling) : value` (clamps log `run_budget_clamp`). Any value `0` disables that dimension (counted and reported, never stopping the run). Code defaults: turns 25/100,
  elapsed 600/3600, tokens 500000/1000000 (calibrated 2026-10-13 from real-provider runs, p95=25535 over 15 runs; PLAN-0492 `evidence/m0-token-calibration.md`).
- **Agent → CP (stream)**: an exhausted run emits one structured `error` event with `code=RUN_BUDGET_EXHAUSTED`, `dimension` (`turns | elapsed | tokens`), `retryable=false` and `outcome`; the Agent
  SSE mapping must carry `dimension` through (pinned by `tests/unit/test_chat_budget_error_sse.py`).
- **CP mapping**: the relay records the dimension in the durable terminal write (`errorDetail=budgetDimension=<dim>` and the run-history payload) and converges the run to `failed` (`partial` when
  assistant content already streamed); `terminalOutcome` stays the existing enum value `error`.
- **UI**: the assistant message renders the localized reason plus the resume hint; takeover is the ordinary send / Follow-up Queue path and never resumes the old run's graph state.
- **Delegation budget (PLAN-0630 M1)**: `agent_principals.delegation_policy` (V100, JSONB NULL, service-validated — no DB CHECK, same as `context_policy` / `hooks`) = `{maxCount >= 0, maxDepth >= 1}`;
  NULL means code defaults `8 / 3`; **maxCount = 0 disables delegation** (every spawn under this principal is refused, reason `delegation_disabled`, same `DELEGATION_LIMIT_EXCEEDED` envelope).
  Instance ceilings `delegationMaxCountCeiling` / `delegationMaxDepthCeiling` (`agent-runtime`, instance-only, `0` = no clamp; effective value = `min(policy, ceiling)`). Judged in CP, pre-persist,
  inside the parent Session+Run row locks: **budget root** = walk up the spawn edges, stop at the first non-spawn session (a fork counts as a root — it is a new authority root, so the walk must not
  test `kind IS NULL`); **depth** = root 0, +1 per spawn edge, refused when `depth > maxDepth`; **count** = spawn sessions in the root tree that have a non-terminal run, refused when
  `used >= maxCount` (a child's terminal run releases its slot). Only the ROOT subject's policy is read — a sub-agent's own limits are inert as a subagent. Human surface (PLAN-0655):
  `POST /api/v1/sessions/{sessionId}/delegation-spawn` creates a budgeted child Session from the UI (Idempotency-Key header, `201` = created, `202` = pending `ChatApproval` + `approvalRequestId` when
  SPAWN_AGENT sits in the ask set, replay after grant answers `201`; `403 AGENT_SPAWN_DENIED` on missing capability atom, `409 DELEGATION_LIMIT_EXCEEDED` incl. `delegation_disabled` for `maxCount=0`);
  `GET /api/v1/sessions/{sessionId}/delegation-usage` is the read-only budget view (`usedSessions/maxCount/currentDepth/maxDepth/policySource/disabled`) resolved at the SAME evaluation point as the
  gate. Refusals: `409 DELEGATION_LIMIT_EXCEEDED` (depth/count/disabled) and `409 DELEGATION_POLICY_INVALID` (unreadable stored policy or broken tree, fail-closed); one durable `agent_spawn_refused`
  audit row written **outside** the rolled-back transaction, no Session/run/participant row and no approval consumption. The delegation edge needs no new columns: it stays
  `sessions.{kind, spawned_from_session_id, spawned_from_run_id}` + `chat_runs.{waiting_on_run_id, waiting_tool_call_id}`.
- **Wake-chain depth (PLAN-0630 M1)**: the same `agent-runtime` domain carries `wakeChainMaxDepth` (default `3`, **instance-only**, `1`–`10`). It bounds the 0624 wake chain: user message = depth 0,
  the first woken agent = 1, and the next link beyond the limit is refused with a visible `wake_dispatch{outcome=chain_refused, reason=depth_exceeded}` event (no run is created). The same domain also
  carries the delegation ceilings `delegationMaxCountCeiling` / `delegationMaxDepthCeiling` (instance-only, `0` = no clamp). It is resolved without user/workspace context, which is why it is
  instance-only — a user/workspace value would be writable but never read.
- **Wake edge (PLAN-0630 M2 T1.7, V105)**: `chat_runs.parent_run_id` UUID NULL — the durable wake edge ("which run's output woke this run"), the only new column of PLAN-0630. No FK (same ruling as the
  V37/V52 carriers: no cascade through this edge), partial index `idx_chat_runs_parent_run`, and `ck_chat_runs_parent_run_not_self` fences the self-reference; longer cycles are path-scoped in CP and
  keyed on the session's default-TO principal (PLAN-0689 A7 removed `sessions.agent_principal_id`; same principal twice on the path ⇒ refuse), not in the DB. Historical rows keep NULL = root
  (no backfill). Spawn runs do NOT write this column — their parent edge is already `waiting_on_run_id`, and writing one fact into two columns would be a second source of truth. Walk semantics
  (PLAN-0630 M2/M3): chain depth is **never persisted** — each derivation walks the edge in place (≤ 10 hops, D30-03/D30-05); a missing ancestor row (session physically deleted) refuses the derivation
  fail-closed with `ancestor_missing` instead of treating the orphan as a new root (D30-08).
- **Route surface**: no new HTTP route; the existing `POST /api/v1/chat` and session SSE carry the behavior.
  Error code enum in `spec/protocol/http/openapi.yaml` is not closed (free-form string), so no schema change is required.

## Agent Run Loop Guard (PLAN-0493)

- **Config surface**: the `agent-runtime` domain carries `loopRepeatWarn` / `loopRepeatRefuse` / `loopRepeatEscalate` (2/3/5), `loopErrorRunWarn` / `loopErrorRunEscalate` (3/5), `loopStaleResultWarn`
  / `loopStaleResultEscalate` (2/5) and `loopWindowSize` (20), all writable at user/workspace scope; `loopRepeatEscalateCeiling` / `loopErrorRunEscalateCeiling` / `loopStaleResultEscalateCeiling` /
  `loopWindowSizeCeiling` (10/10/10/50, `0` = no clamp) are instance-only, and `loopExemptTools` (JSON text array, wildcard-free names, maxItems 64) appends to the irremovable builtin exempt list
  (polls/probes) — invalid values fall back to builtin with a log. Defaults were calibrated against real-provider observation on 2026-10-13 and kept (PLAN-0493 `evidence/m0-observed-repeats.md`).
- **Agent → CP (stream)**: an escalated run emits one structured `error` event with `code=RUN_NO_PROGRESS`, `signal` (`repeat | error | stale`), `retryable=false` and `outcome`, through the same pipe
  as the budget code; tier-1 refuses reject the single call and keep the run alive (identity facts never cross the wire).
- **CP mapping**: the relay converges the run to `failed` (`partial` when assistant content already streamed); the trigger fact stays on `errorCode` (no `errorDetail` payload).
  `GET /api/v1/chat/runs/{id}` exposes the free-form `errorCode` alongside `terminalOutcome` (parity with the session runs list) so reconnect/recovery surfaces can present the reason.
- **UI**: content-bearing failures render the localized reason on the message error box; zero-content stops present a failed-state recovery banner with the reason plus the ordinary-send takeover hint
  (the Follow-up Queue path, never resuming the old graph state).
- **Route surface**: no new HTTP route; the existing `POST /api/v1/chat`, session SSE and `GET /chat/runs/{id}` carry the behavior. `openapi.yaml` `errorCode` stays a free-form string (no schema
  change required, same ruling as PLAN-0492).

## Session Participants (PLAN-0623 M1a — implemented: CRUD + capabilities + soft disable; chat targets use `toParticipantIds`)

- **Data model (V92)**: `session_participants` (R2 polymorphic `(principal_kind, principal_id)` with **no FK** on the polymorphic side — `role_bindings(subject_type, subject_id)` precedent),
  `UNIQUE(session_id, principal_kind, principal_id)`, `UNIQUE(session_id, order_index)` (R4: 10/20/30…, deletes leave gaps), enum CHECKs (
  current `role` is `MEMBER`/`GUARD` only — `OWNER` is derived from `sessions.user_id`, never stored; the legacy single-value role and its partial unique index
  were removed by V295/task-2197; `wake_policy` ALL_MESSAGES/MENTION; `respond_policy` ALWAYS/WHEN_MENTIONED/JUDGE/MUTED with JUDGE reserved for 0624).
- **No `cap_snapshot` column** (Lead ruling 2026-11-02): the cap stays live-only via `resolveCapFor(principalId, workspaceId)`; a participant-level snapshot would be a second source of truth.
  `SessionParticipantsMigrationTest` asserts the column is absent.
- **`session_participant_cursors`** (R7): `(participant_id, last_read_event_seq, updated_at)` — `mention_count` is **not** a column (V112 dropped it; unread is derived, see M5-A below) — FK CASCADE
  from the participant; **read-only in 0623** — the server advances the pointer off the event stream, client reporting lands in 0624.
- **`chat_runs.agent_principal_id`** (R1): the run's responder, `UUID NULL` + FK `agent_principals(id) ON DELETE RESTRICT`; legacy runs stay NULL (the migration invents nothing). Exposed read-only on
  `ChatRunResponse.agentPrincipalId`.
- **`agent_principals.context_policy` JSONB NULL** (D23-20): assembly policy (compaction thresholds / retained-recent window / summary emphasis) belongs to the agent subject. PLAN-0630 M1 adds a
  second instance of the same D23-20 judgement: `agent_principals.delegation_policy` JSONB NULL (V100) carries the delegation budget `{maxCount, maxDepth}` — a subject column, not a config key, with
  the two `agent-runtime` ceiling keys as the instance-level rails. It is a **column, not a `context-policy` config-domain key**, so the instance/user/workspace layering is untouched.
- **Historical backfill semantics (V92)**: sessions that had a non-null `sessions.agent_principal_id`
  (the column was later dropped by V133, PLAN-0689 A7) got exactly one participant row (`order_index=10`, R3
  defaults `ALL_MESSAGES`/`ALWAYS`) plus a cursor starting at `MAX(context_events.sequence)` (history counts as read); principal-null sessions stay empty.
  V295 converted that legacy row to `MEMBER` and kept `delivery_defaults=['to']`; it is now removable/transferable like any other member.
- **Routes (implemented M1a)**: `GET` returns `{participants:[…], capabilities:{view,manage,mention}}` (`manage` = Session owner || `MANAGE_WORKSPACE_AGENTS`; no new catalog atom, no V93);
  `POST/PATCH` return `SessionParticipantView` (AGENT-only `displayName`/`defaultModelProvider`/`defaultModelName`/`source`, HUMAN keeps them null; `displayName` = AGENT 的 `agent_principals.name` /
HUMAN 的账号 `username`（PLAN-0684/该裁定：V82 起 NOT NULL 的唯一显示源，`name` 与 email 不再参与投影，缺失时 null 而非 UUID）、每行 `selfOwned`（能否代发，与 `capabilities.speakAs`
    同一判定）、 <!-- D-183 -->
  `readCursor` is `null` until a cursor row exists); `DELETE` is a **soft disable (D23-26)** — `disabled_at` set, row + `order_index` + cursor kept, GET still returns it, second DELETE is an
  idempotent 204. `POST /api/v1/chat` no longer accepts `asParticipantId` (task-1864): sends address recipients with `toParticipantIds`; an absent field means the Session default TO set,
  an explicit `[]` is message-only, each selected AGENT gets its own run, and HUMAN targets are notify-only. The participant-view SSE query still uses `asParticipantId`.
  Shapes remain `SessionParticipantView` / `SessionParticipantListResponse` / `SessionParticipantCreateRequest` / `SessionParticipantUpdateRequest`.
  Error codes: `PARTICIPANT_ALREADY_EXISTS`, `PARTICIPANT_ORDER_CONFLICT`.
- **Deferred on purpose**: `chat_runs.context_snapshot_seq` (no consumer yet, M1b).
- **Cursor routes and derived unread (PLAN-0660 M5-A)**: `PATCH /api/v1/sessions/{sessionId}/participants/{participantId}/cursor` with body `{lastReadEventSeq}` — **advance-only** (`max(现值, 请求值)`
  ), **clamped** to the Session's current max `context_events.sequence`, and **self-only** (HUMAN row whose `principal_id` is the caller; otherwise **403 `CURSOR_SELF_ONLY`**; unknown
  session/participant → 404 `SESSION_NOT_FOUND` / `PARTICIPANT_NOT_FOUND`). Response = the `CursorView` shape (`lastReadEventSeq` / `mentionCount` / `updatedAt`). `V112` **dropped**
  `session_participant_cursors.mention_count`; `readCursor.mentionCount` is now **derived** — count of `context_events` rows with `event_type='wake_dispatch'`, `payload->>'outcome'='notify'`,
  `payload->>'participantId'=<participant>`, `sequence > last_read_event_seq` — computed in one statement per roster (no N+1). The two former write points (`WakeDispatchService.notifyHuman`,
  `WakeFanOutService.notifyObserver`) no longer touch a cursor. Contract: `spec/session/user-channel.md` §2/§3.
- **User questions (PLAN-0660 M5-B T5.10)**: three **public** routes, user Bearer, **no workspace context** (same shape as `GET /api/v1/user-events`).
  - `GET /api/v1/user-questions?state=pending&limit=` → `{items, pendingCount}`。**addressee-only**：只返回 `addressee_user_id = 调用者` 的行（不是"我能看到的会话里的所有问题"），`pendingCount` 与
    `items` **同过滤条件**（徽标与列表不可能不一致，且计数是派生值、不落计数器）；`state` 目前只接受 `pending`（其余 → 400 `INVALID_REQUEST`，不静默忽略）；`limit` 缺省 20、`>100` 按 **clamp** 处理、
    `<1` → 400。
  - `GET /api/v1/user-questions/{id}`：addressee，**或**会话可见者（`SessionReadAccess` PLAN-0668 D1/D1b 判据：会话 owner / 已启用的受邀 HUMAN 参与者）——两者拿**同一投影**（契约无字段级差异，差异只在
    作答权）；其余一律 **404 `QUESTION_NOT_FOUND`**，**无 403 分支**，且非 UUID 的 id 也是 404（不做"格式错 vs 不存在"的预言机）。
  - `POST /api/v1/user-questions/{id}/answer`：**仅 addressee**，体 `{answer}`。可见性判定**先于**正文校验（非 addressee 即使体为空/非法也恒 404，不能当校验预言机）；addressee 空/纯空白 → 400
    `INVALID_REQUEST`。成功返回**结案投影**（`state=answered` + `settledAt`），非 204；冲突码原样：`409 QUESTION_ALREADY_SETTLED` / `409 QUESTION_EXPIRED`；`502 AGENT_QUESTION_DELIVERY_FAILED` 表示回
    传失败——**行保持 `pending`**（fail-closed，可重试）。
  - 契约：`spec/session/user-channel.md` §5/§6；CP→Agent 回传见上表 `POST /internal/v1/agent/user-question/respond`。
- **Root-run gate（PLAN-0660 T5.16，LD-16=A；T5.25 同批补录）**: 只有 **root run** 可问，两道门——
  - **CP relay 门**（`UserQuestionService.recordPending`，按 `chat_runs.parent_run_id` 判）：子 run → `409 SUBAGENT_QUESTION_REFUSED`；同 run 已有 live approval → `409 QUESTION_APPROVAL_PENDING`；同
    run 已有未决问句 → `409 QUESTION_ALREADY_PENDING`；未知 run / 所有权不符 → `502 AGENT_EVENT_ID_MISMATCH`。被拒一律**不落行、不推 hint、不破流**，只记 CP 日志（`run_question_refused` /
    `run_question_relay_refused`）。
  - **CP→Agent 派发体**（`/internal/v1/agent/chat`，加法可选键）：子 run 带 `parentRunId`（= 父 runId，与 `chat_runs.parent_run_id` 同值），**root run 不带该键**；旧 CP 不发送该键 ⇒ 读取保持加法语义。
  - **Agent 前置门**：`ask_user` 看到非空 `parentRunId` 时在发 `session_question_asked` **之前**返回 `code=SUBAGENT_QUESTION_REFUSED` 的 `error` 结果——不产事件、不进入等待（避免白等一小时 ceiling），
    且不会出现「事件有、行没有」。CP 同码拒绝是兜底。

## Wake and Judge policies (PLAN-0624 M0, data + audit ground)

- **V93 data model**: `session_participants.wake_policy` gains `SCHEDULE` with per-participant `wake_config` JSONB (`intervalSeconds` required; `jitterSeconds`/`maxConcurrent` optional — defaults per
  Q4); `chat_runs.trigger_source TEXT NOT NULL DEFAULT 'user'` with CHECK `{user, mention, schedule, judge, guard, chain}` (G-24; pre-V93 runs read as `user`).
- **`judge_decisions` audit table** (G-15, the only new table of 0624): one row per judge invocation **including failures** (Q2 fail-closed silence must stay visible); `run_id` nullable +
  `ON DELETE SET NULL` (audit outlives the run), `trigger_source` column (trigger path recoverable even when run_id is null), prompt/completion tokens split (Q6 cost-verification input), `outcome` +
  `error` (`succeeded|failed|timeout|throttled`). `input_window` stores the window **description** (seq ranges + summary reference + duty-template version) — never raw messages; `verdict` is the
  judge's raw output (conclusion + reason + mentioned participant ids; mention extraction is an M4 consumer, content shape not validated in M0).
- **Write-only audit**: `judge_decisions` has no query endpoint in 0624 (audit is written, not read; queries land in a later plan). `ChatRunResponse.triggerSource` is the only read surface of this
  batch.
- **Not in this batch**: judge executor (M1), scheduler with jitter/concurrency ceiling (M2), serial @-fan-out (M4), UI/CLI.
- **Wake chain (delivered)**: depth 3 (configurable since PLAN-0630 M1 — see the `wakeChainMaxDepth` entry above), path-scoped cycle detection, and `wake_dispatch{outcome=chain_refused, reason=…}`
  refusals that never create a run. `reason` vocabulary (all under the single `wake_chain_refused` name — zero new event names, PLAN-0630 V12): `cycle` / `depth_exceeded` / `ancestor_missing` /
  `delegation_limit_exceeded` / `tree_broken` / `duplicate` / `parent_invalid` / `root_principal_missing` / `policy_unreadable`; diagnostic context rides the separate `detail=` field, never the reason
token. This vocabulary is chain-admission only. A second, upstream refusal source exists beside it (该任务): when the assistant text carries an `@` token the roster cannot resolve, the chain
    path <!-- task-63 -->
  writes one `wake_dispatch{outcome=refused, reason=mention_unresolved, participantId="", parentRunId=<the run whose output carried the token>}` row per token and wakes nobody (the token is never
  handed to chain admission, so it is NOT one of the `wake_chain_refused` reasons above) — before that the token was dropped in silence, which made "I named someone and nothing happened" unreadable.
  No new event name, outcome value, counter field or route: `spec/session/chat-session.md` §7「不扩契约」 is exactly the rule this rides, and the raw token text is never copied into the payload
  (untrusted model output; `parentRunId` points at the durable assistant message).

## Judge decision (PLAN-0624 M1, internal route)

- POST /internal/v1/agent/judge/decide（service Bearer，沿用现有一次性 lease 模式）：CP 装配 Q1 输入窗口 + 一次性 judgeCredentialLease；Agent 兑换租约（凭证不入请求体）后经共享 ApiSender 发 1 次
  completion（OpenAI 兼容形态，Q6 探测假设 H1；若证伪仅换本端点 adapter），返回 {verdictText, promptTokens, completionTokens, latencyMs}（provider 未报的计量为 null，不合成 0）；失败走 Problem
  Details，CP 侧 fail-closed 落 judge_decisions。CP→Agent 契约固定，模型线形态不泄漏到 CP 的 JudgeModelClient 接缝。路由契约行见 HTTP Routes 表 Agent 段（PLAN-0763 补齐）；实现与调用方见该行。
