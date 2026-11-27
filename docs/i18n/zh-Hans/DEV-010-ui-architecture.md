---
title: DEV-010 - UI 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 10
status: active
created: 2026-09-03
updated: 2026-10-31
---

# DEV-010: UI 架构

> Vue 3 + Pinia + vue-router + Vite + Tailwind CSS 4 + reka-ui。UI 只与 CP 对话（`fetch POST` + 持久 SSE），不直接调用 Agent 或 Runtime。与 DEV-017 以"UI 实现 vs Session 领域"分界：路由/视图/组件/传输层归本文，store 职责边界与跨视图同步归 DEV-017。

### SPEC 指针

跨页面交互状态、设计系统和无障碍契约见根级 proposed SPEC：

- [`spec/ui/interaction-model.md`](../../../spec/ui/interaction-model.md)
- [`spec/ui/design-system.md`](../../../spec/ui/design-system.md)
- [`spec/ui/accessibility.md`](../../../spec/ui/accessibility.md)

这些 SPEC 不复制 OpenAPI/SSE schema，也不替代 feature PLAN 的具体页面流程。

## 0.1 工作区上下文（PLAN-0559）

- 工作区放 URL + sessionStorage；localStorage 只保留 token/user。
- 每个 workspace-scoped 请求带 X-Workspace-Id；切工作区清 workspace-scoped 缓存并丢弃旧响应。
- 角色 OWNER/EDITOR/VIEWER；VIEWER 隐藏写入口，服务端仍以 403 为准。
- 跨标签登出用 BroadcastChannel + storage 兜底；不广播工作区切换。


## 1. 路由与布局

`packages/ui/src/router/index.ts`：

| 路由 | 组件 | 说明 |
|------|------|------|
| `/` | redirect | → `/workspace` |
| `/workspace` | `WorkspacePicker`（AppLayout 内，无 tab 上下文时） | **显式工作区选择面**（PLAN-0608）：角色取 `GET /workspaces` 权威值；已有 tab 上下文时守卫重定向到 `/workspace/{id}` |
| `/workspace/:workspaceId` | WorkspaceView（AppLayout 内） | 工作台（文件树 / 主区 / dock 三栏）；可处于无 Session 空态 |
| `/workspace/:workspaceId/session/:sessionId` | WorkspaceView（AppLayout 内） | 选中该 Workspace 内的 Session 并显示会话页面 |
| `/workspace/:workspaceId/environment` | WorkspaceEnvironmentView（AppLayout 内） | Workspace 执行环境 |
| `/workspace/:workspaceId/settings` | WorkspaceSettingsView（AppLayout 内，PLAN-0560） | 四个**真 tab**：配置（per-workspace 层域）/ 本工作区 MCP / 本工作区技能 / 常规（OWNER 可改名/删除）；成员已升为一级页（该任务），旧 `?tab=members` 重定向过去；旧 `?tab=credentials\|knowledge` 回落「常规」并给迁移提示条（不 404、不静默跳走）；MCP 与技能的本工作区层由该裁定搬回本页  <!-- task-236 D-1432 task-41 --> |
| `/workspace/:workspaceId/scheduled-tasks` | ScheduledTasksView（AppLayout 内） | 定时任务；作为**中间标签栏**的一个标签参与路由投影（`router/index.ts`） |

所有 Workspace 路由共用 `AppLayout`。`AppLayout` 是**两层左栏 + 主区**：最左 `GlobalRail`（可折叠：56px 纯图标 ↔ 图标 + 文字）+ 导航面板（默认 **280px**，可收起/可拖 220–360）+ 主区。工作台内容由 `WorkspaceWorkbench` 承载（结构见 §2 的 `WorkspaceView` 条），顶部有**中间标签栏** `WorkspaceTabBar`（现有路由的投影，不新增路由；`chat` 恒开、其余三个为按 workspace 持久化的打开集合）。无 tab 上下文访问 `/workspace` 时渲染**显式工作区选择面** `WorkspacePicker`（PLAN-0608）。Chat 是 Workspace feature 内的 Session 视图，不再有独立 `/chat` 路由；旧的未匹配路径回退到 `/workspace`。Session id 不能替代 Workspace id（PLAN-222，归档 plans/archive/20260911/PLAN-222-XH-lazy-workspace-execution.md）。

## 2. 视图分层

- **WorkspaceView**（`features/workspace/pages/WorkspaceView.vue`）：**装配层** —— 自身只做路由/布局编排，工作台内容由 `WorkspaceWorkbench` 承载（rail 56 + 导航面板 + 文件树 / 主区 / dock 三栏，结构见 §1 与本条）；有选中 Session 时挂载 Chat，否则显示创建 Session 空态；**遇到 `400 WORKSPACE_CONTEXT_CONFLICT` / `409 WORKSPACE_CONTEXT_REQUIRED` 回退到工作区选择面 `WorkspacePicker`**（PLAN-0608），不弹死路 toast。Workspace 创建入口统一为 `WorkspaceCreateDialog`（PLAN-0384：空态入口 + 工具栏「添加 Workspace」共用同一弹窗）。流程 = 存储方式（托管副本/直接使用目录）→ 仅 direct-attach 走 Runtime-visible source browser 选目录 → 真实 capability 预检驱动的执行模式卡片（MXC experimental / windows-host 高风险 / docker 后置禁用）→ 确认摘要与宿主风险确认 → 创建（`Idempotency-Key`）。托管副本 v1 仅文件导入（Docker 执行后置），不提供执行模式选择；工作区改名/删除走 `WorkspaceSettingsView`（`features/workspace/pages/WorkspaceSettingsView.vue`，PLAN-0560：常规区 OWNER 可编辑/删除 + 二次确认，配置区复用 `ConfigLayerPanels`，MCP 为 `WorkspaceMcpPanel`；旧 `WorkspaceSettingsDialog` 已退役）；移动端（<768px）为独立 IA（§7：树 Sheet + Chat 底部抽屉）。
- **ChatPanel**（`features/workspace/chat/components/ChatPanel.vue`）：Workspace Chat 的内嵌对话组件（消息列表 + 输入框 + SSEStream）；接收 `sessionId` prop；附件写入入口 `handleSend`。
- **FollowUpQueuePanel**（`features/workspace/chat/components/FollowUpQueuePanel.vue`，PLAN-0442）：ChatPanel 内联的 durable Follow-up 队列面，纯 snapshot 驱动——FIFO 计数（含硬上限 5）、逐项撤回、整队暂停时的 Continue、容量 footer；admitted child 不提供撤回，attempted `child_ambiguous` completed 项以消息状态回显。Run 进行中 `InputArea` 以 `chat-queue-button` 提供显式「排队」（`POST /api/v1/sessions/{sessionId}/follow-ups`，带 Idempotency-Key），与普通发送语义区分——队列未清空时普通发送由 CP 409 拒绝。刷新/重连后由 snapshot 恢复，不依赖 SSE 内存态；设计预览与用户视觉批准见 `plans/PLAN-0442-XH-run-guidance-follow-up/design.md` 决策 #24。
- **GuidancePanel**（`features/workspace/chat/components/GuidancePanel.vue` + `composables/useGuidance.ts`，PLAN-0530）：运行中 Run 的独立「指导当前运行」面，与 Send/Follow-up/Stop 完全分离（独立 i18n 命名空间 `chat.guidance*`）。数据唯一源自 CP 快照 `GET /api/v1/chat/runs/{runId}/guidance`（无 Guidance SSE 事件，裁定候选①）；提交走 `POST .../guidance` + `Idempotency-Key`。按 CP `sequence` 升序展示来源/时间/状态（`pending`/`consumed`/`terminal_expired`）。输入仅当 UI 投影状态 ∈ `{executing, thinking, awaiting_approval}` 时可用（映射 CP `{running, streaming, awaiting_approval}`）；Run 终态后输入隐藏但 **列表保留**（`ChatPanel.lastRunId`），切换 Session 时清空。刷新时机：挂载、提交后、streaming 停止、`runRecovery` 信号、会话 SSE 重连（`handleDerivedStateRefresh`）。终态收敛见 `spec/session/chat-run-operation.md` §Run Guidance。错误恢复（PLAN-0536）：`409 GUIDANCE_RUN_NOT_ACTIVE` → 内联横幅 + **清空草稿**（`useGuidance.submit` 返回 `ok|clear|keep` 判别结果）；其余错误保留草稿。前者无法在浏览器断言（409 到达时 Run 已非活跃、输入按 §3.1 卸载），由 `__tests__/GuidancePanel.spec.ts` 覆盖。
- **WorkspaceToolbar**：只保留**聊天级**控件（上传/刷新等）；**会话下拉已删除**（PLAN-0582 T4.1/S1）——会话切换只走导航面板；页面级入口（Environment / Settings / 定时任务）改由**中间标签栏**承接（`WorkspaceTabBar`，S3a），不再在工具栏按路由整页跳转；移动端收敛为 ＋ 新建对话 + ⋯ 溢出菜单。
- **FileNodeMenu**（`features/workspace/components/FileNodeMenu.vue`）：reka-ui `ContextMenu` 封装；文件：Rename/Move/Duplicate/Copy Path/Delete；目录：New File/New Directory/Rename/Move；文本走 `write_file` MCP，二进制走 `POST /api/v1/files/upload` FormData（PLAN-262 M0/B-3）。
- **Sidebar（导航面板）**：面板头 = **工作区行**（当前工作区名/切换/新建/导入/成员入口）+ 新建对话 + 会话搜索框 + 会话树；「New Chat」在当前 Workspace 打开创建 Session 流程；Session 列表点击跳 `/workspace/:workspaceId/session/:sessionId`。**底部孤立「Workspace」导航项已删除**（PLAN-0582 S1）：工作区入口只在面板头，`<1024` 时面板变 sheet 抽屉；缺失工作区时 fail-closed。

