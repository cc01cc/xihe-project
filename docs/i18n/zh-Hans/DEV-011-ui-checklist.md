---
title: DEV-011 - XH UI 视觉检查清单与判据
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 11
created: 2026-05-31
updated: 2026-12-12
status: active
doc_type: standard
---

# DEV-011: XH UI 视觉检查清单与判据

本篇只保留 XH 产品 delta。通用六维、交互模态、WCAG 2.2 AA、布局与断点、内容与 i18n、
动效与预览、业务/AI 状态、证据分级与风险分类以根池 `ui-review` skill 为唯一入口。

本文不复制通用判据，也不把单张截图当成规范。

## 1. 入口与边界

- 任何 UI 审查先读 `ui-review`：六维判据、证据分层、停止条件与常见反例都在根 skill。
- 本文只回答 XH 特有的事：层级、Chat/SSE/审批、actualSource、移动断点、token/组件、
  首装/凭据/日历/任务验收，以及第 11–18 节的判据族。
- 通用章节（注意力预算、六维、证据门槛等）在 `ui-review`；引用用主题名，不用 § 编号。
- 通用判据的补充回写 `ui-review`；XH 产品语义的补充回写本文或 `spec/ui/`。
- 截图只证明状态呈现；点击结果、请求、持久化与权限必须用真实栈验证。
- 不用 mock 绿、未经复验的结论或文案声明代替真实链路证据。

## 2. 层级与唯一入口

- 层级固定为 **工作台 > 工作区 > 会话**。
- 工作台是全局 picker，不是工作区页签；实例层/用户层配置只在设置区。
- 工作区根页可以显示会话索引，不显示具体会话内容；具体会话只在
  `/workbench/:workspaceId/session/:sessionId` 子路由。
- 首页是产品唯一入口：每个合法页面都必须有可见、可理解、可键盘聚焦的控件可达。
- 不得要求手输 URL、依赖书签、开发者知识或历史深链。
- 外部深链可以存在，但不能是唯一入口。
- 返回、面包屑、关闭、取消都要有明确出口；移动端、抽屉、弹窗、侧栏、下拉和权限受限用户同样成立。
- 路由清单应带 `entryFromHome` 与点击路径；headed E2E 从首页逐层点击，不用 `page.goto` 直达代替。
- 不得为了「可达」添加隐藏按钮或调试入口。

## 3. ChatRun/SSE/审批

- Chat SSE 的 `done` 只结束当前 run，不关闭持久 Session SSE。
- 重连必须单飞；不得重复创建 ChatRun，也不得把重连提示当成新消息。
- 同一 Agent/run 的状态独立播报；禁止全局共用一个 spinner 或 live region。
- `dispatch_unknown` 不表示 approved；先刷新 pending/run status，再决定是否允许重新决策。
- 关闭 Approval Modal 不自动 reject；approve/reject/save 必须有明确 decision label。
- 审批错误保留 request/run 关联和可执行恢复路径，不能只显示「失败」。
- 工具调用/命令 running 态按行级状态表达；完成态用短切换，不掩盖状态事实。

## 4. actualSource（日历实际视图）

- 实际视图接受并按来源展示 `human_confirmed`、`agent_reported`、`linked_run`、`system_observed`。
- `confirmedByUserId` / `confirmedAt` 只是 `human_confirmed` 的来源元数据，不是进入实际视图的门槛。
- 用户自建/编辑内容立即生效，不再要求二次确认。
- Agent 与系统记录不得被强制改写成人类确认；UI 用来源标签/筛选表达可信等级，不阻断展示。
- 计划/实际的时间权威在日历，状态权威在对应领域对象；UI 不得从接受状态、文件或会话自动推断 actual。
- 日历改期/取消必须同步重排或取消提醒；重复事件用 `occurrence_key` 去重。

## 5. 移动断点与触控

- XH 断点：767 / 1023 / 1024。
- ≤767px 不挂载对话列；会话经 `MobileChatSheet` 进入，文件树用 Sheet，编辑器全屏。
- ≤1023px 使用移动布局；≥1024px 恢复双列。
- 390px 抽屉/Sheet 必须可开、可关、可点、可返回；焦点不得逃到底层页面。
- 移动触控目标不小于 44×44；桌面按 WCAG 2.2 AA 执行。
- 桌面常驻 chrome 的命中区下限 28px；区头动作簇下限 32px（`ui-baseline/contracts.ts`）。
- 任何断点都不得出现页面级横向溢出；折叠后必须有可回入口。
- 发布截图口径另见宣发规范，不用开发断点读数代替。

## 6. Token、组件与状态

- 颜色、间距、圆角、焦点环、选中态使用 XH token；禁止私定色值和 `transition: all`。
- 组件优先 `reka-ui` 与 `src/components/ui/` vendor 层；不能回答「现成组件为什么不能用」才允许新增。
- 图标优先 `@lucide/vue`；动态图标不用 `i-lucide-*` CSS 类。
- Chat/tool/diagnostic/artifact 使用既有 `MessagePart`/`ToolCall` 类型；不改 wire 字段。
- 状态通道、注意力预算、动效档位与对比度阈值按 `ui-review` 的组件/字阶参考执行；XH 只保留 token 映射。
- 新动效必须有 reduced-motion 覆盖；状态不能只靠动画或颜色表达。

## 7. UI 问题分类与证据

固定检查五类，不再临时拼清单：

- (a) UI 问题：布局、层级、遮挡、溢出、对齐、视觉状态、动效、响应式。
- (b) 信息冗余：重复标题/说明/状态/按钮/同一动作多入口。
- (c) 信息缺失：当前上下文、权限、后续动作、空态原因、错误影响、必要字段。
- (d) 按钮不足：应有主操作/次操作/恢复操作缺失，或只能靠 URL/内部 API 完成。
- (e) 提示不足或过度：危险操作无解释，或普通操作被反复弹窗/提示淹没。

- 提示要给可执行恢复路径，不泄露内部术语。
- 每条问题至少写：路由/元素 + 现象 + 判据 + 分档（P0/P1/P2）+ 证据级别。
- 证据分层 L0 静态、L1 DOM/computed、L2 真实交互/网络、L3 视觉/性能；低层不得代替高层。
- 真实栈优先；mock 只做确定性分支；证据必须绑定同一 HEAD，脏树不取读数。

## 8. 首装、凭据、日历、任务验收

- 首装：从首页可完成 onboarding；`PROVIDER_REQUIRED` 等阻塞错误必须在界面可见并给出后续动作。
- `PROVIDER_REQUIRED` 的处理按角色分流：管理员直达实例模型配置，成员得到管理员处理指引。
- 凭据：reveal 与 manage 分离；明文查看单独权限/审批/审计；日志和 UI 不回显 secret。
- 日历：计划/实际双视图可切换；实际视图按来源展示；时区、参与者、visibility、refs 可见。
- 任务：`blocked` 是派生状态；完成只在 CAS 从 `in_progress` 到 `done` 时生效。
- 任务完成事件带 taskId、revision、completedBy、refs；不得把 blocked 当第四种持久状态。
- 自动化/触发：简单提醒用 `notify_human`，不强制创建 Agent/run；事件目录与 Action 以触发架构的契约为准。
- 任何「完成」都必须有真实栈读数或服务端终态证据，不能以 mock 绿或文案声明代替。

## 9. 语言与文案

- UI locale 规范值只有 `zh-Hans` 与 `en`。
- `zh-CN` 只保留在 `normalizeLocale` 输入别名；`en-US` 只作为外部输入别名。
- 除本节别名说明外，UI 代码与测试使用规范值；`zh-CN`/`en-US` 不得出现在消息键、路由或产品文案。
- 用户文案必须走 `t()`；不得出现裸 key、硬编码整页中文或英文。
- 用户可读正文不得出现类名、shell 命令、契约文件名、`文件:行号`、接口路径、权限原子或内部票号。
- 错误文案给「发生了什么 + 怎么办」，不泄露内部术语；技术细节放默认折叠的诊断区。

## 10. 验证映射

