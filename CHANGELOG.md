# Changelog

## Versioning

The UI, Control Plane, Agent, and Runtime version independently; each manifest is
the single authority. Add unreleased changes under `[Unreleased]`, then move them
to a dated `[x.y.z]` section at release time.

The bump checklist and the shared identity endpoint (`GET /api/v1/version`) are
documented in DEV-002 §7.

## [Unreleased]

### Added

#### 会话、运行与审批

- 会话级 Follow-up 队列：每个 Session 一条持久 FIFO，容量 5；完成或撤回后释放名额。
- Follow-up API：`GET/POST/DELETE /api/v1/sessions/{sessionId}/follow-ups` 与
  `POST .../continue`；新建入队返回 202，幂等重放返回 200。
- 队列推进：父 Run 成功、部分成功或失败后自动续跑下一项；父 Run 取消或
  ambiguous 时整队暂停。
- 已 admission 的 ambiguous 子 Run 不重放；附件与分支归属在 admission 时重验，
  失效即暂停队列。
- 普通 Chat 在队列未清空时返回 409 `FOLLOW_UP_QUEUE_NOT_EMPTY`；删除意图期间
  队列变更与普通 Chat 返回 409 `SESSION_DELETING`。
- 跨用户、跨工作区或跨租户访问 Follow-up 返回 404 `SESSION_NOT_FOUND`。
- UI 新增 Follow-up 队列面板与显式「排队」按钮；刷新后从 snapshot 恢复列表与状态。
- Run 取消：`POST /api/v1/chat/runs/{runId}/cancel`，run 进入 `cancelling`；
  聊天输入区提供停止按钮。
- Run 恢复：`GET /api/v1/chat/runs/{runId}` 返回 run 状态与活跃审批；
  UI 显示「已恢复 / 已取消 / 请重试」三态横幅。
- 刷新后待决审批可继续 approve/reject；关闭审批弹窗不自动 reject。
- 审批错误语义：不存在 404 `APPROVAL_NOT_FOUND`；决策进行中或冲突 409；
  过期 410 `APPROVAL_EXPIRED`；`dispatch_unknown` 可显式重试。
- CP 重启恢复：可恢复的 `awaiting_approval` 继续；不可恢复的活跃 run 标记
  `ambiguous`，错误码 `CP_RESTARTED`。
- 会话删除：先取消该会话全部非终态 run，最多等待 2s 终态投递，再执行删除；
  成功后发送 SSE `complete` 并关闭订阅。
- CP 健康检查每 10s 轮询 Agent / Runtime；连续 3 次失败熔断，30s 后
  half-open 探测。
- Agent 不可用时 chat 请求进入暂存队列，TTL 60s；恢复后自动 drain 重发。

#### 上下文、模板与用量

- 上下文源：每 run 前置刷新 `AGENTS.md`；`GET /api/v1/context/{sessionId}/sources`
  返回元信息，不含正文；SSE `context_sources_changed` 触发 UI 提示。
- 上下文预算：`model-config` 的 `maxInputTokens`、`pruneWindowChars`、
  `recoveryBand`、`maxConsecutiveIneffective`、`agentsMdMaxBytes`、`envMaxBytes`
  均可配置；未设置时使用代码默认值。
- 自动压缩：达到模型窗口 70% 时触发；超窗时 `CONTEXT_OVERFLOW` 至多重试一次；
  prune 写事件墓碑，压缩熔断在连续无效后暂停重试。
- 手动压缩：`POST /api/v1/sessions/{sessionId}/compact`；必须带 `branchId`，
  活跃 run 期间返回 409 `BRANCH_LOCK`。
- API 请求模板：组件清单跟随模板修订；Session 通过
  `PATCH /api/v1/sessions/{sessionId}/api-request-template` 钉住
  layer / templateId / version；run admission 复制模板快照。
- 摘要提供方：`model-config` 的 `summaryProvider` 默认 `rule`，
  `summaryModel` 可选，`summaryTimeoutMs` 默认 15000ms；`llm` 为显式选项，
  失败自动回退规则式并记录 `fallbackReason`。
- 用量与成本：usage 事件带 `model`；CP 在 run 终态按 `pricing` 域的
  每百万 token 输入/输出单价计算一次成本；未映射时 `cost=null` 并告警，不写 0。
- UI 会话信息区显示输入/输出 token、成本或「未映射」、source 徽章。
- 诊断回灌：失败命令的 `path:line[:col]: message` 被解析、去重并限量回灌；
  工具卡片有诊断时展开前 3 条与总数，原文回退默认折叠。
- 任务连续性：TaskPlan / todo / question 事件持久化；run usage 记录
  输入/输出/总 token、轮次、工具调用数、耗时与成本。

#### 工作区与运行时