## 3. 五组件族

位于 `packages/ui/src/components/ui/`，聊天界面自研组件（已替代旧第三方虚拟列表方案）：

设计经验（shadcn-vue 官方组件对照，详见 PLAN-243 附录 A）：

- **分层纪律**：对齐/头像/时间戳上浮 Message，Bubble 只管 surface（自研已做到，予以确认）。
- **状态显式化**：上传态用 `state` prop 驱动，不从 service 派生。
- **无障碍基线**：装饰图标 `aria-hidden`、不可用按钮 `inert` + `tabindex=-1`、思考态 `role=status`（缺失项，做 a11y pass 时补）。
- **BubbleGroup**：同发送者连发合并，治工具调用 burst 刷屏。
- **Footer actions 位**：copy/retry/feedback 标准位置，hover 栏向其收敛。
- **耦合结论**：五族本体零 store 引用（已取证）；耦合在容器层属正常分离；MessageItem 身兼三职可拆（观察项）。

| 组件族 | 用途 |
|--------|------|
| `message-scroller/` | 滚动容器：following-bottom → free-scrolling → anchored-to-message → settling-jump 状态机；`shallowRef` + `data-*` 避免高频响应 |
| `message/` | 消息卡片：Message / MessageGroup / Avatar / Content / Header / Footer |
| `bubble/` | user / assistant / system 气泡，cva 管理 |
| `attachment/` | 媒体/文件/动作按钮，state/size/orientation 变体 |
| `marker/` | 时间/状态分隔线 |

## 4. 传输层（会话级持久 SSE，PLAN-230）

> 分层原则：**传输基元全用第三方，自研只做会话语义**。基元：`@microsoft/fetch-event-source`（UI）、Spring `SseEmitter`（CP）、HTTP SSE；自研约 800 行：chatTransport（单飞/退避）+ useSSE + SSEStream + useStreamParser，以及 CP `SseEmitterManager`（单活/generation/租约/409）。市面方案（AI SDK useChat、TanStack ChatClient）解决的是标准协议通用聊天，自创会话语义无现货；跟踪 TanStack AI（见 PLAN-243 TD-2），多设备/多会话时重估。

```mermaid
%%{init: {'theme': 'neutral'}}%%
flowchart LR
    T["chatTransport<br/>(单飞连接 + 退避重连)"] --> S["SSEStream<br/>(hint 分流 / parser 替换)"]
    S --> P["useStreamParser<br/>(MessagePart 分类)"]
    P --> C["chatStore<br/>(Message.parts)"]
    C --> V["Message 气泡渲染"]
```

- **chatTransport**（`services/chatTransport.ts`）：按 `sessionId` 单飞连接（`connectionGeneration` + `intentionalStops`）；`onerror` 指数退避（250ms 起，上限 5s）；`onclose` 调度重连（无次数上限，`intentionalStops` 才停）；401 清 token 跳 `/login`。
- **useSSE**（`features/workspace/chat/composables/useSSE.ts`，返回 `connect/disconnect/sendMessage`，未提供连接确保方法）：发送前由 `SSEStream` 手工确认连接（未连则 `connectSession` + 等待）；CP 侧 409（`SSE_SUBSCRIPTION_REQUIRED` / `CHAT_IN_PROGRESS`）由调用方处理，UI 无自动 409 重试分支。
- **SSEStream**：带 hint（`reasoning`/`text`）的 token 走 `chatStore.appendToParts` 追加；无 hint 时经 `useStreamParser.handleToken` 再 `replaceStreamingParts` 整量替换；`done` 仅结束 run；`heartbeat` 15s 不进业务气泡。
- **run 级分流（PLAN-0645 M2，2026-11-04）**：会话 SSE 是持久的，且同一连接可同时承载 **`maxConcurrentRunsPerSession`（默认 2）条 run**（M0/M1 已放开准入）。因此传输层到视图层全部按 `runId` 分流，禁止再假设"一个会话一个实时气泡"：
  - 回调签名：`onStart(runId?)`、`onToken(token, hint?, runId?)`、`onDone(outcome?, runId?)`；`onStart` 每个 run 只触发一次（新气泡），`done`/`error` 只收敛**自己**那个 run。
  - `useSSE` 的 scope 是 `Map<runId,{contentStarted}>`（`""` 为 runId-less 旧事件的兜底 scope，且永不抢占带 runId 的 token）；`isStreaming` 是会话级聚合（最后一个 scope 关闭才 false）。
  - `chatStore` 的 live 气泡以 `(sessionId, runId)` 复合键寻址（`getStreamingMessageId(sessionId, runId?)`、`appendToParts(..., runId?)`、`finalizeStreaming(sessionId, runId?)`…）；`202` 迟到时 `adoptRunId` 把兜底 scope 的气泡 re-key 到真实 runId（否则会多出一个气泡）。
  - `SSEStream.vue` 的 parser / 终态错误 / responder 归属都是 per-run（`parsers`/`terminalErrors`/`responders` 三个 Map）；envelope 的 `participantId` 不带 runId，由下一次 run 级回调消费并写进对应气泡。
  - **wire 前提（T0.2 条款，见 OpenAPI `GET /api/v1/events`）**：run 级事件必带 `runId`，CP 在 relay/dispatch 出口补戳（producer 显式值优先）。新增 run 级事件时必须带 `runId`，否则客户端无法分流。