- 通用判据/流程/反例：根池 `ui-review` skill。
- 交互状态与边界：`../../../spec/ui/interaction-model.md`。
- 无障碍 XH delta：`../../../spec/ui/accessibility.md`。
- 设计系统 XH delta：`../../../spec/ui/design-system.md`。
- 架构与工程门：`DEV-010`、`DEV-041`、`DEV-042`。
- 证据与 E2E 策略：`DEV-020`、`DEV-021`。
- 参考标准：Nielsen Norman Group 十条、WCAG 2.2、Apple HIG、Material 3、IBM Carbon、
  Refactoring UI；清单见 `DEV-012-ui-ux-references`。

执行入口：

- 组件门：`pnpm exec vitest run <spec>`，cwd `packages/ui`。
- 真栈基线：`node packages/xhkit/src/e2e-real-stack.mts --stack <n> e2e/real/ui-baseline.spec.ts`。
- 文案泄露门：`node packages/ui/scripts/check-copy-leak.mjs --require-stack --enforce`。

## 11. UI 审阅维度（截图审阅）

本节六条维度只收「看一眼截图能下结论」的项；其余判据留给 E2E 与单测。

**前置**：钉在已提交的树上拍，不拍脏树；固定视口，桌面取 1920×1080、1600×900、1440×900，
移动取 390×844；用真实数据，mock 也必须先跑通读写。

各维依据：

- A 反馈：Nielsen H1/H3/H9；WCAG 4.1.3。
- B 一致性：Nielsen H4；Carbon / Material 设计 token。
- C 层级：Refactoring UI 的字号、字重、色彩层级；8pt 网格。
- D 无障碍：WCAG 2.2 AA 的 1.4.3（4.5:1）、1.4.11（3:1）、2.4.7、2.5.8（≥24×24）、4.1.2。
- E 内容：Nielsen H2/H10。
- F 布局：Apple HIG 44pt 与 Material 48dp 触控目标；响应式。

| 维 | 可判据 | 常见反例 |
| --- | --- | --- |
| A 反馈 | 点击后 1 帧内有状态变化；禁用项视觉可辨且真不可点；错误文案给「怎么办」 | 点了无反应；该禁用却能点；「出错了」当错误文案 |
| B 一致性 | 同动作同图标同尺寸；间距、圆角、描边来自 token；时间、数字、单位全站同一格式 | 同一功能两处不同图标；一页 8px 一页 10px |
| C 层级 | 三级字阶肉眼可分；正文行高 ≥1.5；数字与代码等宽；长值截断或换行不撑破 | 四级标题一样大；长 id 撑破卡片；中英基线跳动 |
| D 无障碍 | Tab 顺序合理且焦点环可见；图标按钮有 `aria-label`；状态不只靠颜色 | 灰色小字对比不足；图标按钮无标签；焦点看不见 |
| E 内容 | 计数与徽标同可见数据一致；空态有出口；无硬编码中英文；示例值是真实形状 | 计数不符；空态只有一行字 |
| F 布局 | 桌面三档页面级横向溢出为 0；滚动条不遮内容；折叠后仍有可读入口；移动触控 ≥44px | 页面级溢出；折叠后无法恢复；把 `PRE.shiki` 内层长行判成溢出 |

### 11.1 F 维「无横向溢出」的可判口径

判据只认页面级，不认「任何元素都不得超出视口」。

```js
// 判据 ①：页面级横向滚动条是否出现
document.documentElement.scrollWidth <= window.innerWidth
// 且 scrollWidth <= document.documentElement.clientWidth
// classic 纵向滚动条会吃掉 clientWidth，只判 innerWidth 会在可用宽变窄时假绿
```

**判据 ② 与 ① 并列，缺一即红**：无裁剪祖先的出视口元素数必须为 0。
只判 ① 会漏掉 `position: fixed` 一类：它不撑页面宽度，却照样被视口切掉。

例外通道登记为「已裁剪」，不判溢出：

| 通道 | 判据 | 说明 |
| --- | --- | --- |
| `PRE.shiki` 内层 `code` / `span.line` | 存在 `overflow-x: auto` 祖先，且该祖先 `scrollWidth > clientWidth` | 代码块横向滚动是标准交互；`white-space: pre` 不得改成 `pre-wrap` 消警 |
| 任意 `overflow-x: auto / hidden / scroll` 容器的子元素 | 同上 | 表格、长路径、时间线同形 |

探针要报三件事：`docW` / `winW` 原始读数；每个出视口元素的最近裁剪祖先
（tag + computed `overflow-x` + 是否真能滚）；无裁剪祖先的元素数。
只有第三个数是真缺陷候选；只报元素数会把设计行为报成缺陷。

当前执行者与阈值：

- `e2e/mock/helpers/face-overflow.ts`：页面根 `scrollWidth <= innerWidth`；
  目标容器 `scrollWidth <= clientWidth + 1`；容器 `overflow-x !== "scroll"`。
- 挂载收敛窗口 3s，轮询 100ms；容器宽度连续两次采样不变才判读数。
- `e2e/mock/three-width-overflow.spec.ts` 覆盖 1920 / 1440 / 1080 的页面根、消息区、成员面板。
- `e2e/mock/task844-1366-face-overflow.spec.ts` 覆盖 1366 / 1920 的 8 个面；
  测试内注入 6000px 探针后，断言必须抛红，证明判据不是恒绿。
- `e2e/mock/helpers/overflow-guard.ts`：页面根 `scrollWidth <= clientWidth + 1`，
  作为只读页面根的第二道检查。

## 12. 动效判据

动效只用来表达状态变化与注意力引导，不用来装饰界面。

### 12.1 动效只许表达两件事

| 用途 | 例子 | 判据（动效停下后） |
| --- | --- | --- |
| 状态变化 | 加载、提交、进行中、开合、上传 | 用户会错过「还在进行」 |
| 注意力引导 | 新内容进入、滚动边缘渐隐、焦点移动 | 用户会错过「出现了 / 移动了」 |

装饰性动效一律禁止：发光、装饰性呼吸边框、无休止旋转图标、卡片 hover 上浮。
判断问题：动效停下后用户会错过什么？答不上来就删除。

### 12.2 动效预算阶梯（M0–M3）

| 档 | 用途 | 允许表现 | 每屏额度 |
| --- | --- | --- | --- |
| M0 静止 | 无状态变化 | 无动效；hover / focus 只用浅底与焦点环 | 不限 |
| M1 状态 | 加载、提交、进行中 | 唯一允许循环的动效：spinner / 骨架 / 行级呼吸；同语义只选一种 | 不限，但同屏并发循环 ≤3 |
| M2 引导 | 内容进入、抽屉开合、滚动边缘 | 一次性 ≤250ms，或滚动驱动遮罩 | ≤1 |
| M3 强调 | 不可逆确认、必须看见的转移 | 一次性强调，最多 2 个周期后静止 | ≤1 |

判断问题同上：会错过「还在进行」归 M1；错过「出现 / 移动」归 M2；
错过「这会毁掉东西」归 M3；答不上来归 M0，不加。

### 12.3 状态矩阵（每种状态只许用对应通道，动效不能是唯一载体）

| 状态 | 允许动效 | 禁止 |
| --- | --- | --- |
| 首次加载 | 形状未知用骨架脉冲；形状已知用 spinner 加标签 | 整块抖动、文字颜色循环 |
| 提交中 | 按钮内 14–16px spinner 加禁用；标签可切换（保存 → 保存中） | 按钮尺寸位置变化、标签消失、整按钮透明度呼吸 |
| 进行中 >1s | 低频行级呼吸，只由非文字非图标面承载（边框 / 背景），并保留 spinner | 放大图标代替加权重、文字透明度呼吸、整行快闪 |
| 完成 / 失败 | 文字、图标、颜色同帧到位；状态词 150ms 交叉淡入，图标 180ms 沉降 | 长过渡、渐隐残影、完成高亮脉冲 |
| hover / focus | 只用浅底、焦点环，无动效 | hover 缩放、位移、发光 |
| 空态 / 错误 | 无动效 | 装饰性无休止脉冲，空态脉冲会被读成「仍在加载」 |
| 完成历史 | 无动效 | 滚动驱动入场在回滚时重播 |

