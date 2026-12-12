# 共享任务板与 steer 通道（team-tasks / steers）

两张面：读 = 任务板只读投影，写 = steer 复用既有 Follow-up 队列。
本文件是这两张面的词汇与语义权威。
`spec/protocol/http/openapi.yaml` 与 `docs/api/inventory.md` 登记同一组路由；
路由的机器判据在 CP 侧（`RouteContractParityTest`）。

## 1 任务板读面（GET /api/v1/sessions/{sessionId}/team-tasks）

- **板 = 树，不是会话**。板键是树根会话（`team_root_session_id`），每次读由
  `DelegationChainWalker.walkFromSession` 重算；行上存的是写时快照。
  同一棵树的任意会话 id 都能定位到同一块板。
- **只读**。这条面没有任何写路由。
  claim / complete / reopen / move / reassign 全部走 agent 工具面
  （`team_task_*`，原子 `TEAM_TASK_MANAGE`）与既有命令原语；不设 UI 第二写入口。
- **可读者 = 树根会话的人类 owner**。树成员是 agent principal，它们用工具面，
  不用这张 HTTP 口；非 owner 回 `403 TEAM_TASK_FORBIDDEN`。
  理由：板会点名每个 teammate 的任务，读者面就等于全队工作明细。
- **墓碑随行**。`status=deleted` 行照常出现在投影里，由客户端再挡一层并计数
  （服务端过滤过、客户端再挡一层，挡了要说明）。服务端不替客户端做「看不见」的决定。
- **两个派生字段**（`ready` / `writeScopeWarnings`）由 CP 算，客户端不自己推：
  - `ready` = 不是终态（completed/deleted 则恒 false）且 `blockedBy` 里没有未完成的行
  - `writeScopeWarnings` = 与本行 `writeScopes` 有路径前缀重叠的非终态行，文案带 `task-<n>`
- **writeScopes 原文不出服务端**：投影里只有派生 warning，advisory 面的存储形态不是 wire 契约。
- **无分页**（单投影全量，最多数百行）。加页是新增面，不是留白。
- **不引入 `team_id`**。团队 = 以 root session 为根的 session tree；
  同一棵树用 `DelegationChainWalker` 的 root 判定，spawn 复用、delegation budget
  与任务板共享这一事实。
- **跨子会话通信独立**：走 inter-session message，不并入任务板，也不把 handoff 扩成通用消息。
  Agent 读写面走 `GET/POST /internal/v1/chat/runs/{runId}/inter-session-messages`
  （显式拉入为 `POST .../{messageId}/inject`）；由 run、workspace、owner 与 root tree 校验，
  目标 Session 必须对当前用户可读。不新增 `/api/v1/sessions/**` 的消息读写路由。

## 2 任务写面（agent 工具 `team_task_create` / `list` / `get` / `update`）

- **一个原子四个面**：全部映射 `TEAM_TASK_MANAGE`（`ToolFaceRegistry`），
  不进 `AGENT_FORBIDDEN_ATOMS`（teammate 是 agent principal，claim/complete 是它的本职）。
- **advisory CAS**：每次变更带 `expectedRevision`，落库是 `WHERE revision = :expected`
  的守卫更新；0 行受影响则 `409 TEAM_TASK_CONFLICT`（行是裁判，不信调用方的读快照）。
  `revision` 单调 +1。
- **没有租约、没有过期**（不做 leased claim 形状）。claim 只在「行未被占」时成立。
- **行本地授权**（原子之外的第二层，都是关系判定，不做角色名特判）：
  - `claim`：行必须未被占
  - `complete` / `reopen` / `move` / `update_details`：调用者会话就是 owner
  - `reassign`：只允许 creating session，且该会话仍须走回本板 root；
    目标须是同树会话（walker 复核），否则 `409 TEAM_TASK_INVALID_TARGET`
- **`blockedBy` 无环**：自指与传递闭包都拒（`409 TEAM_TASK_CYCLE`）；
  引用不存在的行 `404 TEAM_TASK_NOT_FOUND`（不静默丢依赖）。
- **deleted 是墓碑**：除 `reopen` 外一律不可变。板不物理删行。

## 3 steer 通道（POST /api/v1/sessions/{childSessionId}/steers）

- **复用，不另建队列**：steer 就是 child 会话 Follow-up 队列里的一个普通 item，
  归因靠 `source_kind='agent_steer'` + `from_session_id` = 树根会话两列。
  容量、准入、结算、重启恢复、唤醒事件全部沿用既有实现——只有一个写点。
