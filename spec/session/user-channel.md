# Session SPEC：用户通道与未读派生

> 契约状态：`proposed`\
> 实现状态：`implemented`\
> Profile：`cross-boundary`（CP durable + 用户级 SSE + UI + Agent）\
> Owner：CP Notification / UserChannel\
> 消费者：CP、Agent、UI\
> 来源：用户通道设计\
> 更新日期：2026-11-06

## 1 范围与边界

本文件冻结用户级的三类契约：通知可达、未读可下降、推送只做 hint。

- 本文件不定义 session 级或 workspace 级 SSE；那两者归 `chat-session.md` 与 workspace 事件契约。
- 不复用既有两条 SSE：Chat SSE 是「一 session 一 emitter、新连接替换旧连接」，
  Workspace SSE 按 `workspaceId` + kind 白名单；用户通道按 `userId` 订阅，语义不同。
- 用户通道是用户级：连接与鉴权只依赖用户 Bearer，不要求 `X-Workspace-Id`；
  切换 workspace 不重建连接。
- 用户问答（`user_questions`）的四态、路由与错误码在本文件 §6、§6a 冻结；
  事件名与转发边界见 `spec/protocol/event-stream.md` §4。
- 跨子会话 durable message 不通过用户级 SSE 推送；调用方通过
  `GET /internal/v1/chat/runs/{runId}/inter-session-messages` 显式读取，
  避免把消息自动注入 Agent 上下文。

## 2 已读游标

- 游标落点复用既有表 `session_participant_cursors`（一行一 participant），
  不新增表、不新增计数器。
- 推进端点：`PATCH /api/v1/sessions/{sessionId}/participants/{participantId}/cursor`，
  体 `{lastReadEventSeq}`。
- advance-only：新值 = `max(现值, 请求值)`；请求值小于现值时不降级、返回当前值（幂等）。
- clamp：请求值必须被夹取到该 session 当前最大 `sequence`；越界值按上限处理而非报错。
- self-only：仅当参与者 `principal_kind = HUMAN` 且
  `actorId == participant.principal_id` 时允许；其余一律 `403 CURSOR_SELF_ONLY`
  （AGENT 行、他人行都走这条）。
- 推进写 `updated_at`，但不写任何计数列。

## 3 未读派生

- 未读不是持久计数器，而是派生值：
  `mentionCount(participant) = count(events where event_type='wake_dispatch' and payload->>'outcome'='notify' and sequence > cursor.last_read_event_seq)`，
  范围限定该 participant 所属 session。
- 计算必须是单条 SQL 聚合（禁 N+1、禁逐 participant 查询）；
  wire 字段名与结构不变：`participant.readCursor.mentionCount`。
- 推进游标后该值单调不增；新增 notify 行后严格 `+1`；不存在第二事实源。
- `session_participant_cursors` 不设 `mention_count` 列：指针不是计数器。
  CP 主源码零写点，读点只剩派生 SQL。

## 4 用户通道 SSE（事件与路由）

- 路由：`GET /api/v1/user-events`（用户 Bearer，SSE；`Accept: text/event-stream`）。
- 事件名集合封闭为五个，不得再扩：

| 事件 | data 载荷 | 语义 |
|---|---|---|
| `connected` | `{serverTime}` | 握手；不 replay、不定序、不代表 DB 一致 |
| `participant_notified` | `{sessionId, participantId}` | 有人 @ 或 cc 了你；refresh hint |
| `user_question` | `{questionId, sessionId, state}` | 提问落库后推一次（`state=pending`）；正文走投影拉取 |
| `announcement_changed` | `{announcementId, channelId, state}` | 公告发布后的 refresh hint |
| `security_notice_created` | `{notificationId}` | 新建 durable notice 后推一次；幂等冲突旧行不重推 |

事件语义补充：

- `participant_notified`：接收端据此重读名册投影。
- `user_question`：只在提问落库后推一次；结算（`answered`/`expired`/`cancelled`）不重推，见 §6a.4。
- `announcement_changed`：正文、订阅偏好与已读状态走公告投影拉取。
- `security_notice_created`：收件箱与已读状态走安全通知投影拉取。

hint 只做失效提示，不得携带计数、正文、答案或任何业务数据（同 `derived_state_changed` 的冻结口径）。

通道无 replay：订阅晚于发送就永久丢掉那条 hint（不是延迟送达，也没有补发）。
UI MUST 以 `GET /api/v1/user-questions` 等投影读面收敛，不得把 hint 当事实源。

连接管理：