两条硬规则：

- 状态档必须由文字、图标、颜色共同承载，动效只做放大器。
- `prefers-reduced-motion` 下状态仍可读；关掉动效后，状态面不得退化成与邻档无法区分。

### 12.4 时长与缓动只有 5 档（禁止任意值）

| 档 | 值 | 缓动 | 用途 | 现行落点 |
| --- | --- | --- | --- | --- |
| T0 即时 | 80–120ms | `ease` / `ease-out` | 浮层、菜单、tooltip 进出 | vendor tooltip 默认 150ms，登记为例外 |
| T1 结构 | 180–250ms | `ease-out` | 抽屉、手风琴、面板开合 | `animate-accordion-*` 0.2s；`BaseModal` 0.2s；完成沉降 180ms |
| T2 强调 | 300–400ms | `ease-out` | 一次性通知，新增须登记进本表 | 当前 0 个 |
| R1 循环·spinner | 1s | `linear` | 加载 / 提交 | `motion-state-running` 1s |
| R2 循环·呼吸 | 1.6–2.4s | `ease-in-out` | 进行中的行级呼吸 | `motion-state-thinking` 1.8s |

共享原语的 `.motion-status-swap` 150ms 与 `.motion-state-completed` 180ms 是已登记固定值；
新增动效必须落上表五档。

新代码禁止：

- 任意值 `duration-[…]` / `ease-[…]` / `animate-[…]`。
- `transition: all` / `transition-all`；只允许具名属性。
- 时长与缓动写进组件。改档先改本表，再改代码。

扫描命令（在 `A03-xihe/packages/ui/src` 下执行）：

```bash
grep -ro 'duration-\[[^]]*\]' --include=*.vue --include=*.css . | wc -l
grep -ro 'animate-\[[^]]*\]'  --include=*.vue --include=*.css . | wc -l
grep -ro 'ease-\[[^]]*\]'     --include=*.vue --include=*.css . | wc -l
```

计数单位是出现次数，不是行数：`grep -o` 每个命中占一行，`wc -l` 数的是次数。
命中必须逐条登记；未登记即红。`ease-[…]` 在 vendor `MessageScrollerButton.vue`
有一行两处，作为 vendor 例外登记；产品面新增为 0。

### 12.5 一个通道只承载一种语义

左侧 2px 指示条 + 浅底分配给 selected；左侧 2px 条不得同时表示运行中、加载中或未读。
侧栏选中行与聊天流运行行会同屏出现，用户只能读成「都选中」。

`opacity` 呼吸只能作用于非文字非图标面（边框 / 背景）。
把 `animate-pulse` 放在含文字或图标的整行、整按钮上，会把文字压到 50% 透明度。
2s 周期、0.5 幅度已进入 WCAG 2.3.1 的闪烁关注区。

### 12.6 禁止加动效的位置（硬清单）

| # | 位置 | 为什么禁止 |
| --- | --- | --- |
| 1 | 消息气泡进出场 | 动画与滚动锚定竞争，插入节点会吞动画 |
| 2 | 状态文字本身（运行中 → 完成） | 加长过渡让用户以为未结束 |
| 3 | 已有 hover 浅底的位置 | 每次指针移动都重绘 |
| 4 | 列表行入场 / 重排 | 虚拟滚动下新旧行无法区分 |
| 5 | 流式输出 / 日志 / 终端追加 | 每帧追加即闪烁源 |
| 6 | 完成态与历史 | 回看历史时重播 |

共同判据：滚动本身已表达位置变化，状态由文字、图标、颜色承载；
动效只放大，不承担信息。

### 12.7 prefers-reduced-motion 是硬要求

任何新增动效必须落进现有媒体查询，不得引入第二套开关。

| 现有实现 | 覆盖 |
| --- | --- |
| `styles/main.css` 的 `@media (prefers-reduced-motion: reduce)` | `*, *::before, *::after` 的 `animation-duration` / `transition-duration` 强制 `0.01ms !important` |
| 同一文件的 `.motion-state-*` / `.motion-status-swap` 分支 | 逐选择器 `animation: none` |
| `styles/shadcn-vue-tailwind.css` 的 `.shimmer` | `animation: none`，并恢复 `-webkit-text-fill-color` |

任何动效 PR 必查：

- `prefers-reduced-motion: reduce` 下状态仍可读（加载有标签、进行中有静态标记、完成与进行中可区分）。
- `animation` 不得内联声明，也不得写在 `main.css` 之后的 `!important` 规则里绕过全局覆盖。
- 循环动效在 reduce 下必须静止，不得相位抖动。

### 12.8 动效不能掩盖 bug

先修状态事实（真的从运行到完成 / 失败），再谈动效表达。
给永不更新的状态加动效，就是用动效掩盖缺陷：spinner 与呼吸让界面看起来在推进，实际已停。
动效 PR 不得兼作「状态不更新」的绕过；评审若发现动效是为了让 UI 看起来活着，拒绝该 PR。

### 12.9 判据的执行者与边界

- `src/styles/__tests__/motionTokens.spec.ts` 钉住共享词汇与 reduced-motion 分支：
  `.motion-state-thinking`、`.motion-state-running`、`.motion-state-completed`、`.motion-status-swap`
  必须在 `main.css` 出现，并在 reduce 分支里 `animation: none`。
- 同一 spec 禁止裸 `animate-spin`：只有 `components/MotionStateIcon.vue` 与 vendor
  `components/ui/sonner/Sonner.vue` 可以保留；其他产品面新增即红。
- 计数单位是应用点，不是「视觉上不同动画数」；虚拟滚动复用会让一个代码点产生多个可见动画。
- Vendor（`src/components/ui/**`）只判不改；其头部要求与上游逐字节对齐。

## 13. 顶栏 chrome 与输入域视觉权重

本节把顶栏、输入域与提示语写成带测量方式的判据。判据没有测量方式就不算判据。

### 13.1 顶栏是一行

**构成边界**：会话页的页面级顶栏是 `session-topbar`，高 32px，
承载会话标题、会话设置摘要与右栏开合图标。
`workspace-container-tabs` 是容器页签行，从 y=32 开始，不属于页面顶栏。

`workspace-secondary-nav` 是工作区级页面导航带，只出现在非会话的工作区页面。
`workspace-toolbar` 是移动态工具带，桌面态不渲染。

**判据**：

- 会话页 y=0 是 `session-topbar`，高 32px。
- `workspace-container-tabs` 紧接其后，无运行态横幅时 y=32，高 32px。
- 桌面态同一屏 `workspace-dock-toggle` 恰好 1 个，位于 `session-topbar`，不在主容器行或右栏子树。
- 会话页 `workspace-secondary-nav` 与 `workspace-nav-*` 计数为 0；同一工作区的 `/members` 页仍有导航带。
- 六面板图标簇已退役：`workspace-panel-actions` 计数为 0。
- 面板入口只有一条路径：`workspace-dock-toggle` 开右栏 → 右栏页签行 `+` → 选面板类型。
- 桌面态 `workspace-toolbar` 高 0 或不存在；移动端仍渲染，是窄屏唯一页面入口。

**测量**：真实浏览器读 `getBoundingClientRect()`；当前执行者
`e2e/mock/workspace-chat-chrome.spec.ts` 与 `e2e/mock/task174-container-tabs.spec.ts`。

**反例锚点**：把 `workspace-secondary-nav` 挂回会话页，或把 `workspace-dock-toggle`
放回主容器行 / 右栏，上述计数与位置判据必须同时判红。

### 13.2 输入域三级视觉权重

**构成边界**：输入域指同一屏上用户可输入的面：
主输入容器（composer textarea 外框）、辅助字段行（发件人 / 抄送 / 代发）、
行内可点面（chips、`+ 抄送` 胶囊）。

不覆盖消息正文与已发历史（只读）、dock 与设置页表单、tooltip 浮层内控件。
三级判断同屏相对权重，不是逐组件样式：只有一个一级框，辅助行不得升成一级。

