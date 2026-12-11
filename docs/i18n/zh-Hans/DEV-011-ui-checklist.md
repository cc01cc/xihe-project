---
title: DEV-011 - XH UI 视觉检查清单与判据
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 11
created: 2026-05-31
updated: 2026-12-03
status: active
doc_type: standard
---

# DEV-011: XH UI 视觉检查清单与判据

本篇只保留 XH 产品 delta。通用六维、交互模态、WCAG 2.2 AA、布局与断点、内容与 i18n、
动效与预览、业务/AI 状态、证据分级、风险分类与 audit playbook 以根池 `ui-review` skill 为唯一入口。
本文不复制这些通用判据，也不把某一张截图当成规范。

## 1. 入口与边界

- 任何 UI 审查先读 `ui-review`：六维判据、证据分层、停止条件与常见反例都在根 skill。
- 本文只回答 XH 特有的事：层级、Chat/SSE/审批、actualSource、移动断点、token/组件、首装/凭据/日历/任务验收。
- 旧 `DEV-011` 的通用章节（注意力预算、六维、证据门槛等）已迁至 `ui-review`；历史 `§` 编号不再稳定，引用请用主题名。
- 通用判据缺口回写 `ui-review`；XH 产品语义缺口回写本文或 `spec/ui/`。
- 截图只证明状态呈现；点击结果、请求、持久化与权限必须用真实栈验证。
- 不用 mock 绿、旧批次结论或文案声明代替真实链路证据。

## 2. 层级与唯一入口

- 层级固定为 **工作台 > 工作区 > 会话**。
- 工作台是全局 picker，不是工作区页签；实例层/用户层配置只在设置区。
- 工作区根页可以显示会话索引，不显示具体会话内容；具体会话只在 `session/:sessionId` 子路由
  （当前 `/workbench/:workspaceId/session/:sessionId`）。
- 首页是产品唯一入口：每个合法页面都必须有可见、可理解、可键盘聚焦的控件可达。
- 不得要求手输 URL、依赖书签、开发者知识或历史深链；外部深链可以存在，但不能是唯一入口。
- 返回、面包屑、关闭、取消都要有明确出口；移动端、抽屉、弹窗、侧栏、下拉和权限受限用户同样成立。
- 路由清单应带 `entryFromHome` 与点击路径；headed E2E 从首页逐层点击，不用 `page.goto` 直达代替。
- 不得为了“可达”添加隐藏按钮或调试入口。

## 3. ChatRun/SSE/审批

- Chat SSE 的 `done` 只结束当前 run，不关闭持久 Session SSE。
- 重连必须单飞；不得重复创建 ChatRun，也不得把重连提示当成新消息。
- 同一 Agent/run 的状态独立播报；禁止全局共用一个 spinner 或 live region。
- `dispatch_unknown` 不表示 approved；先刷新 pending/run status，再决定是否允许重新决策。
- Approval Modal 关闭不自动 reject；approve/reject/save 必须有明确 decision label。
- 审批错误保留 request/run 关联和可执行恢复路径，不能只显示“失败”。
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
- ≤767px 不挂载对话列；会话经 MobileChatSheet 进入，文件树用 Sheet，编辑器全屏。
- 390px 抽屉/Sheet 必须可开、可关、可点、可返回；焦点不得逃到底层页面。
- 移动触控目标不小于 44×44；桌面按通用无障碍基线执行。
- 任何断点都不得出现页面级横向溢出；折叠后必须有可回入口。
- 发布截图口径另见宣发卡，不用开发断点读数代替。

## 6. Token、组件与状态

- 颜色、间距、圆角、焦点环、选中态使用 XH token；禁止私定色值和 `transition: all`。
- 组件优先 `reka-ui` 与 `src/components/ui/` vendor 层；不能回答“现成组件为什么不能用”才允许新增。
- 图标优先 `@lucide/vue`；动态图标不用 `i-lucide-*` CSS 类。
- Chat/tool/diagnostic/artifact 使用既有 `MessagePart`/`ToolCall` 类型；不改 wire 字段。
- 状态通道、注意力预算、动效档位与对比度阈值按 `ui-review` 的组件/字阶参考执行；XH 只保留 token 映射。
- 新动效必须有 reduced-motion 覆盖；状态不能只靠动画或颜色表达。

## 7. UI 问题分类与证据

固定检查五类，不再临时拼清单：

- (a) UI 问题：布局、层级、遮挡、溢出、对齐、视觉状态、动效、响应式。
- (b) 信息冗余：重复标题/说明/状态/按钮/同一动作多入口。
- (c) 信息缺失：当前上下文、权限、下一步、空态原因、错误影响、必要字段。
- (d) 按钮不足：应有主操作/次操作/恢复操作缺失，或只能靠 URL/内部 API 完成。
- (e) 提示不足或过度：危险操作无解释，或普通操作被反复弹窗/提示淹没。

- 提示要给可执行恢复路径，不泄露内部术语。
- 每条问题至少写：路由/元素 + 现象 + 判据 + 分档（P0/P1/P2）+ 证据级别。
- 证据分层 L0 静态、L1 DOM/computed、L2 真实交互/网络、L3 视觉/性能；低层不得代替高层。
- 真实栈优先；mock 只做确定性分支；证据必须绑定同一 HEAD，脏树不取读数。

## 8. 首装、凭据、日历、任务验收

- 首装：从首页可完成 onboarding；`PROVIDER_REQUIRED` 等阻塞错误必须在界面可见并给出下一步。
- 凭据：reveal 与 manage 分离；明文查看单独权限/审批/审计；日志和 UI 不回显 secret。
- 日历：计划/实际双视图可切换；实际视图按来源展示；时区、参与者、visibility、refs 可见。
- 任务：`blocked` 是派生状态；完成只在 CAS 从 `in_progress` 到 `done` 时生效。
- 任务完成事件带 taskId、revision、completedBy、refs；不得把 blocked 当第四种持久状态。
- 自动化/触发：简单提醒用 notify_human，不强制创建 Agent/run；事件目录与 Action 以触发架构裁定为准。
- 任何“完成”都必须有真实栈读数或服务端终态证据，不能以 mock 绿或文案声明代替。

## 9. 语言与文案

- UI locale 规范值只有 `zh-Hans` 与 `en`。
- `zh-CN` 只保留在 `normalizeLocale` 输入别名；`en-US` 只作为外部输入别名。
- 除本节的别名说明外，UI 代码与测试使用规范值；`zh-CN`/`en-US` 不得出现在消息键、路由或产品文案。
- 用户文案必须走 `t()`；不得出现裸 key、硬编码整页中文或英文。
- 用户可读正文不得出现类名、shell 命令、契约文件名、`文件:行号`、接口路径、权限原子或内部票号。
- 错误文案给“发生了什么 + 怎么办”，不泄露内部术语；技术细节放默认折叠的诊断区。

## 10. 验证映射

- 通用判据/流程/反例：根池 `ui-review` skill。
- 交互状态与边界：`../../../spec/ui/interaction-model.md`。
- 无障碍 XH delta：`../../../spec/ui/accessibility.md`。
- 设计系统 XH delta：`../../../spec/ui/design-system.md`。
- 架构与工程门：`DEV-010`、`DEV-041`、`DEV-042`。
- 证据与 E2E 策略：`DEV-020`、`DEV-021`。

> 编号说明：§11–§18 与英文册同号。下文引用 §10 / §12 / §13 时指英文册原节；
> 中文册此前把其中的通用判据交由根池 `ui-review`，编号差异不改变本节判据。

## 11. UI 审阅维度（截图审阅，2026-11-11 用户裁定）
> 依据：D-926 · D-927

> 用户原话：UI 开发完成后先看截图自审，「各个按钮的布局 以及是否有意义；字体，图标，
> 整体交互以及静态元素」。本节把它展开成六条可判维度，只收看一眼截图能下结论的项；
> 其余判据留给 E2E 与单测。

**前置三条**：钉在已提交的树上拍，不拍脏树；固定视口，主用 1600×1000，
另取 1920×1080 与 390×844 各一轮；用真实数据，mock 也必须先跑通读写。

**各维依据**：

- A 反馈与可用性：Nielsen H1/H3/H9；WCAG 4.1.3。
- B 一致性：Nielsen H4；Carbon / Material 设计 token。
- C 层级与排版：Refactoring UI 的字号、字重、色彩层级；8pt 网格。
- D 无障碍：WCAG 2.2 AA 的 1.4.3（4.5:1）、1.4.11（3:1）、2.4.7、2.5.8（≥24×24）、4.1.2。
- E 内容与真实性：Nielsen H2/H10。
- F 布局与自适应：Apple HIG 44pt 与 Material 48dp 触控目标；响应式。

| 维 | 可判据 | 常见反例 |
| --- | --- | --- |
| A 反馈 | 点击后 1 帧内有状态变化；禁用项视觉可辨且真不可点；错误文案给「怎么办」 | 点了无反应；该禁用却能点；「出错了」当错误文案 |
| B 一致性 | 同动作同图标同尺寸；间距、圆角、描边来自 token；时间、数字、单位全站同一格式 | 同一功能两处不同图标；一页 8px 一页 10px |
| C 层级 | 三级字阶肉眼可分（如 24/16/14）；正文行高 ≥1.5；数字与代码等宽；长值截断或换行不撑破 | 四级标题一样大；长 id 撑破卡片；中英基线跳动 |
| D 无障碍 | Tab 顺序合理且焦点环可见；图标按钮有 `aria-label`；状态不只靠颜色 | 灰色小字对比不足；图标按钮无标签；焦点看不见 |
| E 内容 | 计数与徽标同可见数据一致；空态有出口；无硬编码中英文；示例值是真实形状 | 「本域 8 项配置」却 0 字段；空态只有一行字 |
| F 布局 | 1280/1600/1920 三档页面级横向溢出为 0；滚动条不遮内容；折叠后仍有可读入口；移动触控 ≥44px | 320px 溢出；折叠后无法恢复；把 `PRE.shiki` 内层长行判成溢出 |

### F 维「无横向溢出」的可判口径（2026-11-17 实测）
> 依据：task-90 · task-100

判据只认页面级，不认「任何元素都不得超出视口」。原文没有写明口径，这里补上。

```js
// 判据 ①：页面级横向滚动条是否出现
document.documentElement.scrollWidth <= window.innerWidth
// 且 scrollWidth <= document.documentElement.clientWidth
// classic 纵向滚动条会吃掉 clientWidth，只判 innerWidth 会在可用宽变窄时假绿
```

**判据 ② 与 ① 并列，缺一即红**：无裁剪祖先的出视口元素数必须为 0。
只判 ① 会漏掉 `position: fixed` 一类：它不撑页面宽度，却照样被视口切掉。

同一份 1280×800 mock 会话页上，两条轴读数不同：

| 轴 | 读数 | 结论 |
| --- | --- | --- |
| `documentElement.scrollWidth` | 1270 ≤ `innerWidth` 1280 | 页面级无横向溢出，判据 ① 满足 |
| 单元素 `getBoundingClientRect().right` | 最大 3059，位于 `PRE.shiki` 内层 | 元素出视口，但被裁剪祖先吸收，不升级为页面溢出 |