- 心跳 15s。
- 每 user 订阅者上限 8；同人多 tab 均收到（不做单连接替换）。
- 达上限的拒绝形态必须显式（明确状态码 + problem `code`），不得静默丢弃。

失效：用户被禁用，或 `token_version` / `session_version` 递增后，
既有连接在下一个事件时不投递并关闭（不在空闲期做额外轮询）。

## 5 安全与最小化

- **跨用户隔离**：单连接只投递该 `userId` 的 hint；
  任何他人 session 的 hint 不得串入（断言级要求）。
- **正文最小化**：问题与回答正文不进日志、审计、problem detail 与 SSE 载荷
  （只留 `questionId` 与长度）；结算状态变化也不额外推送。
- **不泄露存在性**：问答读面对外统一 `404`（非 addressee 的 `GET`/`answer` 同样 404，
  不区分「不存在」与「无权」）。
- **端口可空注入**：`UserChannelPort` 无实现时（单测或无 SSE 场景）投递为 no-op，
  业务行为不变。
- **同一投影**：会话可见者与 addressee 拿同一读面投影，字段集不按角色裁剪，差异只在作答权。

不按角色裁剪的理由是一致性：问题与回答最终都会作为消息进入会话流（relay 落地后），
投影若对非 addressee 屏蔽 `answer` 会与消息流自相矛盾。若将来要按角色屏蔽字段，
先改本节再落码。

## 6 用户问答数据模型

本节是 `user_questions` 表结构的可核对清单。任何列、约束或索引的增删，先改本节再改 DDL。

新表只一张；不新建 `read_cursors`（mention 已读复用 §2 的 `session_participant_cursors`，
问题待答数由 `state` 派生，与 §3 同口径）。不落 `workspace_id`：会话可无 workspace，
join 即可得，冗余列会是第二事实源。

| 列 | 类型/约束 | 说明 |
|---|---|---|
| `id` | UUID PK | 主键 |
| `session_id` | UUID NOT NULL → `sessions(id)` `ON DELETE CASCADE` | 发起上下文 |
| `run_id` | UUID NOT NULL → `chat_runs(id)` `ON DELETE CASCADE` | 与 `approval_requests.run_id` 同口径 |
| `asked_by_participant_id` | UUID NULL → `session_participants(id)` `ON DELETE SET NULL` | 代问者（agent 参与者行）；无则为 NULL |
| `addressee_user_id` | UUID NOT NULL → `users(id)`（默认 NO ACTION） | 唯一有作答权的人 |
| `prompt` | TEXT NOT NULL | 问题正文；不建任何索引（禁 trigram 或全文索引），不进日志/审计/problem detail |
| `state` | TEXT NOT NULL，`CHECK ∈ pending/answered/expired/cancelled` | 唯一状态真相 |
| `expires_at` | TIMESTAMPTZ NULL | NULL = `ask`；非空 = `askTimed` |
| `answer` | TEXT NULL | 仅 `pending → answered` 写；不建索引；出 wire 前按不可信文本处理 |
| `created_at` | TIMESTAMPTZ NOT NULL DEFAULT NOW() | 提问时间 |
| `first_delivered_at` | TIMESTAMPTZ NULL | hint 首次成功交给 live 连接时写入；NULL = 尚未成功投递 |
| `settled_at` | TIMESTAMPTZ NULL | 到达终态的时间 |

`addressee_user_id` 同时也是唯一可能收到 hint 的人。`expires_at` 为 NULL 表示阻塞等待
（deadline 归 Agent）；非空表示限时提问。

索引共 3 条：

| 索引 | 定义 | 用途 |
|---|---|---|
| `idx_user_questions_addressee_pending` | `(addressee_user_id, created_at DESC) WHERE state='pending'` | 投影主查询与 `pendingCount` |
| `idx_user_questions_session_created` | `(session_id, created_at)` | 会话可见者读投影 |
| `uq_user_questions_run_pending` | UNIQUE `(run_id) WHERE state='pending'` | 一 run 至多一个未决问句 |

第三条索引保证已结算行不阻塞下一次提问。

不落 DDL 的三条（不是遗漏，写明由谁保证）：

- 「一 run 至多一个未决 human interaction」（问答与审批的交集）跨两张表，约束无法表达
  ⇒ 服务层 CAS + 409。
- 正文长度上限（写侧 ≤2000 字符）是 writer 规则，不进 CHECK：schema 不替模型决定能问多长。
- `answer` 仅 `answered` 非空这一配对由 `pending → answered` 单一路径保证。
  不加 DB CHECK：冻结清单是 1:1 契约，额外 CHECK 会让 schema 比本节多一条（实现漂移），
  而它只能强一个方向。
  真实保证 = 单一路径 + 读面与作答路径共同的断言「任何非 `answered` 终态的行 `answer IS NULL`」
  （expired/cancelled 路径）。

