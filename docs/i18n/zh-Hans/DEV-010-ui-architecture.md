---
title: DEV-010 - UI 架构与实现规范
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 10
status: active
created: 2026-09-03
updated: 2026-12-14
doc_type: architecture
---

# DEV-010: UI 架构与实现规范

> 栈：Vue 3 + Pinia + vue-router + Vite + Tailwind CSS 4 + reka-ui。UI 只与 CP 对话（fetch + 持久 SSE），不直接调用 Agent 或 Runtime。
> 本文合并原 UI 架构、检查清单、参考项目、工程门与实现约定五册；契约见 `spec/ui/`，六维审阅与行业基线见根池 `ui-review` skill。
>
> 读法：§1 路由布局，§2 视图与 feature，§3 组件与传输，§4 i18n/主题/附件，§5 Run 与 toolMode，§6 检查清单，§7 工程门，§8 陷阱与参考。

## 1. 路由与布局

### 1.1 路由表

路由 URL 与 route name 由 `src/router/index.ts` 唯一定义；feature 页面不自行注册路由。

| 路由 | 组件 | 说明 |
|---|---|---|
| `/`、`/workspace` | redirect | → `/workbench`；显式 picker 入口 |
| `/workbench` | `WorkspacePicker` | 无 tab 上下文时的显式工作区选择面 |
| `/workbench/:workspaceId` | `WorkbenchView` | 工作区概览与最近会话索引 |
| `.../tasks`、`.../decisions` | `WorkspaceTasksView`、`DecisionsView` | 工作区级任务与决策 |
| `.../session/:sessionId` | `SessionWorkspaceView` | 会话页面 |
| `.../environment`、`.../scheduled-tasks`、`.../resources`、`.../members` | 对应 View | 环境、定时任务、资源、成员 |
| `.../settings` | `WorkspaceSettingsView` | config / mcp / skills / audit / general 五 tab |

全局页面用各自布局，不套工作区外壳：`/settings/{layer}/:domain`（`SettingsLayout`，layer 取三层之一）。
其余：`/resources/**`、`/members`、`/notifications`、`/calendar`、`/scheduled-tasks`、`/chat/:sessionId`；404 走 `NotFoundView`。

工作台路由共用 `AppLayout`；桌面端 `/workbench/**` 显示工作台页签栏，它是路由投影，不新增路由。
`WorkspaceShell` 渲染工作区导航；会话页用 `workspaceSecondaryNav=false` 隐藏它。
新增工作区页 = 路由表加一条带 `meta.workspacePage` 的记录；导航由 `useWorkspaceNav` 派生，地址用 `router.resolve` 生成。

### 1.2 四层布局

1. 全局导航 `GlobalRail`：56px，图标 ↔ 图标 + 文字双态，不提供自由拖拽。
2. 导航面板 `Navigation Panel` / `Sidebar`：220–360，默认 280。
3. 工作台页签栏 `WorkspaceTabBar`：路由投影。
4. 页面：工作区内容页（无容器）或会话页面（main / right 两栏）。

正名表（界面与代码共用）：

| 正名 | 代码 | 禁用说法 |
|---|---|---|
| 全局导航 | `GlobalRail` | 左栏、rail 栏 |
| 模块舞台 | `ModuleStage` | 主区、外壳 |
| 工作台 | `Workbench` | 工作区 |
| 工作区页面 | `Workspace Page` | 工作台首页、详情页 |
| 会话页面 | `Session Page` | 聊天页、承载页 |
| 主栏容器 | `Main Container` | 中栏、主区 |
| 右栏容器 | `Right Container` | 右栏、侧栏、dock |
| 导航面板 | `Navigation Panel` | 左栏、侧边栏 |
| 工作区导航 | `Workspace Nav Strip` | 二级导航带 |

三条纪律：禁无定语的「左栏 / 右栏 / 侧栏」；「栏」只用于可折叠或可调宽的竖向容器；四词分工为 Rail / Nav / Pane / Stage。

### 1.3 容器与折叠