- **useStreamParser**（`features/workspace/chat/composables/useStreamParser.ts`）：token 实时分类为 `MessagePart[]`（`text`/`reasoning`/`citation`/`artifact`）；`Message.parts` 替代旧 `marked`；代码渲染经 `MarkstreamCodeBlockAdapter` + `parts/TextPart`。

### 4.2 多主体线程渲染（PLAN-0659）

会话是**多主体**的（人类参与者 + 多个 Agent principal），同一条线程会混多个产出者。四个 UI 契约（全部是**呈现层投影**，不改 SSE wire、不改投递后端、不新增设计 token）：

- **run 分组（T1.1）**：`chat/runView.ts` 提供 `runShortCode`（**仅展示**，任何断言/身份一律用全文 `runId`）与 `formatRunDuration`（`createdAt → terminalAt`，在途不显示耗时、不挂定时器）。`MessageList` 按相邻 `runId` 分段：分组态下每个 run 一条 `RunGroupHeader`（run 短码 · 主体名 · 状态 · 耗时），组内消息缩进（`run-group-body` 左边框）；**run 数 ≤1 不分组**（单 run 不增噪音）；**失败/取消默认折叠**为单行 run 头，点击可展开。数据源：`GET /chat/sessions/{id}/runs` 摘要 + message 自带 `runStatus/terminalOutcome` 兜底；`ChatPanel.sessionRuns` 在**会话激活期只有追平循环一个消费者**（每个 tick 写摘要；终态点仅在无追平循环时补拉）——同一事件两个消费者会让调用次数语义漂移（该缺陷教训）。 <!-- BL-228 -->
- **actor 徽标（T1.2）**：`chat/actorView.ts#actorOf` 只从**服务端归因**派生（`Message.participantId` → 会话参与者花名册行）；无归因 ⇒ 不渲染、不猜 PRIMARY。`hasMultipleActors`（≥2 个不同产出者）决定是否给**过程行**（`ProcessRow` 的思考/工具卡）挂徽标：首字母圆点 + 名字，`data-actor-principal-id`/`data-actor-kind` 是 DOM 断言面。**颜色中立**（不引入 per-principal 色值，D31-10 裁定）：可辨靠首字母 + 名字 + kind。
- **投递语义（T1.3）**：`chat/deliveryView.ts` 输出消息头三态 `发送→(A) · @被@者(高亮 chip) · 抄送→(B,C)`。TO/CC 来自 composer 发送参数（`asParticipantId` / `cc`），由 `ChatPanel` 写成 `Message.delivery` 的**本地发送态视图**（不落 localStorage、不进 wire）；`@` 从正文 + 花名册重建（长名优先、只认完整 token）。三态去重（@ 不再进抄送名单）；只有 `role=user` 做 @ 重建。**限制（该缺陷，P3）**：投递语义没有持久载体 ⇒ 会话重载后 TO/CC 丢失，@ 仍在。 <!-- BL-239 -->
- **委派 DAG（T1.4）**：`chat/delegationGraph.ts` 把 sessions 投影成父→子图（`kind=SPAWN` + `spawnedFromSessionId`，与 0655 会话树同源）；节点状态来自父会话 derived-state、预算来自根会话 delegation-usage。`DelegationDagPanel` 在右栏 dock（tab `delegation`，工具栏入口），SVG 自绘边（不引图库）；**截断/孤儿/环三种脏数据显式化**（`truncated` 提示、孤儿不硬挂、环按当前会话为根并防递归）。根=当前会话祖先链顶端；DFS 序、`depth` 从 0。
- **投影前提**：会话列表必须透传 OpenAPI `Session` 契约里 required 的 `kind`/`spawnedFromSessionId`/`spawnedAt`（`api.ts#normalizeSession`，曾丢过这三个字段导致 0655 树/0659 DAG 在真实链路恒空，`d880d705` 修复）。历史消息无 `participantId` 归因（**该缺陷**）时：身份行与 actor 徽标都不渲染——不猜。 <!-- BL-197 -->

### 4.1 Workspace 级事件 SSE（PLAN-0350）

- `useWorkspaceSSE` 按 `workspaceId` 建立独立订阅，Workspace 无 Session 时同样启用；连接 key 使用 `workspace:<id>`，不与 Chat SSE 共用 Session 语义。
- `WorkspaceEvent` 只携带相对路径、变更类型、来源和 Workspace-local `sequence`；`Last-Event-ID` 由 `chatTransport` 保存并在重连时发送。
- `file_changed` 触发 Workspace store 刷新；未修改的打开文件重读，本地有未保存修改时只显示冲突提示；`snapshot_required` 触发既有 HTTP/MCP 文件树补偿。
- 文件内容、目录树和大数据不进入 SSE；完整契约以 `docs/api/inventory.md`、`plans/PLAN-0350-XH-channel-heartbeat/spec/` 为准。

## 5. 附件 UI 流 / i18n / 主题

- **附件**：`services/attachmentService.ts`（函数模块）批量上传 `POST /api/v1/sessions/{sessionId}/attachments` + 前端白名单/500 MiB 大小校验；上传入口在 `InputArea`（`ChatPanel.handleSend` 只负责发消息 + 透传 fileIds）；`InputArea` 有文本则合并发送、无文本则纯附件消息；`MessageItem` 用 `/api/v1/files/{fileId}` 渲染；workspace 文件经 `POST /api/v1/files/upload` 可写，单文件上限 64 MiB（附件只读约定见 DEV-017）。
- **图片**：拖拽/选择自动 Canvas 压缩（`maxDimension(file, 2048)`）；PDF 经 pdfjs-dist（动态 import）预览 + 文本提取。
- **i18n**：`t()` 国际化，`zh-CN`/`en-US` 双 locale；约定 `t()` 消息避免 `{...}` 占位（部分历史文案仍含，已知例外）。
- **主题**：dark / light / system（`ConfigSettings` 下拉选择）；reka-ui（shadcn-vue 封装层共存）+ Tailwind v4 HSL 变量。**默认视觉语言 = B（密集，D31-M2）**：token 在 `packages/ui/src/styles/main.css` 的 `:root`（正文 14px / 行高 20px、间距 4px 步进、圆角主档 4px、唯一强调色 `#2450c8`；该裁定之前是 3.5px 步进 + 行高 1.55，见 `main.css:290` 的 `@theme` 注释），A/C 仅经 `?variant=a|c` 作对比与回归覆盖，组件不得散落新色值。 <!-- D-1842 -->
- **反馈**：Toast（vue-sonner）为主要反馈渠道；另有确认弹窗（ApprovalModal/ConfirmModal）与表单内联错误；日志 console / IndexedDB 10k 两路有效，telemetry 发送当前禁用（详见 DEV-004）。