回滚：`DROP TABLE user_questions;`（3 索引与 4 个 FK 随表，无其它对象依赖）。

## 6a 用户问答实现契约

§6 的列清单不变；本节补语义、路由与错误码。
wire 字段以 `spec/protocol/http/openapi.yaml` 为源，清单以 `docs/api/inventory.md` 为源。

### 6a.1 四态与状态转换

| 转换 | 触发者 | 结果 |
|---|---|---|
| `pending → answered` | `POST /api/v1/user-questions/{id}/answer` | 回调 Agent 成功后提交 |
| `pending → expired` | 截止、run 终态、迟到作答、读面惰性 settle | 落 `expired` + `settled_at` |
| `pending → cancelled` | run 终态 `cancelled`/`cancelling` | `cancelPendingForTerminalRun` |

- answered 路径：条件更新 `state='pending' AND (expires_at IS NULL OR expires_at > now())`；
  CAS 成功后同一事务内回调 Agent（`POST /internal/v1/agent/user-question/respond`）；
  只有 2xx 才提交 `answered` + `answer` + `settled_at`。
  非 2xx、超时或连接失败一律回滚（行留在 `pending`，可重试）。
- expired 路径：askTimed 截止、run 正常终态、迟到作答、读面惰性 settle 都落 `expired`。
- 迟到作答：CAS 失败后重读仍为 `pending` ⇒ 先懒结算为 `expired` 再抛
  `409 QUESTION_EXPIRED`（结算在事务外，避免 409 把结算一起回滚）。
- 读面惰性 settle：list 投影、`pendingCount`、单读在 deadline 后先按
  `expires_at <= now` 条件 CAS 落 `expired` + `settled_at`，见 §6a.5。
- cancelled 路径：run 终态 `cancelled`/`cancelling` 时 `cancelPendingForTerminalRun`
  终止即取消，与「正常结束 ⇒ expired」区分。
- 终态不回滚：`settle` 的更新只匹配 `state='pending'`，重复调用返回 0，
  绝不可能覆盖 `answered` 行。

### 6a.2 公开路由

三条路由都用 user Bearer，无 workspace 上下文。

| 路由 | 权限与结果 |
|---|---|
| `GET /api/v1/user-questions?state=&limit=` | addressee-only；返回 `{items, pendingCount}` |
| `GET /api/v1/user-questions/{id}` | addressee 或会话可见读者；统一 404 收口 |
| `POST /api/v1/user-questions/{id}/answer` | 仅 addressee；成功 200 + 结案视图 |

- 列表：addressee-only（`addressee_user_id = 调用者`，不是「我能看到的会话里的全部问题」）。
  `state` 目前只接受 `pending`；`answered`/`expired`/`cancelled` 返回
  `400 INVALID_REQUEST`，不是被静默忽略。
  `limit` 缺省 20、`<1` → 400、`>100` 夹到 100。
  `pendingCount` 与 `items` 同过滤条件、由行派生、不落计数器。
- 单读：addressee 或会话可见读者（`SessionReadAccess`：session owner 或已启用的
  受邀 HUMAN 参与者），两者拿同一响应视图；其余（含非 UUID 的 id）一律
  `404 QUESTION_NOT_FOUND`，无 403 分支。
- 作答：仅 addressee；可见性判定先于正文校验（非 addressee 即使体为空或非法也恒 404，
  不能当校验预言机）。
  addressee 空或纯空白 → `400 INVALID_REQUEST`（上限 2000）；
  成功 200 + 结案视图（`state=answered` + `settledAt`），不是 204。
  冲突码 `409 QUESTION_ALREADY_SETTLED` / `409 QUESTION_EXPIRED`；
  投递失败 `502 AGENT_QUESTION_DELIVERY_FAILED`（行留 `pending`）。

### 6a.3 CP → Agent 回传

`POST /internal/v1/agent/user-question/respond`（service Bearer，浏览器不得直连）：
体 `{questionId, sessionId, runId, answer}`。

200 = `accepted` 或 `already_delivered`（幂等重放；已投递 id 保留 1h 可重放）。

Agent 侧拒绝形态：

- `400 INVALID_REQUEST`：空答案
- `409 QUESTION_CONFLICT`：session 或 question 与等待中的提问不匹配
- `404 QUESTION_NOT_FOUND`：该 run 没有等待中的提问