- 容器只在会话页面：只有 `WorkspaceWorkbench` 拥有 main / right；右栏 `dockOpen = !layout.dockCollapsed`。
- 工作区内容页不 import 容器或 `WorkspaceWorkbench`；设置页不做右栏 `ContextPane`。
- 分隔条边界命中 4–6px、视觉 1px、`cursor: col-resize`；hover 显示竖向抓手，拖拽实时改宽并显示浮标。
- 双击复位默认宽；折叠只切开关，展开回上次记忆宽度；折叠态与宽度分开持久化。
- 键盘：`role="separator"`、`aria-valuenow/min/max`、左右 ±16px、Home/End 到边界。
- 窄屏 clamp 只影响渲染，不写回用户原值。
- 布局几何唯一 owner 是 `useWorkspaceLayout.ts` 与 `useSplitterPanelBridge.ts`。

## 2. 视图与 feature 分层

| 层 | 职责 |
|---|---|
| `AppLayout` | 全局导航 + 导航面板 + 模块舞台；页签栏宿主 |
| `WorkspaceShell` | 工作区页外壳：工作区导航 + 路由视图 + 状态栏 |
| `WorkspaceRootView` | 工作区概览宿主；不挂容器与 dock |
| `WorkspaceView` | 会话页装配：数据、对话框与 `WorkspaceWorkbench` |
| `WorkspaceWorkbench` | 会话页容器：main / right 两栏；右栏承载 files / code / changes 等面板 |
| `ChatPanel` | 内嵌对话：消息列表 + 输入框 + `SSEStream` |
| `Sidebar` | 导航面板：工作区行 + 新建对话 + 搜索 + 会话树 |

另有 `FollowUpQueuePanel`（durable 队列快照）、`GuidancePanel`（运行中指导面）与 `WorkspaceToolbar`（移动端工具带）。
工作区创建由 `WorkspaceCreateDialog` 统一承载：存储方式 → 仅 direct-attach 时选目录 → capability 预检 → 执行模式 → 确认。

### 2.1 Feature 目录与依赖边界

`src/features/` 下一级目录是一个用户可识别能力：`workspace`、`resources`、`org-members`、`notifications`、`calendar`、`scratchpad`、`harness`、`settings`。
Workspace Chat 是 `workspace` 的子能力，位于 `features/workspace/chat/`，不单独成为一级 feature。

- Feature 私有代码只被本 feature 使用；shared 代码必须有多于一个真实消费者，或属于跨层 wire contract。
- 跨 feature 组合只用对方的公开入口，不得 import 其他 feature 的 private path。
- 路由指向 feature 入口，不拥有 feature state。
- `stores/session.ts`、`stores/auth.ts`、`composables/api.ts`、`services/chatTransport.ts`、`types/`、`i18n/` 是 shared owner。
- `ChatStore` 是按 `sessionId` 索引的本地 view/cache，不拥有 canonical Session / Message / ChatRun。
- 目录基线与测试落点见 `spec/architecture/ui-feature-boundaries.md`。

### 2.2 设置信息架构

设置区以「层 × 域」为骨架，层由路由 `meta.settingsLayer` 决定；全局三层：实例、用户、工作区默认。

| 面 | 内容 |
|---|---|
| 实例层 | 9 个配置域、实例运维、安全与权限 |
| 用户层 | 5 个个人配置域 |
| 工作区默认层 | agent-config / approval-policy / job-policy 三域 |
| 工作区设置 | config / mcp / skills / audit / general 五 tab |

层 × 域矩阵唯一来源是 `LAYER_DOMAINS`（`stores/config.ts`），路由、左栏与 404 判定都从它派生；查询与分组在 `src/lib/settingsIa.ts`。
资源模块是独立路由 `/resources`，不在设置区；深链层回落由 `visibleLayersForResource()` 与 `defaultLayerForResource()` 决定。

## 3. 组件族与传输层

### 3.1 五族与分层纪律

五族位于 `src/components/ui/`，是自研聊天 UI 基座：`message-scroller/`、`message/`、`bubble/`、`attachment/`、`marker/`，分别管滚动、卡片、气泡、附件与分隔线。

- 对齐、头像、时间戳在 Message 层；Bubble 只管 surface。
- 上传态用 `state` prop 驱动，不从 service 派生。
- 装饰图标 `aria-hidden`；不可用按钮 `inert` + `tabindex=-1`；思考态 `role=status`。
- 五族本体不引用 store，耦合留在容器层；官方 shadcn-vue 五件套同名，文档必须写「自研版 / 官方版」。

### 3.2 传输链路

```mermaid
flowchart LR
    T["chatTransport"] --> S["SSEStream<br/>hint 分流"] --> P["useStreamParser"] --> C["chatStore"] --> V["气泡渲染"]
```