- 工作区创建接受可选 `profile`（`strict` / `coding` / `isolated`）与
  `image`（`xihe/workspace:latest`）；非法值返回 400 `INVALID_PROFILE` /
  `INVALID_IMAGE`。
- `POST /api/v1/workspaces/{id}/materialize` 异步触发物化并返回 202；
  归属校验失败 404，Runtime 不可达 502。
- 工作区 UI：创建与设置弹窗、改名/删除二次确认；文件树与右键菜单；
  移动端文件树 Sheet、聊天 Sheet 与全屏弹窗；环境五态、恢复说明、手动刷新与
  Prepare。
- 工作区生命周期：Runtime 使用 `creating/ready/paused/stopped/failed/destroying`
  六态；destroy 期间迟到请求返回 409 `WORKSPACE_DESTROYING`；空闲回收三档。
- 工作区删除：Runtime 清理在提交后 best-effort，失败只记日志。
- Runtime 工作区工具按请求走 Docker exec；strict profile 使用
  `network_mode=none` 与 `readonly_rootfs`；`--oneshot` 以 stdin 单帧进、
  stdout 单帧出。
- 后台 job 使用 `/tmp/xihe-jobs` 状态文件；TTL 15 分钟，最多 100 个，
  输出上限 1MiB；取消按 SIGTERM → 3s → SIGKILL → 校验四阶段执行。
- 文件写入经 openat2 的 `RESOLVE_BENEATH`、`RESOLVE_NO_SYMLINKS`、
  `RESOLVE_NO_MAGICLINKS` 与 `RESOLVE_NO_XDEV`；二进制写入走
  `POST /api/v1/workspaces/{workspaceId}/files/upload` 的 FormData 通道。
- `apply_patch` 支持多文件两阶段原子写入；UI DiffViewer 支持 unified diff 与
  Monaco 两种模式。

#### MCP 与工具

- MCP 服务器状态：`GET /api/v1/workspaces/{workspaceId}/mcp/servers`；错误表为
  404 `WORKSPACE_NOT_FOUND`、409 `WORKSPACE_DESTROYING` / `WORKSPACE_BUSY`、
  503 `WORKSPACE_MATERIALIZATION_FAILED`、502 `RUNTIME_UNAVAILABLE`。
- 工作区设置页展示 stdio MCP 服务器列表：配置与运行时快照合并、五态徽章、
  「无记录」行、失败原因、30s 轮询，页面不可见时暂停。
- 工作区 Job API：`GET/POST /api/v1/workspaces/{workspaceId}/jobs`、
  `GET .../{jobId}/output`、`POST .../{jobId}/cancel`。
- Job 输出分页默认 64KiB、上限 1MiB，游标落在 UTF-8 边界；错误包括
  404 `JOB_ARCHIVE_NOT_FOUND`、`JOB_OUTPUT_LOST`、`JOB_OUTPUT_EXPIRED`；
  取消未确认返回 502 `JOB_CANCEL_UNCONFIRMED`。
- 取消 job 不等于取消 run；job 卡片刷新后可重建并分页续看，取消按钮带二次确认、
  pending 与未确认反馈。
- Remote MCP OAuth：Authorization Code + PKCE；CP 回调保存加密凭据；Agent 只连
  CP 逻辑端点；401 经 CP broker 刷新一次；`requestState` 带 TTL 且一次性消费。
- OAuth token broker：按 user/workspace/server 缓存，TTL 取
  `clamp(expires_in − 60, 0, 300)` 秒；同键刷新单飞；轮换在凭据行锁内串行。
- OAuth 错误：401 `OAUTH_REAUTH_REQUIRED`、503 `OAUTH_TOKEN_UNAVAILABLE`；
  撤销时本地终态、缓存失效，并 best-effort 调用 RFC 7009。
- stdio MCP 改为按 `(workspace, serverId)` 的长驻 `exec attach` 会话；
  状态机、3 次重试与退避、`MCP_SESSION_BUSY` 单飞；不再使用 HTTP bridge 或
  39001 端口。
- 工具面：带 `workspace_id` 的请求按需发现并注入 MCP 工具；纯 chat 只保留
  审批与图片工具；缺 workspace 的 MCP 初始化显式失败。
- Remote MCP 路由：系统 server 走 `POST /api/v1/mcp`，stdio 走
  `/internal/v1/runtime/workspaces/{workspaceId}/mcp/stdio/{serverId}`，remote 走
  `/internal/v1/runtime/remote-mcp/{workspaceId}/{serverId}/call`；`no-auth`
  公开 server 跳过 broker；工具名冲突只给新者加前缀，别名落盘。