## 6. ChatRun 与 toolMode

`ChatPanel` 默认使用 `toolMode=none`；WorkspaceView 显式传入 `toolMode=workspace`。`SSEStream` 将 `provider`、`model`、`toolMode` 和新的 `Idempotency-Key` 一并提交。Chat UI、ChatStore 和 Chat 生命周期 UI 适配位于 `features/workspace/chat/`；SessionStore 与 CP canonical Session/Message/ChatRun lifecycle 不随 UI feature 迁移。

发送状态分为 transport run 与 assistant content 两层：CP 返回 `runId` 后才加入 user message，首个 token/reasoning/artifact 才创建 assistant。`error`、`partial`、`ambiguous` 会结束发送态并保留可恢复状态；空 assistant 直接移除，inline error 与 Toast 使用同一 payload。

## 7. Workspace 移动端独立 IA（PLAN-262 决策 15）

> **移动端：MVP 阶段不新增适配与功能（2026-11-10 用户裁定），既有实现与用例保持不变。**
> 即：不再为新 UI 写移动端布局 / 抽屉 / 断点；本节描述的既有移动端实现与其既有测试**照原样保留并继续跑**（它们是既有设计的回归保护）。解锁条件：桌面 MVP 验收后由用户解除。

移动端（`<768px`，Tailwind `md:` 断点）不是桌面三栏的响应式压缩，而是独立信息架构：

- **单栏栈**：顶栏汉堡按钮（唤出文件树 Sheet）+ 面包屑 + Environment 入口；编辑器全屏；桌面左右栏 `hidden md:flex` 隐藏。
- **文件树**：`Sheet side="left"` 全高抽屉（`features/workspace/components/MobileWorkspaceSheet.vue`），树组件与桌面共用 `FileTree`（同一 store/受控 expanded）。
- **Chat**：底部抽屉（`features/workspace/components/MobileChatSheet.vue`，`Sheet side="bottom"` `h-[75vh]`）+ 右下角浮动 Chat 按钮；与桌面 ChatPanel 共用 Session store。
- **右键菜单**：移动端长按触发 ContextMenu（reka-ui 原生语义），复杂操作走底部操作 Sheet。
- **弹窗**：Create/Settings/Prepare 在移动端全屏 Sheet 化（`SheetContent side="bottom"`）。
- **验收**：桌面 1440 为 M3/M4 Visual 基线；移动 390px 独立 Playwright viewport + 截图验收（PLAN-262 §5.1）。

## 8. workspace 复杂 UI 基座（PLAN-262 决策 14）

workspace 文件管理 UI 基于 reka-ui 无头原语 + 仓库内本地拷贝式封装（`components/ui/context-menu/`、`components/ui/tree/`）；组件源码按 shadcn-vue 设计约定维护，不依赖 shadcn-vue CLI 包：

- **ContextMenu**（`ContextMenu/ContextMenuTrigger/Content/Item/Separator`）：键盘导航/焦点管理/ARIA/子菜单内置；`@select` 为选择事件（`preventDefault` 可阻止关闭）；长按=移动端右键。
- **Tree**（`TreeRoot/TreeItem`，受控 `v-model:expanded`）：`getKey=node.path`、`getChildren=node.children`；`expandedPaths`（store `Set`）↔ 数组双向映射；`update:expanded` 在搜索态下不回写（搜索展开为临时并集）。
- **约束**：`TreeVirtualizer` 封装已就位但默认关闭（当前树全量递归加载，虚拟化收益待大数据量验证）；`AlertDialogAction` 点击无条件关闭——需“校验失败保持打开”的场景（如删除二次确认）必须用普通 destructive `Button`（PLAN-262 E-3）。
- **测试约束**：reka-ui MenuItem 的程序化选择在 jsdom 下不可行（内部 armed ref 无法被合成事件置位，6 种组合已验证）；组件交互连接层由 Playwright 覆盖，单测只覆盖菜单内容判定与 store 分支（PLAN-262 §5.1 备注）。

## 9. 设置信息架构（PLAN-0752，已实施）

设置区不再是「一组路由各挂一页」：**层 × 域**是唯一骨架——**层由路由决定**（`/settings/instance/**` 与 `/settings/user/**` 各自是独立页面，URL 可分享、浏览器后退可用），域决定页签。

