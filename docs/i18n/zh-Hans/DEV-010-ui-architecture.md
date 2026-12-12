---
title: DEV-010 - UI 架构
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 10
status: active
created: 2026-09-03
updated: 2026-12-12
doc_type: architecture
---

# DEV-010: UI 架构

> Vue 3 + Pinia + vue-router + Vite + Tailwind CSS 4 + reka-ui。
> UI 只与 CP 对话（fetch + 持久 SSE），不直接调用 Agent 或 Runtime。
> 跨页面交互、设计系统与无障碍契约见 `spec/ui/`；视觉判据见 DEV-011。
>
> 读法：§1 看路由，§2 看视图与 feature 边界，§4 看聊天传输，§8 看设置信息架构，§9 看区域命名。

## 1. 路由与布局

路由 URL 与 route name 由 `packages/ui/src/router/index.ts` 唯一定义；feature 页面不自行注册路由。

| 路由 | 组件 | 说明 |
|---|---|---|
| `/` | redirect | → `/workbench` |
| `/workspace` | redirect | → `/workbench`；显式 picker 入口 |
| `/workbench` | `WorkspacePicker` | 无 tab 上下文时的显式工作区选择面 |
| `/workbench/:workspaceId` | `WorkbenchView` | 工作区概览（根页）与最近会话索引 |
| `/workbench/:workspaceId/tasks` | `WorkspaceTasksView` | 工作区级任务记录 |
| `/workbench/:workspaceId/decisions` | `DecisionsView` | 决策记录 |
| `/workbench/:workspaceId/session/:sessionId` | `SessionWorkspaceView` | 会话页面 |
| `/workbench/:workspaceId/environment` | `WorkspaceEnvironmentView` | 执行环境 |
| `/workbench/:workspaceId/scheduled-tasks` | `ScheduledTasksView` | 定时任务 |
| `/workbench/:workspaceId/resources` | `WorkspaceResourcesView` | 工作区资源 |
| `/workbench/:workspaceId/members` | `WorkspaceMembersView` | 工作区成员 |
| `/workbench/:workspaceId/settings` | `WorkspaceSettingsView` | 配置 / MCP / 技能 / 审计 / 常规五 tab |

全局页面使用各自的布局，不套工作区外壳：

| 路由 | 组件 | 说明 |
|---|---|---|
| `/settings/{layer}/:domain` | `SettingsLayout` + `SettingsDomainView` | `layer` 取 instance / user / workspace-default |
| `/resources/**` | `ResourcesLayout` | 资源模块 |
| `/members` | `OrgMembersView` | 组织成员与角色 |
| `/notifications` | `NotificationsView` | 通知中心 |
| `/calendar` | `CalendarView` | 日历 |
| `/scheduled-tasks` | `ScheduledTasksOverviewView` | 全局定时任务 |
| `/chat/:sessionId` | `StandaloneChatView` | 无工作区会话 |
| `/:pathMatch(.*)*` | `NotFoundView` | 404 兜底 |

工作台路由共用 `AppLayout`：全局导航 + 导航面板 + 模块舞台。
桌面端在 `/workbench/**` 下显示工作台页签栏；它是路由投影，不新增路由。

`WorkspaceShell` 在工作区内容页渲染工作区导航；会话页用 `workspaceSecondaryNav=false` 隐藏它。
Chat 是 Workspace feature 内的 Session 视图；无工作区会话走 `/chat/:sessionId`，复用 `ChatPanel` 但不带工作区 chrome。

新增工作区页只在路由表加一条带 `meta.workspacePage` 的记录；工作区导航由 `workspacePages.ts` 与 `useWorkspaceNav` 从路由派生。

## 2. 视图分层

| 层 | 职责 |
|---|---|
| `AppLayout` | 全局导航 + 导航面板 + 模块舞台；工作台页签栏的宿主 |
| `WorkspaceShell` | 工作区页外壳：工作区导航 + 路由视图 + 状态栏 |
| `WorkspaceRootView` | 工作区概览宿主；不挂容器与 dock |
| `WorkspaceView` | 会话页装配：数据、对话框与 `WorkspaceWorkbench` |
| `WorkspaceWorkbench` | 会话页容器：main / right 两栏；右栏承载 files / code / changes / notes / monitor / members / delegation / audit 面板 |
| `ChatPanel` | 内嵌对话：消息列表 + 输入框 + SSEStream |
| `FollowUpQueuePanel` | durable Follow-up 队列快照面 |
| `GuidancePanel` | 运行中 run 的独立指导面 |
| `WorkspaceToolbar` | 移动端工具带：文件、新建对话与溢出菜单；桌面隐藏 |
| `FileNodeMenu` | 文件与目录操作；文本走 MCP，二进制走上传 |
| `Sidebar` | 导航面板：工作区行 + 新建对话 + 搜索 + 会话树 |

