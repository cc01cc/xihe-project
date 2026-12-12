# Chat Session 生命周期

> 契约状态：`proposed`\
> 实现状态：`partial`\
> Profile：`lifecycle`\
> Owner：CP Session owner\
> 消费者：UI、Agent、Context、Operation、Workspace\
> 来源：会话生命周期设计（DEV-017）\
> 更新日期：2026-12-10

## 领域边界

Workspace 是独立资源。Session 可以绑定一个 Workspace，但 Workspace 不依赖 Session；没有 Session 时仍可创建、导入、浏览和编辑 Workspace。

Session 负责连续对话上下文、消息、附件引用、模型绑定和 Chat SSE 订阅。它不拥有 Runtime Sandbox 或 Runtime MCP 进程。

## 状态

| 状态 | 说明 | 权威 |
|---|---|---|
| `active` | 可创建 ChatRun、订阅 Chat SSE | CP Session |
| `archived` | 不作为当前交互 Session，服务端数据按保留策略处理 | CP Session |
| `deleted` | 删除 API 成功后的终态；删除前必须处理非终态 run | CP Session + cancellation |

## 规范条款

- Session MUST 最多绑定一个 Workspace；生命周期内不得 rebind 到另一个 Workspace。
- Workspace 切换 MUST 通过选择已有 Session 或创建新 Session 表达，不写成 Session rebind。
- Session API、消息和附件的 canonical source 是 CP；UI local store 只能是 UI 本地的非权威视图。
- Session 删除前 MUST 通过 CP 取消或收口非终态 ChatRun，完成有界等待后再删除；
  不得只删 UI 状态。
- Chat SSE 按 `sessionId` 订阅，Workspace SSE 按 `workspaceId` 订阅，两者不能互充。

### Acting-user 认证上下文

`sessions.user_id` 表示 Session 的人类 owner 与可见性上下文，不单独授予 Agent 代表该用户读写个人数据的权限。

当 Agent 的 `data_partition=acting_user` 时，CP MUST 从已验证的 Agent 凭证、当前 Session/Run
与显式有效的代理关系派生 `acting_for_user_id`。

客户端请求体、工具参数和模型输出 MUST NOT 提供或覆盖该身份。派生失败、关系无效或用户不匹配时，
请求 MUST fail closed。

代用户执行的 durable audit 记录被代表用户的身份，不记录正文。该上下文只对当前被授权的 Session/Run
生效，不改变 Session owner、Agent Owner 或 Workspace membership。

语义与主体、实例边界沿用既有授权与实例隔离规范，不在本节重复。

## 参与者身份与默认 TO

- 会话成员身份只由 `session_participants` 表达；`sessions.user_id` 是 owner/visibility，不是参与者行。
- 存储角色只有 `MEMBER` / `GUARD`；`OWNER` 是读侧从 `sessions.user_id` 派生的概念，
  不是可写 participant role。
- 默认 TO 是 0..N 的 `delivery_defaults` 标记集合，不是单一「主参与者」；
  缺省发送使用该集合，空集是合法状态。
- 未显式指定 `toParticipantIds`、需要单一回答者时，取 default TO 集合中首个 enabled AGENT；
  两者都为空就没有 Agent 回答者，MUST NOT 按角色回落。

## 读面可见性

内容读面与名册读面共用一个判定 primitive（`SessionReadAccess`）。

- 内容读面 MUST 只对 Session owner 或未 disabled 的 HUMAN participant 可见：
  `GET /sessions/{id}`、`GET /sessions/{id}/messages`、
  `GET /sessions/{id}/derived-state` 与 `GET /sessions` 列表。
- 管理者 MUST NOT 因 `MANAGE_WORKSPACE_AGENTS`（workspace scope）或
  `MANAGE_WORKSPACE_MEMBERS`（instance scope）单独获得内容读；
  名册读面仍是 owner、受邀者或 manager。
- 错误形状按面冻结：
  - 内容读面不可见 → `404 SESSION_NOT_FOUND`（不区分不存在与无权，防存在性 oracle）
  - 名册不可见 → `403 SESSION_ACCESS_DENIED`
  - 跨 Workspace → `404`
  - 未认证 → `401`
  - workspace 非成员 → `403 WORKSPACE_FORBIDDEN`