传输原语用 `@microsoft/fetch-event-source`，自研层只管会话语义。

- `chatTransport` 按 session 单飞；`onerror` 指数退避 250ms–5s；401 清 token 跳登录。
- `SSEStream` 带 hint 的 token 追加；无 hint 经 parser 整量替换；done 只结束 run。
- `useStreamParser` 把 token 分为 text / reasoning / citation / artifact。
- 心跳 15s，不进业务气泡。

### 3.3 Run 分流

会话 SSE 持久，同一连接可同时承载多条 run；上限由 `agent-config.maxConcurrentRunsPerSession` 决定，默认 2，可配 1–4。
传输层到视图层都按 `runId` 分流：

- `onStart` 每个 run 只触发一次；done / error 只收敛自己那个 run。
- live 气泡以 `(sessionId, runId)` 复合键寻址。
- 202 迟到时把兜底 scope 的气泡 re-key 到真实 `runId`。
- 无 `runId` 的 token 落入兜底 scope，不得抢占带 `runId` 的 token。
- wire 前提：run 级事件必带 `runId`；新事件不带就无法分流。

### 3.4 工作区事件与多主体线程

`useWorkspaceSSE` 按 workspace 建独立订阅，没有 Session 时也启用；事件只带相对路径、变更类型、来源与 `sequence`，内容不进 SSE。
`file_changed` 触发刷新；`snapshot_required` 走 HTTP 或 MCP 补偿。

多主体线程先按 run 分段：相邻 `runId` 归同一段，单 run 不分组，失败或取消默认折叠。
actor 徽标只从服务端归因派生；无归因不渲染，不用 default TO 猜回答者。
投递分 TO、CC、@ 三态；TO/CC 落 `Message.delivery` 重载后仍在；缺该载体的历史消息只重建 `@`。
委派关系画父到子图；截断、孤儿、环三种脏数据都显式化，不静默修图。

### 3.5 取数层：Vue Query（试点中）

服务端读面统一走 `@tanstack/vue-query`，client 只在 `src/lib/queryClient.ts` 构造一次；应用在 `main.ts` 注册，单测在 `src/tests/setup.ts` **逐 mount** 新建（缓存跨用例可见，复用单例会让「加载中」断言读到上一个用例的缓存）。

- 默认值对齐既有行为，不是照抄示例：`retry: false`（失败即落错误态，重试由界面给按钮）、`refetchOnWindowFocus: false`（禁静默跳动）、`staleTime: 30s` / `gcTime: 5min`（结构性字典一次会话几乎不变，写路径用失效显式刷新）。
- 查询键集中在各域的 `*Queries.ts`（例：`features/org-members/orgMemberQueries.ts`）：读侧按键取数，写侧 `invalidateQueries({ queryKey: keys.all })` 一次失效全族；键写散在组件里迟早漏失效。
- 失效会让**活动中的** query 立刻重取，所以写成功后不需要调用点再手走一遍取数；这是「写后重取、禁乐观更新」在框架层的落点。
- 判据看**请求计数**不看 DOM：`orgUnitChoicesQuery.spec.ts` 钉住「首次 2 个 GET、再次打开 0 个、失效后自动重取」。
- 键族按**资源**而不是按页面建：`rbacQueryKeys` 覆盖 `GET /bindings?scope=instance` 与角色预设，
  护栏、成员抽屉权限包段、授权总览三处读者共用一份缓存（判据：`instanceBindingsQuery.spec.ts` 钉住同树两处读者只发 1 个 GET）。
  审计面（授权总览）用 `staleTime: 0` 保「每次读最新」，但仍写同一个键，所以后续打开的面板拿到的是刚读到的那份。
- 静态目录按**新鲜期**而不是时间猜：提供方目录（`GET /provider-catalog`）与 `api-input-types` 是部署内静态数据，
  四个组件原先各拉一遍；现在共用 `providerCatalogQueryKeys` 并给 `PROVIDER_CATALOG_STALE_MS`（5 分钟），判据见 `providerQueries.spec.ts`（并发只 1 个请求 / 新鲜期 0 个 / 失效后 1 个）。
- 角色预设目录按**作用域**分键：实例作用域 `rbacQueryKeys.presets()`（角色页面、单元写入面板、成员抽屉工作区段共用），
  工作区作用域 `presetsFor(workspaceId)`（键里带 workspaceId，两个工作区不互相顶掉）。写后必须先 `invalidateQueries(rbacQueryKeys.all)` 再重载，
  否则 30s 新鲜期会把「刚删/刚改的旧目录」当成新结果 —— 这条由 `RolesView.spec.ts`（删角色后 `listPresets` 必须再取一次）钉住。