三档实测都是这个形状：页面级溢出全 false，出视口元素却有 53–77 个。
同一读数可读成「无缺陷」或「77 处溢出」，差别全在口径。

例外通道登记为「已裁剪」，不判溢出：

| 通道 | 判据 | 说明 |
| --- | --- | --- |
| `PRE.shiki` 内层 `code` / `span.line` | 存在 `overflow-x: auto` 祖先，且该祖先 `scrollWidth > clientWidth` | 代码块横向滚动是标准交互；`white-space: pre` 是代码语义，不得改成 `pre-wrap` 消警 |
| 任意 `overflow-x: auto / hidden / scroll` 容器的子元素 | 同上 | 表格、长路径、时间线同形 |

探针要报三件事：`docW` / `winW` 原始读数；每个出视口元素的最近裁剪祖先
（tag + computed `overflow-x` + 是否真能滚）；无裁剪祖先的元素数。
只有第三个数是真缺陷候选；只报元素数会把设计行为报成缺陷。

历史探针 `check-ui-overflow` 已在 `xhkit` / `mise` 迁移中移除，当前无执行者。
当时的四份夹具两两成对，证明例外真的生效、不是一起放过：

| 夹具 | 预期 | 证明什么 | 1280×800 实测 |
| --- | --- | --- | --- |
| `fixture-a-unclipped`（2000px 块无裁剪容器） | RED | 探针会红 | docW 2000 > winW 1280；unclipped 1；exit 1 |
| `fixture-b-clipped`（同块塞进 `overflow-x:auto`） | GREEN | 例外真生效 | docW 1280；出视口仍 1 个，被 `DIV[auto]` 吸收；unclipped 0 |
| `fixture-c-shiki-like`（`PRE.shiki` + 314 字符长行） | GREEN | 设计行为不被误判 | docW 1280；出视口 2 个均在 `PRE.shiki[auto]`；unclipped 0 |
| `fixture-d-shiki-plus-unclipped`（shiki 在场 + 另有 2000px 无裁剪块） | RED | 例外不是免死金牌 | docW 2000；unclipped 1 |

探针自身也做过变异验证：删掉 `fixture-b` 的 `overflow-x: auto`，同一夹具由 GREEN 变 RED；
还原后 sha256 逐字节相同，说明「绿」不是恒真。<!-- D-1767 -->

### 11.1 真机证据必须同批过审阅（register §4 第 5 条）
> 依据：task-24 · task-38

**构成边界**：真机证据指任何用来证明「已验」的产物，包括 E2E 截图、真机 run 截图、
探针读数报告与交付图。过审阅指同一批内至少覆盖本节六维中的四维，每条给维名、
判据、读数或截图路径、分档。只有截图目录没有结论、只有 `probe-readings.json`
没有判词、UI 单测绿、拿历史批次结论顶替当批、或一句「看起来修好了」，都不构成证据。

**度量方式**：每份真机证据在自己的 evidence 目录落 `README.md`，审阅结论写成行级记录：
每行含维（A–F 中一个或组合）、现象与判据、读数（截图或探针路径）、分档
（P0/P1/P2/OK），行数 ≥4。复算命令：

```bash
grep -cE "^\|.*\| (P0|P1|P2|OK) \|" internal/A03-xihe/evidence/<批次>/README.md
```

**反例锚点**：只交 `shots/` 目录、`README.md` 没有带分档的审阅行，判红；
审阅行引用的截图属于别的批次，判红。正确样本是
`internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md`：缺陷表每行带
分档、维、页面、现象、读数，`probe.mjs` 可复算，截图在 `shots/`。
反面教训是 task-38 之前的多批截图从未过审阅，四条缺陷全靠用户看图指出。

**分档**：P0 阻断（点不动 / 数据矛盾 / 路径不可达）；P1 明显（层级、一致性、
WCAG AA 违例）；P2 打磨（间距、字重、微差）。P0 与 P1 一律转卡，P2 攒批。

**经验回流**：判据不清就回写本节，并补反例，下一批不再重犯；实现偏离就开卡，
写在文档里不算修复。正文只留新判据与反例，截图留在证据目录并用路径引用。

**来源（2026-11-11 核对）**：Nielsen Norman Group 十条可用性启发式；W3C WCAG 2.2
Quick Reference；Apple Human Interface Guidelines；Material 3；IBM Carbon；
Refactoring UI。标准清单见 `DEV-012-ui-ux-references`（中文册）。

## 12. 动效判据（2026-11-18 用户裁定，与 §10 同构）

> 本节按英文册 §12 对齐。用户问「UI 是不是全静态、running 该不该有动效」，
> 实测答案是「并非静态（88 个动效应用点），但此前没有判据管它们」。
> 本节沿用 §10 的结构：先用途，再预算阶梯与状态矩阵，最后机器判据与已知局限。
>
> 逐点审计（A 保留 77 / B 改 4 / C 删 1 / D 不一致 6 = 88）在
> `internal/A03-xihe/evidence/2026-11-18-motion-audit/README.md`；
> 复跑 `motion-inventory.mjs`，exit 0 表示四类之和等于实测总数。

### 12.1 动效只许表达两件事（用途）

| 用途 | 例子 | 判据（动效停下后） |
| --- | --- | --- |
| 状态变化 | 加载、提交、进行中、开合、上传 | 用户会错过「还在进行」 |
| 注意力引导 | 新内容进入、滚动边缘渐隐、焦点移动 | 用户会错过「出现了 / 移动了」 |

装饰性动效一律禁止：发光、装饰性呼吸边框、无休止旋转图标、卡片 hover 上浮。
判断问题：动效停下后用户会错过什么？答不上来就删除。与 §10「只有误操作才配颜色」同形。

### 12.2 动效预算阶梯（M0–M3，与 §10 的 L0–L4 并排读）

| 档 | 用途 | 允许表现 | 每屏额度 |
| --- | --- | --- | --- |
| M0 静止 | 无状态变化 | 无动效；hover / focus 只用 §10 的浅底与焦点环 | 不限 |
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
| 完成 / 失败 | 0ms 切换：文字、图标、颜色同时到位 | 加过渡、渐隐残影、完成高亮脉冲 |
| hover / focus | 只用 §10：浅底、焦点环，无动效 | hover 缩放、位移、发光 |
| 空态 / 错误 | 无动效 | 装饰性无休止脉冲，空态脉冲会被读成「仍在加载」 |
| 完成历史 | 无动效 | 滚动驱动入场在回滚时重播 |

两条硬规则：

1. 状态档必须由文字、图标、颜色共同承载，动效只做放大器。只靠动效表达状态，
   色觉缺陷或动效敏感用户就读不出状态（WCAG 1.4.1 / 2.3.3）。
2. `prefers-reduced-motion` 下状态仍可读。关掉动效后，状态面不得退化成与邻档无法区分（§12.7）。

### 12.4 时长与缓动只有 5 档（禁止任意值）

| 档 | 值 | 缓动 | 用途 | 今日值来源（2026-11-18 实测） |
| --- | --- | --- | --- | --- |
| T0 即时 | 80–120ms | `ease` / `ease-out` | 浮层、菜单、tooltip 进出 | 15 个 vendor `animate-in/out` 中 12 个显式 `duration-100`；`SheetContent` 与 `DialogScrollContent` 用 `duration-200`，属 T1 |
| T1 结构 | 180–250ms | `ease-out` | 抽屉、手风琴、面板开合 | `animate-accordion-*` 0.2s；`BaseModal` 0.2s |
| T2 强调 | 300–400ms | `ease-out` | 一次性通知，新增须登记进本表 | 今日 0 个 |
| R1 循环·spinner | 1s | `linear` | 加载 / 提交 `animate-spin` | Tailwind 默认 1s |
| R2 循环·呼吸 | 1.6–2.4s | `ease-in-out` | 进行中的行级呼吸（§12.3） | 尚无实现；新实现必须落此档，`animate-pulse`（2s / 0.5）不合格，见 §12.5 |

新代码禁止：

- 任意值 `duration-[…]` / `ease-[…]` / `animate-[…]`。实测 `duration-[` 0、
  `animate-[` 0、`ease-[` 2（同一 vendor 行，`MessageScrollerButton.vue:61`）；
  产品面必须保持 0。
- `transition: all` / `transition-all`。只允许具名属性；
  实测 9 处（多为 vendor）加 1 处 CSS（`BaseModal.vue:186-190`），登记为存量。
- 时长与缓动写进组件。改档先改本表，再改代码。

机器判据（2026-11-18 读数为基线；2026-11-19 修正计数单位，规则未放宽）：

```bash
cd A03-xihe/packages/ui/src
grep -ro 'duration-\[[^]]*\]' --include=*.vue --include=*.css . | wc -l   # 基线 0
grep -ro 'animate-\[[^]]*\]'  --include=*.vue --include=*.css . | wc -l   # 基线 0
grep -ro 'ease-\[[^]]*\]'     --include=*.vue --include=*.css . | wc -l   # 基线 2
```

计数单位是出现次数，不是行数：`grep -o` 每个命中占一行，`wc -l` 数的是次数；
旧的 `grep -rn … | wc -l` 会把同一行两个任意值读成 1。
历史执行者 `check-motion-arbitrary-values` 已在迁移中移除，当前无执行者；
它曾在命中时 exit 1 并给 `file:line`，面覆盖 `.ts` 且忽略注释。
豁免必须逐 token 登记，并在 `VENDOR.md` 家族表列出，不支持整目录豁免。

### 12.5 一个通道只承载一种语义

§10 已把「左侧 2px 指示条 + 浅底」分配给 selected；因此左侧 2px 条不得同时表示
「运行中 / 加载中 / 未读」。侧栏选中行与聊天流运行行会同屏出现，用户只能读成「都选中」。

同理，`opacity` 呼吸只能作用于非文字非图标面（边框 / 背景）。把 `animate-pulse`
放在含文字或图标的整行、整按钮上，会把文字压到 50% 透明度，周期性更难读；
2s 周期、0.5 幅度已进入 WCAG 2.3.1 的闪烁关注区。

### 12.6 禁止加动效的位置（硬清单）

| # | 位置 | 为什么禁止 |
| --- | --- | --- |
| 1 | 消息气泡进出场 | 高频流加虚拟滚动，动画与滚动锚定同帧竞争，插入节点重排会吞掉动画，表现为闪一下；滚动本身已表达位置变化 |
| 2 | 状态文字本身（运行中 → 完成） | 必须 0ms 切换；过渡会让用户以为还没结束，状态不更新时更糟；文字是信息不是装饰 |
| 3 | 已有 hover 浅底的位置 | §10 把 hover 放在 L2，只浅底；加动效等于每次指针移动都重绘，并把 L2 抬成 L3 |
| 4 | 列表行入场 / 重排 | 虚拟滚动下「新行渐入」与「行被复用」无法区分，用户会看到读过的行再次渐入 |
| 5 | 流式输出 / 日志 / 终端追加 | 每帧追加都做动画就是闪烁源；到达速率本身就是动效 |
| 6 | 完成态与历史 | 完成后高亮脉冲暗示还有内容；滚动驱动动画在回看历史时重播 |