**判据**：同一屏输入域不得全部做完整框；全部重要等于没有重要。

| 级 | 形态 | 适用 | 锚点 |
| --- | --- | --- | --- |
| 一级·框 | 完整 `border` 加圆角 | 用户真正输入的主容器 | `InputArea.vue` 的 `composer-surface` |
| 二级·下边框 | 淡 `border-b`，无侧框与上框，无圆角框 | 发件人 / 抄送 / 代发 | `RecipientField.vue` 行容器 |
| 三级·仅阴影 | 无 `border`，用 `shadow-*` 建立可点面 | chips、`+ 抄送` 胶囊 | `RecipientField` chip、`cc-expand` |

**为什么 vendor 默认不满足**：`components/ui/input/Input.vue` 基类是
`rounded-lg border … h-8`，vendor 输入框本身就是一级。
composer 辅助行是「标签 + chips + 输入」的行内形态，
塞 vendor Input 会在每行插入 32px 实框。

二级是本设计系统的新形态，只在 composer 字段本地实现；
禁止给全局 `Input.vue` 加 `secondary` 变体，那会变成没人拥有的全局开关。

**测量**：真实浏览器读 `getComputedStyle` 三处：

- 主容器 `borderTopWidth == 1px` 且 `borderTopLeftRadius > 0`。
- 发件人 / 抄送 / 代发行 `borderTopWidth == 0` 且 `borderBottomWidth >= 1px`。
- chip `borderTopWidth == 0` 且 `boxShadow != "none"`。

**反例锚点**：把发件人 / 抄送 / 代发行换成 vendor `Input.vue`，
「辅助行 `borderTopWidth == 0`」读数变成 `1px`，行内可点面不再是唯一三级形态，必须判红。

### 13.3 焦点指示只许一套

**构成边界**：焦点指示是键盘 Tab 落定后可见的环，来源只有两种：
`@layer base` 的全局 `*:focus-visible { outline }`，或组件自己的 `focus-visible:ring-*`。
不算焦点指示：hover 态、`shadow-sm` 一类投影层、全透明占位层（alpha 0）、鼠标 `:focus`。

「一套」指有效环层加有效 outline 层合计 ≤1；
外层包住可聚焦子元素并画指示，内层不得自己画。

**判据**：

- 同一可聚焦元素同一时刻只许一个焦点视觉。
- 嵌套表单（外层容器 + 内层 `input` / `textarea` / contenteditable）由外层画环。
- 内层不得自绘 `box-shadow` 环，也不得保留 UA 或全局 outline。

**测量**（按键盘路径，脚本 `focus()` 不算）：

- Tab 到达目标后先等落定再读 `getComputedStyle`；焦点环带 `transition-shadow` 时，
  立即读会得到动画起始值。落定下限 220ms，长于 vendor 默认 150ms。
- 读数必须同时给 `outline` / `outlineStyle` 与 `boxShadow` / `--tw-ring-shadow`，
  并说明该面由哪条规则画。
- 一个量至少给两层对照（自身层加父或子），否则分不清「修好了」与「级联补回来了」。
- 全仓扫描遍历每个 tab stop，先把 `boxShadow` 拆层再判：
  环层 = `inset == false && offsetX == 0 && offsetY == 0 && blur == 0 && spread > 0` 且 alpha > 0；
  投影层 = `blur > 0` 或 `offset ≠ 0`；alpha 0 的层直接丢弃。
- 双指示 = 存在有效环层，且 `outlineStyle != "none"` 加 `parseFloat(outlineWidth) >= 1`。
  字面判 `boxShadow != "none"` 不可用：会把全透明层、`shadow-sm` 投影与真双指示混在一起。

**现行落点**：

- `styles/main.css` 的 `*:focus-visible` 必须在 `@layer base` 内。
- `InputArea.vue` 的 `composer-surface` 用 `has-[:is(input,textarea):focus-visible]:ring-2`
  加 `border-ring`；内层 textarea `focus-visible:outline-none`。
- `RecipientField.vue` 内层 input `focus-visible:outline-none`，由 composer surface 画环。
- vendor `components/ui/tabs/TabsTrigger.vue` 用 `border-ring` + `ring-3`，不留 outline。
- 两个可聚焦分隔条 `AppLayout.vue` / `WorkspaceDock.vue` 用
  `focus-visible:ring-2 focus-visible:ring-ring/50`。

**反例锚点**：

- 内层 textarea 自绘 `box-shadow … 0 0 0 3px` 环，即双指示。
- 容器有永久 `border` 与 `focus-visible:ring` 却无 `border-ring` / `border-0`，也是双边缘。
- 用 `:focus` 代替 `:focus-visible`，或用颜色变化替代焦点环，判红。

**静态门**：`src/styles/__tests__/focusRingLayer.spec.ts` 覆盖 base 层成员、
vendor 输入环、两个分隔条环、容器环与常驻边不得同画，以及正反自检。

**真栈门**：`ui-baseline.spec.ts` 第 ④ 项用 `FOCUS_RING_MAX_LAYERS = 1` 钉环层数，
并要求焦点链非空、环或 outline 可见、环容器 `borderWidthPx == 0`。

### 13.4 提示语不得整幅占行

**构成边界**：整行提示指常驻 chrome 里逐字段的永久说明段，即 `composer-*-hint` 家族，
三个条件同时成立：永久、每字段一条、整行宽。
不覆盖：一次性 `role="status"` 通知、控件缺失时的解释 `composer-workspace-less-hint`、
空态与错误文案、tooltip 浮层本身。

**判据**：按字段渲染成永久整行的说明退役，迁进 tooltip
（栈内 `components/ui/tooltip/*`，reka-ui 原语，禁止手搓），四条同时成立：

- 键盘可达：focus 时显示，不能只 hover。
- 文案单一来源：仍在 `src/i18n/index.ts`，不在组件硬编码。
- 动效档：§12.4 的 T0，目标 80–120ms；vendor 默认 150ms 已登记为例外，新增不得自造时长。
- AT 可读：文本常驻 DOM（`sr-only`），不只在浮层打开时存在。

**现行落点**：`RecipientField.vue` 的 `<testid>-hint-trigger` 是真实 `<button>`，
`<testid>-hint` 是 `sr-only` 常驻文本；`composer-send-hint` 与 `composer-cc-hint`
由 `RecipientRow.vue` 传入。`InputAreaTerminology.spec.ts` 钉住 `sr-only` 与 trigger 同源。

**例外（照实登记，不是放宽）**：`composer-workspace-less-hint`（独立会话必须说明缺哪两个控件）、
`composer-no-recipient-hint` 与 `compose-deeplink-unsat-hint`（可关闭、非常驻）仍保持成行。

**测量**：真实浏览器 Tab 到 `composer-*-hint-trigger` 后，`[data-testid="composer-*-hint"]`
的文本仍在 DOM 且可被读屏读到；composer 区域内永久提示段计数为 0。

**反例锚点**：把任一 `composer-*-hint` 从 tooltip 改回常驻 `<p>`，
永久提示段计数由 0 变 1，必须判红。

## 14. 面向用户的文案不得出现「审查者形态」的字符串

这是判据，不是风格偏好。用户可读文字不得出现这些形态：
类名、shell 命令、契约或 spec 文件名、`文件:行号`、接口路径、权限原子或枚举常量、
内部票号，或把「读面」「契约」这类内部行话当正文。

为什么判形态而不是枚举词表：早期判据枚举已知坏字段名，真实泄漏却是形态。
同一页可能同时泄漏类名、`grep` 命令、`openapi.yaml`、`lib/routes.ts:34`
与 `/api/v1/rag/*`，枚举永远追不上新形态。

范畴错误：可验证性属于测试面与证据包，不属于产品文案。
文案给用户读，「怎么核这条声明」给评审读。把评审的核实义务写进用户正文，
输出会退化成工程工作日志，测试还会固化这种变形。

### 14.1 度量方式（五必填）