- **懒加载树也走同一条查询线**：组织单元树的根、每一层子级与子树内名搜各有一个键（`orgUnitQueryKeys.roots/children/search`）。
  此前树面板与成员表名字解析之间靠一张模块级 `inflightChildren` 表去重（各自完成即删），现在删除那张表 —— 请求去重与跨调用方共享由缓存承担，
  两套去重并存只会让人不知道该信哪一套。写后作废也只剩一条路径：清本地 item 子层 + `invalidateQueries(orgUnitQueryKeys.all)`。
  直接驱动 composable 的用法要自带 client（`useOrgUnitTree(client)`）；组件里传 `useQueryClient()`，判据是请求计数（`useOrgUnitTree.spec.ts`：树拉过的子层，名字解析 0 个请求；写后作废再展开重新取 1 次）。
- **命中缓存的域不迁**：`stores/config.ts`（层×域读面 + 逐域 allSettled 隔离）与 `stores/credentials.ts`（含 stale-request token）本身就是缓存层，
  把它们的取数换成查询键是净负收益（多一层映射、少一层产品语义）；这类域要动的是「绕过 store 另拉一遍」的调用点，不是 store 本身。
- 非响应式取数用 `queryClient.query(options)`（v5.108 起 `fetchQuery` / `ensureQueryData` 已废弃，别再写）。
- 现状：组织成员域已迁移（组织单元清单、成员写护栏目录）；其余手写 `loading` 状态机仍在（登记在 DEV-018）。迁移顺序按「读面是否结构性字典」优先，不按文件体积。

## 4. i18n、主题与附件

- i18n SSOT 是 `src/i18n/locales.ts`；规范值只有 `zh-Hans` 与 `en`，`zh-CN`/`en-US` 只做输入别名。
- 用户文案必须走 `t()`；不得裸 key、硬编码整页文案；`t()` 消息不得含 `{...}` 占位。
- 语言切换唯一入口 `applyLocale`，同时写 `i18n.global.locale` 与 `<html lang>`；业务代码不得直写。
- **键的取用只有 `useT()` 一个入口**（`src/i18n/useT.ts`）：它把 `t` 的键参数收窄成 `I18nKey`
  （`src/i18n/generated/I18nKey.ts`，由 `scripts/gen-i18n-key-type.mjs` 从 `src/i18n/messages/` 派生）。
  错键、拼错的键、由变量拼出的键在**编译期**报 TS2322/TS2345，`<template>` 里的表达式同样受检；
  类型管不到的绕过（`$t(`、取回未收窄的 `t`）由门兜底。
- 三条写法约定（其余写法会被类型或门判红）：
  - **后缀拼键用模板字面量**：`K` 为 `as const` 时写 `` t(`${K}suffix`) ``；不要写 `K + "suffix"`。
    `+` 会把字面量拓宽成 `string`，收窄当场失效（实测：这条曾让 358 处拼键退回无保护）。
  - **命名空间下的键从 `I18nKey` 推导后缀联合**，不新写 `as const` 清单：
    `K extends `${P}${infer R}` ? R : never` 作用在 `Extract<I18nKey, `${ns}.${string}`>` 上（`ns` 为命名空间前缀）。
    新增文案自动进联合，删一条则模板字面量不再收窄成 `I18nKey`；表与文案因此不会各自漂移
    （现例：`settings.instanceResources.mcp.nodeRuntime.*`、`settings.ctx.*`）。
  - **运行时值取键走成员判定**（`lib/hasOwn` + 类型谓词），查不到就保留原文兜底；不要用
    `as I18nKey` 之类下标强转，也不要把查不到的键静默换成空串。