- **矩阵单一来源**：`packages/ui/src/lib/settingsIa.ts`（本模块只做**查询与分组**：`LAYER_DOMAINS` **由 `stores/config` 提供**）、`settingsLayerForPath()`（兜底页按路径推层，避免 404 顶着错的层标题）、`settingsDomainPath()`（域 → 设置区路由）。矩阵现状（2026-11-14 复核，与 `stores/config.ts:164-192` 一致）：**instance 11 / user 8 / workspace-default 3 / per-workspace 3**（该裁定 49A 与 PLAN-0766 T2.4 让模型 4 域退出工作区层，该任务再撤 `agent-templates`、并把 `agent-profile` **迁出设置区**：旧路径 `/settings/{instance,user}/agent-profile` 302 → `/members`）。**`INSTANCE_DOMAINS` 仍是域宇宙 12 域**（域类不减、矩阵格减），别把两个数写成同一个。 <!-- D-1122 task-485 -->
- **组页（一页多段、域不合并）**：注册表 `lib/settingsIa.ts#SETTINGS_GROUPS` 现有 `model-config`（llm-provider / context-policy / api-request-templates）与 `agent-config`（agent-templates / agent-runtime，该任务新增）两组；组 id **不是域 id**、不进 `INSTANCE_DOMAINS`/`LAYER_DOMAINS`；某层是否成组 = `groupDomainsForLayer()` 与该层矩阵求交集后 **≥2** 个成员；通用壳 `views/settings/SettingsGroupView.vue`，新增组 = 注册表一行 + `router/index.ts` 的 `SETTINGS_GROUP_VIEWS` 一行 + i18n 三键。 <!-- task-485 -->
- **路由**（`packages/ui/src/router/index.ts`）：`/settings/:layer/:domain` 承载 instance/user，`/workspace/:workspaceId/settings` 用 `?tab=` 承载工作区层，`/settings/*` 兜底 404；旧 `/settings/knowledge` **已直接删除**（决策 10：一次性改、不留 redirect）。知识库在 CP 侧是**后端缺口 G3**（无库实体），资源区落点 `/resources/knowledge` 是缺口说明页；`KnowledgeBaseView` 当前没有任何可达页面挂载它，行为由组件级用例钉住。
- **左栏**：`components/settings/SettingsSidebar.vue`（**按层分组、可折叠；不做层切换器**——层写在地址里，当前层默认展开，展开另一层只是「看一眼」，点其条目即跳该层路由）。**资源组已整体搬出设置区**（PLAN-0772 M2 / 该任务）：`SettingsResourceNav.vue` 现在是**资源模块**左栏的行渲染件（`ResourcesLayout` 传 `activeId`），设置区不再有它；搬走后设置区左栏条目只剩「配置域 + 实例运维与安全」，入口数 = 域数 − 组折叠 + 组入口（实例层再减按权限过滤的项，`SettingsSidebar.vue:190-203` 是唯一过滤算法、`:209-214` 是唯一计数算法）。**可复算读数**：用户层 8 − 3（两个组各折叠 3 域 → 2 条组入口）= **5**；实例层 11 − 3 + 2 运维 + 5 安全 = **15**，再按权限减 —— 缺 `MANAGE_ROLES` 少 `roles` ⇒ **14**，也非实例管理员再少 `config-locks` ⇒ **13**。`e2e/mock/resources-ia.spec.ts` 钉着实例管理员视角的 **14**。全局设置只有**实例 / 用户**两层，工作区设置在各工作区内部（见本节「工作区层入口是 tab 不是新页」一条），左栏不出现工作区层。 <!-- task-188 -->
- **权限两面不许混用**：`components/settings/SettingsPermissionGate.vue` —— `variant="no-atom"` 是信息条（`data-testid="settings-no-atom-notice"`，页面照常取数：CP 侧本就没有这个原子）；`variant="atom-denied"` 是 403 卡片（`data-testid="settings-atom-denied"`，点名缺失原子、明写「不是后端缺口」，主体不挂载 ⇒ 不发无谓请求）。五页判定表与请求数断言见 `internal/A03-xihe/docs/settings-m2-migration-matrix.md` §8.2（跨仓路径，one 私有层）。
- **工作区层入口是 tab 不是新页**：`features/workspace/pages/WorkspaceSettingsView.vue` 有 **`config` / `mcp` / `skills` / `general`** 四个**真 tab**（`type SettingsTab`，`:55`；`data-testid="ws-settings-tab-*"`，计数判据写死 **4**）——MCP 与技能的**本工作区层**由该裁定（该任务）搬回本页（面板 `data-testid="ws-settings-mcp"` / `ws-settings-skills`，`:434` / `:441`；MCP 面板权限门 `:readonly="!auth.canWriteWorkspace"`，技能面板无写面）。**成员已升为一级页** `/workspace/:id/members`（该任务，旧 `?tab=members` 重定向过去）；**per-workspace 配置层由 PLAN-0773 M4-1 接回**（`?tab=config`，域集由 `LAYER_DOMAINS.workspace` 单向给出）——~~「`config` 随该任务退役」~~ 那句是旧表述，与代码不符，已更正（该任务同源：把过期断言误判成产品缺陷的根因之一）。`credentials` / `knowledge` **不是 tab**：旧 `?tab=<资源>` 落到这页时**静默回落「常规」**（该任务 / `DSD-1511`：MVP 前不留「请到别处」的空壳），页面不 404、不额外发请求，也不再写任何搬移说明（原迁移提示条 `ws-settings-resource-moved` 与其直链已整块删除）。资源区同理：MCP / 技能的 WORKSPACE 层深链 `?layer=WORKSPACE` **静默回落该资源的默认可见层**（`visibleLayersForResource()` / `defaultLayerForResource()`：mcp → 实例层、skills → 用户层），指路卡 `WorkspaceLayerMovedNotice` 随同一裁定删除。`config` / `mcp` / `skills` **不是**遗留名：它们是真入口，不回落。`?tab=` 的白名单只有 `tabFromQuery()`（`:77`）一处，它是「哪些算 tab」的唯一判据。 <!-- task-41 D-1432 task-236 task-468 D-1330 task-145 task-253 -->
- **证据**：PLAN-0752 `tasks.md` M2–M4 已完成；浏览器量测脚本在 `one/.tmp/xh/task-{78,81,82,89,91}/verify.cjs`（临时目录，不随仓分发，捕获见任务台账）。
- **本节复核记录**：2026-11-14 按该任务（矩阵与 `agent-config` 组）、（缺口文案去内部标识）、（抽屉换 vendor `Sheet`、加载态 `Skeleton`、页签 vendor `Tabs`）与本轮 `resources-ia.spec.ts` 计数读数回填；四处「计数 / 组 / 工作区层 tab / 资源组归属」均已对过代码。 <!-- task-485 task-509 task-510 -->

## 10. 布局与区域命名契约（2026-11-10 用户裁定）

> 本节是**区域命名与布局契约的唯一正文**（2026-11-10 用户确认命名方案后落盘）。纪律自本日起对**新写的**文档、代码与 testid 生效；存量正文按 §10.7 分批对齐。
>
> **实现状态 `partial`**（2026-11-11 回填）：§10.3 的分隔条交互在工作区三列**已实现**（下给 `file:line`）；§10.1 的 `GlobalRail` / `ModuleStage` 正名与 §10.2 的全局两级结构**已落地**（`f97bdf039`，T2.1/T2.2）；`ListPane` / `MainPane` / `ContextPane` 三列正名与悬停「三点抓手」**尚未落地**（逐行见「现状」列与 §10.6）。
>
> **与 PLAN-0582 S2 的关系**：`composables/useWorkspaceLayout.ts:18-20` 的 S2 注释（fixed 56px icon-only / `48<->176` dual state gone）**就全局导航条而言被本节 supersede** —— 2026-10-31 的 S2 约束的是**工作区内部那条 rail**；2026-11-10 用户要的是**跨模块的全局导航**要双态，两者不是同一条。工作区导航面板（`NavPanel`）的折叠语义**不变**。该 S2 代码注释在 **PLAN-0762 M1 落地时同批更新**；本卡只改文档，不动源码。

### 10.1 区域命名表（唯一正名）

| 中文正名 | 英文/代码 | testid | 判据 | 现状（2026-11-11 回填） |
| --- | --- | --- | --- | --- |
| 全局导航条 | `GlobalRail` | `global-rail` | 唯一、最左、切模块、可折叠（56px 图标 ↔ 图标+文字） | **已落地**（`f97bdf039`，T2.1）：`components/sidebar/GlobalRail.vue` —— `SidebarProvider` + `collapsible="icon"` + `SidebarRail` 双态（持久化键 `xihe-global-rail-open`）、testid `global-rail`；`App.vue:69` 常驻。旧 `components/sidebar/NavRail.vue` **产品零挂载**（唯一 import = 无入口引用的设计稿 `src/preview/mock/screens/S1SettingsAfter.vue` + 单测 `NavRail.spec.ts`；两者已随本次删除移除），且已违反该裁定（admin 入口）/ （语言入口）⇒ **已删除**（`38c5b833`，5 文件 −1,369 行；该任务只读判定 + 用户 2026-11-11 批准；证据见 `internal/A03-xihe/evidence/2026-11-11-navrail-residue/removal.md`）  <!-- D-933 D-899 task-38 --> |
| 模块舞台 | `ModuleStage` | `module-stage` | 全局导航右侧容器，一次只装一个模块 | **已落地**（`f97bdf039`，T2.2）：`layouts/ModuleStage.vue:13`（testid `module-stage`），`App.vue:66-68` 包裹唯一 `router-view`；模块内部布局仍归各模块自己的 layout（`AppLayout` / `SettingsLayout`） |
| 模块内导航 | `SettingsNav` / `WorkspaceNav` | `settings-nav` / `workspace-nav` | 模块内部的分区/列表导航 | **部分**：`settings-nav-*` 已符合（`components/settings/SettingsResourceNav.vue`）；工作区侧无 `workspace-nav` |
| 内容列 | `ListPane` / `MainPane` / `ContextPane` | `list-pane` / `main-pane` / `context-pane` | 可折叠、可调宽的数据列 | **未落地**：现分四段 —— 导航面板（`sidebar-resizer`）/ 文件树（`tree-resizer`）/ 主区（路由容器 `workspace-route-viewport`）/ dock（`dock-resizer`，即 `ContextPane`） |