| 必填项 | 本判据的取值 |
| --- | --- |
| 量什么 | 渲染文字里的正则命中数；写出形态与违规字符串 |
| 量哪里 | `main.innerText` 强制轴；portal 子树逐块读取，默认 report-only；根优先级 `main` → `container` → `body` |
| 读哪层 | 渲染文字层是唯一判据层；源码层查 `t()`；i18n 源层只定位 |
| 何时量 | 路由 `networkidle` 之后，并展开所有 `role=tab`；一次性通知与 toast 不计 |
| 判红长什么样 | 面 / 形态 / 违规字符串；`--anchor` 双向钉住 |

portal 轴默认只报不判红，`--portals-enforce` 才并入总账；实际使用的根必须写进读数。
判红必须能红：注入 `RagProxyController` 后 2 条断言变红，其余仍绿；
`--anchor` 只在 portal 子树注入泄漏串，改前 `main` 根报 0，改后 portal 轴报出。

盲区由视口与交互共同决定：同一代码在 1920 与 390 挂在不同位置，
390 的移动变更 Sheet 挂在 `document.body`，桌面 dock 在 `main` 内；portal 只有打开后才存在。
因此补三个可选矩阵字段：

| 字段 | 用途 | 示例 |
| --- | --- | --- |
| `viewport` | 逐面视口，默认 `1920x1080` | `#mobile-changes-sheet` 只在 390 出现 |
| `open` | 这个面前必须先点哪些选择器 | 不带 open 步骤，portal 块计数为 0，门根本没开门 |
| `container` | 没有 `main` 时的面内容根，第二根档 | `/members` 解析为 `[data-testid=org-members-page]` |

新 portal / 浮层面必须同时交 `viewport` 与 `open`（或 `container`）；
只加根轴会得到计数 0 的假覆盖。

### 14.2 正则白名单（唯一允许表达式，禁枚举字符串）

```text
类名                          [A-Z][A-Za-z]*(Controller|Service|Repository|Middleware)\b
命令                          \bgrep\b
契约 / spec 文件名            \b(openapi|swagger)\.ya?ml\b
源码文件:行号                 \b[\w./-]+\.(ts|vue|java|yaml|yml|mjs|js|json):\d+
接口路径                      \/api\/v1\/
权限原子 / 枚举常量           \b[A-Z][A-Z0-9]+(_[A-Z0-9]+)+\b
内部票号                      \b[A-Z]-\d+\b
行话：读面                    读面 | \bread-face\b | \bread face\b   (i)
行话：契约                    契约 | \bcontracts?\b                  (i)
```

最后两条必须覆盖中英两种语言；只写中文会让英文面假绿。
`findLeaks()` 加 `g` 时必须保留 `i`，否则英文大小写变体漏网。
规范副本 `src/lib/copyLeakPatterns.ts` 与 Node 门逐项对齐，
由 `src/lib/__tests__/copyLeakPatterns.spec.ts` 守住；改一侧必红。

**实现锚点**：`LEAK_PATTERNS`（9 种形态）加
`packages/ui/src/views/resources/__tests__/KnowledgeResourceView.spec.ts` 的否定断言；
机器门 `packages/ui/scripts/check-copy-leak.mjs`，默认 report-only，`--enforce` 才阻断。

### 14.3 扫描矩阵必须落盘

扫描面是 `route × tab/layer`，网格清单必须提交（`packages/ui/scripts/copy-leak-matrix.json`）。
只扫路由默认态会漏内容：面板可能在 `role=tab` 后面，默认层只显示一条迁移通知。
矩阵要列出每个格子，而不是在报告里写「扫了 N 页」。

矩阵字段至少包含 `route`、`tabs`、`viewport`、`open`、`container`、`via`。
带 `via: "mock"` 的格子由 mock 车道 spec 覆盖，门显式打印并跳过。

### 14.4 反例锚点（两个方向都要钉）

- 只扫 i18n 源层会假阳：源码命中多是注释与已迁移 / 未挂载的面。
  源码清单不是渲染级证据。
- 只扫默认态会假阴：面板在页签后面，仪器没看见不等于不存在。

### 14.5 例外（照实登记，不是放宽）

用户主动展开的技术细节不算违规：诊断面按 `packages/ui/AGENTS.md` 的既有约定
（错误面：code → copy），把 `code` 与 `technicalDetail` 放进同一个默认折叠控件，
标签写明是技术细节。

判据针对用户读的正文；折叠内容不是正文，
但必须能一眼看出是技术细节，且不得混进正文。

例外只覆盖折叠内容，常驻屏幕的错误码仍算违规。
现行写法：`code` 与 `technicalDetail` 进同一个默认折叠控件；
不采用给门开 DOM 面白名单的方案，那会把 §14.1 的单一判断层从渲染文字移到 DOM 轴。

文案侧后果：错误码折叠后，「可见可复制」只在展开后成立，
凡要求用户「提供错误码」的文案也必须写出动作（展开技术细节）。
`errors.unknownCode` 在双语两册同一次修改。

### 14.6 门跑不到的格子必须显式标出，不得静默跳过

资源详情 › 实例层 › API 未返回字段 这类文案只在 wire 缺键时渲染。
真实栈上实例列表可能全空，门到不了该格，由 mock 道 spec `e2e/mock/resource-detail.spec.ts` 覆盖。

这类格子矩阵里带 `via: "mock"`，门打印 `MOCK` 并说明由哪个 spec 覆盖，然后跳过：

- 不得静默跳过，否则「覆盖 N 个面」是假声明。
- 不得打印「0 命中 / 0 字符」，那读起来像「扫过且干净」；门没扫，读数就不能是 0。

### 14.7 文案出处不得取自模型自述

**判据**：产品文案里的任何事实主张（UI 做了什么、覆盖什么、为什么没结果）
都必须取自仪器读数，即同一 run 的 CP 日志、API 响应、渲染文字或持久记录；
不得取自模型描述自己的行为。

**可操作判据（三步，第二人可复算）**：

- 文案里每个动作 / 能力名词（「检索」「读你的工作区」「调用工具」）
  都必须指向同一 run 的一条仪器记录（CP 日志行、响应字段、`main.innerText` 片段）。
  没有记录就不写；也不写「大概覆盖 X 和 Y」这种半猜，只报观察到的。
- 出处放证据面，即五必填表的「量哪里 / 读数」两列，永不放进用户文案。
- 「UI 没有这个面」与「这个面本 run 没触发」是两个主张：
  前者要 §14.8 的寻址证据，后者要本 run 记录；两者都不得由自述推出。

**反例锚点**：把「检索当前只覆盖本会话与你的工作区文件」写进任 i18n 键。

- 该句不含九种形态，是干净散文，`check:copy-leak` 仍绿。
  谁声称正则会自动抓到自述文案，就是在卖假绿。
- 会红的一半：第 1 步把判据钉在能力轴而非文字轴。
  该 run `tools=0` 与句子直接矛盾，评审按本条判红，
  用同一只读探针（列出该 run 持久记录与工具数）复算。

### 14.8 仪器取不到不等于没有：两条寻址坑

| 坑 | 症状 | 可操作判据 |
| --- | --- | --- |
| 缺 `x-workspace-id` 头 | CP 回 404，不区分无权限与缺头 | 同头同参重放；加已知存在的对照组 |
| `branchId` 是必填查询参数 | 省略即 404，不是全量列表 | 查 OpenAPI 的 `required`；404 先怀疑寻址不完整 |

缺头时 CP 回 404，从不回 403，也不说无权限或缺头。
`branchId` 省略也是 404，不是全量列表。
任何「取不到」结论前，先证明请求与页面真实请求逐头逐参一致：抓 UI 自己发的请求，
同头同参重放；再用已知存在的资源做对照组。

**通用形态**：404 或空结果不是产品面缺失的证据。要写「没有」，
必须展示完整寻址：同头同参，加一个已知存在的对照命中。

## 15. main landmark 四条判据

> 依据：W3C APG · Main Landmark 四条规则。判据没有测量方式等于没有判据。

### 15.1 清单从路由反推，不从目录反推