CP 侧任何非 2xx、connect 5s / 请求 10s 超时、连接失败，统一
`502 AGENT_QUESTION_DELIVERY_FAILED` 并回滚；答正文只走这条 wire。

### 6a.4 relay 门、hint 与已知边界

- relay 门（`UserQuestionService.recordPending`）被拒一律不破流、不推 hint：
  - 未知 run 或所有权不符 → `502 AGENT_EVENT_ID_MISMATCH`
  - 提问参与者不属于该 run 的 responder → 同码 `502`
  - run 所属 Session 缺失或归档，或 addressee 读不到该 Session
    → `409 QUESTION_SURFACE_UNAVAILABLE`
  - 同 run 已有 live approval → `409 QUESTION_APPROVAL_PENDING`
  - 同 run 已有未决问句 → `409 QUESTION_ALREADY_PENDING`
- CP 日志事件：`run_question_asked` / `run_question_refused` / `run_question_relay_refused` /
  `run_question_answered` / `run_question_expired` / `run_question_cancelled`
  （只带 questionId、runId 与长度）。
- root / child 同一规则：`parent_run_id` 不再是一刀切拒绝条件。
  子会话是一等团队会话，child run 只要满足「Session 有可交互人类 + 调用方属于该 run」
  即可提问。Agent 侧也不再按 `parentRunId` 本地拒绝，准入只由 CP 判定。
- `409 SUBAGENT_QUESTION_REFUSED` 不再是 child-run 的拒绝码。
- 结算不推送：`user_question` hint 只在提问落库后推一次（`state=pending`）；
  `answered`/`expired`/`cancelled` 不改推 hint——作答方从 `POST answer` 的响应收敛，
  其他标签页或其他设备靠重读投影收敛。
- `first_delivered_at` 写点：`pending` hint 只在成功投递给至少一个 live 用户连接后写首次值；
  无连接时保持 NULL，后续重试成功再写，且永不覆盖已存在值。推送失败不回滚 durable 问句。
- 重复 hint 不保证去重：同一行可能因重投递被再推一次（幂等靠读面，不靠 hint 计数）。

### 6a.5 读面惰性 settle

- 触发点：`GET /api/v1/user-questions`（列表投影 + `pendingCount`）与
  `GET /api/v1/user-questions/{id}`（单读）在返回前先结算超期行。
  前者按 addressee 批量（`settleExpiredForAddressee`），后者按主键单行
  （`settleExpiredById`，读一行不会碰到别人收件箱）。
- 条件批量更新 `state='pending' AND expires_at <= now`，与作答 CAS 同一谓词、同一状态机；
  落 `expired` + `settled_at`（终态不回滚，重复结算返回 0）。
- 读接口是可写事务：只在 `changed > 0` 时记 `run_question_expired`
  （`reason=read_after_deadline`）；没有超期行时行为与纯读一致，
  投影与计数仍是派生值、不落计数器。
- 结算不推 hint：与 §6a.4 同一条口径——结算不改推 `user_question`，
  其他标签页或设备靠重读投影收敛。
- 冻结词汇不变：超期行作答仍 `409 QUESTION_EXPIRED`，
  不降级为 `QUESTION_ALREADY_SETTLED`。
- 无调度器（已知边界）：CP 无后台扫描线程——从不被读、且 run 未到终态的行仍可能长期
  `pending`（等下一次读面或 run 终态清理）；Agent 侧超时只返回 `no_answer`，
  不回调 CP settle。

## 7 不扩契约

- 本文件冻结的面之外不新增事件名、计数维度或路由；用户通道之外若有新面，
  必须先改本文件再落码。
- 路由总量：4 条 public（`user-events` + 3 条问答）+ 1 条 internal（Agent 回传）；
  `docs/api/inventory.md` 与 OpenAPI 登记同一集合。
- `FrozenWakeEventNameScanTest` 守护 `wake_*` 事件名集合，不覆盖 `user-events` 通道；
  故用户通道事件名在本文件冻结，并由契约测试断言（防止后续静默新增）。

## 8 验证

- 游标：覆盖推进与 clamp。
- 用户级可见性与跨用户隔离。
- 问答：四态转换、公开路由错误码、relay 门拒绝形态、读面惰性 settle。
- 事件名封闭：契约测试断言五个事件名之外没有新增。

## 决策

### one-projection-for-visible-and-addressee

- 结论：会话可见者与 addressee 拿同一读面投影，字段集不按角色裁剪，差异只在作答权。
- 边界：问题与回答最终都会作为消息进入会话流；若将来要按角色屏蔽字段，先改本节再落码。
- 反例：对非 addressee 屏蔽 `answer`，让投影与消息流各说一套。