- **唯一的受控放宽入口是 `useRuntimeT()`**（可 `grep`、可计数，且不假装键已被检查）：
  - 键来自服务端码、层 id、状态值这类**运行期字符串**时用它；纯函数 helper 把 `t` 声明成 `RuntimeTranslate`
    并由组件宿主传入 `useRuntimeT()` 的结果；静态字面量键的 helper 直接声明 `TypedTranslate`。
  - 旧的 `widenTranslate(t)` 桥（把收窄的 `t` 交给 `(key: string) => string` 消费者）已于 2026-12 整体删除：
    全仓 207 处调用点（103 文件）按上面两条口径收口，删除后无替代桥、无 `as any`。
  - `useRuntimeT()` 按 vue-i18n 自带的 `te()` 判定，
    查不到就**原样返回传入的键**，让「显示原文」成为显式行为，而不是让 `t()` 静默渲染裸键；
    不需要任何手工维护的键清单（判据来自 `messages/` 派生）。
  ⇒ 禁 `as any`、禁 `$t`、禁把 `t` 整个放宽成 `(key: string)`；单测里的假翻译器同样受此约束。
- 主题 dark / light / system；默认视觉语言是密集档 B。
- 附件批量上传，前端白名单 + 500 MiB 校验；图片用 Canvas 压缩；PDF 用 pdfjs 预览。
- 工作区文件上传单文件上限 64 MiB；文本走 MCP，二进制走上传。
- 反馈主渠道是 Toast；另有确认弹窗与表单内联错误。

## 5. Run 与 toolMode

| toolMode | 场景 |
|---|---|
| `none` | 普通聊天 |
| `workspace` | 工作区工具会话 |

`toolMode` 由 CP 按会话最终授予推导，UI 不按页面写死也不提交；Run 冻结推导结果，状态由 CP 权威，UI 只投影。
终态错误显示在消息内，不把后端 Problem 原样糊在气泡。
发送态分两层：transport run 与 assistant content。用户消息在 CP 返回 `runId` 后落；assistant 消息在首个 token / reasoning / artifact 时创建。
`error`、`partial`、`ambiguous` 结束发送态但保留可恢复状态；空的 assistant 消息移除；行内错误与 Toast 使用同一 payload。

## 6. 检查清单

P0 = 阻断合入。问题固定五类：布局/层级/遮挡/溢出（a）、信息冗余（b）、信息缺失（c）、按钮不足（d）、提示过度（e）。
每条问题写「面 + 现象 + 判据 + 分档（P0/P1/P2）+ 证据级」。

### 6.1 入口与层级（P0）

- [ ] 层级固定 工作台 > 工作区 > 会话；工作台是全局 picker，根页不显示具体会话内容。
- [ ] 每个合法页面都从首页可见、可理解、可键盘聚焦地到达；不得要求手输 URL 或开发者知识。
- [ ] 外部深链可以存在，但不能是唯一入口；不得为「可达」加隐藏按钮。
- [ ] 返回、面包屑、关闭、取消都有明确出口；移动端、抽屉、弹窗与权限受限用户同判。
- [ ] 路由清单带 `entryFromHome` 与点击路径；headed E2E 从首页逐层点击，不用 `page.goto` 直达。

### 6.2 Chat、SSE 与审批（P0）

- [ ] `done` 只结束当前 run，不关闭持久 Session SSE；重连单飞，不重复建 ChatRun。
- [ ] 重连提示不当新消息；同一 Agent/run 独立播报，禁全局单 spinner 或 live region。
- [ ] `dispatch_unknown` 不等于 approved；先刷新 pending / run status，再允许重新决策。
- [ ] 关闭 Approval Modal 不自动 reject；approve / reject / save 有明确 decision label。
- [ ] 审批错误保留 request / run 关联与可恢复路径，不只显示「失败」。
- [ ] 工具调用 running 态按行级表达；完成态用短切换，不掩盖状态事实。

### 6.3 视觉、焦点与溢出（P0）

- [ ] 颜色、间距、圆角、焦点环、选中态用 XH token；禁私定色值与 `transition: all`。
- [ ] 组件优先 reka-ui 与 `src/components/ui/` vendor 层；图标优先 `@lucide/vue`，动态图标不用 CSS 类。
- [ ] 同一可聚焦元素只一个焦点视觉；嵌套表单由外层画环，内层不得自绘或留 outline。
- [ ] 页面级横向溢出 0：`scrollWidth <= innerWidth` 且 `<= clientWidth`；无裁剪祖先的出视口元素 0。
- [ ] 代码块与 `overflow-x` 容器的横向滚动判为「已裁剪」，不算页面溢出。
- [ ] 移动触控 ≥44×44；桌面常驻 chrome 命中区 ≥28px，区头动作簇 ≥32px。
- [ ] 断点 767 / 1023 / 1024；≤767 不挂对话列，≤1023 移动布局；折叠后必有回入口。
- [ ] 动效只表达状态变化与注意力引导；装饰性动效（发光、无休止旋转、hover 上浮）禁。
- [ ] 时长与缓动只用 T0 80–120ms、T1 180–250ms、T2 300–400ms、R1 1s、R2 1.6–2.4s 五档；禁任意值。
- [ ] `prefers-reduced-motion` 下状态仍可读；新增动效落现有媒体查询，不引第二套开关。
- [ ] 状态由文字、图标、颜色共同承载；`opacity` 呼吸只作用于非文字非图标面。
- [ ] 顶栏一行：`session-topbar` 32px，桌面 `workspace-dock-toggle` 恰好 1 个；六面板图标簇计数 0。
- [ ] 输入域三级权重：只一个一级框，辅助行用下边框，chips 用阴影；永久逐字段整行提示计数 0。