- 工具能力门：provider catalog 提供 per-API-type `tools` 与 provider 级
  `supports.toolsPartial`；当前 `catalogRevision` 为 v3；不支持的 apiType 在
  dispatch 前失败，错误码 `LLM_TOOL_ROUTE_UNSUPPORTED`，SSE 返回 200 + `error`。
- 用户直连 MCP mutation 不要求 Agent 审批，并记 Ledger `actorType=user`、
  `kind=tool_call`；`web_fetch` auto-allow；`INTERNAL_ONLY` 工具不上 Gateway。

#### UI 与客户端

- Chat SSE 使用会话级持久连接：`done` 只结束当前 run，不关闭 SSE；
  heartbeat 15s；重连单飞；token 逐段渲染。
- `POST /api/v1/chat` 是唯一提交入口；缺少活跃订阅 409
  `SSE_SUBSCRIPTION_REQUIRED`；并发超限 409 `CHAT_IN_PROGRESS`；
  Agent 熔断返回 `AGENT_CIRCUIT_OPEN`。
- 附件链路：批量上传、前端白名单与大小校验、自动发送、历史消息加载、附件删除；
  通用 `FileUpload.vue` 支持选择与拖拽。
- Markdown 支持 CommonMark + GFM、`<think>` 折叠块与行内 citation。
- MessageScroller 组件族支持锚定、自动跟随、预加载保持、消息级跳转与可见性追踪；
  打开聊天默认滚到 `last-anchor`。
- 模型选择器使用 reka-ui `Combobox` + `Collapsible`，值采用 `provider/model`，
  支持搜索、分组、收藏置顶、feature tags 与 context window。
- 输入区改为圆角卡片，textarea 使用 `field-sizing: content` 自适应高度，
  焦点环画在容器上。
- 移动端使用侧栏抽屉与移动 IA；聊天、文件树与全屏弹窗各有移动入口。
- 空聊天状态显示欢迎消息与建议提示卡片。

#### 安全与契约

- 公开 API 统一 `/api/v1`、服务间统一 `/internal/v1`；统一 Bearer、camelCase
  与 Problem Details，MCP / OAuth 协议字段保持原样。
- Chat SSE 使用 `Authorization` header 鉴权，token 不再出现在 URL query。
- 服务端日志统一脱敏 token、JWT、Bearer 与 PEM；`X-Request-Id` 贯通
  CP / Runtime / Agent。

### Changed

#### 破坏性变更

- policy rules 裁决与 `/api/v1/policy/rules` CRUD 退役；授权改为 grant 查表，
  审批触发由 `approval-policy` 的 ask 清单决定；`/api/v1/policy/domains` 与
  ToolFace 分类保留。
- 独立 `context-templates` 写入面退役；写请求返回 410
  `CONTEXT_TEMPLATE_CONFIG_RETIRED`；上下文组件归属 API 请求模板修订。
- 数据库 Schema 由 Flyway 单一管理，基线为 `V1__baseline_schema.sql`、
  `V2__baseline_seed.sql` 与后续增量迁移；旧本地数据库需
  `mise run dev:reset -- -Reset` 重建，不复用旧结构。
- 工作区删除接口恒返回 204，移除非文档化的 502；数据库逻辑删除为权威。
- stdio MCP 从容器内 HTTP bridge 改为长驻 `exec attach`；daemon HTTP 与
  39001 端口发布删除。
- Runtime 工作区执行改为 per-request Docker exec；host fs fallback、
  `container_addr` HTTP 路径与 instance token 删除。
- Provider catalog 当前 `catalogRevision` 为 v3；客户端需读取
  `supports.tools`、`supports.toolsPartial` 与 per-API-type capability。
- Session 模板绑定路由改为 `PATCH /api/v1/sessions/{sessionId}/api-request-template`；
  `layer`、`templateId`、`version` 必须同时提供，缺一返回 400 `INVALID_REQUEST`。
- Job API 收敛到 `/api/v1/workspaces/{workspaceId}/jobs`；旧
  `/api/v1/operations/items/{itemId}/job-output` 与 `/cancel` 退役。
- MiMo 使用原生 `xiaomi_mimo` 路由，带工具时不再自动切 OpenAI 兼容路由；
  OpenAI 兼容路由缺 `baseUrl` 直接失败，不回落到默认端点，错误码
  `LLM_BASE_URL_MISSING`。

#### 默认值与行为

- `approval-policy.askActionClasses` 控制要问的 actionClass；默认清单为
  `write`、`exec`、`delete`、`network`、`CREATE_ACCOUNT`、`CREATE_TEMPLATE`、
  `MANAGE_WORKSPACE_AGENTS`、`SPAWN_AGENT`。
- `askActionClasses` 行为：在册 + `mode=manual` 弹审批；在册 + `mode=auto`
  放行并记 `allowed_by`；不在册在授权通过后直过；缺配置用默认清单，
  显式空数组表示什么都不问。