工作区创建统一由 `WorkspaceCreateDialog` 承载，顺序是：存储方式 → 仅 direct-attach 时的目录选择 →
capability 预检 → 执行模式 → 确认 → 创建。改名与删除走设置页；移动端使用独立 IA。

### 2.1 Feature 目录与依赖边界

`src/features/` 下每个一级目录是一个用户可识别能力：`workspace`、`resources`、`org-members`、`notifications`、`calendar`、`scratchpad`、`harness`、`settings`。
Workspace Chat 是 `workspace` 的子能力，位于 `features/workspace/chat/`，不单独成为一级 feature。

- Feature 私有代码只被本 feature 使用；shared 代码必须有多于一个真实消费者，或属于跨层 wire contract。
- 跨 feature 组合只用对方的公开入口；不得 import 其他 feature 的 private path。
- 路由指向 feature 的页面入口，不拥有 feature state。
- `stores/session.ts`、`stores/auth.ts`、`composables/api.ts`、`services/chatTransport.ts`、`types/`、`i18n/` 保持 shared owner。
- `ChatStore` 是按 `sessionId` 索引的本地 view/cache，不拥有 canonical Session / Message / ChatRun；这些由 `SessionStore` 与 CP 持有。

完整目录基线与测试落点见 [`spec/architecture/ui-feature-boundaries.md`](../../../spec/architecture/ui-feature-boundaries.md)。

## 3. 组件族

五族位于 `packages/ui/src/components/ui/`，是自研聊天 UI 基座：

| 族 | 用途 |
|---|---|
| `message-scroller/` | 滚动容器；四种滚动状态机 |
| `message/` | 消息卡片、头像、内容、头尾 |
| `bubble/` | user / assistant / system 气泡 |
| `attachment/` | 媒体、文件、动作按钮 |
| `marker/` | 时间与状态分隔线 |

分层纪律：

- 对齐、头像、时间戳在 Message 层；Bubble 只管 surface。
- 上传态用 `state` prop 驱动，不从 service 派生。
- 装饰图标 `aria-hidden`；不可用按钮 `inert` + `tabindex=-1`；思考态 `role=status`。
- 五族本体不引用 store；耦合留在容器层。

## 4. 传输层

```mermaid
flowchart LR
    T["chatTransport<br/>单飞 + 退避"] --> S["SSEStream<br/>hint 分流"]
    S --> P["useStreamParser<br/>MessagePart"]
    P --> C["chatStore<br/>Message.parts"]
    C --> V["气泡渲染"]
```

传输原语用 `@microsoft/fetch-event-source`；自研层只处理会话语义。

- `chatTransport` 按 session 单飞；`onerror` 指数退避 250ms–5s；401 清 token 跳登录。
- `SSEStream` 带 hint 的 token 追加；无 hint 经 parser 整量替换；done 只结束 run。
- `useStreamParser` 把 token 分为 text/reasoning/citation/artifact。
- 心跳 15s，不进业务气泡。

### 4.1 Run 分流

会话 SSE 是持久的，同一连接可以同时承载多条 run。上限由 `agent-config.maxConcurrentRunsPerSession` 决定，默认 2，可配 1–4。
传输层到视图层都按 `runId` 分流：

- `onStart` 每个 run 只触发一次；done/error 只收敛自己那个 run。
- `chatStore` live 气泡以 `(sessionId, runId)` 复合键寻址。
- 202 迟到时把兜底 scope 的气泡 re-key 到真实 runId。
- 无 `runId` 的 token 落入兜底 scope，不得抢占带 `runId` 的 token。
- wire 前提：run 级事件必带 `runId`；新事件不带就无法分流。

### 4.2 Workspace 事件

`useWorkspaceSSE` 按 workspace 建独立订阅，没有 Session 时也会启用。
事件只带相对路径、变更类型、来源与 `sequence`；文件内容不进 SSE。

`file_changed` 触发刷新；`snapshot_required` 走 HTTP 或 MCP 补偿。

### 4.3 多主体线程

多主体线程先按 run 分段：相邻 `runId` 归入同一段，单 run 不分组，失败或取消默认折叠。

actor 徽标只从服务端归因派生；没有归因时不渲染，不用 default TO 或任何角色猜回答者。
投递语义分 TO、CC、@ 三态；TO/CC 落 `Message.delivery`，重载后仍在；历史消息缺少该载体时只重建 `@`。

委派关系画成父到子图；截断、孤儿、环三种脏数据都要显式化，不能静默修图。

## 5. 附件、i18n 与主题

- 附件批量上传，前端白名单 + 500 MiB 校验；图片用 Canvas 压缩；PDF 用 pdfjs 预览。
- 工作区文件上传单文件上限 64 MiB；文本走 MCP，二进制走上传。
- i18n SSOT 是 `src/i18n/locales.ts`；用户文案走 `t()`。
- 主题 dark/light/system；默认视觉语言是密集档 B。
- 反馈主渠道是 Toast；另有确认弹窗与表单内联错误。