### 6.4 文案与证据（P0）

- [ ] 用户可读正文不出现 9 类形态：类名、命令、契约文件名、`文件:行号`、接口路径、权限原子、票号、「读面」「契约」行话。
- [ ] 人工扫描时扫 route × tab/layer，含 `viewport`/`open`/`container`；只扫路由默认态会漏（面板常在 `role=tab` 后面）。
- [ ] 门跑不到的格子显式写明「未扫」，不静默跳过；不得把「没扫」写成「0 命中」。
- [ ] 机器门已退役（2026-12，原扫描脚本从未接线），本节只剩人工判据与上面的形态表。
- [ ] 错误码与 `technicalDetail` 进同一默认折叠控件；在屏的错误码仍算违规。
- [ ] 新增/改动的 `t` 只来自 `useT()`；动态键走推导后缀联合或 `hasOwn` 成员判定，不新写 `as const` 清单、不用 `+` 拼键、不用 `as any`。
- [ ] 文案事实主张取自同 run 仪器读数（CP 日志、响应字段、渲染文字），不取自模型自述。
- [ ] 404 或空结果不是缺失证据：同头同参重放，并用已知资源做对照。

### 6.5 表单与设置面

| 判据 | 要点 |
|---|---|
| 单列优先 | 一个控件一行；左标签列只在只读键块，≤3 键 |
| 标签与必填 | 可编辑控件有可见标签；必填 / 可选手写；placeholder 不作唯一解释 |
| 提交点 | 一个语义组一个提交动作；布尔即时生效不配保存 |
| dirty | 未保存可见；离开拦截确认或明写「不保存即丢弃」 |
| 错误 | 错误就地、按块降级、块内给重试；404 用空态不用红卡 |
| 枚举 | 有限集合用选择器，不裸文本 |
| 继承 | 「留空 = 继承」显式：显示生效值与来源层 |
| 复杂度 | 单弹窗或抽屉 ≤6 个语义组；超限改整页或分节导航 |
| 校验 | 判据在 `lib/formFieldRules.ts` 的 valibot schema（与 `services/apiPayload*.ts` 同套）；`formValidation.ts` 只管折文案、`showError`、服务端码归一 |
| 接入 | 表单内受控输入带 `data-form-field="<规则 id>"`，所在 SFC 从 `lib/formValidation` 导入；`gate:form-validation` **零容忍**普查（不设基线，未接入即红）；查询过滤表单标 `data-form-kind="filter"` |
| 跨字段 | 一致性判据（如确认口令）用规则表的 `compare` 规格 + 调用方传 `compareValue`，不在组件里手写 `a !== b` |

### 6.6 无障碍地标

- [ ] `main` 清单从路由反推，不从目录反推；分「自备 / 祖先提供 / 缺失」三桶，和等于真实面数。
- [ ] 注释不是代码：匹配 `<main` 前先剥注释；命中给 `file:line` + 原文。
- [ ] `<main` 后允许行尾的四种字符；禁在公共外壳（`ModuleStage`）统一套 main，避免双层。
- [ ] 多个 `navigation` 合法，但同页标签必须互异且走 `t()`；单个 main / form 不强制命名。
- [ ] 消融必须发生在装配之后：删行 → 仪器 exit 1 并点名 → 写回 → `git diff --quiet` 通过。

### 6.7 首装、凭据、日历与任务