- **边界**：一个面有没有 main 由路由渲染哪个组件决定。`App.vue` 把单个
  `<router-view>` 挂进 `ModuleStage`，`ModuleStage` 是裸 div，无 main；
  main 要么来自组件自身，要么来自祖先布局。
- **测量**：通过 AST 取 `routes` 数组（仓内钉 `typescript`，不是手写括号匹配），
  把每个真实渲染组件的面分三桶：自备 / 祖先提供 / 缺失；三桶之和必须等于真实面数。
- 重定向或通配节点不渲染组件，不参与判断。读数必须在 commit 上复算。
- **反例锚点**：走 `src/views/**` 会漏掉 `features/**` 下的模块页，
  又把布局子页误判成缺失；清单必须以路由为准。
- **现行落点**：`AppLayout.vue` 的 `<main id="main-content" tabindex="-1">` 覆盖布局子页；
  `LoginView`、`RegisterView`、`OnboardingView`、`OrgMembersView` 各自带 `<main>`。

### 15.2 注释不是代码

- **边界**：模板或行注释里的文字，包括「本页没有 main」这种自述，什么也证明不了。
- **测量**：匹配 `<main` 或 `role="main"` 之前先剥注释；每个声称命中的必须给
  `file:line + 源码原文`，没有行号的命中不算。
- **反例锚点**：把 `OrgMembersView.vue` 里「本页没有 `<main>`」的注释读成有 main 的证据，
  是假绿。`grep -rl SidebarInset` 会命中 3 条注释加 vendor barrel，读起来像「被引用」；
  任何计数判据都必须先剥注释再数。

### 15.3 `<main` 可以单独成行

- **边界**：标记可以 `<main` 在一行、属性在下面几行；`AppLayout.vue` 就是这种写法。
- **测量**：`<main` 后面允许的字符集必须包含行尾（空白、`>`、`/` 或换行四种都算）；
  写一条用裸 `<main` 行的正例，不能只测单行标签。
- **反例锚点**：逐行匹配要求 `<main` 后跟空白 / `>` / `/`，会把全站真正有 main 的布局
  读成缺失，是假红。

### 15.4 禁止一把套：公共外壳统一套 main 会造出两层

- **边界**：绝不能在 `ModuleStage`（所有路由的容器）放一个共享 `<main>`；
  页面 main 必须唯一且顶层；一页真的多于一个时，每个必须有唯一可访问名。
- **测量**：数平台无障碍树节点，不在源码里数：CDP `Accessibility.getFullAXTree`，
  只数 `ignored != true` 的节点（隐藏 main 对辅助技术不存在）。
- **反例锚点**：在 `ModuleStage` 放一把 main，会让已有页面各多一个嵌套 main，
  违反 APG 第三条与「可见 main 至多一个」。`role="main"` 不是原生元素，不采用；
  第三方地标库为少量标签付耦合与退出成本，不成立。

## 16. 地标嵌套、标签唯一与消融的四条判据

> 依据：W3C APG 的地标规则。

### 16.1 顶层四则约束 banner / main / complementary / contentinfo 本身，不禁止 nav 嵌套

- **边界**：APG 说 banner、main、complementary、contentinfo 地标应是顶层地标，
  对象是这四类角色及其是否位于顶层，不是禁止 banner 里放 nav；
  同一页 APG 也说地标可嵌套以表达父子关系。
- 所以 banner 里的面包屑、complementary 里的导航都不是缺陷；缺陷只有未命名地标与同角色两名。
- **面包屑必须是带标签的 `nav`**；把它降成 `region` 是违规，把它移出 banner 又要动 sticky 布局。
  判据是保留嵌套、给每个地标唯一标签，不搬不降。
- **测量**：数平台无障碍树（CDP `Accessibility.getFullAXTree`，只数 `ignored != true`）；
  逐面取每个地标的 `role`、可访问名、以及祖先链里是否还有地标；
  「这四类是顶层」的判据是祖先链中没有地标。
- 哪个组件渲染谁的 DOM 必须实测，不得猜：节点 `backendNodeId` → `DOM.resolveNode`
  → 向上读 `parentElement` 与 `__vueParentComponent.type.__name`。
- **反例锚点**：把带标签的 `nav` 放进 `main`，仪器必须报「navigation 嵌套在 main」；
  镜像假缺陷是把 banner 里的 `nav` 当违规去修，那条路会为字面绿把面包屑降成 `region`。

### 16.2 多个 navigation 合法，标签必须互异

- **边界**：一页可以有几个 `navigation`，APG 要求多于一个时每个应有唯一标签。
  「只许一个 navigation」不是判据；照它做会把主导航降成 `region` 换字面绿。
- 单个 `main` / `form` 不需要命名；只有同角色出现多次才要求命名。
- **测量**：一个面同时满足三件事才算绿：rail 的 `navigation` 恰好 1 个且有标签，
  `main` 恰好 1 个，该页所有 `navigation` 标签互不相同。
- 可访问名必须是 i18n 解析值（不是裸 key，不是硬编码中文），标签一律走 `t()`，zh / en 同一次落。
- **反例锚点**：删掉任一新加的 `aria-label`，仪器必须报未命名地标。
  另一半是把「多于一个 navigation」当红旗，那会把合法的多个导航压成一个。
- **现行落点**：`GlobalRail.vue` 的 `role="navigation"` 与 `t('common.globalNav')`；
  `SettingsSidebar.vue` 的 `nav` 与 `t('settings.ia.navLabel')`；
  `Breadcrumb.vue` 的 `nav` 与 `t('common.breadcrumb')`。
  `GlobalRail.spec.ts` 钉住地标语义、唯一标签与 skip-link。

### 16.3 消融必须发生在装配之后：缺席不等于摘除

- **边界**：「改前普查里没有标签」只证明当时没装，不证明装上再删后仪器仍能抓到。
  缺席是基线，摘除才是判据；「必须复现」那一半不得用改前基线顶替。
- **测量**：在源码删那一行 → 跑仪器 → 必须 exit 1 并点名该地标 →
  把原始字节完整写回，再 `git diff --quiet <范围>` 证明树逐字节相同。
- 创建或删除节点禁止用 DOM 注入：框架拥有的面上，`addInitScript` 的增删会被补丁覆盖或重渲染重建。
- **反例锚点**：删 `SettingsSidebar` 的 `aria-label` 行 ⇒ exit 1 且恰好 1 条红；
  写回后 `git diff --quiet` 通过。用改前普查当「必须复现」不算。

### 16.4 门读数的复用与时间性：lease 加记录的 HEAD

- **边界**：门的「改前」读数可以跨卡复用，但两个条件必须同时成立：
  ① 同一个 `lease`（`node packages/xhkit/src/dev-stack.mts status` 报同一 `startedAt`）；
  ② `git diff --name-only <记录的 HEAD>..HEAD -- <范围>` = 0。
  只满足一个，比的就不是同一份字节。
- `session` 面不能跨时间比，同一窗口内也不行：它随服务端会话数据漂移，与代码无关。
- **测量**：报告生成器的 diff 基准必须钉在读数所记的 `HEAD`；
  用当前 `HEAD` 当基准，卡自己的提交一落就永远复现不了。
- **反例锚点**：把「同一窗口」当「可比」，session 读数的漂移会被误读成回归；
  把跨轮次复用当无条件，前一次读数可能坐在过期 `lease` 上。

## 17. 表单设计规范

本节只把表单面变成可查项；颜色与注意力按 `ui-review`，焦点按 §13.3，动效按 §12。
判据用现行组件举例，不把某次实现状态当成规范。

### 17.1 单列优先

**判据**

- 可编辑面单列：一个控件独占一行；同一组最多两个短控件成对，标签在上，块标题用 `<h3>`。
- 左标签列只允许出现在只读键块内，该块最多 3 个键。
- 可编辑控件不得两个成列并排；身份块可以保留「标签列 + 内容列」，
  但内容列里的可编辑字段仍单列堆叠。

**现行落点**

- `apd-identity` 是 `AgentPrincipalDetailDrawer.vue` 里唯一的 `.apd-two-col`；
  它承载只读身份键，可编辑字段在第二列内继续单列堆叠。