任务卡上的三个候选（气泡进出场、状态文字、已有 hover 浅底）全部保留；
第 4–6 条是同一判据推广到虚拟滚动与流式面（`MessageItem` / `MessageScrollerViewport`）。

### 12.7 prefers-reduced-motion 是硬要求

任何新增动效必须落进现有媒体查询，不得引入第二套开关。

| 现有实现 | 覆盖 |
| --- | --- |
| `styles/main.css:253` | `*, *::before, *::after` 的 `animation-duration` / `transition-duration` 强制 `0.01ms !important` |
| `styles/shadcn-vue-tailwind.css:569` | `.shimmer` 显式 `animation: none` 加 `-webkit-text-fill-color: currentColor` |

任何动效 PR 必查：

- `prefers-reduced-motion: reduce` 下状态仍可读（加载有标签、进行中有静态标记、完成与进行中可区分）。
- `animation` 不得内联声明，也不得写在 `main.css` 之后的 `!important` 规则里绕过全局覆盖。
- 循环动效在 reduce 下必须静止，不得相位抖动（见下）。

已知缺口（2026-11-18 源码实测）：全局覆盖只设 `animation-duration`，
缺 `animation-iteration-count: 1`；`infinite` 动画仍会循环，只是周期被压到 0.01ms，
浏览器每帧采到近似随机相位，静止可能表现为抖动。修法二选一：
加 `animation-iteration-count: 1 !important`，或给 `animate-spin` 家族加
`motion-reduce:animate-none`（约 63 处，用全局规则）。视觉后果仍需浏览器实测。

### 12.8 动效不能掩盖 bug（硬约束）

已确认事实：F1 / F2 是状态根本不更新，`e2e-1` 实测运行锚点 25s 不变，
这是状态事实缺陷，不是动效缺陷。给永不更新的状态加动效，就是用动效掩盖缺陷：
spinner 与呼吸让界面看起来在推进，实际已停，分诊时还会误判「链路活着」。

固定顺序：先修状态事实（真的从运行到完成 / 失败）；再谈动效表达。
动效 PR 不得兼作「状态不更新」的绕过；评审若发现动效是为了让 UI 看起来活着，
拒绝该 PR，改开状态缺陷卡。

### 12.9 判据的执行者与已知局限

- 执行者：`internal/A03-xihe/evidence/2026-11-18-motion-audit/motion-inventory.mjs`，
  枚举、套具名规则、断言四类之和等于实测总数，exit code 即判据。
  改本节判据必须同批改该脚本，否则本节又成未验证文档。<!-- D-1767 -->
- 计数单位是应用点，不是「视觉上不同动画数」；虚拟滚动复用会让一个代码点产生多个可见动画。
- `transition` / `<Transition>` 只登记在审计报告支撑层，未逐点分类；面更大，且一半是 vendor。
- Vendor（`src/components/ui/**`）只判不改；其头部要求与上游逐字节对齐，
  不一致只能在本仓侧解决，或开批次改 vendor 并登记。

## 13. 顶栏 chrome 与输入域视觉权重（2026-11-19 用户裁定）
> 依据：task-38 · D-1871

> 来源：用户在一张真实截图上点出四处缺陷：顶栏两行、提示语各占一行、
> CC 找不到、输入时出现第二个方框。此前没有任何判据覆盖它们，
> 所以自审一直没抓到。本节把它们变成带测量方式的判据。
> 判据没有测量方式就不算判据，这是本节存在的理由。

### 13.1 顶栏是一行

**构成边界**：顶栏指 `workspace-secondary-nav` 这一条带，承载页面导航与面板开关。
`workspace-container-tabs` 属于容器页签行，归主栏容器自己，「顶栏」不包含它；
`workspace-toolbar` 也不属于顶栏，它是主容器内的工作台工具带，桌面态不得成带。
「一行」说过多次却不落地，根因正是这条边界没画：读者无法决定容器页签要不要搬，
于是谁都不动。

**判据**：桌面态（≥ `md`）有且只有一条顶栏 `workspace-secondary-nav`，
六个面板开关（files / code / changes / monitor / members / delegation）
都落在该带的 x 区间内。

**测量**（1920×1080 真实浏览器，读 `getBoundingClientRect()`；看起来像一行不算）：

| 元素 | 要求 |
| --- | --- |
| `workspace-secondary-nav` | 高 32px（`h-8`），与页面顶部对齐 |
| `workspace-secondary-nav-actions` | 存在、`width > 0`，x 区间在 nav 带内 |
| `workspace-toolbar` | 桌面态高 0 或不存在；移动端仍渲染，是窄屏唯一页面入口，见 `WorkspaceToolbar.vue` C3 注释 |
| 顶部带数 | y < 40 区域只有一条带同时承载导航与面板开关 |

**实现约束**：开关簇经 Vue 核心 `<Teleport to="#workspace-nav-actions">` 迁入；
props / emits / testid 保持不变。不得把工作台 6 个 props、6 个 emits 提到外壳合并行，
那会把视觉卡变成结构重构。

**反例锚点**：把面板开关放回 `workspace-toolbar` 内容带，
「nav-actions 在 nav 带 x 区间内」与「toolbar 桌面态不成带」两条必须同时判红。

真实读数在 `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md`
的 §F-1 表：1366×768 会话页曾测到 `workspace-secondary-nav` y0–32（h=32）、
`workspace-toolbar` y32–72（h=40）、容器页签 32，合计 3 带 / 104px；
其余 5 页只有一条 32px 带。复跑 `probe.mjs`，原始读数在同目录 `probe-readings.json`。

**静态守卫不存在**：曾经引用的 `TopBarSingleRow.spec.ts` 已不在仓库，
2026-11-19 核查 0 命中。挂载点现在在 `WorkspaceWorkbench.vue:1228`
（`id="workspace-nav-actions"`，位于容器页签行 `#actions` 槽 `:1209`），
`WorkspaceSecondaryNav.vue:63-64` 与 `WorkspaceToolbar.vue:52` 只留迁移说明。
判红目前只能靠真实浏览器读数，不得引用不存在的 spec。<!-- task-24 task-118 D-1907 -->

### 13.2 输入域三级视觉权重

**构成边界**：输入域指同一屏上用户可输入的面：主输入容器（composer textarea 外框）、
辅助字段行（发件人 / 抄送 / 代发）、行内可点面（chips、`+ 抄送` 胶囊）。
不覆盖消息正文与已发历史（只读）、dock 与设置页表单（不在 composer 屏，
各自屏内判定）、tooltip 浮层内控件（浮层自带层级）。
三级判断同屏相对权重，不是逐组件样式：只有一个一级框，辅助行不得升成一级。

**判据**：同一屏输入域不得全部做完整框；全部重要等于没有重要。

| 级 | 形态 | 适用 | 锚点 |
| --- | --- | --- | --- |
| 一级·框 | 完整 `border` 加圆角 | 用户真正输入的主容器 | `InputArea.vue` composer 容器 |
| 二级·下边框 | 淡 `border-b`，无侧框与上框，无圆角框 | 发件人 / 抄送 / 代发 | `RecipientField.vue` 行容器 |
| 三级·仅阴影 | 无 `border`，用 `shadow-*` 建立可点面 | chips、`+ 抄送` 胶囊 | `RecipientField` chip、`cc-expand` |

**为什么 vendor 默认不满足**：`components/ui/input/Input.vue` 基类是
`rounded-lg border … h-8`，vendor 输入框本身就是一级。composer 辅助行是
「标签 + chips + 输入」的行内形态，塞 vendor Input 会在每行插入 32px 实框，
权重与主输入相同，正是本节禁止的。二级是本设计系统的新形态，
只在那几个 composer 字段本地实现；禁止给全局 `Input.vue` 加 `secondary` 变体，
那会变成没人拥有的全局开关。

**依据**：信息层级，辅助字段不得与主输入等重；不是「看起来更轻」。

**测量**：真实浏览器读 `getComputedStyle` 三处：主容器 `borderTopWidth == 1px`
且 `borderTopLeftRadius > 0`；发件人 / 抄送 / 代发行 `borderTopWidth == 0`
且 `borderBottomWidth >= 1px`；chip `borderTopWidth == 0` 且 `boxShadow != "none"`。

**反例锚点**：把发件人 / 抄送 / 代发行换成 vendor `Input.vue`，
「辅助行 `borderTopWidth == 0`」读数变成 `1px`，行内可点面不再是唯一三级形态，
必须判红。真实读数见 `2026-11-19-ui-live-review/README.md` §F-2：
修复前 composer 高 222px，字段上方有四条提示行共 88px；辅助行升成完整框
会继续增大footprint，所以两条判据成对读。

### 13.3 焦点指示只许一套

**构成边界**：焦点指示指键盘 Tab 落定后可见的环，来源只有两种：
`@layer base` 的全局 `*:focus-visible { outline }`（`main.css:247`），
或组件自己的 `focus-visible:ring-*`，包括 `shadow-*` 工具铺的环层。
不算焦点指示：hover 态、`shadow-sm` 一类投影层、全透明占位层（alpha 0）、
鼠标 `:focus`（`:focus-visible` 为 false，不是键盘态）。
「一套」指有效环层加有效 outline 层合计 ≤1；内外层按盒归属决定：
外层包住可聚焦子元素并画指示，内层不得自己画。

**判据**：同一可聚焦元素同一时刻只许一个焦点视觉。嵌套表单（外层容器 +
内层 `input` / `textarea` / contenteditable）由外层画环，内层不得自绘
`box-shadow` 环，也不得保留 UA 或全局 outline。

**根因（实测，别再追错）**：composer 那个「随光标出现的方框」不是 UA outline，
内层 `outline-style` 已算成 `none`；内层 textarea 画的是
`box-shadow … oklab(0.205 0 0 / 0.5) 0 0 0 3px`，外层容器有 `1px oklch(0.922 0 0)` 边，
所以是两个框、颜色和宽度都不同。`--ring` / `--sidebar-ring` = `var(--primary)`
是对 shadcn 官方值的**有意偏离**（`m2-impl.md:26/48`）；为「diff 干净」
把这两行改回 `oklch(0.708 0 0)` 是功能回归，不是清理。

**测量**（按焦点取证纪律走键盘路径；脚本 `focus()` 不算）：
Tab 到达目标后先等落定再读 `getComputedStyle`。

> **落定是硬前置**：焦点环带 `transition-shadow` 时，按 Tab 后立即读
> `getComputedStyle` 得到的是动画起始值，环层 alpha 仍为 0。
> 同一元素实测为立读 `oklab(0 0 0 / 0) 0px 0px 0px 0px`，
> 400ms 后 `oklab(0.205 0 0 / 0.5) 0px 0px 0px 2px`。
> 后果是系统性假阴：存在的环被读成不存在。
> 因此任何 doubles 读数（含 doubles = 0）都必须同时给每停点落定时长；
> 落定下限 220ms，长于 vendor 默认 150ms。本仓测量用 220ms。