- 写面 MUST 保持 owner-only（`requireCurrent` / `requireOwned`）；
  dispatch、fork、delegation、MCP、scheduled 等写路径不得因读面放宽而接受受邀参与者。
- 列表投影 MUST 使用 `SessionSummary`（`required` 含
  `kind/spawnedFromSessionId/spawnedAt`）；单会话 `Session` MUST 声明同一 lineage（optional）。
  UI MUST 保留 OpenAPI `required` 字段：列表缺字段逐行丢弃并 WARN，单条读抛 typed error。

会话派生读面 `GET /api/v1/sessions/{sessionId}/scheduled-tasks` 是会话的只读投影。
读者谓词 MUST 复用内容读 primitive（`SessionReadAccess.requireReadable`）；
非读者与不存在的 Session 同为 `404 SESSION_NOT_FOUND`。

该面 MUST 同时列出 `origin='user'` 与 `origin='system'` 行。系统投影行存在于 `scheduled_tasks`，
但不对应任何人的写面；隐藏它会让 UI 看不到真实排期。

跨 Workspace 的 `GET /api/v1/scheduled-tasks` MUST 只列调用者自己的 membership bindings
（服务端求值，客户端不得传 scope，`instance:admin` 不例外），且只列 `origin='user'` 行。

字段与错误形状以 `spec/protocol/http/openapi.yaml` 与 `docs/api/inventory.md` 为准。

## 投递语义（通知 / 唤醒）

投递指把一条消息或一次唤醒交给收件人，结果只有「通知」与「唤醒」两类。
本节冻结一次 `@` 或 cc 投递成立的判据与失败收口。

### 通知与唤醒判据

- **人 = 通知**：`HUMAN` 参与者被投递时 MUST 只产生 durable `wake_dispatch`
  （`outcome=notify`）与 `readCursor.mentionCount` 推进；
  MUST NOT 产生 ChatRun，MUST NOT 指定 responder。
- **通知判据**：投递成立的条件 MUST 是「对象为该 Session 的参与者、未 disabled、
  属于本 Session（`participant.sessionId == sessionId`）」，不是 speak-as
  （对另一个人类该问题恒为否）。
- **通知不授予发言权**：通知路径 MUST NOT 调用 speak-as，MUST NOT 写
  `chat_runs.agent_principal_id`，MUST NOT 依赖能力原子或角色名判据。
  受众是显式寻址的名册成员，不是可见性决策。
- **AGENT 唤醒仍需授权**：唤醒 `AGENT` 参与者会写 `chat_runs.agent_principal_id`，
  MUST 保持 speak-as 代发言授权（caller = Session owner）。

授权拒绝 MUST 以判定结果跨调用边界，不得以异常跨越事务边界；
拒绝行 `outcome=refused` MUST 随正常提交落地。

### 失败收口与守恒

- 任一收件人失败（授权拒绝或运行时异常）MUST 只终结该收件人（`refused` / `dropped` 可查）；
  同轮其它收件人与 cc 观察者 MUST 仍被投递。
- 轮次汇总 MUST 满足 `enqueued == started + deferred + dropped`。
- 每次投递 MUST 以 `started`/`deferred`/`dropped`/`notify`/`refused`/`skipped_*` 之一收口
  并留可查留痕；不得因事务回滚而只剩日志行。
- 本文件不新增事件名、计数维度或 API 路由；新增语义 MUST 复用既有 `wake_dispatch` 信封的
  `outcome` / `reason` 字段。

### 显式 TO 的目标与 run 归属

显式 TO 的语义是：这条消息由被点名的这些主体各自回应。TO 从单值扩到集合。

- **目标集合 = 本 Session 的任意未停用参与者**：`toParticipantIds` MUST 只接受本 Session 的参与者
  （参与者、未 disabled、属于本 Session，不是 speak-as）。
- **HUMAN 目标只通知**：HUMAN 目标 MUST 以 `202 + notifiedTargets[]`（`reason="notify"`）收口，
  MUST NOT 产生 run。
