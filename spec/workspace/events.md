# Workspace 文件事件

> 契约状态：`proposed`  
> 实现状态：`partial`（持久身份、CP ingress、显式文件订阅，以及统一 automation 事件/订阅/投递底座已落地；真实 watcher 全链路未验收）
> Owner：Runtime watcher（持久 spool）+ CP trigger ingress/sequence/SSE 映射
> 消费者：UI Workspace store、CP refresh、Runtime file tools  
> 来源：PLAN-0389、PLAN-0350、DEV-015；自动化事件底座 task-1704，文件事件 task-1713/1714
> 更新日期：2026-12-01

## 事件语义

Runtime watcher 只发送 Workspace-relative POSIX path 与 `created/modified/deleted` hint。
CP 分配 sequence、做 Workspace authorization 并向 UI 发送 Workspace SSE。
文件正文/目录树通过 HTTP/MCP 查询，事件不是正文 source。

事件队列有界且非阻塞；overflow、watcher error、canonicalization failure 转 `snapshot_required` 或显式 watcher failure。不得发送 host absolute path、secret、完整文件内容或 checkpoint ref。

## 持久事件身份

- Runtime 必须在首次发送前生成 opaque `sourceEventId`。
- 同一事件的所有 HTTP 重传必须沿用同一 `sourceEventId`。
- Runtime 必须把未确认事件写入有界持久 spool，收到 CP 2xx 后才能淘汰。
- CP 5xx 或传输失败保留 spool 行并退避重传；CP 4xx 记 dead-letter 读数后淘汰。
- CP 以 `workspace.file.changed:<sourceEventId>` 做事件级去重。
- CP SSE 的 Workspace-local `sequence` 只作 UI 顺序提示，不是自动化事件身份。
- spool 溢出或无法持久化时只能报告 `snapshot_required`/watcher failure，不得伪造事件。

## 自动化订阅边界

- watcher 与 Runtime ingress 只能登记事实，不得直接启动 Session、Agent run 或 Workspace Job。
- 文件事件只有登记成功并完成订阅 fan-out 后，才允许由固定 Action 执行器消费。
- Action 必须是 `notify_human`、`start_agent_run` 或 `start_workspace_job` 之一。
- 创建 run/job 的 Action 必须把 `{rootEventId,causationEventId,automationDepth}` 写入目标行；其终态事件原样续传根与直接原因，并保持同一深度。
- `automationDepth` 从根事件 `0` 起算，派生对象自身为 `1`；深度 `4` 的投递不得再创建 run/job，避免出现第五层自动化。
- `notify_human` 与 `advise` 不创建新的执行对象，不扩展因果深度。
- 订阅管理复用 `trigger_subscriptions` 与 `trigger_deliveries`，不建第二张订阅表或第二套事件总线。
- 文件订阅只接受 `eventType=workspace.file.changed`。
- `filter` 必须含非空 `pathPrefixes` 与 `changeTypes`，change type 只允许 `created/modified/deleted`。
- `start_agent_run` 必须显式给出 `sessionId` 与 `prompt`；`start_workspace_job` 必须显式给出 `command`。
- `notify_human` 只能使用 `self/taskOwner/taskLeader/participants/completedBy` 封闭 selector。
- 执行前按 owner 当前 Workspace membership、Session 准入或 `EXEC` 权限重新鉴权；创建时快照不作数。
- 投递按 `subscriptionId + path` 限速；超限把 delivery 记为 `cancelled` 且 `lastError=skipped_rate_limited`。
- 禁用订阅必须取消该订阅的 pending delivery。
- 同一 `sourceEventId` 重放只产生一条事件事实、一条 delivery 与一次 Action 效果。
- 订阅必须按 Workspace、owner、path 范围、change type、权限与速率同时判定。
- 文件事件本身不得隐式生成 checkpoint capture 或 import job。

## 订阅与 owner

- 事件以 `workspaceId` 为权限与订阅主键，不依赖 Session；Workspace 可在无 Session 时继续发事件。
- UI Workspace SSE 与 Chat SSE 分离；断线后通过 snapshot/HTTP refresh 补偿，不假设 exactly-once replay。
- CP sequence 只是 UI 顺序提示；Runtime 不生成可持久化全局序号，automation 身份只用 `sourceEventId`。

## 负向约束

- watcher/ingress 不得直接生成 checkpoint capture、import job 或 Session。
- 显式订阅 Action 只能通过领域命令服务生成 run/job，不得绕过权限、配额与幂等。
- 没有持久 `sourceEventId` 的文件事件不得进入自动化事件总线。
- checkpoint capture/restore 不生成 file event replay；restore 后以显式 snapshot/refresh 重新读取。
- sequence gap 只能触发 `snapshot_required`，不能伪造中间事件。
- watcher stop 随 Workspace destroy/eviction 清理；失败路径不得遗留进程、队列或端口。

## 验证映射

- 当前实现：Runtime `workspace_events.rs` + `ws_file_handler.rs` 持久 spool、PLAN-0350。
- CP ingress：`RuntimeWorkspaceEventIngressService` 写 `trigger_events`，controller 在事务后发布 SSE。
- CP route/SSE/OpenAPI：CP Workspace Event controller/inventory。
- 文件订阅校验：`TriggerFileSubscriptionService`；限速与投递门禁：`TriggerFileRateLimiter`。
- 自动化事件登记、订阅与 delivery：task-1704 底座。
- 领域事件：approval/chat/job/schedule/calendar/task 分别由 task-1709/1710/1711/1712/1705/1706 接入。
- webhook 事件：task-1715/1716 接入。
- queue overflow、断线、snapshot refresh：PLAN-0389 T3.3/V7，尚未完成。