> **第五必填项：读的是哪一层**（级联会把删掉的声明填回来）。
> 焦点视觉变更必须量**落定后的最终** `outline` / `box-shadow`，不能只量删掉的声明。
> 两个实测反例：
>
> 1. 只删 vendor `TabsTrigger` 的 `focus-visible:outline-1 outline-ring`，
>    全局 `*:focus-visible { outline: 2px solid var(--ring) }` 会补回来，
>    `workspace-container-tab-main-*` 仍是真双指示（outline solid/2px + 3px 环）。
> 2. 同一 Δ 叠两层：composer 列与消息列差 131px，第一层是
>    `mx-auto max-w-4xl` 居中（(1158−896)/2 = 131），去掉后还剩 16px，
>    第二层是 composer 框的 `px-4`（消息滚动容器 `padding-left: 0`）。
>    只修一层就把 16px 残余当噪声。
>
> 因此读数必须写明量的是哪个元素盒（含 padding 与定位上下文），
> 且一个量至少要给两层对照（自身层加父或子），否则分不清「修好了」
> 与「级联补回来了」。
>
> **先定绘制层，再两个属性一起读**：焦点环可能由全局 `@layer base`
> 的 `*:focus-visible { outline }` 画，也可能由组件 `focus-visible:ring-*` 画。
> 读数必须同时给 `outline` / `outlineStyle` 与 `boxShadow` / `--tw-ring-shadow`，
> 并说明该面由哪条规则画。<!-- task-75 -->
> 实测反例：折叠区「技术细节」触发器没有 ring 工具，`boxShadow` 恒为 `none`，
> `--tw-ring-shadow` 恒为 `0 0 #0000`，但环真实存在（`outline: 2px solid`）。
> 只读 `box-shadow` 会把「有环」读成「无环」；已有两帧因此带着
> `boxShadow=none` 读数交付。
> 真正看不见的样本是双 `none`：`styles/dockview-theme.css:32` 在 dockview 区域内
> 同时记录 `outline-style:none` 与 `box-shadow:none`。

1. 内层：`outlineStyle == "none"` 且 `boxShadow == "none"`。
2. 外层：`boxShadow` 里有环，或 `outlineStyle != "none"`，不得两者都有。
3. 全仓扫描：遍历每个 tab stop，先把 `boxShadow` 拆层再判。
   环层指 `inset == false && offsetX == 0 && offsetY == 0 && blur == 0 && spread > 0`
   且颜色 alpha > 0；投影层指 `blur > 0` 或 `offset ≠ 0`；alpha 0 的层是透明占位，
   直接丢弃。双指示指存在有效环层，且 `outlineStyle != "none"` 加
   `parseFloat(outlineWidth) >= 1`。
   字面判 `boxShadow != "none"` **不可用**：2026-11-19 独立复测 2 假阳 / 4 假阴，
   既把全透明五层、实际只有 outline 的 `dock-tab-files` 判红，
   也把 `shadow-sm` 投影的 `message-search-toggle` 判红，还漏掉四个真双指示。
   修正后的清单是 4 个 `global-rail-menu-*` 按钮（`outline 2px solid` 加实心 `ring 2px`）
   与页签 `outline-1` + `ring-3` 一对（vendor `components/ui/tabs/TabsTrigger.vue:20`）。
   两者本批已修：rail 加 `focus-visible:outline-none`，vendor trigger 去掉
   `focus-visible:outline-1 focus-visible:outline-ring`，保留 `border-ring` + `ring-3`；
   修复后复测 0。

**反例锚点**：把内层 textarea 自绘的 `box-shadow … 0 0 0 3px` 环放回
（2026-11-19 修复前态），外层 1px 边加内层 3px 环即双指示，
第 1 条「内层 `boxShadow == "none"`」必须判红。
真实读数见 `2026-11-19-ui-live-review/README.md` §F-4：
一屏曾有 4 套焦点语言、4 个双指示（`chat-input` 内环 3px `oklab(0.205 0 0 / 0.5)`；
`InputArea.vue:2176` 用 `focus-visible:ring-3`，`RecipientField.vue:225` 用
`focus-visible:ring-1`，另有 rail 与页签两处）。
第二个反例是判据写错：字面 `boxShadow != "none"` 会 2 假阳 4 假阴，
判红也证不了修复。

### 13.4 提示语不得整幅占行

**构成边界**：整行提示指常驻 chrome 里逐字段的永久说明段，即
`composer-*-hint` 家族，三个条件同时成立：永久、每字段一条、整行宽。
不覆盖：一次性 `role="status"` 通知（可关闭、非常驻 chrome）、
控件缺失时的解释（`composer-workspace-less-hint`，独立会话必须说明为何少两个控件）、
空态与错误文案（§11 维 A）、tooltip 浮层本身。
一次改动同时动四处：提示进 tooltip 会改变文案来源、键盘路径、动效档与 AT 可读性，
必须一起查。<!-- task-547 -->

**判据**：按字段渲染成永久整行的说明退役，迁进 tooltip
（栈内 `components/ui/tooltip/*`，reka-ui 原语，禁止手搓），四条同时成立：

1. 键盘可达：focus 时显示，不能只 hover。
2. 文案单一来源：仍在 `src/i18n/index.ts`，不在组件硬编码。
3. 动效档：§12.4 的 T0，80–120ms，`ease` 或 `ease-out`，不自造时长。
4. AT 可读：文本常驻 DOM（`sr-only`），不只在浮层打开时存在。

**例外（照实登记，不是放宽）**：`composer-workspace-less-hint`
（独立会话必须说明缺哪两个控件）与一次性 `role="status"` 通知
（`chat-to-empty-hint`、`compose-deeplink-unsat-hint`，可关闭、非常驻）仍保持成行。
<!-- task-547 -->

**测量**：真实浏览器 Tab 到 `composer-*-hint-trigger` 后，
`[data-testid="composer-*-hint"]` 的 `getBoundingClientRect().height > 0`；
composer 区域内永久提示段（`.space-y-1.5` 下 `[data-testid*="hint"]` 的 `<p>` 子节点）计数为 0。

**反例锚点**：把任一 `composer-*-hint` 从 tooltip 改回常驻 `<p>`
（外层仍是 `.space-y-1.5`），计数由 0 变 1，必须判红。
真实读数见 `2026-11-19-ui-live-review/README.md` §F-2：修复前 composer 高 222px，
四条提示行共 88px 在字段上方；§F-5（`/resources/knowledge` 整页工程工作日志）
是**范围**反例：本条只绑 `.space-y-1.5 > p[data-testid*="hint"]`，覆盖不到 40 行外的整行段落，
所以「不红」不等于「没问题」。

## 14. 面向用户的文案不得出现「审查者形态」的字符串

> 来源：2026-11-19 本卡裁定 2。这是判据，不是风格偏好。<!-- D-1879 task-47 -->

**判据**：用户可读文字不得出现这些**形态**：类名、shell 命令、契约或 spec 文件名、
`文件:行号`、接口路径、权限原子或枚举常量、内部票号，或把「读面」「契约」
这类内部行话当正文。

**为什么判形态而不是枚举词表**：早期判据枚举已知坏字段名，真实泄漏却是**形态**。
本卡实测一页同时泄漏类名、`grep` 命令、`openapi.yaml`、`lib/legacyRoutes.ts:34`
与 `/api/v1/rag/*`，没有一个在预枚举表里，所以枚举永远追不上新形态。
<!-- task-47 task-39 -->

**范畴错误（真正根因）**：可验证性属于测试面与证据包，不属于产品文案。
文案给用户读，「怎么核这条声明」给评审读。把评审的核实义务写进用户正文，
每句用户文字都要自带引文，输出必然退化成工程工作日志；
而且测试会主动固化这种变形（本卡 spec 曾断言 `toContain("怎么核")` /
`toContain("CP")`，只改文案不改断言就会有人改回去）。<!-- task-47 -->

### 14.1 度量方式（五必填；第五项由本卡在裁定三之上补）
> 依据：D-1880 · D-1876 · D-1879

| 必填项 | 本判据的取值 |
| --- | --- |
| 量什么 | 渲染文字里的正则命中数，必须同时写出命中的形态与违规字符串 |
| 量哪里 | 两条轴：一是 `document.querySelector("main").innerText`，即强制轴；二是 `document.body` 下所有不含 `main` 的直接子树，即 portal 族，逐块读取并带块标识，默认 report-only，`--portals-enforce` 并入总账。根优先级为 `main` → 面声明的 `container` → `body` 兜底，实际用了哪个根必须写进读数 |
| 读哪层 | 一是渲染文字层，唯一判据层；二是组件源码层，`t()` 键引用完整性，归 `lint:i18n`；三是 i18n 源层，只用于定位，永不作为判据。每条读数必须写明读的是哪层 |
| 何时量 | 路由 `networkidle` 之后，并展开所有 `role=tab`；一次性 `role="status"` 通知与 toast 不计，按设计是瞬态 |
| 判红长什么样 | 写出面 / 形态 / 违规字符串。必须能红：本卡做过变异测试，把 `RagProxyController` 注入正文，2 条断言变红，其余 6 条仍绿。本卡还加反例锚点 `--anchor`：只在 portal 子树里注入一个泄漏形态串，两侧都钉住，改前 `main` 根必须报 0 命中以证明盲区真实，改后 portal 轴必须报出来以证明收敛；改后 0 命中不算收敛证明 <!-- task-47 task-75 --> |

盲区由视口与交互共同决定（本卡实测）：同一代码在 1920 与 390 挂在不同位置，
390 的移动变更 Sheet 挂在 `document.body`，桌面 dock 在 `main` 内；
portal 只有打开后才存在。因此补三个可选矩阵字段：

| 字段 | 用途 | 实测读数 |
| --- | --- | --- |
| `viewport` | 逐面视口，默认仍是 `1920x1080` | `#mobile-changes-sheet` 只在 390 出现 |
| `open` | 这个面前必须先点哪些选择器 | 不带 open 步骤时，1920 与 390 的 portal 块计数都为 0，门根本没开门，不是面不存在 |
| `container` | 没有 `main` 时的面内容根，第二根档 | `/members` 解析为 `[data-testid=org-members-page]`，不再吞导航 chrome |

因此新 portal / 浮层面必须同时交 `viewport` 与 `open`（或 `container`）：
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

最后两条必须覆盖中英两种语言（本卡补）：原先只匹配中文，
英文那轮全 0，看像干净，实际是判据不全造成的假绿：
屏幕上写着 `The read face returned none of these fields`，门看不见。
通用形态：判据按语言写、读数按语言取时，0 读数先怀疑判据，不要先怀疑产品。
同一课的另一半：`findLeaks()` 曾只加 `g` 去掉 `i`，英文大小写变体照样漏网。
规范副本 `src/lib/copyLeakPatterns.ts` 与 Node 门逐项对齐，
由 `src/lib/__tests__/copyLeakPatterns.spec.ts` 守住；改一侧必红。

**实现锚点**：`LEAK_PATTERNS`（9 种形态）加
`packages/ui/src/views/resources/__tests__/KnowledgeResourceView.spec.ts`
两条否定断言；机器门 `packages/ui/scripts/check-copy-leak.mjs`，report-only。
<!-- task-51 -->

### 14.3 扫描矩阵必须落盘