- **第一个 AGENT 目标承载提交**：请求序中第一个 AGENT 目标 MUST 拥有本次 `user_submission` run
  （`runId` = `runIds[0]`）；其余目标 MUST 作为派生 run 派发，wake 审计 `triggerSource="to"`。
  MUST NOT 为未选中主体虚构 run。
- **只有 HUMAN 目标时无人作答**：本次 run MUST 以 `terminalOutcome=suppressed_no_responder` 终结，
  并在 202 回报 `notifiedTargets[]`；MUST NOT 回落默认 TO 或其他角色代答。
- **origin 不得当分组依据**：派生 run 的 `origin` MUST 取该 run 载体的既有分类
  （wake 载体为 `scheduled`，用户提交为 `user_submission`），`parent_run_id` MUST 保持 NULL。
  MUST NOT 新增 origin 枚举或列。
- **读侧按 durable 键归组**：读侧 MUST 按 `runId`、消息的 durable `delivery` 或
  `trigger_source` 归组，不得按 `origin` 推断「同一消息」。
- **单一入口**：单目标与多目标 MUST 走同一个 `TargetedWake` 入口，只差目标集合大小。

### 显式 TO 的失败、排队与幂等

- **显式 TO 优先于 @ 抑制**：带 `toParticipantIds` 的提交 MUST NOT 被 `@` 抑制成
  `suppressed_no_responder`。
- **同一参与者只开一个 run**：`@` 与 TO 命中同一参与者时 MUST 由 TO 路径唯一建 run
  （mention 轮跳过 TO 目标），一条消息不得为其开两个 run。
- **运行时失败不得静默**：目标在运行时派发失败（DB 约束、网络、Agent 不可用）
  MUST 部分成功，并在 202 响应回报 `failedTargets:[{participantId,reason}]`。
- **失败留痕可计数**：运行时失败 MUST 以 ERROR 级 `event=to_target_dispatch_failed` 留痕。
- **五桶守恒**：`runIds + failedTargets + deferredTargets + notifiedTargets + suppressedTargets == 请求目标数`。
  `notifiedTargets` 是已通知的 HUMAN 目标（无 run）；`suppressedTargets` 是按策略刻意不唤醒的目标，
  `detail` 是机器 token。
- **前置校验失败整条拒绝**：目标不存在、无权限或已停用时 MUST 整条拒绝（400/403）；
  前置失败与运行时失败不得混用同一处理。
- **deferred 是排队，不是失败**：目标因 Session 并发满（`maxConcurrentRunsPerSession`）
  顺延入 follow-up 队列时，MUST 在 202 回报
  `deferredTargets:[{participantId,reason:"deferred"}]`，MUST NOT 计入 `failedTargets`。
- **deferred 以返回值结束**：唤醒 MUST 以返回值 `deferred` 结束，不得抛异常。
  准入拒绝若以异常穿过 REQUIRED 事务边界，会把调用方共享事务标成 rollback-only，
  导致 deferred 入队与 `wake_dispatch` 审计一起回滚（`UnexpectedRollbackException`）。
- **deferred 审计**：审计 MUST 保留 `outcome=deferred`，INFO 级
  `event=to_target_deferred` 留痕。
- **幂等身份含集合**：排序后的 TO 集合 MUST 进入 `Idempotency-Key` 的 request hash
  （同内容不同收件人 MUST NOT 判为重复）；`cc` 仍不入哈希（notify-only）。

### 点名解析：代码段内的 `@` 不是投递意图

同一份 `MentionParser.parse` 同时供两条路径：assistant 正文的开链入口（`WakeChainService`）
与消息 `delivery.unresolved` 的投影（`ChatSubmissionService`）。

agent 回复会贴代码。代码里的 `@click="toTop"` 会被投影成未识别 chip；
若代码里恰好写到真实成员名，还会真的开出一条 mention chain。

- **代码即非发言**：解析前 MUST 先按 Markdown 屏蔽代码区——fenced code block
  （连续三个及以上反引号或波浪号，行首至多 3 个空格缩进，可带 info string）
  与行内 code span（反引号 run 长度 N 需由同长度 N 闭合）。