- `apd-model`、`apd-delegation`、`apd-memory`、`apd-hooks` 使用 `space-y-2`，不套两列网格。
- `DelegationPolicyFields.vue` 的 `maxCount` / `maxDepth` 是两个短数字控件成对，属允许形态。

**反例**

- 把可编辑块套进 `.apd-two-col`，或让左标签列放超过 3 个键，判红。
- 只读块可以保留标签列，但键数超过 3 必须合并或拆块。

### 17.2 标签在上，必填 / 可选显式

**判据**

- 每个可编辑控件都有可见标签，用 `<Label :for>` 或原生 `<label for>` 绑定。
- 标签文字不得与 placeholder 逐字节相同。
- 必填显式标出；可选字段写明「可选」。
- placeholder 只是示例，永不作为唯一解释；解释放 hint 或 `aria-describedby`。

**现行落点**

- `AgentModelBindingFields.vue` 的 provider / connection / model 三段都有 `<Label :for>`。
- `DelegationPolicyFields.vue` 的 maxCount / maxDepth 用原生 `<label for>`。
- `AgentModelBindingFields.vue` 的三个 `SelectValue` placeholder 复用了标签键；
  按本条，空态不得让 placeholder 看起来像已选。

**验收**

- 组件测试：每个可编辑控件解析到 `label[for]`，placeholder 与标签文字不同；
  可选字段显示「可选」。

### 17.3 一组改动一个提交点

**判据**

- 一个语义组恰好一个提交动作：要么整组保存，要么整组即时生效。
- 同一组不得同时有开关与保存按钮。
- 纯布尔（Switch / Checkbox）即时生效、即时报错，不配保存按钮。
- 多个语义组可以共用一个全局保存栏；保存栏不是每个组各一个按钮。

**现行落点**

- `AgentPrincipalDetailDrawer.vue` 用 `apd-save-bar` + `apd-save-all` 作为
  persona / model / delegation / hooks 的统一提交点。
- 分区保存键计数为 0（`apd-model-save`、`apd-delegation-save`、`apd-hooks-save` 不存在）。
- `apd-memory-switch` 是纯布尔即时写，没有 `apd-memory-save`。
- `AgentPrincipalDetailDrawer.spec.ts` 钉住「保存点收敛」与「记忆无保存按钮」。

**反例**

- 一个弹窗里每个块各放一个保存按钮，用户得自己判断哪个提交刚改的字段，判红。
- 含 `Switch` 的块再渲染保存 testid，判红。

### 17.4 未保存改动：dirty 指示加离开策略

**判据**

- 有未保存修改时，页面或块显示可见 dirty 指示（文字或标记）；
  保存按钮从禁用变可用不算。
- 离开（关抽屉、切主体、改路由、刷新）二选一：拦截并确认，或明写「不保存即丢弃」。

**现行落点**

- 可编辑 section 带 `:data-dirty`；`apd-persona-unsaved`、`apd-model-unsaved`、
  `apd-delegation-unsaved`、`apd-hooks-unsaved` 显示未保存文字；`apd-save-all-hint` 显示待保存段数。
- `useDraftLeaveGuard` 同时挂 `onBeforeRouteLeave` 与 `onBeforeRouteUpdate`；
  只有 dirty 时才注册 `beforeunload`。
- 关抽屉走 `apd-unsaved-confirm`，提供保留 / 丢弃两个动作；
  换页走 `settings-leave-confirm`，与抽屉关闭互不串。
- `AgentPrincipalDetailDrawer.spec.ts` 钉住关闭确认、换页确认、继续编辑与丢弃。

**反例**

- dirty 只用于禁用保存按钮，关抽屉或换页静默丢草稿，判红。
- 浏览器刷新不拦截，也不提前写明「不保存即丢弃」，判红。

### 17.5 错误就地、按块降级

**判据**

- 错误出现在失败块内，不阻塞其他块；错误块必须给重试动作。
- 404 与空数据用空态文案（「这里没有」「找不到」）加重试；
  不得把原始错误码或后端消息当红卡贴进表单中间。
- 每个 `ErrorBlock` 调用点必须带重试回调或相邻重试按钮。

**现行落点**

- `apd-persona-error` / `apd-model-error` / `apd-delegation-error` / `apd-memory-error` /
  `apd-hooks-error` 各自落在失败块内，并配 `apd-persona-retry`、`apd-model-retry`、
  `apd-delegation-retry`、`apd-memory-retry`、`apd-hooks-retry`。
- 记忆写失败时开关回滚到库里仍生效的值，并留下重试入口。
- `AgentPrincipalDetailErrorBlock.vue` 统一错误呈现。

**验收**

- 组件测试：断网或写失败后错误块可见、其他块仍可操作、重试能再次发起请求。
- 真栈按同一判据执行断网重试；组件测试不替代真实网络分支。

### 17.6 枚举必须选择器

**判据**

- 取值来自有限集合的字段必须用选择器（`Select` / `RadioGroup` / `Combobox`），永不裸文本输入。
- 受控词表来自常量或 i18n 键，不靠打字。
- 字段 testid 背后的元素不是 `type=text` 的 `INPUT`，且选项来源单一。

**现行落点**

- `AgentPrincipalHooksSection.vue` 固定组合为 `guard` + `approval.requested`；
  `apd-hooks-composer` 只提供固定组合，`apd-hooks-fixed-preview` 显示将写入的句子。
- 高级详情 `apd-hooks-raw-*` 只读展示原始 `kind` / `on`，不是自由文本输入。
- `AgentPrincipalDetailDrawer.spec.ts` 钉住固定组合可用条件与只提交固定 guard 组合。

**验收**

- 组件测试：该 testid 后的 tagName 不是 `INPUT`；选项来源可枚举。
- 设置区与侧栏里的裸机器枚举（domain slug、英文动作名）按同一规则判。

### 17.7 「留空 = 继承默认」必须显式

**判据**

- 分层配置里，「本层未设置，继承上层」必须可见：
  显式「继承（= X）」/「未设置」选项，或 placeholder 显示生效值与来源。
- 空白值、空 placeholder、空选项都不得暗示继承。
- 生效值始终可见，即使不可编辑，并标明来自哪一层。

**现行落点**

- `ConfigDomainPanel.vue` 的 `selectPlaceholder` 在继承态显示生效值与来源短语；
  `__unset__` 选项只在 `field.allowCustom` 时出现。
- `ConfigDomainPanel.effective.spec.ts` 覆盖继承态、覆盖态、无生效值、目录漂移、
  allowCustom 的未设置项、用户层覆盖与来源为空。

**反例**

- 层没有覆盖时选择器渲染空白，既无继承项也无生效值，判红。
- 「未选择」文字与字段标签逐字节相同，空态读起来像已选，判红。

### 17.8 复杂度阈值

**判据**

- 单个弹窗或抽屉最多 6 个语义组；超过 6 个或有跨组校验，
  必须改成整页或用分节导航。
- 可静态判：一个文件里由 `Dialog` / `Sheet` 容器承载的顶级 `<section data-testid="...">`
  超过 6 个即红。

**现行落点**

- `AgentPrincipalDetailDrawer.vue` 的顶级 section 为 6 组：
  identity、model、delegation、memory、hooks、capabilities。
- 危险区 `apd-danger` 是页脚动作区，用 `div` 承接，不算语义 section。

**反例**

- 768px 弹窗装 8 个语义组、4 个保存按钮与两次二次确认，判红。
- 拆后每个面最多 6 组，无跨组校验。

### 17.9 业界对照（只摘判据依赖的条目）

| 系统 | 对应实践 | 条目 |
| --- | --- | --- |
| GOV.UK Design System | 一页一问，标签在输入上，提示与错误相邻，提交前检查答案 | 17.1 / 17.2 / 17.8 |
| NN/g 表单可用性 | 单列布局，可见标签代替 placeholder，错误在字段旁 | 17.1 / 17.2 / 17.5 |
| Material 3 文本框 | 标签 / 支持文字 / 错误文字三部分；错误替换支持文字 | 17.2 / 17.5 |
| Atlassian 与 Lightning 设置页 | 分块页面即时保存，没有逐节保存按钮 | 17.3 / 17.8 |