扫描面是 `route × tab/layer`，网格清单必须提交（`matrix.json`）。
只扫路由默认态会漏内容：本卡实测 `/resources/skills` 默认只显示
「已迁到工作区设置」的 66 字符通知，真正的面板在 `role=tab` 后面，
由此得出「9 页中 1 页泄漏」的错误结论；展开页签后实际 4 个面泄漏。<!-- task-47 -->

### 14.4 反例锚点（两个方向都要钉）
> 依据：D-1876

- 只扫 i18n 源层会假阳：66 处源码命中，多是**注释**与已迁移 / 未挂载的面。
  实测 `MANAGE_PERSONAL_SKILLS` 与内部票号 `P-189-3` 从源码能查到，
  但从未出现在任何渲染页，说明源码清单不是渲染级证据。
- 只扫默认态会假阴：见 §14.3。仪器没看见不等于不存在。

### 14.5 例外（照实登记，不是放宽）

**用户主动展开**的技术细节不算违规：诊断面按 `packages/ui/AGENTS.md`
的既有裁定（错误面：code → copy），把 `technicalDetail` 放进默认折叠控件，
标签写明是技术细节。判据针对用户读的正文；折叠内容不是正文，
但必须能一眼看出是技术细节，且不得混进正文。

例外只覆盖折叠内容，常驻屏幕的错误码仍算违规（2026-11-19 Lead 裁定 2）。
一手证据：本卡触发器第一次真实运行时 `session` 格首轮判红
（形态为权限原子 / 枚举常量，样本 `CHECKPOINT_UNAVAILABLE`，复跑干净），
那是变更面板**常驻在屏**的错误码，不是构建或 HMR 噪声。<!-- task-58 -->

现行写法：两个诊断形态收成一个：`code` 与 `technicalDetail` 进同一个默认折叠控件
（`packages/ui/AGENTS.md` §错误面）。被拒方案是给门开 DOM 面白名单，
那会把 §14.1 的**单一判断层**从渲染文字移到 DOM 轴，
等于为少改几条 spec 拆掉判据。
文案侧后果：错误码折叠后，「可见可复制」只在展开后成立，
凡要求用户「提供错误码」的文案也必须写出动作（展开技术细节）。
`errors.unknownCode` 在双语两册同批修改。

### 14.6 门跑不到的格子必须显式标出，不得静默跳过
> 依据：task-57

「资源详情 › 实例层 › API 未返回字段」下的文案只在 wire 缺键时渲染。
真实栈上实例列表全空（`credentials` 0 行、`agent-principals` 0 行、`mcp` 404），
门到不了该格，由 mock 道 spec `e2e/mock/resource-detail.spec.ts` 覆盖。

这类格子矩阵里带 `via: "mock"`，门打印
`MOCK … (not scanned by the gate, covered by <spec>)` 并跳过：

- 不得静默跳过，否则「覆盖 12 个面」是假声明。
- 不得打印「0 命中 / 0 字符」，那读起来像「扫过且干净」；门没扫，读数就不能是 0。

这是 §14.4 的对偶：仪器没看见不等于不存在；
仪器报 0 也不等于仪器看过。

### 14.7 文案出处不得取自模型自述（Lead 批准入总账 F-24）
> 依据：task-59

**判据**：产品文案里的任何**事实主张**（UI 做了什么、覆盖什么、为什么没结果）
都必须取自**仪器读数**，即同一 run 的 CP 日志、API 响应、渲染文字或持久记录；
不得取自模型描述自己的行为。

这不是比喻，是同一裁定的**新形态**：以前替模型推断，这里有人把**模型的话**
当仪器读数。一手证据（同 run 对照）：CP 记录该 run **`tools=0`**，
持久记录只有 USER + ASSISTANT，而模型 `reasoning` 列出了
「工作区文件工具、git、团队任务」——**根本不存在**的工具集。
照自述写文案就会产出「检索在你的工作区文件里没有找到内容」：
**从未发生的事被写成发生过，还附带给用户错误下一步**。<!-- D-1879 task-59 -->

**可操作判据（三步，第二人可复算）**：

1. 文案里每个**动作 / 能力**名词（「检索」「读你的工作区」「调用工具」）
   都必须指向同一 run 的一条仪器记录（CP 日志行、响应字段、`main.innerText` 片段）。
   没有记录就不写；也不写「大概覆盖 X 和 Y」这种半猜，只报观察到的。
2. 出处放**证据面**，即五必填表的「量哪里 / 读数」两列，
   永不放进用户文案，那是 §14 的范畴错误；不得为自证把出处推回正文。
3. 「UI 没有这个面」与「这个面本 run 没触发」是两个主张：
   前者要 §14.8 的寻址证据，后者要本 run 记录；两者都不得由自述推出。

**反例锚点（必须能红，且第二人可复算）**：把
「检索当前只覆盖本会话与你的工作区文件」写进任 i18n 键。

- 诚实的一半：该句**不含九种形态**，是干净散文，`check:copy-leak` 仍绿。
  谁声称正则会自动抓到自述文案，就是在卖假绿。
- 会红的一半：第 1 步把判据钉在**能力轴**而非文字轴。
  该 run `tools=0` 与句子直接矛盾，评审卡按本条判红，
  用同一只读探针（列出该 run 持久记录与工具数）复算。
  与 §14.6 一样，本条**明说九种形态覆盖不到它**，免得下一位以为正则在兜底。

### 14.8 仪器取不到不等于没有：两条寻址坑
> 依据：task-59 · task-64

两坑在同一夜连咬，症状相同：仪器报空或 404，下一句就结论「这个面不存在」。

| 坑 | 实测症状 | 可操作判据 |
| --- | --- | --- |
| 缺 `x-workspace-id` 头 | CP 回 **404**，从不回 403，也不说无权限或缺头 | 任何「取不到」结论前，先证明请求与页面真实请求逐头逐参一致：抓 UI 自己发的请求，同头同参重放；再用已知存在的资源做对照组，对照组命中才说明寻址可用 |
| `branchId` 是必填查询参数 | 省略即 **404**，不是全量列表 | 写探针前查 `spec/protocol/http/openapi.yaml` 该操作的 `required`（此处 `openapi.yaml:4109`）。404 的第一候选解释是「寻址不完整」，不是「资源不存在」 |

**通用形态**：404 或空结果不是产品面缺失的证据。要写「没有」，
必须展示完整寻址：同头同参，加一个已知存在的对照命中。

本卡 P-9 就是这么纠正的：最初的 404 被读成「没有知识库面」；
补上头与 `branchId` 后面全在，真正发现是**该 run 检索从未发生**（`tools=0`）。
两个结论产出的文案不同，错的会把用户送去找不存在的入口。<!-- task-59 -->

## 15. main landmark 四条判据（2026-11-19 实测）
> 依据：task-81 · D-1869①

> 来源：本卡给 4 个缺 main 地标的面（`/members`、`/login`、`/register`、
> `/onboarding`）补了原生元素；完整表与无障碍树读数在
> `internal/A03-xihe/evidence/2026-11-19-task81-main-landmark/README.md`
> （A03 `c7092cc007`）。业界依据为 W3C APG · Main Landmark 四条规则：
> 一页一个 main；main 是顶层地标；多于一个时每个必须有唯一标签；
> 用 HTML `main` 元素。以下四条都是先命中、后钉住的判据；
> 判据没有测量方式等于没有判据。<!-- D-1871 task-81 -->

### 15.1 清单从路由反推，不从目录反推

- **边界**：一个面有没有 main 由**路由渲染哪个组件**决定。`App.vue` 把单个
  `<router-view>` 挂进 `ModuleStage`，`ModuleStage` 是裸 div，无 main；
  main 要么来自组件自身，要么来自祖先布局。
- **测量**：通过 AST 取 `routes` 数组（仓内钉 `typescript` 6.0.3，
  **不是手写括号匹配**），把每个真实渲染组件的面分三桶：自备 / 祖先提供 / 缺失；
  三桶之和必须等于真实面数（本轮 28 = 9 + 19 + 4）。44 个路由节点中，
  16 个是重定向或通配节点，不渲染组件，不参与判断。读数**必须在 commit 上复算**
  （`node scan-landmark.mjs --ref c7092cc007…` ⇒ 44 节点 / 0 缺失）；
  工作树计数只证明当时那一刻。
- **反例锚点**：走 `src/views/**` 会同时犯两个错：漏掉 `features/**` 下的模块页
  （`/members` 实际是 `src/features/org-members/pages/OrgMembersView.vue`），
  又把布局子页误判成缺失。此前「views 下 25 个文件缺 main」的假声明就来自这里；
  **真实数量是 4 个面**。

### 15.2 注释不是代码

- **边界**：模板或行注释里的文字，包括「本页没有 main」这种自述，什么也证明不了；
  它是散文，不是地标。
- **测量**：匹配 `<main` 或 `role="main"` **之前先剥注释**；每个声称命中的必须给
  `file:line + 源码原文`，**没有行号的命中不算**。
- **反例锚点**：扫描器第一版把 `OrgMembersView.vue` 里「本页没有 `<main>`」
  的注释读成**有 main 的证据**，把自述缺口变成存在声明，是假绿。
  剥注释后，9 个命中全带行号与源码原文。
  **同一个坑仍在树里**：`src/views/auth/LoginView.vue:73`、`RegisterView.vue:79`
  与 `OnboardingView.vue:63` 各有一条**注释**，说明有意不用 `SidebarInset`
  （它带侧栏布局语义，产品代码零引用）；不剥注释跑
  `grep -rl SidebarInset` 会得 4 个命中（3 条注释加
  `components/ui/sidebar/index.ts` 的 barrel），读起来像「被引用」。
  任何计数判据都必须先剥注释再数。

### 15.3 `<main` 可以单独成行

- **边界**：标记可以 `<main` 在一行、属性在下面几行，`src/layouts/AppLayout.vue:468`
  就是这种写法。
- **测量**：`<main` 后面允许的字符集必须包含**行尾**（空白、`>`、`/` **或换行**
  四种都算）；写一条用裸 `<main` 行的正例，不能只测单行标签。
- **反例锚点**：逐行匹配要求 `<main` 后跟空白 / `>` / `/`，会把
  `AppLayout.vue:468`——**全站真正有 main 的布局**——读成缺失，是假红。
  两个方向代价不同：假绿让人不去修，假红让人去修本已存在的东西。

### 15.4 禁止一把套：公共外壳统一套 main 会造出两层

- **边界**：**绝不能**在 `ModuleStage`（所有路由的容器）放一个共享 `<main>`；
  页面 main 必须唯一且顶层；一页真的多于一个时，每个必须有唯一可访问名。
- **测量**：数**平台无障碍树**节点，不在源码里数：CDP
  `Accessibility.getFullAXTree`，只数 `ignored != true` 的节点
  （隐藏 main 对辅助技术不存在，不得计入）。本轮 5 个面各报恰好 1 个；
  `/workbench` 作**对照面**，唯一目的是证明本次改动没有引入第二个 main。