- **代码区内的 `@` 全不参与**：MUST NOT 解析为 mention，MUST NOT 计入 `unresolvedTokens`，
  MUST NOT 参与 `@all` 判定，MUST NOT 开 wake chain。
- **单一解析入口不变**：开链与投递投影 MUST 继续共用同一份解析结果；
  MUST NOT 为实现「忽略代码」再写第二份解析或投影实现。
  第二份实现等于允许两条路径对「什么算未送达」各说各话。
- **不扩契约**：`messages.delivery.unresolved` 键、`wake_dispatch` 信封与 `reason` 词表
  MUST 保持不变；本条只收窄「什么算一次点名」，不新增字段、事件名或路由。
- **已知不覆盖（不得假称已覆盖）**：下列区域内的 `@` 仍按正文解析。
  - 缩进 4 空格的代码块
  - HTML `<code>` / `<pre>`
  - 表格单元格里的行内代码
- **未闭合围栏**：围栏未闭合时 MUST 按 CommonMark 语义「直到内容结尾都是代码」处理。
- **验收证据**：`MentionParserTest` 覆盖围栏内 `@click`、行内 code span、
  围栏内真实成员名、未闭合围栏、波浪号围栏、孤立反引号。
- **不唤醒断言**：
  `WakeChainServiceTest#fencedCodeBlockNamingARealParticipantWakesNobody` 断言不唤醒；
  `ChatSubmissionServiceIntegrationTest#fencedCodeNamingARealMemberNeitherProjectsNorWakes`
  断言 `delivery` 无 `unresolved` 且 durable `wake_dispatch` 计数为 0。

### 投递目标的持久载体

- composer 的 TO / CC 受众 MUST 落 `messages.delivery`（JSONB，可空）：
  `{"to":[...],"cc":[...]}`，只存 participantId。`@` 仍由正文加花名册重建，不重复存。
- 读取面 MUST 在消息 DTO 中回传 `delivery`；缺字段的消息（含内部 wake 提示）
  MUST 视为「无投递记录」，不得伪造默认受众。
- 刷新后 TO / CC MUST NOT 丢失；UI 不得以「本地发送态」作为唯一来源。

### 消息主体归属

- **归属 = 谁说的，且只存 id**：`messages.participant_id`（UUID，可空，`ON DELETE SET NULL`）
  MUST 存会话参与者 id（`session_participants.id`），MUST NOT 存名字。重命名不得留下陈旧文案。
- **写入方唯一**：assistant 消息 MUST 在单一写入点
  （`ChatSubmissionService.persistAssistantResponse`）按 `chat_runs.agent_principal_id`
  → 参与者行（`participantIdForPrincipal`）落值。
- **映射不到就留空**：run 无主体或映射不到 MUST 保持 NULL；MUST NOT 回落会话级字段，
  MUST NOT 用默认 TO 猜回答者。错误归属比没有归属更糟。
- **用户消息不归属**：composer 的 `toParticipantIds` 是目标集合
  （字段缺省时取会话 default TO 集合，可能为空），MUST NOT 当作作者写入。
  human 作者归属需拆 author/target 或加 wire 字段，不在本契约范围。
- **缺归属的消息**：MUST 保持 NULL，不回填。读面 MUST 省略该字段（而非发 null）；
  UI MUST 在字段缺失或花名册无该行时不渲染徽标，MUST NOT 显示「未知」，MUST NOT 上屏裸 UUID。
- **归属与 run 一致**：assistant 消息的 `participant_id` MUST 等于该 run 的 responding participant
  （单测加真栈断言；run responder principal 与 participant 行 MUST 同一行）。
- **契约面**：OpenAPI `SessionMessage.participantId` 可空；fork 或复制消息 MUST NOT 复制归属
  （子会话花名册未复制，父 id 会悬空或撞 FK）。

## 消息读面分页

- `GET /api/v1/sessions/{sessionId}/messages` MUST 支持游标分页：
  `?limit=`（默认 50，上限 200；超上限截断到 200 并在响应回显实际值，不得静默返回全集）
  与 `?before=`（不透明游标，客户端 MUST NOT 解析）。