- **非抢占**：在途 child run 让队首 ineligible（既有 `anchor_not_terminal`），
  所以 steer 在下一个 admission 边界送达。
  它是「迟一点送达的持久指令」，不是中断信号；按中断理解会等一个永不到来的 abort。
- **归因必须在列，不能在 content**：admission 会 `setContent(null)`（`FollowUpQueueService`），
  把来源塞进正文等于重启或准入后必丢。
- **`null` = 无归因**：`source_kind` 可空、无 DEFAULT、零回填；
  人类 follow-up 与所有存量行都是 `NULL`。
  「无归因不渲染徽标」，客户端不得把 null 替换成 `human`（DEV-032）。
- **CHECK 是蕴涵不是双条件**：`agent_steer` 必带 `from_session_id`；
  但 human 行允许带 `from_session_id`
  （将来「人类向某会话提的请求」要能落，不该为此再开 DDL 变更）。
- **授权 = 关系**：调用者须拥树根会话（人类 owner 通道，同 follow-up 租户闸）。
  不可达或跨租户则 `404 SESSION_NOT_FOUND`；可达但不是本树 Lead 则 `403 STEER_FORBIDDEN`。
  顺序是先授权后队列形状，否则错误码会变成「这个 child 忙不忙、满没满」的探针。
- **`expectedRevision` = advisory-only**：随 item 持久化并回显（`expected_revision` 列），
  不作 CAS 闸门。给队列加全局 revision 是新机制（膨胀门不过）；
  要防陈旧插话属独立机制，不在本面默认内。
  不许塞进 `tool_timeouts`：那是「工具名 → 秒数」的表，admission 真会按工具名读它，
  把无关整数塞进去等于伪造一个叫 `expectedRevision` 的工具。
- **幂等**：`Idempotency-Key` 必填 1..128；首次 `202`、同键同文 `200` 且不重复写
  （不重盖归因、不再记审计）。同键异文 `409 IDEMPOTENCY_KEY_REUSED`。
- **不新增 SSE**：child 视图靠既有 `derived_state_changed` hint 重读。

## 4 真栈判据

每条判据必须给出「操作序列 + 观察点 + 通过条件」；不得写成「验一下 steer 能用」。

### A 组：任务板与 CAS 并发

| # | 操作序列 | 观察点 | 通过条件 |
|---|---|---|---|
| A1 | 两个 agent principal 同时对同一 `(teamRootSessionId, taskNo)` 板行 `claim` | 两个响应 + `team_tasks` 行终态 | 恰一个成功、另一个 `409` 且带原 `revision`；无重复 owner |
| A2 | `complete` / `reopen` / `move` 三动作各用陈旧 `expectedRevision` 重放 | 三个响应 | 均 `409`（CAS 拒绝），行状态未变 |
| A3 | `create` 带 `blockedBy` 指向自身 + 指向存在的行串成 A→B→C→A | 响应 | `TEAM_TASK_CYCLE` 拒绝；依赖缺失 id ⇒ `404` 而非静默丢 |
| A4 | 非 board root owner 的会话读 `GET /api/v1/sessions/{id}/team-tasks` | 响应 | `403`（人类 owner 闸）；树成员走工具面不走 HTTP 口 |

### B 组：steer 通道

| # | 操作序列 | 观察点 | 通过条件 |
|---|---|---|---|
| B1 | child run 在途时 `POST /steers`（幂等键 K1） | 202 + 队列 + 下一 admission 边界 | 202 入队；不抢占在途 run；steer 文本在下一个 admission 边界送达 child |
| B2 | 同 K1 同文重发；同 K1 异文重发 | 两个响应 | 前者 `200` 且不重复写（无第二行、无新审计）；后者 `409 IDEMPOTENCY_KEY_REUSED` |
| B3 | `sourceKind` / `fromSessionId` 归因存活 | `session_follow_up_item` 行 + `GET` 视图 | admission 清 `content` 后归因列仍在；`agent_steer` 行必有 `from_session_id` |
| B4 | 非树根 owner 调 `POST /steers` | 响应 | `403 STEER_FORBIDDEN`；跨租户 child ⇒ `404`（不作存在性探针） |
| B5 | 停栈前 park 的 steer → 重启后恢复 | 重启后队列与 child run | steer 续跑（既有恢复路径）；同时观察 `afterCommit` 风险（见 C3） |