**三条纪律**（对新增内容强制）：

1. **禁用无定语的「左栏 / 右栏 / 侧栏」**：必须带限定语（全局 / 模块 / 列表 / 主列 / 上下文）。
2. **「栏」只用于可折叠或可调宽的竖向容器**；纯导航叫「导航」（`XxxNav`），不叫「栏」。
3. **四词分工**：`Rail` = 图标条 · `Nav` = 导航列表 · `Pane` = 内容列 · `Stage` = 容器；不混用。

### 10.1.1 工作台组件称呼（2026-11-20 用户裁定，DSD `D1468`）

> 本节是 §10.1 的**补充**，不替换上面那张四行「区域命名表」：那张表管**布局骨架**（全局导航条 / 模块舞台 / 模块内导航 / 内容列），本节管**工作台组件里每个具体部件的称呼**。两者冲突时以本节为准，**旧四行保留**；「内容列 `ListPane` / `MainPane` / `ContextPane`」仍是 §10.1 现状列标明的**未落地设想**，不要与本节的两栏容器混为一谈。

**四层结构**（自上而下，唯一正名）：

1. **全局导航** `Global Rail`（`GlobalRail.vue`，56px ↔ 图标+文字）：跨模块最左端的唯一入口。
2. **导航面板** `Navigation Panel`（`Sidebar.vue`，280px，可拖 220–360）。
3. **主区（模块舞台内）顶部** = **工作台页签栏** `Workspace Tab Bar`（`WorkspaceTabBar.vue`，i18n `tabBarLabel`「工作台页签」）：它是**路由投影**，不新增路由。
4. **页面**（下面两类之一）。

四层与容器归属（内联 SVG，口径见 DEV-030 §6.1）：

<svg viewBox="0 0 660 300" width="100%" role="img">
  <title>工作台四层结构与两类页面的容器归属</title>
  <rect x="8" y="16" width="48" height="268" rx="5" fill="#f3f4f6" stroke="#9ca3af"/>
  <text x="32" y="150" font-size="11" fill="#374151" text-anchor="middle">全局导航</text>
  <rect x="64" y="16" width="104" height="268" rx="5" fill="#f9fafb" stroke="#9ca3af"/>
  <text x="116" y="42" font-size="12" fill="#374151" text-anchor="middle">导航</text>
  <text x="116" y="58" font-size="12" fill="#374151" text-anchor="middle">面板</text>
  <rect x="176" y="16" width="476" height="268" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="414" y="10" font-size="11" fill="#6b7280" text-anchor="middle">工作区 / 会话</text>
  <rect x="184" y="28" width="460" height="32" rx="4" fill="#f3f4f6" stroke="#9ca3af"/>
  <text x="414" y="49" font-size="12" fill="#374151" text-anchor="middle">工作台页签栏</text>
  <rect x="184" y="74" width="460" height="90" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="414" y="96" font-size="12" fill="#374151" text-anchor="middle">工作区页面 · 5 个</text>
  <rect x="196" y="108" width="436" height="26" rx="4" fill="#f9fafb" stroke="#d1d5db"/>
  <text x="414" y="126" font-size="11" fill="#6b7280" text-anchor="middle">工作区导航</text>
  <text x="414" y="152" font-size="11" fill="#6b7280" text-anchor="middle">无容器</text>
  <rect x="184" y="178" width="460" height="94" rx="5" fill="#ffffff" stroke="#9ca3af"/>
  <text x="414" y="200" font-size="12" fill="#374151" text-anchor="middle">会话页面 · 2 条路由</text>
  <rect x="196" y="212" width="300" height="48" rx="4" fill="#eef2ff" stroke="#4f46e5"/>
  <text x="346" y="241" font-size="12" fill="#312e81" text-anchor="middle">主栏容器</text>
  <rect x="508" y="212" width="124" height="48" rx="4" fill="#eef2ff" stroke="#4f46e5"/>
  <text x="570" y="241" font-size="12" fill="#312e81" text-anchor="middle">右栏容器</text>
  <text x="414" y="288" font-size="11" fill="#6b7280" text-anchor="middle">容器只在会话页面</text>
</svg>

**两类页面 —— 关键修正：容器不是页面级概念，是工作台组件的结构**：

| 页面类别 | 几条 | 组件链 | 有容器吗 | 有工作区导航 |
| --- | --- | --- | --- | --- |
| 工作区内容页 | 5 个（环境 / 定时任务 / 资源 / 成员 / 设置） | `pages/WorkspaceShell.vue` = 工作区导航 `WorkspaceSecondaryNav`（判据 `route.meta?.workspaceSecondaryNav !== false`）+ `<div class="min-h-0 flex-1 overflow-y-auto"><RouterView /></div>` + 工作区状态栏（六页共有，该裁定） | **没有容器、没有右栏**：这 5 页不 import 任何容器或 `WorkspaceWorkbench` ⇒ 没有容器行 | 有  <!-- D-1527 --> |
| 会话页面（2 条路由，同一个组件、同一个页面类别） | 2 条：`/workspace/:id`（`name` `workspace`，即导航里的「会话」入口，带 `meta.workspacePage`；无 `:sessionId` 时 `sessionId` 回退到 `sessionStore.currentSession`，见 `pages/WorkspaceView.vue:233-242`）与 `/workspace/:id/session/:sessionId`（`name` `workspace-session`，`meta.workspaceSecondaryNav = false`） | `pages/WorkspaceView.vue` → `features/workspace/components/WorkspaceWorkbench.vue` | **有**，两栏：`CONTAINER_IDS = ["main","right"]`（`features/workspace/lib/containers.ts:32-33`）；右栏行仅在 `dockOpen = !layout.dockCollapsed` 时渲染（`WorkspaceWorkbench.vue:239`、`:499`） | 无（会话页面连壳层那一条也不画，该裁定 rev7 / 该任务）  <!-- D-1907 task-118 --> |

⇒ 因此两件事必须分开说：①「工作区页面也设两栏容器」是**错的说法** —— 容器属于**工作台组件**，不在工作区页面里；②「会话页面」也不是第二类「承载页」 —— 上面那片页面类别本来就叫**会话页面**，那 2 条路由只是它的两个入口（带 `:sessionId` 与不带），**不存在「工作台承载页 / 承载页 / 承接页」这个类别**（2026-11-20 用户纠正，见 `D1469`）。

**称呼表**（正名 / 英文 / 代码锚点 / 禁用说法及原因）：