- 游标 MUST 基于复合 `(created_at, id)`：单时间戳键在批量写入同毫秒时会跳过或重复消息。
  返回消息 MUST 按 `(created_at, id)` 正序；`nextCursor` 取本次窗口最旧一条的边界。
- 响应 MUST 提供 `truncated`（还有更旧消息）与 `nextCursor`（无更旧时省略，不得为空串）；
  不带 `limit`/`before` 的客户端 MUST 保持既有「返回全部可见消息的数组」契约。
- 分页 MUST 在可见性过滤之后计数（内部 wake 消息、branch path 之外的消息不占页大小），
  且 MUST 使用游标而非 OFFSET。

## 团队树与子会话复用

- **树 = 团队作用域**：以 root session 为根、`spawned_from_session_id` 为边；不新增 `team_id`，
  树身份由 `DelegationChainWalker` 的 root 统一计算。
- **子会话可复用**：`spawn_agent` 带 `targetSessionId` 时在既有 `kind=spawn` 子会话里新建一条 run，
  不复制 session。目标必须同树、同 workspace、同 owner，且首个 default TO Agent principal
  与本次 spawn 目标一致；任一不符 fail closed。
- **contextMode 五态**：
  - `continue`：复用目标上下文
  - `fresh`：新 child，不继承
  - `fork`：复制目标可见历史
  - `refs`：只注入显式 refs
  - `snapshot`：持久快照，契约未闭合前 fail closed
- **默认值**：新建默认 `fresh`，复用默认 `continue`。
- **会话仍是唯一容器**：复用不会把子会话升为 root，也不改动其 `spawned_from_*` provenance；
  跨子会话通信走独立 inter-session message，不写进 message 表冒充会话历史。
- **inter-session message 默认不注入**：消息按 target session 持久化，`context_eligible=false`；
  只有显式读取或引用才进入 Agent 上下文，并记录 `injected_at` / `injected_run_id`。
- **Agent 读写面**：`GET/POST /internal/v1/chat/runs/{runId}/inter-session-messages`，
  由 run、workspace、owner 与 root tree 校验；显式拉入使用 Agent 路径 `/{messageId}/inject`。

## 派生态 anchor 消息投影

派生 run（`kind=SPAWN` 子会话）在父会话时间线上以一条 anchor 呈现：位置取子会话开始的时间戳，
状态就地更新，子 run 的终态回复仍落在消息流末尾。

契约草案见 [`derived-state-anchor.md`](./derived-state-anchor.md)。

UI 实现：
`packages/ui/src/features/workspace/chat/derivedAnchors.ts`（投影）、
`components/RunAnchorItem.vue`（呈现）、
`composables/useDerivedAnchors.ts`（读投影接线）、
`sessionRoute.ts`（会话路由形态）。

### 数据来源

anchor 是呈现层投影，MUST 由既有读面合成；MUST NOT 新增 SSE 事件名、durable 记录、
API 路由或 run 状态词。

| 来源（既有读面） | 提供 |
|---|---|
| `GET /sessions/{id}/derived-state` 的 `activeChildren[]` / `terminalNotices[]` | `runId`、`childSessionId`、状态、`terminalAt`、`name` |
| `GET /sessions`（`SessionSummary`：`kind=SPAWN` / `spawnedFromSessionId` / `spawnedAt`） | 时间锚 `startedAt`、子会话标题、`agentPrincipalId` |
| `GET /workspaces/{id}/agents`（既有名册） | `agentPrincipalId → name`（主体显示名；不可得时退化为 run 短码） |

`startedAt` MUST 取子会话的 `spawnedAt`（缺失回落 `createdAt`）；
MUST NOT 取「当前时间」或「最新消息时间」。显示名不可得时 MUST NOT 上屏 UUID。

### 时间锚不可变、状态就地更新

- anchor 身份 MUST 是 (`runId` ∨ `childSessionId`) 复合键；状态变化 MUST 是同一 anchor 的重绘，
  MUST NOT 追加第二条 anchor。
- 状态刷新 MUST 复用既有事件链（SSE `derived_state_changed` / `spawn_agent` 工具调用
  ⇒ 父会话 derived-state 重读）；MUST NOT 为 anchor 新增轮询或定时器。