- **反例锚点**：候选 A（`ModuleStage` 里放一把 main）会让**已有的 24 个面**
  各多一个嵌套 main，违反 APG 第三条与「可见 main 至多一个」，
  这是机器可判的判据，不是口味。同批被拒的还有 B `SidebarInset`
  （它确实带 main，但那是侧栏语义容器，这 4 个面无 rail，产品代码实测零引用；
  零引用是剥注释后的数，剩余命中是 §15.2 的三条注释加 vendor barrel 本身）、
  C `role="main"`（APG 要求原生元素，还自带一条可判约束：`<main>` 不得位于分区内容内）、
  D 第三方地标库（为 4 个标签付耦合与退出成本，不成立）。

## 16. 地标嵌套、标签唯一与消融的四条判据（2026-11-19 实测）
> 依据：task-84 · task-89 · D-1869①

> 来源：本卡给 rail 补 `navigation` 地标与 skip-link，另一卡给三个未命名地标补名
> 并补两对 spec，记录在 `5c780b6f0` §27。表与读数在
> `internal/A03-xihe/evidence/2026-11-19-task89-landmark-labels/README.md`
> （A03 `79769f95a`）。四条都是先命中、后钉住；判据没有测量方式等于没有判据。
> <!-- D-1871 task-84 task-89 -->

### 16.1 顶层四则约束 banner / main / complementary / contentinfo 本身，不禁止 nav 嵌套

- **边界**：APG 说「banner、main、complementary、contentinfo 地标应是顶层地标」，
  对象是**这四类角色**及其是否位于顶层，**不是**禁止 banner 里放 nav；
  同一页 APG 也说「地标可嵌套以表达父子关系」。
  所以 banner 里的面包屑、complementary 里的导航**都不是缺陷**；
  缺陷只有未命名地标与同角色两名。
  **面包屑必须是带标签的 `nav`**（APG：「A nav element labeled Breadcrumb …
  makes it a navigation landmark」）；把它降成 `region` 是违规，
  而把它移出 banner 又要动 sticky 布局。
  判据是保留嵌套、给每个地标唯一标签，**不搬不降**。
- **测量**：数**平台无障碍树**（CDP `Accessibility.getFullAXTree`，
  只数 `ignored != true`）；逐面取每个地标的 `role`、可访问名、
  以及**祖先链里是否还有地标**；「这四类是顶层」的判据是**祖先链中没有地标**
  （实测 banner 无地标祖先）。
  哪个组件渲染谁的 DOM 必须**实测，不得猜**：节点 `backendNodeId` →
  `DOM.resolveNode` → 向上读 `parentElement` 与
  `__vueParentComponent.type.__name`；本卡就是这样测出
  **`/workbench` 面根本没有 banner 地标**（未命名 banner 在
  `settings-group` 与 `resources` 上）。
  **卡面写「X 面有 Y 元素」是需要核实的声明**：实测处理优先于转抄处理。
- **反例锚点**：把**带标签的** `nav` 放进 `main`，仪器必须报「navigation 嵌套在 main」；
  镜像假缺陷是把 banner 里的 `nav` **当违规去修**，
  那条路会为字面绿把面包屑降成 `region`，直接破坏 APG 面包屑规则。<!-- task-84 -->

### 16.2 多个 navigation 合法，标签必须互异，禁止拿「只许一个」当判据

- **边界**：一页可以有几个 `navigation`，APG 要求「多于一个 navigation 地标时，
  每个应有唯一标签」。**「只许一个 navigation」不是判据**：
  照它做会把主导航降成 `region` 换字面绿，是假绿。
  **单个 `main` / `form` 不需要命名**：只有同角色出现多次才要求命名，
  给唯一地标命名是噪声。
- **测量**：一个面同时满足三件事才算绿：rail 的 `navigation` **恰好 1 个且有标签**，
  `main` **恰好 1 个**，该页所有 `navigation` 标签**互不相同**；
  可访问名必须是 i18n **解析值**（不是裸 key，不是硬编码中文），标签一律走 `t()`，
  zh / en 同批落。
- **反例锚点**：**删掉任一新加的 `aria-label`**，仪器必须报未命名地标
  （本卡实测 `settings-group` 报未命名 `navigation`，exit 1）。
  另一半是把「多于一个 navigation」当红旗，那会把 `settings-group` 上
  3 个合法导航压成 1 个。<!-- task-89 -->

### 16.3 消融必须发生在装配之后：缺席不等于摘除

- **边界**：「改前普查里没有标签」只证明**当时没装**，不证明装上再删后仪器仍能抓到。
  **缺席是基线，摘除才是判据**，「必须复现」那一半**不得**用改前基线顶替。
- **测量**：在源码删那一行 → 跑仪器 → 必须 exit 1 并点名该地标 →
  **把原始字节完整写回**，再 `git diff --quiet` `<范围>` 证明树**逐字节相同**
  （不是「看起来一样」）。创建或删除节点禁止用 DOM 注入：
  框架拥有的面上，`addInitScript` 的增删会被补丁覆盖或重渲染重建，
  本卡两个锚点第一版就是这么假失败的。<!-- task-84 -->
- **反例锚点**：本卡第一版拿改前普查当「必须复现」，
  被拒，所以总账才有「消融必须发生在装配之后；缺席不等于摘除」。
  **返工后的测量**：删 `SettingsSidebar` 的 `aria-label` 行 ⇒ exit 1 且恰好 1 条红；
  写回后 `git diff --quiet` 通过。<!-- task-89 -->

### 16.4 门读数的复用与时间性：lease 加记录的 HEAD

- **边界**：门的「改前」读数**可以跨卡复用**，但**两个条件必须同时成立**：
  ① 同一个 `lease`（`dev-stack.mjs status` 报同一 `startedAt`）；
  ② `git diff --name-only <记录的 HEAD>..HEAD -- <范围>` **= 0**。
  只满足一个，比的就不是同一份字节。
  **`session` 面不能跨时间比，同一窗口内也不行**：它随服务端会话数据漂移，
  与代码无关（四个点实测 464 / 430 / 430 / 464，跨窗口与窗口内都在动）。
- **测量**：报告生成器的 diff 基准**必须钉在读数所记的 `HEAD`**；
  用当前 `HEAD` 当基准，卡自己的提交一落就永远复现不了
  （本卡在自己的输出上踩过一次，修法就是钉 `census.A03HEAD`）。
  门的其他读数保持原样：`findings` 恒 0，portal 命中 0，`--portals-enforce` 关闭。
  <!-- task-89 -->
- **反例锚点**：把「同一窗口」当「可比」，
  本卡报了 17 个面中 16 个字段级同值、只有 `session` 从 464 到 430，
  这点噪声被误读成回归；把跨卡复用当无条件，
  前一张卡的读数坐在旧 `lease` 上，比较横跨两份字节。<!-- task-89 -->

## 17. 表单设计规范（2026-11-21 用户裁定）
> 依据：task-172

> 缘起：四个关于「智能体配置」弹窗的问题：这是不是新 UI；shadcn-vue
> 有没有表单推荐；业界实践怎么说；这个 UI 能不能接受。
> 本节只把**表单**面变成可查项；颜色、焦点、动效仍按 §10 / §12 / §13。
>
> 反例均取自 `A03-xihe/packages/ui/src/components/settings/AgentPrincipalDetailDrawer.vue`
> （下称 `APD`，行号 2026-11-21 实测）及其同族字段组件。
> 机器可判形态与门草案规则在
> `internal/A03-xihe/evidence/2026-11-21-form-design-standard/README.md`。

| 条 | 一行判据 | 今日状态 |
| --- | --- | --- |
| 17.1 | 单列优先：左标签列只给 ≤3 个只读键 | 六个块用两列，其中四个可编辑 |
| 17.2 | 标签在输入上方；必填 / 可选显式 | 部分字段只有一行提示；placeholder 与标签重复 |
| 17.3 | 一个语义组一个提交点；纯布尔即时生效 | 一个弹窗四个保存按钮，记忆开关还要保存 |
| 17.4 | 未保存改动要有 dirty 指示加离开策略 | dirty 算了但不显示、不拦截 |
| 17.5 | 错误就地、按块降级；错误块必须可重试 | 错误就地但不可重试；404 不回落空态 |
| 17.6 | 枚举字段必须是选择器，不用自由文本 | hook advisor kind 是自由文本加 placeholder |
| 17.7 | 「留空 = 继承」必须是显式选项 | 留空的分层选择**就是**继承态，没有显式项 |
| 17.8 | 超过 6 个语义组或跨组校验 ⇒ 整页 / 分节导航 | 一个 768px 弹窗装八个语义组 |

### 17.1 单列优先

**判据**

- 可编辑面单列：一个控件独占一行（同一组最多两个短控件成对），标签在上，
  块标题用 `<h3>`。
- 左标签列只允许出现在只读键块内，该块最多 3 个键。
- 机器形态：可编辑 `<section>` 不得命中两列网格模板（今日 `.apd-two-col`）。

**反例**

- `.apd-two-col` 在 `APD:1078-1083`，值为
  `grid-template-columns: 7.5rem minmax(0, 1fr)`；`:1075` 注释说本卡为
  768px 配置弹窗引入。它套在六个块上：`apd-identity:646`、`apd-persona:685`、
  `apd-model:702`、`apd-delegation:827`、`apd-memory:862`、`apd-hooks:895`，
  其中四个可编辑。<!-- task-137 -->
- 只读块自带第二标签列：`dt class="w-20"`（80px）在 `APD:652` 与 `APD:676`。
  该块四个键：名称、`APD:660` 状态徽标、`:664` 归属徽标、`:676` 创建时间，
  超出 ≤3。

**验收**

- 四个可编辑块（model / delegation / memory / hooks）不再命中两列模板；
  只读块可保留标签列，但降到 ≤3 个键（例如状态与归属合成一个「状态」键）。
- 静态门可判：找 `<section>` 源码里同时有 `grid-template-columns` 与
  可编辑控件（`Input` / `Select` / `Switch` / `Textarea`）。

### 17.2 标签在上，必填 / 可选显式

**判据**

- 每个可编辑控件都有可见标签，用 `<Label :for>` 绑定；标签文字不得与 placeholder 逐字节相同。
- 必填显式标出；可选字段写明「可选」（i18n 键 `optional` 在 `i18n/index.ts:2828`）。
- placeholder 只是示例，永不作为唯一解释；解释放 hint 或 `aria-describedby`。

**反例**

- `DelegationPolicyFields.vue:84` 只渲染一行提示，没有字段级标签，
  读者只能猜每个输入是什么。
- `AgentModelBindingFields.vue` 确有 `<Label :for>`（`:200`、`:229`、`:260`），
  但同一文字也被推进 `SelectValue` 的 placeholder（`:214`、`:244`、`:277`），
  空态看起来像已选（与本卡 D7 同族）。<!-- task-139 -->
- hook kind 是 `Select`，选项 `ADVISOR_KINDS = ["guard"]`（`AgentPrincipalDetailDrawer.vue:174`），
  另有 `__custom__` 选项（`:176`）打开自定义标签 `Input`
  （`apd-hooks-custom-tag`，`:1087-1097`）；控件可访问名来自
  `t(K + 'hooksKindLabel')`（`:1070`，文本在 `i18n/index.ts:8252`），
  自定义选项来自 `hooksKindCustom`（`:1083`，`i18n/index.ts:8253`）。
  所以早先「只有 placeholder、没有标签」已不成立，但自定义腿仍是自由文本。

**验收**