## 6. ChatRun 与 toolMode

| toolMode | 场景 |
|---|---|
| `none` | 普通聊天 |
| `workspace` | 工作区工具会话 |

`toolMode` 由 CP 按会话最终授予推导，UI 不按页面写死也不提交；Run 冻结推导结果。
Run 状态由 CP 权威；UI 只投影。终态错误显示在消息内，不把后端 Problem 原样糊在气泡。

发送态分两层：transport run 与 assistant content。用户消息在 CP 返回 `runId` 后才落；assistant 消息在首个 token/reasoning/artifact 时创建。
`error`、`partial`、`ambiguous` 结束发送态但保留可恢复状态；空的 assistant 消息会被移除，行内错误与 Toast 使用同一 payload。

## 7. 移动端与复杂 UI 基座

- MVP 阶段不新增移动端适配；既有实现与用例保留。
- 移动端断点为 768px（Tailwind `md:`），是独立 IA：树用 Sheet，Chat 用底部抽屉。
- 复杂 UI 基座复用组件族与布局 owner，不另建第二套状态。

## 8. 设置信息架构

设置区以「层 × 域」为骨架，层由路由决定。
全局设置分三层：实例、用户、工作区默认；工作区设置在各工作区内部，不是第四个全局层。

| 面 | 内容 |
|---|---|
| 实例层 | 9 个配置域、实例运维、安全与权限 |
| 用户层 | 5 个个人配置域 |
| 工作区默认层 | agent-config / approval-policy / job-policy 三域 |
| 工作区设置 | config / mcp / skills / audit / general 五 tab |

层 × 域矩阵的唯一来源是 `LAYER_DOMAINS`（`stores/config.ts`）；路由、左栏与 404 判定都从它派生。
资源模块是独立路由 `/resources`，不在设置区；深链的层回落由 `visibleLayersForResource()` 与 `defaultLayerForResource()` 决定。

## 9. 布局与区域命名

### 9.1 四层结构

1. 全局导航（`GlobalRail`）：56px 图标 ↔ 图标 + 文字。
2. 导航面板（`Navigation Panel` / `Sidebar`）：220–360，默认 280。
3. 工作台页签栏（`WorkspaceTabBar`）：路由投影。
4. 页面：工作区内容页（无容器）或会话页面（有 main/right 两栏容器）。

### 9.2 唯一正名

命名先定“它是什么”，再定“它叫什么”。下表是界面与代码共用的正名表：

| 正名 | 英文/代码 | 禁用说法 |
|---|---|---|
| 全局导航 | `GlobalRail` | 左栏、rail 栏、全局条 |
| 模块舞台 | `ModuleStage` | 主区、外壳 |
| 工作台 | `Workbench` | 工作区 |
| 工作区页面 | `Workspace Page` | 工作台首页、详情页 |
| 会话页面 | `Session Page` | 聊天页、承载页、承接页 |
| 主栏容器 | `Main Container` | 中栏、主区 |
| 右栏容器 | `Right Container` | 右栏、侧栏、dock |
| 面板 | `Panel` | 容器 |
| 容器页签行 | `Container Tab Row` | 二级页签 |
| 导航面板 | `Navigation Panel` | 左栏、侧边栏、sidebar |
| 工作区导航 | `Workspace Nav Strip` | 二级导航带 |
| 设置导航 | `Settings navigation` | 设置菜单、设置侧栏 |

三条纪律：

1. 禁无定语的「左栏/右栏/侧栏」，必须带限定语。
2. 「栏」只用于可折叠或可调宽的竖向容器；纯导航叫导航。
3. 四词分工：Rail 图标条、Nav 导航列表、Pane 内容列、Stage 容器。

### 9.3 容器只在会话页面

工作区内容页不 import 容器或 `WorkspaceWorkbench`。只有会话页面通过 `WorkspaceWorkbench` 拥有 main 与 right 两栏；
右栏仅在 `dockOpen = !layout.dockCollapsed` 时渲染。

### 9.4 折叠与拖拽

- 边界命中 4–6px，视觉 1px，`cursor: col-resize`，不设可见箭头。
- hover 显示竖向三点抓手；拖拽实时改宽并显示 px 浮标，clamp 到 min/max。
- 双击复位默认宽；折叠按钮只切开关，展开回上次记忆宽度。
- 折叠态与宽度分开持久化；窄屏夹取只影响渲染，不写回原值。
- 键盘：`role="separator"`、`aria-valuenow/min/max`、左右 ±16px、Home/End 到边界。
- 全局导航是图标 ↔ 图标 + 文字双态，不提供自由拖拽。

布局几何唯一 owner 是 `useWorkspaceLayout.ts` 与 `useSplitterPanelBridge.ts`。

### 9.5 范围边界

- 设置页不做右栏 `ContextPane`。
- 全局导航当前只有工作台与设置两个模块；新增模块要另行定义信息架构与命名。