- 子 run 的终态回复 MUST 仍走既有 terminal 消息路径（assistant 消息），因此自然落在流末尾；
  anchor 不承担回复职能。
- 刷新页面或重进会话后 anchor MUST 仍落在同一位置：位置只由 durable `startedAt` 决定，
  MUST NOT 依赖前端内存。

### 状态语义单解析器

- derived-state 的两套词表（`activeChildren[].status` 7 值、`terminalNotices[].state` 5 值）
  MUST 先归一到 `ChatRunResponse.status` 的 12 值冻结词表
  （`runStateView.ts#runStatusOfDerivedChild`），再由同模块取 tier / label。
  组件 MUST NOT 自写 `status === "..."` 判定。
- 映射是函数、不是新增词表：`terminalNotices.state` 的 `success`/`error` MUST 映射为
  `succeeded`/`failed`，`partial`/`ambiguous`/`cancelled` 同名；
  7 个 active 值本身已是 wire 状态，MUST 原样使用。
- 缺失或未知状态 MUST 呈现为「无状态」：不显示 label、不猜 `running`。

### 呈现与排序

- anchor MUST 与消息共用同一条时间线，按 `startedAt` 插入；
  MUST NOT 单开区块，MUST NOT 恒定置顶或置底。
- 插入点 MUST 落在 run 分组边界，不得把某个 run 的组头与其消息切开。
- 同一时刻多条 anchor MUST 可区分主体：主体显示名优先，名称不可得时用 run 短码；
  MUST NOT 只靠时间戳区分。
- 状态文案 MUST 复用既有 i18n key（`chat.derivedStateStatus.*` /
  `chat.derivedStateOutcome.*` / `chat.runState.*`）；耗时 MUST 复用
  `runView.ts#formatRunDuration`，在途不显示耗时（不引入每秒定时器重渲染）。
- 数量上限 MUST 显式：默认 24（`DelegationPolicyValidator` 8×3 最坏情况）；
  超限 MUST 显式告知（保留最近 N 条），MUST NOT 静默丢弃。

### 点击导航

- 点击 anchor MUST 切到该 anchor 所属子会话：`Session.id == childSessionId`，
  路由形态 = 既有 `{ name: "workspace-chat", params: { sessionId } }`（与 steer 深链同一入口）。
- anchor 与 DAG 面板并存、职责分开：anchor 是时间线视角，DAG 是结构视角。
  DAG 节点 MUST 同样可点击，跳转语义与 anchor 一致。
- MUST NOT 把 DAG 降级为 anchor 的补充视图，MUST NOT 让 anchor 复刻树形
  （同层两个视角，无环）。
- 目标会话不可达（已删或跨工作区）时 MUST NOT 伪造成功：沿用既有导航错误处置，不静默。

### 不覆盖的范围

- anchor 只覆盖本线程看不见的派生 run（`kind=SPAWN` 子会话）。
- 同会话 run 不覆盖：TO fan-out 产生的多个 run 与单 run 都在同一会话内，
  对话流的 run 头（`RunGroupHeader`）已经锚在该 run 起点并就地更新状态；
  再给它们各加一条 anchor 等于同一事实两套机制。
- 可执行判据：同会话 fan-out 两主体 ⇒ 两个 run 头各自锚在自己 run 的起点；
  子会话 ⇒ 一条 anchor 锚在子会话 `spawnedAt`。两者都 MUST NOT 挂到流末尾。
- 不新增 SSE 事件名、durable 事件、API 路由、run 状态词、图库依赖。

## 可观测性：上下文指纹

指纹回答「同 session 内模型输出变化时，是拼接侧变了还是模型侧变了、具体哪一层变了」。

指纹是既有上下文源的摘要，不是新一套上下文模型。以下条款是不变量，实现与测试必须可反驳。

### 两级模型

| 层级 | 字段 | 允许值 |
|---|---|---|
| 落库文档（`chat_runs.context_fingerprint`） | `status` | `ok` / `disabled` / `error` |
| 读侧信封 | `available` + `reason` | `available=false` ⇒ `reason ∈ {pre_plan, not_dispatched}` |