| # | 正名 | 英文 | 代码锚点 | 禁用说法及原因 |
| --- | --- | --- | --- | --- |
| 1 | 工作台 | `Workbench` | `sidebar.workbench`、该裁定 | 禁用「工作区」：模块名与对象名混用（该裁定改的正是这一处）  <!-- D-924 --> |
| 2 | 工作区 | `Workspace` | `/workspace/:workspaceId` | 禁用「项目」「空间」：非本系统术语 |
| 3 | 工作区页面 | `Workspace Page` | `WorkspaceShell.vue` + `meta.workspacePage` | 禁用「工作台首页」「工作区详情页」：听起来像另一个页面 |
| 4 | 会话页面（会话页） | `Session Page` | router: `workspace`（`/workspace/:id`）与 `workspace-session`（`session/:sessionId`），同一组件 `WorkspaceView.vue` | 禁用「聊天页」「chat 页」「对话页」：三说法混用，「对话」已是页签名；禁用「工作台承载页 / 承载页 / 承接页」：不存在这个页面类别（`D1469`） |
| 5 | 主栏容器 | `Main Container` | `CONTAINER_IDS[0] = "main"` | 禁用「中栏容器」（只有两栏，「中」无意义）、「主区」「内容区」（与上层主区撞名） |
| 6 | 右栏容器 | `Right Container` | `CONTAINER_IDS[1] = "right"` | 禁用「右栏」「侧栏」「dock」：§10.1 纪律 1 禁无定语栏名；dock 是实现名不是界面名 |
| 7 | 面板 | `Panel` | `DOCK_TAB_IDS`、`pane:<container>:<view>` | 禁用把面板叫容器：该裁定两栏是容器，面板是容器内页签内容  <!-- D-1777 --> |
| 8 | 容器页签行 | `Container Tab Row` | `WorkspaceContainerTabs.vue` | 禁用「二级页签」「上排页签」：与工作台页签栏不在同一层级 |
| 9 | 工作台页签栏 | `Workspace Tab Bar` | `WorkspaceTabBar.vue` | 禁用「中间标签栏」「顶部页签」：描述位置而非身份 |
| 10 | 全局导航 | `Global navigation` | `GlobalRail.vue` | 禁用「全局条」：导航类部件正名一律「定语 + 导航」，缺「导航」词根的短称不许用（`DSD-1490`）；「栏 / 条 / 带」这类形态后缀在行文里可用，但不作称呼表条目名。另禁「左侧栏」「rail 栏」 |
| 11 | 导航面板 | `Navigation Panel` | `Sidebar.vue` | 禁用「左栏」「侧边栏」「sidebar」：sidebar 是组件名，面板里既有工作区也有会话 |
| 12 | 区头 | `Section Header` | `sidebar-workspaces-header`、`sidebar-sessions-header` | 禁用「分组标题」「列表头」：区头带动作与计数 |
| 13 | 会话行 / 工作区行 | `Session Row`、`Workspace Row` | `WorkspaceSessionGroups.vue` | 禁用「会话项」「工作区项」：item 太泛 |
| 14 | 摘要行 | `Session Settings Summary` | `session-settings-summary`（`D1450` / `D1463`） | 禁用「顶部设置入口」：该入口已取消 |
| 15 | 工作区导航 | `Workspace Nav Strip` | `workspace-nav-*`（会话页面计数须为 0） | 禁用「二级导航带」：形态称法，正名取「工作区导航」（`DSD-1490`）；禁用「工作区 tab」「二级 tab」：与页签栏、容器页签行三者撞名 |
| 16 | 工作台导航 | `Workspace tab bar` | `WorkspaceTabBar.vue`、i18n `workspace.tabBarLabel`（「工作台页签」，不改） | 与第 9 行同指一个部件：第 9 行记的是**形态名**（页签栏），本行记的是**结构正名**（导航）；界面标签仍用 `workspace.tabBarLabel`「工作台页签」，不改 |
| 17 | 设置导航 | `Settings navigation` | `SettingsSidebar.vue`（nav `navLabel`）、`SettingsLayout.vue`（aside `navScopeLabel`、窄屏抽屉标题 `drawerTitle`） | 禁用「设置菜单」「设置目录」「设置侧栏」：缺「导航」词根（`DSD-1490`）；§10.2 散文既已用此名，本行把它升为称呼表条目 |

**补充禁用词表**（在 §10.1 三条纪律之上）：

- 禁把「容器」说成「面板」或反之：容器 = 一行两栏之一；面板 = 容器里的页签内容。
- 禁「中栏 / 中栏容器」：桌面只有 main / right 两栏，窄屏 `activeColumn` 只是可见性切换（`containers.ts:41`），不产生第三栏。
- 禁无定语的「右栏 / 侧栏」：要么「右栏容器」，要么「右栏会话配置面板」（面板级）。
- 「主栏」是界面短称（页签行标签用），**文档正名一律「主栏容器」**。
- **禁「工作台承载页 / 承载页 / 承接页 / 托管页」**：这不是新的页面类别。两类页面只有「工作区页面（5 个内容页，无容器）」与「会话页面（2 条路由，有容器）」；把后者叫「承载页」会让「容器只在会话页面」这条结论重新变模糊（2026-11-20 用户纠正 ⇒ `D1469`）。
- **禁「全局条」这一短称**（`DSD-1490`，2026-11-20 用户裁定）：导航类部件的正名一律「定语 + 导航」（全局导航 / 工作台导航 / 工作区导航）；形态后缀（栏 / 条 / 带 / 面板）只是描述形态，行文里可用、**不作称呼表条目名**。

**与 §10.1 既有四行表的关系**：新增补充、不删旧行；「内容列」四段现状（导航面板 / 文件树 / 主区 / dock）是**未落地**的 `ListPane`-`MainPane`-`ContextPane` 设想，本节的两栏容器是**已落地**的 `main` / `right`，两者不是同一层东西，不得互相替换引用。

**附：i18n 两处对齐（同批另行落地，本节只登记口径）**：`containerMain`「内容」→「主栏」、`containerRight`「右栏」→「右栏容器」（英文 `Content`→`Main column`、`Right panel`→`Right container`）；理由 =「内容」在主栏里不成立（主栏也可承载文件树等面板，该裁定两容器等价），「右栏」违反 §10.1 纪律 1。同步点见 `D1468` §五。同日另补四条对齐：`workspace.tabBarAriaLabel`（aria 专用键「工作台导航」，可见文案 `tabBarLabel`「工作台页签」不改）、`workspace.containerTabsLabelMain` / `containerTabsLabelRight`（容器页签行 landmark 名一律用**部件名**，不得是容器名、不得是疑问句）、`containerSwitcherLabel` 改「容器切换行」、`settings.ia.drawerTitle`（窄屏抽屉标题，与按钮键 `menuButton`「目录」拆开）。 <!-- D-1777 D-1778 -->

### 10.2 三层布局模型与 MVP 范围

- **全局层**：`GlobalRail` + `ModuleStage`。**MVP 的全局导航只放两个模块：工作台 / 设置页**（2026-11-10 用户裁定「先这俩」；2026-11-11 命名修正该裁定：**模块名改「工作台」，避免与「工作区」混淆**）。模块清单扩展**待裁定**（§10.6）。 <!-- D-924 -->
- **工作台模块**：承载**会话（含不属于任何工作区的会话）+ 工作区**（工作区列表/切换/新建/导入/成员）。「工作区」只是工作台下的一个对象，不是模块名。
- **主体工作区**：左（会话/任务列表 `ListPane`）+ 中（`MainPane`）+ 右（`ContextPane`，即现 dock）；左右可折叠。
- **设置页**：左 = 设置导航（`SettingsNav`，**不是**全局导航）+ 右 = 内容。**MVP 两栏，不做右栏**（见 §10.5）。

### 10.3 折叠与拖拽交互规格（Sash 模式，2026-11-10 用户明确要求）