- 组件单测：每个可编辑控件解析到 `label[for]`，placeholder 与标签文字不同；
  可选字段显示「可选」。

### 17.3 一组改动一个提交点

**判据**

- 一个语义组恰好一个提交动作：要么整组保存，要么整组即时生效；
  同一组不得同时有开关与保存按钮。
- 纯布尔（Switch / Checkbox）即时生效、即时报错，不配保存按钮。
- 可静态判：一个 `<section>` 同时含 `Switch|Checkbox` 与保存按钮
  （`data-testid` 以 `-save` 结尾）即红。

**反例**

- 一个 `APD` 弹窗有四个并行保存按钮：`apd-model-save:812`、
  `apd-delegation-save:847`、`apd-memory-save:880`、`apd-hooks-save:947`，
  用户得自己判断哪个提交刚改的字段。
- 记忆是纯布尔却要第二次点击：`apd-memory-switch:867`（Switch）与
  `apd-memory-save:880` 相邻（整块 `APD:876-886`）。

**验收**

- 每个可编辑块至多一个提交动作；含 `Switch` 的块不再渲染保存 testid。
- 若保留拆分保存，同行注释必须写清为何不能即时生效，评审能读到理由。

### 17.4 未保存改动：dirty 指示加离开策略

**判据**

- 有未保存修改时，页面或块显示可见 dirty 指示（文字或标记）；
  保存按钮从禁用变可用不算。
- 离开（关抽屉、切主体、改路由、刷新）二选一：拦截并确认，或明写「不保存即丢弃」。

**反例**

- `APD` 算了 `modelDirty`（`:302`）与 `modelSaveBlocked`（`:304`），
  却只用来禁用保存按钮；全文件 grep 无 `beforeunload`、无
  `onBeforeRouteLeave`、无离开确认。
- 关抽屉会丢草稿（`resetDrafts` 在 `:221` 随 open 变化重算），
  没保存的模型修改点浮层就静默消失。

**验收**

- 真实栈 Playwright 可判：改字段，断言 dirty 指示可见，关弹窗，
  断言出现拦截提示或明写「未保存」。
- 无静态门可判，必须真实栈。
- 执行者 `xhkit e2e real-stack --specs ui-baseline`（`e2e-host` 起一次性原生栈，
  跑本卡加在 `e2e/real/ui-baseline.spec.ts` 的六个 `@host` 用例：
  beforeunload、路由离开守卫、抽屉关闭确认，正反各一，
  用例数用 `--expect-tests=6` 钉住；任务块 `mise.toml:467-470`，
  别名 `e2e:ui-baseline` / `test:e2e:ui-baseline`）。
  **真实读数（2026-11-21，两轮均 exit 1）**：窗口内首轮 3 失败 / 3 通过，
  其中 2152 / 2163 是无效红（落点 `/settings` 渲染零个 `config-text-*`，
  助手抛 `NO_CONFIG_TEXT_MSG`，用例体没跑）；本卡把落点改到
  `/settings/instance/context-policy` 并对齐抽屉保存键
  （`apd-hooks-save` → `apd-save-all`）后复跑读到
  **2 失败 / 4 通过（22.8s）**：2136 ✗ 在断言级（`fired` = 0，本卡 J7），
  2152 ✗ 在断言级（url 落到 `/login`，本卡 J1，**产品缺口：17.4 守卫未触发**）；
  两红都是产品缺口（J7 / J1），不是执行器或接线问题；
  2145 ✓ / 2163 ✓ / 2171 ✓（由助手级红转绿）/ 2190 ✓。
  本卡只加这六个；矩阵里另外三条仍按 T-2318 手工或预览跑，不进 host 道。
  前半「dirty 指示可见」在今天的仓库里没有对象：
  **等本卡命名 testid，再由本卡加断言；在此之前该判据 UNCOVERED，不是 PASS**。
  <!-- task-190 task-151 task-37 task-34 -->

### 17.5 错误就地、按块降级

**判据**

- 错误出现在失败块内，不阻塞其他块；错误块必须给重试动作。
- 404 与空数据用空态文案（「这里没有」「找不到」）加重试；
  不得把原始错误码或后端消息当红卡贴进表单中间。
- 可静态判：每个 `ErrorBlock` 调用点必须带重试回调或 `retry` 字样。

**反例**

- `apd-roles-error:973-977`：只读能力块失败时整个列表被换成无重试按钮的
  `ErrorBlock`。加载（`:966-972`）与空（`:978-983`）分支都在，
  错误分支既不重试也不降级。
- 区块错误由 `sectionError(cause, t(K + "saveFailed"))`
  （`:499`、`:535`、`:560`、`:594`）生成，后端错误码都塌成「保存失败」。
  `:420-449` 的映射表是好的，缺的是重试步骤。

**验收**

- 每个 `ErrorBlock` 调用点有 `@retry` 或相邻重试按钮；
  真实栈端到端可判：断网、保存、见重试、恢复、重试成功。

### 17.6 枚举必须选择器

**判据**

- 取值来自有限集合的字段必须用选择器（`Select` / `RadioGroup` / `Combobox`），
  永不裸文本输入；受控词表来自常量或 i18n 键，不靠打字。
- 机器形态：字段 testid 背后的元素不是 `type=text` 的 `INPUT`，
  且选项来源单一。

**反例**

- hook advisor kind 的自定义腿仍是自由文本：`apd-hooks-kind` 是 `Select`
  （`ADVISOR_KINDS = ["guard"]`，`APD:174`），加 `__custom__` 选项
  （`APD:176`）打开 `apd-hooks-custom-tag`（`APD:1087-1097`，
  placeholder `hooksCustomPlaceholder`），值经 `trim()` 直接进列表
  （`APD:568-570`），一个拼写错误就成另一个「kind」。
  `on` 白名单今日只有 `approval.ask`（`ADVISOR_EVENTS`，`APD:175`，本身也是 `Select`），
  说明取值集合本来就是有限的。
- 设置区与侧栏里的裸机器枚举（domain slug、英文动作名）是本规则镜像，
  见本卡 D3 与 `check-ui-rulings` 的 R 规则族。<!-- task-139 -->

**验收**

- 字段不再是文本输入，选项来源可枚举（组件常量 / i18n 数组 / 服务端目录）。
- 组件单测：该 testid 后的 tagName 不是 `INPUT`。

### 17.7 「留空 = 继承默认」必须显式

**判据**

- 分层配置里，「本层未设置，继承上层」必须是显式选项
  （例如「继承（= X）」或「未设置」）；空白值、空 placeholder、
  空选项都不得暗示继承。
- 生效值始终可见，即使不可编辑，并标明来自哪一层。

**反例**

- `ConfigDomainPanel.vue:786-798`、`:807`、`:817-819`：层没有覆盖时
  `entries` 为空，选择器渲染空白，既无「继承」项也无 placeholder；
  兜底项 `__unset__` 只在 `allowCustom` 时出现。16 个设置选择器因此打开即空白
  （本卡 D1，P0）。<!-- task-139 -->
- 相关症状：「未选择」文字与字段标签逐字节相同
  （`AgentModelBindingFields.vue:214` 及同族），空态读起来像已选。

**验收**

- 每个分层选择器有显式继承项，并显示生效值；
  至少 5 个组件单测（空层 / 继承 / 覆盖 / 清回继承 / 跨层来源可见）。

### 17.8 复杂度阈值

**判据**

- 单个弹窗或抽屉最多 6 个语义组；超过 6 个或有跨组校验，
  必须改成整页或用分节导航。
- 可静态判：一个文件里由 `Dialog` / `Sheet` 容器承载的
  顶级 `<section data-testid="...">` 超过 6 个即红。

**反例**

- 一个 768px `APD` 弹窗有八个语义组：identity `:646`、persona `:685`、
  model `:702`、delegation `:827`、memory `:862`、hooks `:895`、
  capabilities `:962`、danger `:1011`，加四个保存按钮与两次二次确认
  （`APD:1042`、`:1061`）。

**验收**

- 弹窗拆成两到三个面（主体概览 / 模型 / 授权与 hook / 危险区），
  或改成自己的设置页；拆后每个面最多 6 组，无跨组校验。

### 17.9 业界对照（只摘判据依赖的条目）

| 系统 | 对应实践 | 条目 |
| --- | --- | --- |
| GOV.UK Design System（问题页 / 错误摘要 / 检查答案） | 一页一问，标签在输入上，提示与错误相邻，提交前检查答案 | 17.1 / 17.2 / 17.8 |
| NN/g 表单可用性 | 单列布局，可见标签代替 placeholder，错误在字段旁 | 17.1 / 17.2 / 17.5 |
| Material 3 文本框 | 标签 / 支持文字 / 错误文字三部分；错误替换支持文字而不是叠在下面 | 17.2 / 17.5 |
| Atlassian 与 Lightning 设置页（分节加自动保存） | 分块页面即时保存，没有逐节保存按钮 | 17.3 / 17.8 |

> 出处为 GOV.UK、NN/g、Material 3、Atlassian Design System 与
> Lightning Design System 的公开设计系统文档；逐条链接在证据文件 §3。
> 此处措辞为转述，反映 2026-11-21 的版本，属文档化声明，未逐页重新核对。

### 17.10 判据现状与执行者

| 条 | 今日可机判 | 最小可执行形态 | 拟定归属 | 执行者与实测读数（历史 `check-form-contract` 探针，2026-11-21） |
| --- | --- | --- | --- | --- |
| 17.1 | 可（静态） | 规则 A：可编辑 section 命中两列网格 | 新门草案 | **已落地** = `F1` 违规 2 / 债 2，`F2` 2 / 0 |
| 17.2 | 可（组件单测） | 断言 label[for] 解析，placeholder 与标签不同 | 组件 spec | 静态面 = `F11` 11 / 0（写控件无关联标签）；placeholder 重复标签的组件用例仍缺 |
| 17.3 | 可（静态） | 规则 B：同一 section 内 Switch / Checkbox 与保存 testid | 新门草案 | 本族 `F7` 实测 0（0 / 0）：规则要求开关与保存按钮在同一 section 且无 form 根，真实调用点不是这个形状，**判据已死**；rule-1 要重做形状测试，不得再称机判 |
| 17.4 | 否，需真实栈 | Playwright：改字段、dirty 指示、关闭时拦截 | 真栈 spec | **执行器已接线**：`xhkit e2e real-stack --specs ui-baseline` 跑本文件六个 `@host` 用例。加 `⑥E1'` 锚点后旧的决策到测试检查已闭合。六个用例在真实栈跑过两轮（2026-11-21，均 exit 1）：首轮 3 失败 / 3 通过，后为 2 失败 / 4 通过（22.8s）；2136 ✗（本卡 J7，beforeunload 0），2152 ✗（本卡 J1 产品缺口：路由守卫不拦截，url 落到 `/login`）；2145/2163/2171/2190 ✓。可见 dirty 指示仍 **UNCOVERED（不是 PASS）**，等本卡给 testid |
| 17.5 | 半可（静态加真栈） | 规则 C：ErrorBlock 调用点缺重试即红；断网重试走真栈 | 新门草案加真栈 | 静态面已落地 = `F3` 10 / 2 与 `F8` 3 / 0（保存按钮无 disabled 兜底）；断网到重试成功仍要真实栈 |
| 17.6 | 可（静态） | 规则 D：枚举字段 testid 落在文本输入即红 | 新门草案 | **已落地** = `F4` 4 / 0，`F5` 4 / 0，`F6` 23（枚举词根 20 加长度 3）/ 32 |
| 17.7 | 可（组件单测） | 分层选择器必须给继承项与生效值，≥5 例 | 组件 spec | 静态面 = `F9` 0 / 10（只有输入框无档位提示）；组件面只有 `ConfigDomainPanel.spec.ts` 的 `lockLayered`，钉住锁死面不渲染档位控件；生效值与继承项正例随 `task-155` |
| 17.8 | 可（静态） | 规则 E：弹窗内顶级 section 超过 6 | 新门草案 | section 计数与 `F7` 同形状，同样 0 ⇒ **未落地**，待 rule-1 补计数规则 |