- [ ] 首装可从首页完成 onboarding；`PROVIDER_REQUIRED` 可见：管理员直达实例模型配置，成员得处理指引。
- [ ] 凭据 reveal 与 manage 分离；明文查看走单独权限 / 审批 / 审计，日志与 UI 不回显。
- [ ] 日历计划 / 实际双视图可切换；实际视图按来源展示 `human_confirmed` / `agent_reported` / `linked_run` / `system_observed`。
- [ ] `confirmedByUserId` / `confirmedAt` 只是来源元数据，不是进入实际视图的门槛；agent 记录不改写成人类确认。
- [ ] 任务 `blocked` 是派生状态；完成只在 CAS `in_progress`→`done` 时生效，事件带 taskId / revision / completedBy / refs。
- [ ] 任何「完成」须有真实栈读数或服务端终态证据，不以 mock 绿或文案代替。

### 6.8 证据分级与执行入口

证据 L0 静态、L1 DOM/computed、L2 真实交互/网络、L3 视觉/性能；低层不得代替高层。
截图只证明状态；点击结果、请求、持久化与权限必须真实栈验证。
跨轮次复用读数须同时满足同一 `lease` 与 `git diff --name-only <HEAD>..HEAD -- <范围>` = 0；session 面不跨时间比。

```powershell
cd packages/ui; pnpm exec vitest run <spec>
cd packages/ui; pnpm exec vitest run src/styles/__tests__/focusRingLayer.spec.ts
mise run test:e2e:host:real
```

## 7. 工程门

### 7.1 范围与文件长度

本册覆盖 `packages/ui/src/**/*.{ts,vue}`、`src/**/*.spec.ts` 与 `__tests__`、`packages/ui/scripts/**`；根 `scripts/**` 归 `mise run lint:scripts`。
长度阈值：源文件 ≤500 行、测试与 e2e 支撑 ≤800 行、`src/i18n/messages/**` 分片 ≤900 行（分片是一次性拆分产物、无法再切，故单列为独立档位）；行数含空行与注释；存量登记基线，只许变小。
执行者：TS/Vue 走 oxlint `max-lines`（`overrides` 放宽测试与 e2e 支撑 800、i18n 分片 900），Java 走 checkstyle `FileLength`（主源 500 / 测试 800），Python 走 pylint `too-many-lines`（`src` 500 / `tests` 800），Rust 走 `check-rust-length.mts`（产品 500 / 测试 800）。
`.vue` 的模板与样式块另走 `scripts/check-vue-block-budget.mjs`（gate `vue-block`：`<template>` ≤500、`<style>` ≤300，跳空行），对应 ESLint `vue/max-lines-per-block` 的按块口径——oxlint 对 `.vue` 只 lint `<script>`，模板不在其分析面内。
基线只由各门 `--write-baseline` 生成或收紧，禁止手改或借收账吸收新增长。

### 7.2 lint 豁免与 warnings 容差

<!-- lint-rule-registry:begin -->

| 规则 | 实测命中 | 为什么 off | 类 |
|---|---:|---|---|
| `no-underscore-dangle` | 114 | 允许 `__esModule`、`_internal*` 前缀 | S |
| `no-useless-constructor` | 1 | 有意保留的空构造 | Z |
| `sort-keys` | 8996 | 键序按语义分组 | F |
| `sort-imports` | 2998 | 导入按语义分组 | F |
| `func-style` | 4227 | function 与箭头混用 | S |
| `no-ternary` | 2283 | 内联三元且与 unicorn 互斥 | S |

<!-- lint-rule-registry:end -->

- 新增豁免须写明依据、命中读数与类别；禁整目录放行。
- 包级 `pnpm run lint` 的 oxlint 段带 `--deny-warnings`：warnings 视同红，容差为 0。
- 登记册与 `.oxlintrc.json` 的一一对应不再由门校验（原登记册校验脚本已退役，2026-12-13 实测漂移 129 条）；新增 `off` 仍须在本表写理由，评审看 diff。

### 7.3 spec 类型与用例

| 文件 | 允许 | 禁止 |
|---|---|---|
| `*.spec.ts` | 纯单元测试，jsdom | 起真实后端、写盘证据 |
| `e2e/mock/**` | Playwright mock lane | 依赖真实 provider |
| `e2e/real/**` | host E2E | 页内直连 API 而不标注 |

spec 必须能单独跑；共享 setup 只做环境初始化，不藏断言；新测试禁 dynamic import。
单测形态：`pnpm run test:unit <spec>` 后直接跟路径，禁止写 `--`；等价 `pnpm exec vitest run <spec>`。

### 7.4 验收命令