- `status` 恰好三种，不得新增第四种；`not_dispatched` 是读侧合成态，不落库。
- 「完全没有文档」绝不允许被映射成 `disabled` 或 `error`：历史行（`pre_plan`）与
  「提交了没发出去」（`not_dispatched`）都不是关闭，也不是出错。
- `disabled` 是唯一 `enabled=false` 的落库态；`error` 保持 `enabled=true`
  （fail-open 不等于关闭）。

### 不可见不等于无变化

- 层不可见（`unavailable`，如 `tools=agent_side`）时 diff 只能报 `unavailable`，
  绝不降级为 `unchanged`。
- 任一侧文档状态非 `ok` 时，整体 diff 为 `unavailable + sides[side,status/reason]`。
- 理由：把「没数据」读成「没变化」会让人得出与事实相反的结论。宁可不给结论，也不给假结论。

### 记录与层

- **记录时点**：每次 run 首次下发前（`dispatchAttempt = 1`）；overflow 重发不覆盖
  （SQL 层 `context_fingerprint IS NULL` 守卫）。「只记首次下发」必须写进 OpenAPI 与本节。
- **层（固定顺序）**：`template` / `skills` / `history` / `memory` / `userInput` /
  `attachments` / `config` / `tools` / `outbound`。每层只含 `hash/count/bytes`。
- **tools 不可见**：`tools` 由 Agent/MCP 侧解析，CP 不可见，恒
  `{"unavailable":"agent_side"}`；不得用 `toolMode` 等相似字段填充。
- **确定性**：sha256 over 显式 canonical JSON（对象键 UTF-8 字节序递归排序、数组语义序、
  数字规范化、排除时间戳/runId/attemptId/token）。
  验收含真实 `context_projections` 快照在两个独立进程计算相等。
- **隐私**：只含 hash、计数、字节与闭集枚举，不含内容片段；
  敏感工作区用工作区开关（`context-policy.defaults.fingerprintEnabled=false`）关闭。
- **与 Run Trace 的关系**：trace 是事件时间线（cursor/asOf 分页），指纹是下发上下文快照摘要
  （一列、无分页）；互补不合并。

## 恢复与失败

- Chat SSE 断线由 UI transport 按 session generation 和 `Last-Event-ID` 恢复；
  恢复不创建新的 Session。
- Session 查询失败、Workspace context 缺失或授权失败 MUST 显式返回错误；
  UI 不得伪造默认 Session。
- Session 与 Workspace 的授权边界来自 Security/CP；本文件不定义 role/scope。

## 验证

- Workspace 固定绑定与不 rebind：跨 Workspace 作用域拒绝（404）与
  Agent 跨 workspace fail-closed 已有负向验证。
- 跨 Session 延续入口尚未实施。
- 投递语义验收：`WakeDispatchServiceTest`、`WakeFanOutServiceTest`；
  通知与唤醒以 `wake_dispatch` 的 `outcome` 为准。
- Agent principal 与 Workspace 绑定见 `agent/principal-workspace-binding.md`。
- 当前实现对账见 `evidence/current-state.md`。
- 真实 delete、recovery、SSE 验证尚未完成。

## 决策

### derived-anchors-are-a-projection

- 结论：派生 anchor 是呈现层投影，由既有读面合成；不新增事件、durable 记录、路由或 run 状态词。
- 边界：只覆盖本线程看不见的 `kind=SPAWN` 子会话；同会话 fan-out 的多个 run 由既有 run 头承担。
- 反例：为 anchor 新增 SSE 事件或 durable 状态，或把它挂到对话流末尾。

### multi-target-to-is-per-recipient

- 结论：显式 TO 从单值扩到集合，集合内每个被点名主体各自回应；
  首个 AGENT 目标承载 `user_submission` run。
- 边界：HUMAN 目标只通知、不承载 run；集合内只有 HUMAN 时以 `suppressed_no_responder` 终结，
  不回落默认 TO 或其他角色代答。
- 反例：为未选中主体虚构 run，或按 `origin` 推断「同一消息」。