**契约**：

- **边界拖动**：命中区 4–6px（视觉 1px 线）、`cursor: col-resize`、**不设可见箭头按钮**。
- **hover 抓手**：鼠标进入边界 → 竖向三点「⋮」出现在该列垂直中心 + 边界线高亮，离开即消失。
- **拖拽**：实时改宽 + 显示当前 px 浮标；**clamp 到 min/max**，窄屏夹取**只影响渲染、不写回**用户原值。
- **双击复位**：双击边界回到该列默认宽。
- **折叠按钮只切开关**：展开回**上次记忆宽度**（不是默认宽）；折叠态与宽度**分开持久化**。
- **键盘可达（禁止抄漏）**：`role="separator"` + `aria-valuenow/min/max`、`←/→` ±16px、`Home`/`End` 到边界。VS Code 的 sash 键盘不可达，我们**必须**保留此能力（WCAG）。
- **全局导航例外**：全局导航是「图标 ↔ 图标+文字」双态（`shadcn-vue Sidebar` 的 `collapsible="icon"` + `⌘/Ctrl+B` + `SidebarRail` hover），**不提供自由拖拽** —— 中间宽度无信息价值（VS Code 活动栏同理固定）。

**现状**（逐项核对，HEAD `4204d7be8`）：

| 项 | 状态 | 位置 |
| --- | --- | --- |
| 两处分隔条 + a11y | 已实现 | 导航 `layouts/AppLayout.vue:449-461`（`sidebar-resizer`）、dock `features/workspace/components/WorkspaceDock.vue:342-359`（`dock-resizer`）：`role="separator"` + `aria-orientation` + `aria-valuenow/min/max`。文件树不再有独立分隔条 —— 该裁定（`e88bfd492`）把它并进右栏 `files` 面板，宽度即 dock 宽，`tree-resizer` 已整段删除；其「不存在」由 `WorkspaceWorkbench.spec.ts:1176` 的正向判据钉住  <!-- D-1777 D-1778 --> |
| 4–6px 命中区 / 无箭头按钮 | 已实现 | 两处均 `w-1`（4px）+ `cursor-col-resize` + `hover:bg-primary/20` / `focus-visible:bg-primary/30` |
| 键盘 ±16 / `Home`·`End` | 已实现 | 常量 `composables/useWorkspaceLayout.ts:55/41/48`；dock 显式处理 `WorkspaceDock.vue:313-318`（`Home`→MIN、`End`→MAX）；导航与文件树经 `composables/useSplitterPanelBridge.ts:73` 的 `RESIZE_KEYS` |
| 拖拽 px 浮标 | 已实现（dock） | `WorkspaceDock.vue:361+`，`data-testid="dock-resize-bubble"`，仅显示不持久化 |
| 双击复位 | 已实现 | 两处 `@dblclick`（`AppLayout.vue:460` / `WorkspaceDock.vue:354`；树那一处随 `tree-resizer` 一起删了） |
| 折叠态与宽度分开持久化 | 已实现 | `composables/useWorkspaceLayout.ts:33-34`（`xihe-layout-global` / `xihe-layout-ws:<id>`）、`:88-99`（`navOpen` / `treeCollapsed` / `dockCollapsed` 与各自宽度分开） |
| 窄屏夹取不写回 | 已实现 | `composables/useSplitterPanelBridge.ts:29`（stored-width clamp 只作用于 keyboard/dblclick/release）；`clampNavWidthForViewport` 同口径 |
| **hover 竖向三点抓手** | **已落地**（`PLAN-0762 M4 T4.1`） | 统一定义在 `components/shared/SashGrip.vue:2`（引入 `GripVertical`），标记 `:24-29`；导航 `AppLayout.vue:462`（`sidebar-resizer-grip`）与 dock `WorkspaceDock.vue:358`（`dock-resizer-grip`）都在用；原「仅注释提到、src 无引入」已不成立 |
| **全局导航双态 / `SidebarRail` / `⌘B`** | **已落地**（`f97bdf039`） | `components/ui/sidebar/` 已 vendor **26 个文件（24 个 `.vue` + `index.ts`/`utils.ts`）**（计数命令见证据）—— **原理由「`shadcn-vue Sidebar` 组件族尚未 vendor」已不成立**；`SidebarProvider.vue:57-62` 即 `⌘/Ctrl+B`，`SidebarRail.vue` hover 切换，`GlobalRail.vue:62-71` 在用；单测 `components/__tests__/GlobalRail.spec.ts:118-130` |

**复用而非新建**：布局几何的唯一 owner 是 `composables/useWorkspaceLayout.ts`（常量 `:24-51`、状态接口 `:88-99`）与 `composables/useSplitterPanelBridge.ts`；新增列一律走这套，**不另建第二份布局状态**。

### 10.4 移动端：MVP 阶段范围不变

见 §7 顶部横幅：**MVP 阶段不新增移动端适配与功能**，既有实现与既有用例照原样保留并继续跑。本节不重复正文。

### 10.5 不做项：设置页右栏 `ContextPane`
> 依据：BL-566

设置页右栏（挂域说明 / 继承链 / 来源）= **MVP 不做**，登记 **该缺陷**（编号由 Lead 确认；登记动作不在本卡）。设置页现状见 §9；本节只钉「不做」这个结论，避免后续被当成漏做。 <!-- BL-566 -->

### 10.6 待裁定

下列三项中标「待裁定」的实施方不得自行选择；已裁定项就地标注裁定来源与日期（见第 3 条）：

1. **全局导航后续模块清单**：MVP 只放「工作台 / 设置页」两个；第三个模块何时进、进什么，待用户裁定。（模块命名该裁定） <!-- D-924 -->
2. **设置页右栏参数**：`ContextPane` 挂什么、默认宽、是否可折叠 —— 与 §10.5 的「不做」配套，等桌面 MVP 验收后另定。
3. ~~**`shadcn-vue Sidebar` 三档固定宽 vs 现有 220–360 自由拖拽**~~ → **已裁定：全局导航采 `Sidebar`**（来源：PLAN-0762「已消解冲突」+ 决策 1，2026-11-10 用户裁定「可全量用 `Sidebar`、可固定宽」；落地 `f97bdf039`，2026-11-11）。**边界（不得扩读）**：仅全局导航与设置页左导航走 `Sidebar` 的 CSS 变量档宽；**工作区内部 220–360 连续拖拽模型不变**，三列几何仍归 `useWorkspaceLayout.ts` 单一 owner。

### 10.7 存量表述待对齐（分批）

本契约自 2026-11-10 生效；**既有正文本次不改**（避免把一张 4 处改动的卡做成 20 处）。下列位置仍是无定语表述，下一批照单改，且对齐时**同批跑 `mise run lint:links`**：

| 位置（行号按本次改动后计） | 现表述 | 建议正名 |
| --- | --- | --- |
| **:48**（§1 `AppLayout` 段） | 「两层**左栏** + 主区」 | 全局导航条 + 模块内导航 + 模块舞台 |
| **:143**（§7「单栏栈」条） | 「桌面**左右栏** `hidden md:flex` 隐藏」 | 列表列 / 上下文列 |
| **:165**（§9 骨架条首项） | 「**左栏**：`SettingsSidebar.vue`…」 | 模块内导航（`SettingsNav`） |