```powershell
mise run lint
cd packages/ui; pnpm run lint
cd packages/ui; pnpm run typecheck
mise run test:ui
mise tasks
```

- 包级 lint 走 `pnpm run lint`（`lint-gates.mjs` keep-going 跑全部门），只覆盖 UI 包；仓根脚本走 `mise run lint:scripts`。
- 门清单以 `mise tasks` 现查为准，本文不抄门名与门数。
- `typecheck` 与 `oxfmt` / `oxlint` 必须同批执行，不许先格式检查后补类型。

## 8. 实现陷阱与参考

### 8.1 栈与组件

- 组件默认用栈内已有能力：reka-ui + shadcn-vue vendor 层。
- 不新增第三方 UI 库；确需引入先评估退出成本；vendor 组件只判不修。
- Select / Tab 以上游行为加本地封装实现，不用 reka patch。
- `ComboboxContent position="popper"` 的触发器必须由 `ComboboxAnchor` 包裹。
- `CollapsibleTrigger` 自带切换，不得再绑 click；`AlertDialogAction` 点击后无条件关闭，需保窗时改用普通 Button。

### 8.2 单测稳定性

失败先分清「实现错」与「夹具错」；替身不稳时加 retry 只推迟失败。

| 陷阱 | 做法 |
|---|---|
| singleton composable mock | 用 `vi.mock` 工厂返回同一实例 |
| async 组件 | 用稳定替身，不在断言里等真实异步 |
| 定时器 | fake timers + 显式 flush |
| 全局状态 | 每例清理 store 与 localStorage |
| 文案断言 | 取 i18n 同源常量 |

### 8.3 异步与懒加载

- 动态 import 只用于路由级或按需场景；组件内不 await 不可控外部状态。
- Suspense 替身必须有稳定 fallback testid；卸载后回调检查 `isUnmounted` 或作用域。

### 8.4 dock 与主列

- 两栏容器是 main / right；右栏只在 `dockOpen` 时渲染；移动端用 activeColumn 切换，不造第三栏。
- 移动端 MVP 不新增适配；存量实现与用例保留。
- 栏宽引用 `useWorkspaceLayout.ts` 常量，不写字面量；分隔条语义与双击复位见 §1.3。
- dock 恒为正常列（pinned），不是 absolute overlay；写 `"floating"` 应编译失败。

### 8.5 错误面与交付证据

- 错误面帮助恢复：默认层给下一步动作，码与堆栈进折叠详情；不让用户读原始 Problem。
- 空态与错误态分开，404 不落成空列表；重试按钮只在真能重试时显示。
- 脏树不得作为交付证据；同一批比对用同一 lease 与 HEAD，跨时间窗口读数不可比。
- 证据目录按 `<日期>-<批次>/`：`README.md`、`shots/`、`readings.json`、`probe.mjs`。

### 8.6 截图与自审

- 钉 commit 拍、固定视口（桌面 1920 / 1600 / 1440，移动 390×844），用真实数据或跑通读写的 mock。
- 每批截图独立目录，不覆盖历史；结论至少四行，带维度与分档。
- 六维截图审阅：A 反馈（点击有响应）、B 一致性、C 层级（三级字阶）、D 无障碍（焦点/标签/颜色）、E 内容、F 布局（无横向溢出）；Windows 基线未比对时必须写 Linux lane 未跑。

### 8.7 参考项目与标准

参考只借布局、交互模式与视觉层级，不复制组件代码，也不引入其设计系统。
新增参考先答：对应哪个模块、补哪种能力；答不上来不进清单。

| 领域 | 参考 | 借鉴范围 |
|---|---|---|
| AI 聊天 | LibreChat、Lobe Chat、Open WebUI、NextChat | 消息列表、模型选择、配置分层 |
| Agent 编排 | Langflow、Flowise、n8n | 节点编排、HITL、执行追踪 |
| 代码 / 沙盒 | Bolt.new、Replit、Cursor/Cline | 三分栏、文件树、diff 与审批 |
| 知识库 | AnythingLLM、NexusRAG | workspace 隔离、引用徽标、来源卡 |

shadcn-vue 取舍（`^2.8.2`）：采用 Typeset / shimmer / scroll-fade；不用 `@shadcn/helpers` 做审批剧本。
标准基线：WCAG 2.2 AA、NN/g 十启发式、Apple HIG、Material 3、IBM Carbon、Refactoring UI；引用时写「条目 + 阈值 + XH token 值」。