- 摘要默认从 `llm` 改为 `rule`；`llm` 仍可显式启用，失败自动回退规则式。
- 设置页配置面板改为 schema 驱动：数据库为空时仍渲染全部字段。
- Agent 配置送达：非必需域瞬断保留上一份有效值并上报 `degraded`；
  用户层 `embedding` / `rag` / `agent-runtime` 覆盖随 run payload 送达。

### Fixed

#### 会话与运行

- 压缩缩容失败时保留 `[Constraints]`，并 carry-forward 上一轮约束，
  不再静默丢约束。
- Guidance 终态互斥：consume 与 run 终态用条件更新判定；终态 consume 返回
  409 `GUIDANCE_ALREADY_TERMINAL_EXPIRED`，重复 consume 返回 200；
  非属主 replay 返回 403 且不回记录字段。
- 取消 run 不再绕过待决审批清理，已取消 run 不再残留在 `get_pending()`。
- 审批状态机补齐 `waiting_for_approval` → `completed/failed`；中继流中断改为
  ambiguous 收尾，保持可恢复。
- 流活性：心跳、工具、审批与状态事件都参与判活；连续 30s 无事件才算静默，
  长工具调用不再误报 `AGENT_TIMEOUT(ambiguous)`。
- 物化增加总时限，超时标记 failed 并署名，不再无限停留 `materializing`。
- Agent 配置就绪读取 `status` 而非失效键。
- Agent 崩溃后可通过 `XIHE_RECOVER_SESSION_IDS` 从 CP Event Store 重放并重建会话。

#### 工作区与文件

- 工作区文件点击自动打开编辑器辅助面板。
- 文件树加载竞态修复：进行中的加载不再吞掉变更后的刷新。
- 目录判定使用 API `type` 字段；创建/删除等待真实结果后再提示，消除假成功。
- 二进制上传走 FormData，PNG/字体不再经 UTF-8 损坏；`splitPdf` 无路由时
  fail-closed 显式报错。
- Runtime 配置轮询失败不再被当作空配置而停掉在跑 bridge；启动前按 pid 文件
  终止残留 bridge，避免孤儿进程与 pid 覆盖。
- CP→Runtime 调用增加 connect 2s / read 10s 超时，Runtime 半死不再悬挂请求线程。

#### MCP、认证与工具

- OAuth 刷新竞态修复：同键单飞、凭据行锁内轮换、撤销代数防止旧刷新复活。
- stdio job 结果字段序列化补全，`get/list_background_process` 不再缺字段。
- 只读 `read_file_range` 接通沙盒二进制实现，修复文本重复实现与硬编码
  `is_binary:false` 的漂移。
- `write_file_binary` 死配置从 Policy / Proxy / Agent 三处清理。
- Gateway 工具 registry 与 Runtime 实际工具对齐；`apply_patch` 等内部工具
  保留审批但不暴露到 Gateway。

#### 聊天与 UI

- 长回复不再卡在首个字符；真实流式使用 `streaming=True`，按 token 更新。
- 未认证时登录页不再请求配置接口，消除 401 循环刷新。
- 401 时若已在 `/login` 或 `/register`，不再重复跳转，消除认证路由死循环。
- Shiki 异步高亮未完成或失败时回退显示原始代码，不再出现空代码块。
- 模型选择器始终显示当前生效模型，与 SSE 请求的 `model` 字段一致。
- SSE 未建立时发送消息不再永久停在「Thinking...」，提示错误并恢复可发送状态。
- 流式回复中的代码高亮与数学公式不再闪烁。
- `done` 丢失时 30s 超时降级，不再永久等待。
- 消息气泡间距收紧；时间戳与操作栏绝对定位，不再占用行高。
- Toast 增加去重与数量上限。
- 运输层重试错误不再反复弹出 `Failed to fetch`。

### Removed

- `/api/v1/policy/rules` 的 list/create/conflicts/delete 路由与 permission-rules UI。
- 独立 `context-templates` 配置写入面。
- stdio MCP 的容器内 HTTP bridge、daemon HTTP 与 39001 端口发布。
- Runtime 的 host fs fallback、`container_addr` HTTP 路径与 instance token。
- 旧 `/api/v1/operations/items/{itemId}/job-output` 与 `/cancel` 路由。
- 旧的 sentinel 自动滚动实现。
- 旧的自定义 Toast 方案与 `src/styles/variables.css`。

## [0.1.0] — 2026-10-21

### Added

- 初始版本基线：四个模块保持 `0.1.0`，建立 manifest 单一派生、
  `GET /api/v1/version` 身份面与 bump 校验；本条目不改变任何模块版本号。