> 规则正文、正反自测与误报边界在
> `internal/A03-xihe/evidence/2026-11-21-form-contract-gate/README.md`；
> 本节只登记归属与今日谁在跑。静态门落地前，未落地条目按评审清单人工执行，
> 评审记录写出命中规则编号。

> 执行者列读数口径（2026-11-21 04:1x 实测）：门为 `check-form-contract`，
> report-only，接在 `one/mise.toml` 的 `check:form-contract`，不在提交路径；
> `--selftest` 42/42 通过；整树 602 个文件报 26 违规 / 36 债 / 2 `NOT_STATIC`。
> `F6` 条数随并发批次改动的被扫文件浮动（rule-1 交卡时 27 / `F6` 24，
> 本卡复跑 26 / `F6` 23，差的 1 条在长度族，不是判据漂移）。
> 探针本身在 `xhkit` / `mise` 迁移中移除，当前无执行者。
> **`F7` 报 0 不等于仓库干净**：是形状从未命中，本表已按此措辞。

## 18. P-3 四维判据（信息密度 / 布局 / 可发现性 / 焦点一致性，2026-11-22 入册）
> 依据：task-736

> 背景：MVP 验收缺口 P-3 记录「信息密度、布局、可发现性、焦点一致性四个维度
> 从未入册」。产品侧已修过两处（`e721fb469` 把域页层阻断提示条换 vendor Alert；
> `59b14f25b` 把焦点轮廓搬进 base 层并补缺环），但判据侧此前只有 §16 四条地标，
> 修了也无法判断是否回归。本节把每个维写成**三段**：判据（可度量）→ 反例
> （什么必须判红）→ 读数方式（testid / 命令 / 视口）。阈值一律沿用已入册的存量口径，
> 不新造数字。存量读数带测量日期，复跑前不得当成当前 `HEAD` 的读数。

### 18.1 信息密度：顶带与 composer 占视口都有上限

**判据**

- **顶带**：1920×1080 会话面，`[data-testid="message-scroller-viewport"]` 的
  `getBoundingClientRect().y` **≤104px**，其上带层 **≤3 条**
  （带宽 ≥50% 视口且高 ≥20px 才算一条）。阈值沿用
  `2026-11-19-ui-density-recheck` 的 F-1，不在这里改数。
- **composer**：composer 高 / 视口高 **≤15%**（1920、2560）或 **≤22%**（1366），
  可见行 **≤3 行**。阈值沿用同一证据的 F-2。
- 两条同时成立才算绿；任一超限即红，不许用「整体看起来不挤」替代。

**反例**

- 2026-11-19 实测同一会话面：内容区起点 **y=157**（14.5%），其上 **5 条带 / 157px**，
  顶带判红；composer **174.4px**，占 1920 的 **16.1%**、1366 的 **22.7%**，
  composer 判红（2560 的 12.1% 是唯一通过档）。读数与逐带明细见
  `internal/A03-xihe/evidence/2026-11-19-ui-density-recheck/README.md` §1.2–§1.3。
- **被否决的写法**：「留白不够」「信息太挤」没有阈值、没有量具，第二人无法复算，
  不得入册。

**读数方式**

- 视口固定 1920×1080 / 1366×768 / 2560×1440，跑
  `node internal/A03-xihe/evidence/2026-11-19-ui-density-recheck/probe-density.mjs`；
  读数落在同目录 `readings.json`（`bandsAbove` 与 composer 行明细），截图在 `shots/`。
- 存量读数日期为 **2026-11-19**。本卡（2026-11-22）未起栈复跑；
  报告引用时必须写明该日期，并先按 §16.4 校验 `lease` 与 `HEAD`，
  再由读者决定是否重跑。

### 18.2 布局：页面级横向溢出与无裁剪出界元素都为 0

**判据**

- **页面级横向溢出 = 0**：`document.documentElement.scrollWidth <= window.innerWidth`
  且 `scrollWidth <= document.documentElement.clientWidth`，两条都须成立，
  让 classic 纵向滚动条吃掉 `clientWidth` 时不能假绿。
- **无裁剪出视口元素 = 0**：`position: fixed` 元素不撑 `scrollWidth`，
  只判第一条会漏掉它们；判据是「无裁剪祖先的出视口元素数」。
- **设置区内容列**：`mx-auto w-full max-w-6xl px-6`（1152px 加 24px padding），
  不许局部字面宽度（如 `max-w-[920px]`），也不许按 920/960/1010 算出的批注行。

**反例**

- `fixture-a-unclipped`：`docW=2000 > winW=1280` 且有 1 个无裁剪元素，必须 RED；
  `fixture-d-shiki-plus-unclipped` 即使页面上有代码块也必须保持 RED，
  证明例外不是免死金牌。
- 把 `PRE.shiki` 内层长行判成页面溢出是假红；代码块横向滚动是标准交互，
  例外通道见 §11 F 维。
- 设置区内容列用 `max-w-[920px]` 即红；今日四个设置容器都用 `max-w-6xl`
  （`SettingsLayout.vue:267`、`ConfigSettings.vue:131/134`、
  `SettingsLayerHeader.vue:81`、`WorkspaceSettingsView.vue:340/353`）。

**读数方式**

- 夹具自检：`node check-ui-overflow --fixtures`。2026-11-22 实测 4 份夹具，
  **RED 2 / GREEN 2**（a 与 d 红，b 与 c 绿）；探针打印 `docW` / `winW` /
  `clientW`、最近裁剪祖先分组与逐夹具无裁剪计数。
- 逐面真实栈计数：用同一探针指向真实页面，只把「无裁剪出视口元素」
  当缺陷候选；读数保留 `docW` / `winW`，避免把页面溢出与有意的裁剪混淆。

### 18.3 可发现性：默认层必须有可操作出口，迁移入口必须可回落

**判据**

- **默认层至少 1 个可操作出口**：每个资源面默认层在 `main` 内至少渲染一个可操作控件
  （`button` / `a[href]` / `input` / `select` / `textarea`）。
  默认层只显示说明文字、真正面板在页签后面，即红。
- **迁移或移除的入口仍回落到可用层**：层迁走后，深链必须静默回落到
  **有可操作控件**的层，退役指针节点反向查找为 0
  （`workspace-layer-moved` 与其动作都不在）。「入口没了加白页」即红。
- **今日不能机判的部分**：「功能存在但用户找不到」没有通用探针。
  缺两样：逐面 `data-testid="<feature>-entry"` 命名约定；
  条件隐藏控件到常驻入口的映射。**本项不可量，需产品侧先给 testid。**
  在此之前只做审阅，每条记录必须为每个 `v-if` 隐藏动作写出常驻入口 testid，
  或记录「无入口」。

**反例**

- 2026-11-19 实测 `/resources/skills` 默认态只渲染 66 字符的
  「已迁到工作区设置」通知，真正面板在页签后（§14.3），默认层可操作出口 0，红。
  该形状已被本卡移除，留此作反例，不是当前缺陷。<!-- task-145 -->
- 深链回落层空白或又是通知卡即红；`workspace-layer-moved` 节点重现却没有可点动作即红
  （现有 spec 反向查找为 0）。
- **被否决的写法**：「用户应该能找到」「入口不够明显」不可判，不得入册。

**读数方式**

- 组件层：`pnpm exec vitest run src/views/resources/__tests__/SkillsResourceView.spec.ts`
  （cwd `packages/ui`）。2026-11-22 实测 **6 passed**；
  `SkillsResourceView.spec.ts:55` 钉住「`?layer=WORKSPACE` 回落到 USER、
  退役节点反向查找 0」，`:63` 钉住默认 USER 层渲染 `PersonalSkillsPanel`。
- 真实栈：1920×1080 用 `2026-11-19-ui-density-recheck/discover-1920.json`
  的 testid 清单逐面数默认可操作控件；该 dump 只覆盖一个会话面，
  **不是全站读数**，全量覆盖仍需探针。

### 18.4 焦点一致性：每个焦点目标恰好一条指示

**判据**

- **全局只有一套 base 焦点处理**：`*:focus-visible` 的
  `outline: 2px solid var(--ring)` 必须留在 `@layer base`（`main.css:253`）；
  移出会让 `focus:outline-none` 失效，判红。
- **代子聚焦的容器不得画两条边**：开标签 class 含 `:focus-visible]:ring` 的，
  必须同时带 `:focus-visible]:border-ring` 或显式 `border-0`
  （静态边由 `ring-1 ring-border` 画）。两者都缺，静态边与焦点环同时出现，判红。
- **Vendor 输入族与分隔条保留自己的环**：vendor `Input` / `Textarea` 必须含
  `focus-visible:ring-3` 与 `focus-visible:ring-ring/50`；
  两根分隔条必须含 `focus-visible:ring-2 focus-visible:ring-ring/50`，
  否则层迁移后失去唯一指示。

**反例**

- 2026-11-19 修复前形态（`59b14f25b` 之前）：base 规则在层外，
  vendor 输入依赖可被工具类覆盖的 outline；迁移后不补自己的环即红。
  证据：`internal/A03-xihe/evidence/2026-11-19-ui-focus-token-specs/README.md` §4。
- 容器有永久 `border` 与 `:focus-visible]:ring`，却无 `border-ring` / `border-0`，
  双边缘，判红。
- 用 `:focus` 代替 `:focus-visible`，或用颜色变化替代焦点环，判红
  （§13.3 已登记「焦点指示只许一套」）。

**读数方式**

- 静态结构门：`pnpm exec vitest run src/styles/__tests__/focusRingLayer.spec.ts`
  （cwd `packages/ui`）。2026-11-22 实测 **6 passed**，覆盖 base 层成员、
  vendor 输入环、分隔条环与 B1「焦点环与永久边不得同时画」。
- 允许例外在 spec 里明写：composer 容器 `InputArea.vue:2176` 用
  `border-0` 加 `ring-1 ring-border`，聚焦只加深 `ring-2`，不添第二条边；
  `RecipientField.vue:217` 与 vendor `InputGroup.vue:16` 用合规的 `border-ring` 形态。
- 真机对应：`packages/ui/e2e/real/ui-baseline.spec.ts` 第 ④ 项断言聚焦元素
  `borderWidthPx === 0`（`ui-baseline.spec.ts:1324`），静态门与真实栈互相约束。