出处为 GOV.UK、NN/g、Material 3、Atlassian Design System 与 Lightning Design System
的公开设计系统文档；此处措辞为转述。

### 17.10 判定方式与执行者

| 条 | 判定方式 | 现有落点 |
| --- | --- | --- |
| 17.1 | 审阅 + 组件测试 | `apd-identity` 的 `.apd-two-col`；四个可编辑块 `space-y-2` |
| 17.2 | 组件测试 | `AgentModelBindingFields.vue`、`DelegationPolicyFields.vue` |
| 17.3 | 组件测试 | `AgentPrincipalDetailDrawer.spec.ts` 保存点与记忆用例 |
| 17.4 | 组件测试 | `useDraftLeaveGuard` + `AgentPrincipalDetailDrawer.spec.ts` |
| 17.5 | 组件测试 + 真栈断网 | 五个 `apd-*-retry` |
| 17.6 | 组件测试 | `AgentPrincipalHooksSection.vue` 固定组合 |
| 17.7 | 组件测试 | `ConfigDomainPanel.effective.spec.ts` |
| 17.8 | 静态审阅 | APD 顶级 6 个 section |

未机判条目按评审清单人工执行；评审记录写出命中的条目编号。

## 18. 四维判据（信息密度 / 布局 / 可发现性 / 焦点一致性）

本节把每个维写成判据、反例与读数方式。阈值沿用已入册口径，不新造数字。

### 18.1 信息密度：顶带与 composer 占视口都有上限

**判据**

- **顶带**：1920×1080 会话面，`[data-testid="message-scroller-viewport"]` 的
  `getBoundingClientRect().y` ≤ 104px，其上带层 ≤ 3 条
  （带宽 ≥ 50% 视口且高 ≥ 20px 才算一条）。
- **composer**：composer 高 / 视口高 ≤ 15%，在 1920×1080、1440×900、1600×900 三档都成立。
- composer 根背景 alpha = 1；内层 tint 为 `bg-muted/30`（alpha 0.3）。
- composer 内盒中心与主列中心偏差 ≤ 2px；composer 被顶带裁掉 ≤ 0.5px。
- 两条同时成立才算绿；任一超限即红，不许用「整体看起来不挤」替代。

**反例**

- 顶带超过 3 条或内容区起点超过 104px，判红。
- composer 超过视口 15%，或根背景透出消息列表，判红。
- 「留白不够」「信息太挤」没有阈值、没有量具，第二人无法复算，不得入册。

**读数方式**

- `e2e/real/ui-baseline.spec.ts`：2 主题 × 3 视口 × 6 类断言。
- `e2e/real/ui-baseline/contracts.ts` 的常量：
  `CHROME_MAX_BANDS = 3`、`CHROME_MAX_CONTENT_TOP = 104`、
  `COMPOSER_MAX_VIEWPORT_RATIO = 0.15`、`COMPOSER_CENTER_TOLERANCE_PX = 2`。
- 读数必须绑定同一 `HEAD`；引用跨轮次读数时按 §16.4 校验 lease 与 HEAD。

### 18.2 布局：页面级横向溢出与无裁剪出界元素都为 0

**判据**

- 页面级横向溢出 = 0：`document.documentElement.scrollWidth <= window.innerWidth`
  且 `scrollWidth <= document.documentElement.clientWidth`，两条都须成立。
- 无裁剪出视口元素 = 0：`position: fixed` 元素不撑 `scrollWidth`，
  只判第一条会漏掉它们；判据是「无裁剪祖先的出视口元素数」。
- 设置区内容列：`mx-auto w-full max-w-6xl px-6`（1152px 加 24px padding），
  不许局部字面宽度（如 `max-w-[920px]`），也不许按 920/960/1010 算出的批注行。

**反例**

- 注入 6000px 探针后页面根或容器仍判绿，说明判据恒绿，判红。
- 把 `PRE.shiki` 内层长行判成页面溢出是假红；例外通道见 §11.1。
- 设置区内容列用 `max-w-[920px]` 即红。

**读数方式**

- `e2e/mock/helpers/face-overflow.ts`：页面根严格比较，容器 `scrollWidth <= clientWidth + 1`，
  且容器 `overflow-x !== "scroll"`。
- `e2e/mock/three-width-overflow.spec.ts`：1920 / 1440 / 1080 三档。
- `e2e/mock/task844-1366-face-overflow.spec.ts`：1366 / 1920 八面，加 6000px 反证。
- `e2e/mock/helpers/overflow-guard.ts`：页面根 `scrollWidth <= clientWidth + 1`。

### 18.3 可发现性：默认层必须有可操作出口，迁移入口必须可回落

**判据**

- 默认层至少 1 个可操作出口：每个资源面默认层在 `main` 内至少渲染一个可操作控件
  （`button` / `a[href]` / `input` / `select` / `textarea`）。
  默认层只显示说明文字、真正面板在页签后面，即红。
- 迁移或移除的入口仍回落到可用层：层迁走后，深链必须静默回落到有可操作控件的层；
  退役指针节点 `workspace-layer-moved` 与其动作反向查找为 0。
- 「功能存在但用户找不到」没有通用探针；审阅记录必须为每个 `v-if` 隐藏动作
  写出常驻入口 testid，或记录「无入口」。

**反例**

- 默认层只渲染一条迁移通知，真正面板在页签后，默认可操作出口 0，红。
- 深链回落层空白或又是通知卡，红；`workspace-layer-moved` 节点重现却没有可点动作，红。

**读数方式**

- 组件层：`pnpm exec vitest run src/views/resources/__tests__/SkillsResourceView.spec.ts`
  （cwd `packages/ui`）：`?layer=WORKSPACE` 从工作区筛选开始；
  `All` 下隐藏创建 / 导入，并显示 `skills-choose-write-layer`。
- `e2e/mock/config-settings.spec.ts` 断言 `workspace-layer-moved` 与
  `workspace-layer-moved-action` 计数为 0。
- 真实栈或 mock 的面清单逐面数默认可操作控件；单面 dump 不是全站读数。

### 18.4 焦点一致性：每个焦点目标恰好一条指示

**判据**

- 全局只有一套 base 焦点处理：`*:focus-visible` 的
  `outline: 2px solid var(--ring)` 必须留在 `@layer base`；
  移出会让 `focus:outline-none` 失效。
- 代子聚焦的容器不得画两条边：开标签 class 含 `:focus-visible]:ring` 的，
  必须同时带 `:focus-visible]:border-ring` 或显式 `border-0`
  （静态边由 `ring-1 ring-border` 画）。两者都缺，静态边与焦点环同时出现，判红。
- Vendor 输入族与分隔条保留自己的环：vendor `Input` / `Textarea` 必须含
  `focus-visible:ring-3` 与 `focus-visible:ring-ring/50`；
  两个可聚焦分隔条必须含 `focus-visible:ring-2 focus-visible:ring-ring/50`。

**反例**

- base 规则在层外，`focus:outline-none` 写了等于没写，判红。
- 容器有永久 `border` 与 `:focus-visible]:ring`，却无 `border-ring` / `border-0`，双边缘，判红。
- 用 `:focus` 代替 `:focus-visible`，或用颜色变化替代焦点环，判红（§13.3）。

**读数方式**

- 静态结构门：`pnpm exec vitest run src/styles/__tests__/focusRingLayer.spec.ts`
  （cwd `packages/ui`）：base 层成员、vendor 输入环、两个分隔条环、
  容器环与常驻边不得同画，以及正反自检。
- 真栈：`e2e/real/ui-baseline.spec.ts` 第 ④ 项，`FOCUS_RING_MAX_LAYERS = 1`，
  焦点链非空、环或 outline 可见、环容器 `borderWidthPx == 0`。
- 允许例外在 spec 里明写：`composer-surface` 用 `border-ring` 加 `ring-2`；
  `RecipientField` 内层 input 与 vendor `InputGroup` 用合规形态。