### C 组：等待可续跑

| # | 操作序列 | 观察点 | 通过条件 |
|---|---|---|---|
| C1 | run 进入 ask_user 等待期，CP 落盘 checkpoint（含 pending AI 消息两工具调用） | CP checkpoint 写入 + 闩状态 | 落盘成功、不上闩；对照：未注册 schema 的同形态仍闩死 |
| C2 | kill CP → 重启 → 认领 waiting 行 | `GET /internal/v1/chat/runs/{runId}/user-questions/waiting` + agent resume | answered 直回信封不再问人；pending 重挂等待且不重发问题 |
| C3 | 答案 durable 后 respond 失败 → park → 终态事件驱动重放 | `chat_run` 状态 + 日志 | 答案 durable 不丢、run 经排水恢复 `running`；同时验 `afterCommit` 风险 |
| C4 | approval 对称口读事实 | `GET /internal/v1/chat/runs/{runId}/approval/waiting` | `approved/rejected` 读后行状态零变化；`dispatching/dispatch_unknown` 折叠为 wire `pending`；expired 惰性结算 |

`afterCommit` 风险指 `resumeQueued` 可能抛 `No active transaction`；
单测已复现，生产路径待判。

### D 组：agent 四工具直连

| # | 操作序列 | 观察点 | 通过条件 |
|---|---|---|---|
| D1 | 配 `XIHE_CP_URL` 起 run，模型调用 `team_task_create` | agent 侧 callable → CP MCP `tools/call` | 工具在表（`XIHE_CP_URL` 条件成立）；CP 收到 `team_task_create` + 正确实参；三身份头齐全 |
| D2 | 不配 `XIHE_CP_URL` 起 run | run 工具表 | 四工具零出现（灰度门）；无意外传输面 |
| D3 | 配 CP 但 CP 返回 `isError` | agent 侧信封 | CP `code` 原样透传，不重分类、不开造新 code |

### 执行顺序

A→B→C→D。A/B 只需 CP + runtime 栈；C 需 kill/restart 编排；
D 需 agent 真 LLM run（provider 凭据）。

## 5 不扩契约

- 本文件冻结的两张面之外不新增事件名、队列、等待原语或写路由；
  需要新面先改本文件再落码。
- steer 与等待可续跑互不感知：steer 不创造等待语义，admission 产物是普通 child run；
  该 run 若随后自己进入 ask_user 等待，走 durable 答案信封（两层不交叉）。
- approval 的对称重放口不属于本面；语义须与显式重试对齐后再落。

## 6 验证

- 单测与门禁：`TeamTaskServiceTest` / `TeamTaskControllerTest` / `TeamTasksMigrationTest` /
  `SteerServiceTest` / `FollowUpItemSourceMigrationTest`，加 CP 四个门禁测试
  （`RouteContractParityTest` / `DefaultSetAtomMatrixTest` / `PermissionAtomLabelsTest` /
  `DefaultSetMigrationParityTest`）。
- 真栈：按 §4 的 A、B、C、D 四组判据执行。

## 决策

### board-read-face-is-read-only

- 结论：任务板读面 `GET /api/v1/sessions/{sessionId}/team-tasks` 没有任何写路由。
- 边界：claim / complete / reopen / move / reassign 全部走 agent 工具面与既有命令原语。
- 反例：为板加第二条 HTTP 写入口。

### steer-reuses-follow-up-queue

- 结论：steer 就是 child 会话 Follow-up 队列里的一个普通 item，不另建队列。
- 边界：归因靠 `source_kind='agent_steer'` + `from_session_id`；
  容量、准入、结算、恢复与唤醒全部沿用既有实现。
- 反例：为 steer 另造一半队列，或把来源塞进 `content`（admission 会清空）。

### expected-revision-is-advisory-only

- 结论：steer 的 `expectedRevision` 随 item 持久化并回显，不作 CAS 闸门。
- 边界：只影响 steer 插话；队列不做全局 revision，也不把该值塞进 `tool_timeouts`。
- 反例：用 `expectedRevision` 拒绝插话，或把它伪装成工具超时表的一行。

### team-task-tools-need-cp-url

- 结论：只有配置了 `XIHE_CP_URL` 的 run 才出现四个 `team_task_*` 工具。
- 边界：未配置时工具表零出现（灰度门）；CP 返回 `isError` 时原样透传 code，不重分类。
- 反例：未配 CP 仍暴露工具，或把 CP 错误重映射成新 code。
