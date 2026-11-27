---
title: DEV-011 - UI 视觉检查清单
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 11
created: 2026-05-31
updated: 2026-11-22
status: active
---

# UI 视觉检查清单

> 面向 UI 开发者与审查者：按 §1-8 逐项核对 + §9 截图基线。
>
> 全局交互、状态、焦点、键盘和 reduced-motion 目标态见 [`spec/ui/`](../../../spec/ui/)，本文保留可执行的视觉检查项。
>
> 涉及 UI 变更的 PR 必须逐项核对本清单。发现的问题均来自实际 E2E 截图审查。

## 0.1 清单总览（两列分域）

<svg viewBox="0 0 660 308" width="100%" role="img" aria-labelledby="dev011-overview">
  <title id="dev011-overview">DEV-011 清单总览：§1–§9 逐项核对，§10–§18 判据族</title>
  <rect x="16" y="16" width="312" height="276" fill="#f9fafb" stroke="#d1d5db"/>
  <rect x="332" y="16" width="312" height="276" fill="#f9fafb" stroke="#d1d5db"/>
  <text x="32" y="42" font-size="12" fill="#374151">逐项核对 §1–§9</text>
  <text x="348" y="42" font-size="12" fill="#374151">判据族 §10–§18</text>
  <rect x="336" y="50" width="304" height="22" fill="#eef2ff"/>
  <text x="32" y="68" font-size="12" fill="#374151">§1　页面渲染</text>
  <text x="32" y="90" font-size="12" fill="#374151">§2　图标渲染</text>
  <text x="32" y="112" font-size="12" fill="#374151">§3　主题切换</text>
  <text x="32" y="134" font-size="12" fill="#374151">§4　登录/注册页</text>
  <text x="32" y="156" font-size="12" fill="#374151">§5　聊天界面</text>
  <text x="32" y="178" font-size="12" fill="#374151">§6　Sidebar</text>
  <text x="32" y="200" font-size="12" fill="#374151">§7　暗色模式对比度</text>
  <text x="32" y="222" font-size="12" fill="#374151">§8　i18n</text>
  <text x="32" y="244" font-size="12" fill="#374151">§9　E2E 截图基准</text>
  <text x="348" y="68" font-size="12" fill="#312e81">§10　注意力预算</text>
  <text x="630" y="68" font-size="10" fill="#4f46e5" text-anchor="end">L0–L4</text>
  <text x="348" y="96" font-size="12" fill="#374151">§11　UI 审阅维度</text>
  <text x="348" y="124" font-size="12" fill="#374151">§12　动效判据</text>
  <text x="630" y="124" font-size="10" fill="#4f46e5" text-anchor="end">M0–M3</text>
  <text x="348" y="152" font-size="12" fill="#374151">§13　顶栏与输入域</text>
  <text x="348" y="180" font-size="12" fill="#374151">§14　文案禁审查者形态</text>
  <text x="348" y="208" font-size="12" fill="#374151">§15　main 地标</text>
  <text x="348" y="236" font-size="12" fill="#374151">§16　地标嵌套与唯一</text>
  <text x="348" y="264" font-size="12" fill="#374151">§17　表单设计</text>
  <text x="348" y="288" font-size="12" fill="#374151">§18　四维判据</text>
</svg>

> 图注：左列 §1–§9 为逐项勾选清单（页面渲染 → E2E 截图基准），右列 §10–§18 为门可判的判据族。两条阶梯只在右列：§10 用 L0–L4（层级阶梯），§12 用 M0–M3（动效预算，与 §10 并排读，见 §12.2）。
    锚点即各节 H2 标题。

## 1. 页面渲染

- [ ] 页面无空白/白屏（Vue inline template 不渲染 → 必须用 SFC）
- [ ] 标题、副标题文字正确显示
- [ ] 表单字段标签与输入框对齐
- [ ] 按钮文字/图标完整可读
- [ ] **两层表面实测（亮色）**：rail / 导航面板 / 文件树 / dock = canvas `#f7f7f8`，主内容与卡片 = content `#ffffff`；平均通道差 **3.01%**（算法见 §7.1），落在本节要求的 2–4%
- [ ] **两层表面实测（暗色）**：canvas `oklch(0.185 0 0)`（≈ `rgb(19,19,19)`）vs content `oklch(0.145 0 0)`（≈ `rgb(10,10,10)`）；平均通道差 **3.53%**，同样落在 2–4%
- [ ] **四断点无横向溢出**：1800 / 1440 / 1280 / 1024 各测一次（含 dock 打开态与文件树展开态），`document.documentElement.scrollWidth <= clientWidth`
- [ ] **dock 模式按断点派生**：视口 ≥1800 默认 `pinned`、<1800 默认 `floating`；用户手动切换后刷新仍保持（`dockModeManual`），且 UI 上有「手动」标记

## 2. 图标渲染

- [ ] 新增图标优先使用 `@lucide/vue` 组件；`i-lucide-*` CSS 类仅允许存量静态场景，动态组件（按扩展名/状态切换图标，如 FileTreeNode/ModelPopover）须用组件（历史 Tailwind v4 动态渲染不可靠）
- [ ] 主题选择器（`ConfigSettings` 内 light/dark/system 下拉）正常显示与切换
- [ ] 发送按钮纸飞机图标正常显示
- [ ] 消息气泡 bot/user 头像图标正常显示

> **根因**：`i-lucide-*` CSS 类在 Tailwind v4 动态渲染场景下不可靠。存量代码仍有 20+ 处 `i-lucide-*`（含动态场景），新代码遵守本条，存量逐步迁移。

## 3. 主题切换

- [ ] light 模式：背景白色，文字深色，按钮可见
- [ ] dark 模式：sidebar 与 chat 区域有可辨识的色差（`--sidebar-background` 与 `--background` 差值 ≥ 4%）
- [ ] dark 模式下表单输入框边框可见
- [ ] 主题切换后页面无闪烁/残影
- [ ] 主题切换后设置页下拉值与实际主题一致

## 4. 登录/注册页

- [ ] 登录页：标题"登录"、用户名/密码字段、登录按钮、"没有账号？注册"链接
- [ ] 注册页：标题"注册"、用户名/密码/确认密码字段、注册按钮、"已有账号？登录"链接
- [ ] 底部链接文字不冗余（不应出现"登录 登录"）
- [ ] 表单字段有正确的 `name` 属性（E2E 选择器依赖）

## 5. 聊天界面

- [ ] 空状态：chat 显示欢迎语 + 建议问题；会话列表为空时 Sidebar 显示"暂无对话"
- [ ] 消息气泡：用户消息右对齐（`bubbleVariant=default`），助手消息左对齐（`muted`），系统消息 `outline`
- [ ] 助手消息头像有 bot 图标，用户消息头像有人物图标
- [ ] 时间戳在 hover 工具栏中可见
- [ ] 输入框 placeholder 文字正确
- [ ] 发送按钮在输入为空时禁用（半透明）

## 6. Sidebar

- [ ] 会话列表按时间分组（今天/昨天/更早）
- [ ] 搜索框输入后过滤会话列表
- [ ] 搜索无匹配时显示"暂无对话"
- [ ] 点击会话项高亮当前选中状态
- [ ] 导航面板折叠/展开动画流畅；收起后 rail 上有明确的展开入口（不靠快捷键）

### 6.1 rail（`GlobalRail`，双态：折叠 56px 纯图标 ↔ 展开图标 + 文字）

- [ ] **双态**（`GlobalRail.vue:187`：`--sidebar-width-icon: 3.5rem` = 折叠 56px、`--sidebar-width: 12rem` = 展开，`collapsible="icon"`）：折叠态纯图标无文字标签、展开态图标 + 文字；
  每个图标有 `aria-label` 且 hover 有 tooltip
- [ ] 收起/展开入口**不只在导航面板头、也不只靠快捷键**：全局导航自带 `SidebarRail` hover 切换（`GlobalRail.vue:190`）+ `⌘/Ctrl+B`（`SidebarProvider`）；导航面板折叠态另渲染一条 56px
  折叠条（`Sidebar.vue:284-288`，`sidebar-collapsed-strip`，只含展开控件）；`<1024` 时全局导航整条隐藏（`App.vue:29-36`）

### 6.2 三处栏宽与夹取（PLAN-0582）

- [ ] 导航面板 **220–360**（默认 280）、文件树 **200–320**（默认 240、收起 40）、dock **320–480**（默认 360）
- [ ] **栏宽只许比 rail-vs-rail，或按容差断言**：`store px → 渲染 px 的误差 ≤1%+1px；折叠档 ≤2.5%；禁止对渲染宽断言整数。` 原因：reka 侧 layout 是百分比（内联 `flex: <p> 1 0px`）、px→%
  必然量化，且 resize handle 的 `-ml-1` 参与 grow 分配；**折叠档与展开档不同源**（`data-state=collapsed` 时 layout 只有 4.44%，同一绝对误差在 40px 上放大到 ~2.4%），别把两个口径合成一个数。
  五档读数与被证伪的三条假设见该任务 <!-- task-28 -->
- [ ] 分隔条语义齐：`role="separator"` + `aria-valuenow/min/max`；方向键 ±16、`Home`/`End` 到边界；**双击恢复默认宽**；拖拽时显示实时宽度浮标
- [ ] **窄屏夹取不回写**：1280–1439 面板显示 260、1024–1279 显示 240；回到宽屏恢复用户原值 —— 用 `localStorage` 的 `xihe-layout-global.navWidth` 前后对照证明原值未被覆盖
- [ ] **防挤压**（spec §1.5-C，主列是被保护量；已随 S3b + S5-W2 实现）：① 主列硬底线 **640**（`MAIN_MIN_WIDTH`）压倒一切，**包括用户手动展开偏好**；② **720 舒适线**（仅 pinned dock
  挤压时触发）：先让**文件树**让位 → 仍 <720 再让**导航面板**让位，顺序固定 `文件树 → 导航面板`（`navYielded` 把面板收成 rail）；③ 仍 <**640** → dock **渲染**转 `floating`（**不关 dock**，
  用户 pinned 选择保留）并给一次性提示（`workspace.squeezeFloatingNotice`），**不静默**；④ floating 后仍 <640 → 文件树、再导航面板依次让位（导航面板是最后杠杆，即使被手动重开也让位）——
  底线不可破

## 7. 暗色模式对比度

| 元素 | 期望 |
|------|------|
| sidebar 背景 | 比 chat 区域亮 2-4%（便于区分层级） |
| chat 区域背景 | 不低于 6% 亮度（避免纯黑） |
| 卡片/气泡背景 | 比 chat 区域亮 2%（突出内容） |
| 边框 | 在 dark 模式下仍可见 |

### 7.1 亮色模式层级（PLAN-0582 新增判据）

页面画布键 `--background` = `oklch(0.985 0 0)` ≈ `rgb(250,250,250)`（DSD-1521 方案 B，用户 2026-11-21 拍定），与下表的 `--surface-canvas = var(--sidebar)` 是两条通道；不要用本表的 hex 反推
    `--background`。

| 元素 | 期望 |
|------|------|
| canvas（rail / 导航面板 / 文件树 / dock） | `--surface-canvas` = `#f7f7f8` |
| content（主内容 / 卡片 / 输入框） | `--surface-content` = `#ffffff` |
| 两层平均通道差 | **3.01%**（落在 2–4% 目标内） |
| 边界 | `--border-subtle` = `#e5e7eb`，1px 单线，两表面之间不得出现双线 |
| 暗色对应 | canvas `oklch(0.185 0 0)`（≈ `rgb(19,19,19)`）vs content `oklch(0.145 0 0)`（≈ `rgb(10,10,10)`），平均通道差 **3.53%** |

**算法（可复算，不接受「看着差不多」）**：平均通道差 = Σ|通道差| ÷ 3 ÷ 255 × 100。亮色 = (8+8+7)/3/255 = **3.0065% → 3.01%**；暗色按无彩度 oklch 换算（Oklab 无彩度时 `Y = L³`，再 sRGB 编码）
    得 `rgb(19,19,19)` vs `rgb(10,10,10)`，= 9/255 = **3.53%**。另附 WCAG 对比度：亮色 **1.07:1**、暗色 **1.06:1** —— 这是**层差指标**，不是可读性判据（正文对比度仍按上表判）。

## 8. i18n

- [ ] 所有用户可见文案使用 `t()` 国际化函数
- [ ] `zh-CN` 和 `en-US` 两个 locale 均有对应 key
- [ ] 链接文字不出现原始 key（如 `login.login`）
- [ ] 表单验证错误信息有对应翻译
- [ ] 中英两侧键集合差集 = 0（2026-11-10 实测：`packages/ui/src/i18n/index.ts` zh 2307 / en 2307）—— 机器判据：`mise run lint:i18n`（该任务起为常驻门禁，只读、通过时零输出） <!-- task-96 -->
- [ ] 同一键在两侧的 `{placeholder}` 集合一致（漂移会让运行时渲染出 undefined）
- **已知陷阱（2026-11-10 实测）**：同名族前缀写错只有运行时才暴露 —— `ApprovalModal.vue` 的「另一窗口已处理」第二条提示曾写作 `chat.approvalResolvedElsewhereDraftKept`，而键实际在
  `workspace.*`，用户看到的是**裸 key**（已修 `efa527a0`）。扫描口径：键差集 + 占位漂移 + 源码 `t("…")` 静态引用三查，脚本已转正为仓库门禁
  `mise run lint:i18n`（`A03-xihe/scripts/i18n-scan.mjs`，该任务）。 <!-- task-96 -->
- **已知陷阱（2026-11-10 实测）｜省略号字形**：手写的 `加载中...`（三个半角句点）与实际 i18n 值 `common.loading` = `加载中…`（**U+2026 单字符省略号**）不是同一个字符串 ⇒ `text=加载中...` /
  `textContent` 断言会「页面明明显示了却匹配不到」（该任务实测：产品已修好，用例仍红，两条现象同时存在）。**判据**：① 断言优先用 `data-testid` / role / `aria-*` 等结构锚点；②
  必须断言文案时取 i18n 同源常量，不手写字面量；③ 确需手写时只匹配不含标点的稳定前缀（如 `加载中`）。同族字符差异：全角/半角括号、`：`vs`:`、`·`vs`-`、不间断空格（U+00A0）。 <!-- task-112
  -->
- **新门禁首日误报审计（2026-11-10 实测，该任务）**：`mise run lint:i18n` 上线首日在 `literal-brace` 规则上**误报 3 处** —— `chat.delivery.mentioned` 的 vue-i18n 字面量插值 `{'@'}`、
  `settings.jsonPlaceholder` 的 mcpServers JSON 样板（中英各一）；规则改成「花括号内是标识符 / 是 `'…'` 字面量 / 含引号 ⇒ 放行」之后才可用。三条要求：① **新门禁上线第一天必须做误报审计** ——
  拿真仓跑一遍，把每条命中判成「真缺陷」或「规则误报」，**误报不清零就上线 = 以后没人看**（没人看的门禁等于没有门禁）；② **误报判定口径** —— 真·漏替换是非标识符花括号（`{...}`、`{ … }`、
  `${x}`）；合法花括号是已声明的插值参数 `{name}`、vue-i18n 字面量 `{'@'}`、JSON 样板（花括号内含引号）；③ **每条放行规则都要有正例单测** —— 本次
  `legitimate braces (vue-i18n literals, JSON samples) are not false positives` 与「`{...}` 仍会红」的负例成对存在，**改规则必须同时改这两条**。 <!-- task-96 task-148 -->

## 9. E2E 截图基准

- [ ] `login-page` — 登录页完整渲染
- [ ] `register-page` — 注册页完整渲染
- [ ] `chat-empty` — 空会话页面 + sidebar
- [ ] `chat-with-messages` — 有消息的会话页面
- [ ] `theme-default-light` — 浅色主题页
- [ ] `theme-dark-persisted-chat` — 深色模式会话页面
- [ ] `workspace-3col-1920` — 工作台三栏（rail + 面板 + 树/主/dock）@1920
- [ ] `workspace-dock-overlay-1440` — dock 浮层态 @1440（含阴影，主列不参与 flex）
- [ ] `workspace-rail-collapsed` — 导航面板收起后的 rail 态
- [ ] `workspace-tree-empty` — 文件树空态（新建文件主按钮 + 上传次按钮 + 拖拽提示）

> **平台限制（勿误读为回归）**：基线比对**只在 Linux 生效**（`packages/ui/e2e/helpers/visual.ts:16-26`：非 Linux 直接打 `visual-baseline-platform` annotation 并 return）。Windows
    上跑出的「通过」= 未比对，只能**人工复核 actual/diff**；记录时必须写「Linux lane 未跑」。

> **断言陷阱（2026-11-10 实测）｜redirect 丢 query**：`/settings/config` 自 `6002ea60`（PLAN-0752 M1）起是 `redirect: () => defaultLayerPath("instance")`，**不携带 query** ⇒
    `goto("/settings/config?tab=tool-faces")` 的参数静默失效，用例会「**落到了正确页面，但断言的是另一个状态**」（旧页某只读态 vs 域页默认页签）。**判据**：① 断言前先核该路径在
    `router/index.ts` 里是组件路由还是 redirect，redirect 是否透传 `query`/`params`；② 指向旧入口的用例同时断言落地 URL（`page.url()`）或目标页 testid，不要只断言内容；③
    迁移期把用例直接指向最终地址（新代码同理：导航不要 push 旧入口字面量，复用 `lib/settingsIa` 的 SSOT 函数）。

> **断言陷阱（2026-11-10 实测）｜Vue 布尔属性写成 `:attr="cond"`**：Vue 给元素设属性走两条路——属性名是 DOM 属性（`key in el`）走 `patchDOMProp`，布尔值被正确强制；否则走 `patchAttr`，而
    `patchAttr` 的布尔判定用的是**七项小名单** `isSpecialBooleanAttr`（`itemscope,allowfullscreen,formnovalidate,ismap,nomodule,novalidate,readonly`，`@vue/shared` 3.5.44），**不是**
    `isBooleanAttr`。不在名单里的布尔属性拿到 `false` 会被渲染成 `attr="false"`，而 HTML 对布尔属性**只看存在性** ⇒ 控件被永久禁用，且看起来「已经设成 false 了」。**本仓库 jsdom 实测**：
    `inert: false` ⇒ `inert="false"`（属性仍在，该任务就红在 `expected 'false' to be undefined`）；`disabled` / `hidden` / `readonly` / `required` / `multiple: false` ⇒
    属性被正确移除（它们是 DOM 属性，走另一条路）。**判据（可执行）**：① 一律写 `:attr="cond || undefined"`（或 `cond ? '' : undefined`），不要赌某个属性在当前环境有没有 DOM 实现；②
    单测必须断言**假态下属性不存在**——`expect(el.hasAttribute("inert")).toBe(false)`；只写 `toHaveAttribute` 抓不到 `attr="false"`（属性确实在，断言会过）；③ 遇到新 HTML 属性（`inert` /
    `popover` / `commandfor` / `anchor` 这类）先按①写，别照抄浏览器当前行为——「有没有 DOM 属性」随浏览器与 jsdom 版本变化。 <!-- task-122 -->

> **交互陷阱（2026-11-12 实测）｜`AlertDialogAction` 自动关闭先清空"待确认"状态**：`AlertDialogAction` 是 reka-ui `DialogClose` 的包装，点下即**无条件关闭**；关闭会**同步先触发
    `@update:open`**，如果"确认后要提交的 payload"存在 ref 里，它会被这个 `@update:open` 处理器清空 ⇒ **我们自己的 click handler 跑的时候读到 `null`，于是点了确认、
    一个请求都没发**（该任务实测）。**怎么认出它**：确认框的**文案断言全过**（框确实开了、字也对），唯独请求计数是 **0** —— 红字是
    `expected "vi.fn()" to be called 1 times, but got 0 times`。**这类红最容易被误判成"mock 没接上"**：屏幕上一点异常都看不出来，于是有人去改 mock，mock 越改越像真的、问题却还在。
    **排查方向**：先在 click handler 里打印它收到的 payload —— 是 `null` 就是本陷阱。**改法**：不要让 `AlertDialogAction` 承担"确认后必须执行副作用"的动作，改用普通 `Button`
    并显式控制关闭顺序（先取 payload → 再关 → 再提交），实测处 `components/settings/PersonalSkillCreateDialog.vue`。 <!-- task-312 -->

---

## 10. 注意力预算（2026-11-03 用户裁定，配色判定标准）

**原则**：视觉权重（颜色/对比/填充）按**注意力的用途**分配，不按"元素身份"分配。判断一个新元素该不该上彩色，先问三题：多常用？多不可逆？多难发现？——**会误操作才值得上色，
    低频且易发现的操作一律中性**（例：「新建对话」低频、可逆、位置固定 ⇒ 中性，不用品牌色）。

### 层级阶梯（L0–L4，判定表）

| 层级 | 用途 | 允许的表现 | 每屏额度 |
|---|---|---|---|
| L0 表面 | 页面/卡片底 | 白 / 近白 / 浅灰 | 不限 |
| L1 内容 | 正文、标题 | 深灰字，靠字重字号拉层级 | 不限 |
| L2 可操作 | 按钮、边框、图标、hover | 中灰边框 + 文字；hover 只加浅灰底 | 不限 |
| L3 强调 | 主 CTA、选中指示、焦点环 | 可上色，但**只能 1–2 处** | 每屏 ≤ 2 |
| L4 危险 | 删除、覆盖、不可恢复 | 红，只在确认时出现 | 每屏 ≤ 1 |

判定问题：**这个元素如果消失，用户会误操作吗？** 会 → L3/L4；不会 → L2，不许上色。

### 状态矩阵（每种状态只许用对应通道，不许靠变色表达）

| 状态 | 正确做法 | 禁止 |
|---|---|---|
| hover | 只加极浅底（surface 深一档），文字/边框不动 | hover 变品牌色/变蓝 |
| **focus（键盘）** | 环形轮廓（2px ring + offset），**必须与 hover 视觉上可区分** | 与 hover 同一个底变色（键盘用户不知道自己焦点在哪） |
| active/pressed | 轻微下沉或底色再深一档 | 用品牌色填充 |
| selected | **左侧 2px 指示条 + 浅底**，文字加粗一档 | 整行品牌色填充 |
| disabled | 降对比但保持 ≥3:1 可读 + `cursor: not-allowed` | 降到几乎看不见（像渲染 bug） |
| danger | 红**只在实际危险元素上**，不染整块背景 | 整行红底 |

### 可发现性例外
全灰 ≠ 什么都找不到。低频操作的可发现性靠**位置固定 + 文字标签 + 空态引导**，不靠颜色；颜色退出后，这些通道必须还在。

### 焦点态取证纪律（2026-11-15，； 实测）
> 依据：D-1435 · task-40

拍「焦点环」这类验收图时，**只能用键盘路径（Tab / `tab=<n>`），不得用脚本 `focus()`，更不得在同一个镜头里先做点击/展开/悬停**。理由不是偏好，是实测：

| 前置操作 | 路径 | `:focus` | `:focus-visible` | 图里有环 |
|---|---|---|---|---|
| 无 | 脚本 `focus()` | true | **true** | 有 |
| **先点击某按钮** | 脚本 `focus()` | true | **false** | **没有** |
| 先点击 | Tab 到目标 | true | true | 有 |

⇒ 决定 `:focus-visible` 的是**此前有没有指针交互**，不是「脚本 vs 键盘」。而截图脚本的 `expand`/`hover` 步骤本身就是指针操作，所以「先展开再拍焦点」会**稳定拍出无环图**。

**两条硬约束**：① 焦点图必须走 `tab`；② `focus=` 只在目标位于数十个 tab stop 之后（实测某页需 53 次 Tab）时使用，且**禁止与 `expand`/`hover` 同镜头**（脚本已硬拦）。
    **假焦点图是最坏的一类证据：`:focus=true`、有 activeElement、PNG 也生成了，看起来完全正常。**

### 危险红「入口 / 确认」两档判据（2026-11-17， 判定 + `check-danger-entry.mjs`）
> 依据：task-109

`:153` 的「红，只在**确认时**出现」与 `:155` 的「会误操作才上色」是**两条正交的轴**。混成一句判就会出现本卡开头那种错：
把「本该有确认」当场「不该红」。所以先分轴、再给机器判据。

| 轴 | 问什么 | 答「是」的动作 | 归谁判 |
| --- | --- | --- | --- |
| **A 该不该红**（`:155`） | 这个元素如果消失，用户会误操作吗？ | 会 ⇒ L3/L4；不会 ⇒ L2，不许上色 | **人判**（要读业务语义：可逆性、未提交状态、是否有回滚面） |
| **B 红在哪一档**（`:153`） | 红是否只在**确认时**才出现？ | 否 ⇒ 违规 | **机判**（静态扫描，见下） |

**顺序不可反**：先定 A，再定 B。若 A 判「会误操作」而确认面**尚不存在**，那不是「不该红」，是**缺确认** ——
此时改颜色等于把危险动作**藏起来**（中性色 + 一步不可恢复），比现状更坏。正确顺序 = **先补确认面，红才落到确认键上**。

#### B 轴的四态（机器可判，判定对象是**元素 × 所处阶段**）

判据对象不是组件、不是动作，是**元素在哪个阶段可见**。同一动作的入口与确认键是两个判定对象，结论不同。

| 态 | 含义 | 判定 | 典型写法 |
| --- | --- | --- | --- |
| `ENTRY_STATIC` | 静态面就红，且不在确认面 | **违规** | `class="text-destructive"` |
| `CONFIRM_SURFACE` | 在确认面容器内 | 合规 | `BaseModal` / `ConfirmModal` / `AlertDialogContent` 内的 `bg-destructive` |
| `HOVER_ONLY` | 唯一红 token 在交互段（`hover:` / `focus:` / `active:` / `peer-*:` …） | 合规 | `text-muted-foreground hover:text-destructive` |
| `STATE_GATED` | 红只在动态条件分支出现 | 合规 | `:class="pending ? 'text-destructive' : 'text-muted-foreground'"` |

#### 三条易判错的边界（每条都有反向夹具钉住）

1. **可见性门控 ≠ 颜色门控。** `opacity-0 group-hover:opacity-100` 只让按钮 hover 时才**看得见**，
   颜色本身仍是静态红 ⇒ 判 `ENTRY_STATIC`（违规）。判据是**颜色 token 出现在哪个体**，不是它什么时候可见。
2. **确认面有红不能为入口红开脱。** 同一动作若入口红 + 确认面也红，入口那处仍违规。
3. **条件分支必须真能看见。** `:class` 对象写法里值为**字面 true** 的键（`{ 'text-destructive': true }`）不是分支，判 `ENTRY_STATIC`；
   只有**真/假两个分支都可达**的三元或变量键才算 `STATE_GATED`。

#### 可执行判据（`internal/A03-xihe/scripts/check-danger-entry.mjs`）

判据文本以脚本导出的 `CRITERION` 常量与本节同字为准（该裁定：有机器判据才配进文档）。 <!-- D-1767 -->
**逐字原文（勿改写标点/箭头，机器判据就是这几行）**：

```js
CRITERION = {
    id: "DEV-011:155",
    question: "这个元素如果消失，用户会误操作吗？",
    answerYes: "会 -> L3/L4；L4 危险红按 :153 只在确认时出现",
    answerNo: "不会 -> L2，不许上色",
    ladder: "DEV-011:153 L4 危险 = 红，只在【确认时】出现，每屏 <= 1",
}
```

```bash
node internal/A03-xihe/scripts/check-danger-entry.mjs --selftest   # 夹具 + 双向变异，exit 0 才算判据本身可信
node internal/A03-xihe/scripts/check-danger-entry.mjs              # 全仓扫描，与基线比新增；exit 1 = 有新增违规
node internal/A03-xihe/scripts/check-danger-entry.mjs --raw        # 全部读数的 state × rawState 全表（= --readings）
node internal/A03-xihe/scripts/check-danger-entry.mjs --json       # 基线文档 + raw 形态读数节（raw 不进基线文件）
node internal/A03-xihe/scripts/check-danger-entry.mjs --write-baseline    # 收账（幂等：同一棵树两次写盘 sha 相同）
node internal/A03-xihe/scripts/check-danger-entry.mjs --migrate-baseline  # 换键迁移（边界校验，见下）
```

**判据必须能红**：`--selftest` 含**双向变异** —— 把确认面红搬到入口 ⇒ 必须变 `RED`；把入口红搬回确认面 ⇒ 必须变 `GREEN`。
只朝一个方向验的判据会把仪器调成偏心版，下一个缺陷照样过。

#### 两套读数：公开分档 vs 形态读数（2026-11-17）
> 依据：task-142

每个读数带两个数，**分工不同、不合并成一个数**：

| 读数 | 是什么 | 参与判定 |
| --- | --- | --- |
| `state` | **合规定性**。容器识别会覆盖它：元素在确认面内一律记 `CONFIRM_SURFACE`，与它自身是静态红还是分支红无关 | **是**，唯一决定 exit code |
| `rawState` | **形态读数**。分类器对「元素自身的红以什么形态出现」的原始读数（静态 / 交互门控 / 动态分支 / disabled 段） | 否，不进公开分档 |

两者不一致是**预期**（`CONFIRM_SURFACE` 的 `rawState` 绝大多数是 `ENTRY_STATIC`：确认面里的静态红本就合法）。
要盯的是形态读数的**变化**：① `rawState` 掉档；② 有危险红的条数下降而分档没涨 —— 元素被判 `NONE`（= 从读数表里消失）。
报告默认印「形态读数」节，`--raw` 给全表，`--json` 带 `raw` 节。

**为什么必须打印**（该任务实证）：修 `ConfirmModal` 的捆绑前景字面量后，`rawState=STATE_GATED` 涨了 1（5→6）， <!-- task-137 -->
而公开分档只把 `CONFIRM_SURFACE` 17→18 记了一笔 —— 读者看得见后者，前者当时在**任何** CLI 输出里都印不出来。

#### 基线与键
> 依据：task-143

基线键 = `file:(id||tag)`；`id` 取 `data-testid` **原文**（模板字面量保留插值表达式，如
`provider-connection-delete-${defaultConnection.id}`），同一基座撞车时按行序加 `#1/#2`，且撞车会印出来（不静默）。

- **不用行号做键**：本基线 8 条里有 3 条行号在半天内就漂了（1340→1347 / 1921→1928 / 2256→2335+）—— 插一行 import 就能造出「消失 + 新增」成对假红。
- **收账与迁移分开**：`--write-baseline` 是收账（不问边界）；`--migrate-baseline` 是迁移（内容多重集 `file+tokens+conditional` 必须与旧基线**逐条相等**，否则 **exit 3 拒写**）—— 换键可以，
  顺手收新东西不行。

#### 确认面的三种识别（2026-11-17）
> 依据：task-149

| 来源 | 规则 | 为什么需要 |
| --- | --- | --- |
| 名字白名单 | `BaseModal` / `ConfirmModal` / `AlertDialogContent` / `DialogContent` / `RevertPreviewDialog` | vendor 与项目内既有确认壳 |
| 手写语义 | `role="alertdialog"` **且** `aria-modal="true"` | 手写确认框没有组件名（实例 `ProviderHub:1934`）。**要求 `aria-modal`** 才认：只写 `role` 的常驻区块不少，一律白名单化会把真违规藏起来 |
| 源码推导（模态外壳） | 组件的**每一个** `<slot>` 渲染位置都在模态原语（`DialogContent`/`SheetContent`/`AlertDialogContent`/`BaseModal`/`ConfirmModal`）内 | 白名单是手维护的，缺口以假阳性形式出现（`CheckpointDialogShell` 实例 ⇒ `RevertPreviewDialog:427`） |

**不收 `role="dialog"`**：generic dialog ≠ 确认阶段（导航 sheet / 导入表单都是 dialog），现有 4 处手写 `role="dialog"` 里也没有动作元素红（2026-11-17 实测）。
**推导判据是「每个 slot 出口都在模态内」，不是「模板里有模态原语」**：后者会把 `Sidebar.vue`（桌面支 slot 在普通 div、只有移动支进 `SheetContent`）与 `FileNodeMenu.vue`（slot 在普通元素、
    几个 `BaseModal` 是并列兄弟）推导进来。
夹具实测（`fixture-m-not-shell` + `fixture-n-not-shell-user`）：宽松判据下宿主的**入口红被读成 `CONFIRM_SURFACE`**，`--selftest` 两条 FAIL、exit 1 —— **假合规比假阳性更坏，
    而且它是静默的**（报告上只表现为「违规少了」）。推导名单会打进报告（`推导出的模态外壳：…`），避免它变成第二份看不见的白名单。

#### `cn('…')` 兜底必须逐 token 判门控（ ③）
> 依据：task-149

`:class` 里既无对象、无三元、也不是数组时（vendor 常见 `cn('…默认类…', props.class)`），旧实现整条判「始终开着」，
于是字面量内部的**逐 token 门控全部失效**：`data-[variant=destructive]:text-destructive` 本表示「只在 destructive 变体下红」，
却被读成入口静态红（`DropdownMenuItem:27`，vendor 默认类 —— 改它等于改本来正确的代码）。
现行：逐 token 判门控（变体 / 交互段 / disabled）后取**最坏**的一个；只要有任何一个 token 是裸的，仍是 `ENTRY_STATIC`
（反例夹具 `fixture-j2-cn-bare` 钉住这点，防止被写成「一律 STATE_GATED」这种假修）。
变体门控的锚点同时放宽到 `(?:^|[\s:])`：`dark:data-[variant=destructive]:focus:bg-destructive/20` 这类「修饰符在前」的写法以前读成无门控；
**只放宽结构变体（`data-`/`aria-`/`has-`/`[&…]`），不放宽 `dark:`/`sm:` 本身** —— `dark:bg-destructive` 在暗色用户眼里就是入口静态红。

**已知局限**（照实写，否则下次被当缺陷）：
1. 行内两段式确认的**确认臂**（同一行 `v-if` 出来的第二个按钮）不在确认面容器内，扫描器读作 `ENTRY_STATIC`，
   靠输出的 `<v-if 条件>` 标注供人判读。**不把条件分支一律判合规** —— 那会让「入口红」整类失去咬合力。
2. 手写 `role="dialog"` 的确认框不在白名单（generic dialog ≠ 确认阶段）；这类框请改用 `role="alertdialog"` + `aria-modal`。
## 11. UI 审阅维度（截图审阅，2026-11-11 用户裁定 / ）
> 依据：D-926 · D-927

> 用户原话：UI 开发完成后先截图自审 ——「各个按钮的布局 以及是否有意义；字体，图标，整体交互以及静态元素」。
> 本节把这句话展开成**可判**的六维；判据只收「看一眼截图能下结论」的，不能判的留给 E2E/单测。

**前置三条**：钉在 commit 上拍（不拍脏树）· 固定视口（1600×1000 主用，另取 1920×1080 与 390×844 各一轮）· 用真实数据（mock 也要先跑通读写，别用占位符糊）。

| 维 | 看什么 | 业界依据 | 可判据 | 常见反例 |
| --- | --- | --- | --- | --- |
| **A 反馈与可用性** | 每个可点元素点下去有没有可观察结果；加载/禁用/错误态齐不齐 | Nielsen H1/H3/H9；WCAG 4.1.3 | 点击后 1 帧内有状态变化（spin/文案/跳转）；禁用项视觉可辨且真不可点；错误文案给「怎么办」 | 点了没反应；该禁用却能点；「出错了」当错误文案 |
| **B 一致性** | 同一语义的图标/控件/格式是否同源 | Nielsen H4；设计 token（Carbon/Material） | 同动作同图标同尺寸;间距/圆角/描边来自 token 非魔数；时间/数字/单位全站一个格式 | 同一功能两处不同图标；某页 8px 某页 10px 间距 |
| **C 层级与排版** | 字阶、行高、长值、CJK 混排 | Refactoring UI（层级=字号+字重+色彩）；8pt 网格 | 三级字阶肉眼可分（如 24/16/14）；正文行高≥1.5；数字/代码等宽；长值截断或换行不撑破 | 四级标题同样大小；长 id 撑破卡片；中英基线跳动 |
| **D 无障碍** | 对比度、焦点、键盘、触控目标、可访问名 | WCAG 2.2 AA：1.4.3(4.5:1) / 1.4.11(3:1) / 2.4.7 / 2.5.8(≥24×24) / 4.1.2 | Tab 顺序合理且焦点环可见；图标按钮有 aria-label；状态不能只靠颜色 | 灰色小字对比不足；图标按钮无标签；焦点看不到 |
| **E 内容与真实性** | 文案、计数、空态、i18n | Nielsen H2/H10 | 计数/徽标与可见数据一致；空态有出口；无硬编码中英文；示例值是真实形状 | 「本域 8 项配置」却 0 字段；空态只有一行字没按钮 |
| **F 布局与自适应** | 溢出、滚动、折叠态、断点 | Apple HIG（44pt）/ Material（48dp）触控；响应式 | **页面级**无横向溢出：1280/1600/1920 三档均 `documentElement.scrollWidth ≤ innerWidth`（口径与例外见本节末「F 维可判口径」）；滚动条不遮内容；面板折叠后仍有可读入口；移动端触控目标≥44px | 320px 溢出；折叠后无法恢复；移动端按钮叠在一起；**把 `PRE.shiki` 内层长行判成「溢出」** |

### F 维「无横向溢出」的可判口径（2026-11-17， 实测 + 探针）
> 依据：task-90 · task-100

**判据只认页面级，不认「任何元素都不得超出视口」。** 原文「无横向溢出」没写是哪种口径 —— 这一句就是补那个缺口。

```js
// 唯一判据 ①：页面级横向滚动条是否出现
document.documentElement.scrollWidth <= window.innerWidth
// 且 scrollWidth <= document.documentElement.clientWidth
// （classic 纵向滚动条会吃掉 clientWidth；只判 innerWidth 在「内容 1275 < winW 1280、可用宽 1270」这一档会假绿）
```

**判据 ②（与 ① 并列，缺一即红）：无裁剪祖先的出视口元素数 = 0。**
只判 ① 会漏掉 `position: fixed` 一类：它不撑 `documentElement.scrollWidth`，但照样被视口切掉。

**两条轴不是一回事**（该任务 1280×800 mock 会话页实测）： <!-- task-90 -->

| 轴 | 读数 | 结论 |
| --- | --- | --- |
| 页面级 `documentElement.scrollWidth` | 1270 ≤ `innerWidth` 1280 | **无横向溢出，满足判据** |
| 单个元素 `getBoundingClientRect().right` | 最大 3059（`PRE.shiki` 内层 `code`/`span.line`） | 元素出视口，但**被裁剪祖先吸收**，不升级为页面溢出 |

三档实测全是这个形状：页面级溢出 **全 false**，而「出视口元素」有 53–77 个。**同一个读数既能读成「无缺陷」也能读成「77 处溢出」，差别全在口径。**

**例外通道（不判溢出，登记为「已裁剪」）**：

| 通道 | 判据 | 说明 |
| --- | --- | --- |
| `PRE.shiki` 内层（`code` / `span.line`） | 存在 `overflow-x: auto` 祖先且该祖先 `scrollWidth > clientWidth` | 代码块横向滚动 = 标准交互（GitHub / IDE 同形）；`white-space: pre` 是代码语义要求，**不得**为消「溢出」改成 `pre-wrap`（行号与折行会错位 = 破坏语义） |
| 任意 `overflow-x: auto / hidden / scroll` 容器的子元素 | 同上 | 表格、长路径、时间线等宽内容一律同形 |

**探针（判据的执行者，不是可选项）**：`internal/A03-xihe/scripts/check-ui-overflow.mjs`

```bash
# 一条命令证明判据两侧都能读：不需要起任何服务
node internal/A03-xihe/scripts/check-ui-overflow.mjs --fixtures
```

它必须报三件 —— **只报元素数会把设计行为报成缺陷**：

1. `docW` / `winW`（判据 ① 的原始读数）
2. 每个出视口元素的**最近裁剪祖先**（tag + computed `overflow-x` + 该祖先是否真能滚）
3. **无裁剪祖先的元素数**（**只有这个数才是真缺陷候选**）

四份夹具两两成对，证明例外条款真的在起作用、不是「一起放过」：

| 夹具 | 预期 | 证明什么 | 实测（1280×800） |
| --- | --- | --- | --- |
| `fixture-a-unclipped`（`w-[2000px]` 块 + 无裁剪容器） | **RED** | 探针**会红** | docW 2000 > winW 1280；unclipped 1；exit 1 |
| `fixture-b-clipped`（同一块塞进 `overflow-x:auto`） | **GREEN** | 例外条款**真生效** | docW 1280；出视口仍 1 个，但被 `DIV[auto]` 吸收 ⇒ unclipped 0；exit 0 |
| `fixture-c-shiki-like`（`PRE.shiki` + 314 字符长行） | **GREEN** | 设计行为不被误判 | docW 1280；出视口 2 个全在 `PRE.shiki[auto]` ⇒ unclipped 0 |
| `fixture-d-shiki-plus-unclipped`（shiki **在场** + 另有 2000px 无裁剪块） | **RED** | 例外**不是免死金牌** | docW 2000；unclipped 1 ⇒ 仅因页面上有 PRE 就放过整页会被这条抓住 |

**探针自己也会被变异验证**：把 `fixture-b` 容器的 `overflow-x: auto` 删掉（单行 `edit`），同一份夹具立刻从 GREEN 变 **RED**（exit 1），还原后 sha256 逐字节相同 —— 即「绿」不是恒真的。
    这就是该裁定要的东西：**有机器判据才配进文档；没有探针的口径一年后就是「文档说不能溢出、实际没人测」。** <!-- D-1767 -->

### 11.1 真机证据必须同批过审阅（register §四 第 5 条）
> 依据：task-24

**构成边界**：「真机证据」= 任何以「已验」为验收依据的产物 —— E2E 截图、真机 run 截图、探针读数报告、交付图。「过审阅」= **同一批**里对这批截图按本节六维（A–F）
    中的**至少四维**各给一条结论（维名 + 判据 + 读数或截图路径 + 分档）。**不构成证据**：只有图没有结论的截图目录、只有 `probe-readings.json` 没有判词的读数、UI 单测绿（单测不是真机）、
    拿历史批次的审阅结论顶替当批、文档里一句「看起来修好了」。

**度量方式（可复算）**：每份真机证据在自己的 evidence 目录落 `README.md`，审阅结论写成**行级记录** —— 每行含「维（A–F 中的一个或组合）+ 现象（判据原文）+ 读数（截图或探针路径）+
    分档（P0/P1/P2/OK）」，**行数 ≥ 4**。复算：

```bash
# 审阅结论行数（期望 >= 4）：每行必须带分档 token
grep -cE "^\|.*\| (P0|P1|P2|OK) \|" internal/A03-xihe/evidence/<批次>/README.md
```

**反例锚点（判据必须能红，否则是装饰）**：只交 `shots/` 目录、`README.md` 里没有带分档的审阅行 ⇒ **判红（证据不完整）**；审阅行引用的截图路径属于别的批次 ⇒ 判红。做对的样本：
    `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` —— §1 缺陷清单每行带「分档 + 维 + 页面 + 现象 + 读数」（如上式实测匹配 ≥ 4 行），§2 逐条给读数，`probe.mjs` 可复算，
    截图在 `shots/`。反面教训：该任务之前的多批真机截图**没有过审阅**，四条缺陷（顶栏两行 / 提示各占一行 / 抄送找不到 / 输入框第二套方框）全靠用户看图指出 —— 这就是本条存在的原因。 <!--
    task-38 -->

**分档**：**P0 阻断**（点不动 / 数据矛盾 / 路径不可达）· **P1 明显**（层级、一致性、无障碍 AA 违例）· **P2 打磨**（间距、字重、微差）。P0/P1 一律转卡，P2 攒批。

**经验回流（这条是本节存在的理由）**：审阅发现的问题按两类分流 ——
```
① 判据没写清 ⇒ 回写本节（加判据/反例），下一批就不会再犯；
② 实现偏离判据 ⇒ 转卡修代码，不把「写在文档里」当修好。
每批审阅只留「新判据 + 新反例」，截图存证不堆进文档（图放 .tmp/<批次>/，报告给路径）。
```

**来源（2026-11-11 核对）**：Nielsen Norman Group《10 Usability Heuristics》（条目名已抓取核对）· W3C WCAG 2.2 Quick Reference · Apple Human Interface Guidelines · Material 3 · IBM Carbon ·
    Refactoring UI。详见 `DEV-012-ui-ux-references`。

## 12. 动效判据（2026-11-18 用户裁定，与 §10 同构）

> **这一节为什么存在**：用户问「UI 是不是都是静态的、运行中之类的 UI 该不该有动效」，实测答案是「**不是静态的**（88 处动画应用点），但**没有一条判据管它**」—— 本文件此前 grep
    `动效|动画|transition` 只命中 §6 的一行（导航面板折叠），而配色已有完整的 L0–L4 预算 ⇒ **88 处是各人各写**。本节按 §10 的结构补齐：先答用途，再给预算阶梯与状态矩阵，
    最后给机器判据与已知局限。
>
> 逐处盘点（**A 该留 77 / B 该改 4 / C 该删 1 / D 不一致 6 = 88**）见 **跨仓路径** `internal/A03-xihe/evidence/2026-11-18-motion-audit/README.md`（ONE 工作区私有层，不入本仓链接）；复算：
    `node internal/A03-xihe/evidence/2026-11-18-motion-audit/motion-inventory.mjs`（退出码 0 = 四类之和 == 实测总数）。

### 12.1 动效只许表达两件事（用途）

动效的合法用途只有两个，第三条起一律不许：

| 用途 | 例子 | 判据（停掉动效后） |
| --- | --- | --- |
| **状态变化** | 加载中、提交中、进行中、开/关、上传中 | 用户会**漏掉「还在进行」** |
| **注意力引导** | 新内容进场、滚动边界渐隐、焦点转移 | 用户会**漏掉「出现了 / 位置变了」** |

**装饰性动效一律不许** —— 发光、装饰性呼吸边框、图标无限旋转、卡片悬浮升起这类，**一律不加**。判定问题：**这个动效停下来时，用户会漏掉什么？答不出 ⇒ 删**（与 §10「会误操作才值得上色」同一句式）。

### 12.2 动效预算阶梯（M0–M3，与 §10 的 L0–L4 并排读）

| 层级 | 用途 | 允许的表现 | 每屏额度 |
| --- | --- | --- | --- |
| **M0 静止** | 无状态变化的元素 | **无动效**；hover / focus 只走 §10 的通道（浅底 / 2px 焦点环） | 不限 |
| **M1 状态** | 加载中、提交中、进行中 | 唯一允许的**循环**动效：转圈 / 骨架 / 行级呼吸（同屏同语义只许**一种**载体） | 不限，但**同屏并发循环动效 ≤ 3 处** |
| **M2 引导** | 新内容进场、抽屉与菜单开合、滚动边界 | **一次性**过渡（≤250ms）或滚动驱动遮罩 | 每屏 ≤ 1 |
| **M3 强调** | 不可逆确认、必须看到的转移 | 一次性突出，**最多 2 个周期后静止** | 每屏 ≤ 1 |

判定问题：**这个动效消失时，用户会漏掉什么？** 漏掉「还在进行」⇒ M1；漏掉「出现了 / 位置变了」⇒ M2；漏掉「会毁掉东西」⇒ M3；**答不出 ⇒ M0（不许加）**。

### 12.3 状态矩阵（每种状态只许用对应通道，不许用动效**本身**表达状态）

| 状态 | 允许的动效 | 禁止 |
| --- | --- | --- |
| 加载中（首次） | 形状**未知** ⇒ 骨架 pulse；形状**已知** ⇒ 转圈 + 文案 | 整块内容抖动、文字色轮播闪 |
| 提交中 | 按钮内 14–16px 转圈 + 按钮禁用；文案可同时切换（「保存」→「保存中」） | 按钮尺寸 / 位置变化、文案消失、整键 opacity 呼吸 |
| 进行中（长任务 >1s） | **行级低频呼吸**，载体只能是**非文字、非图标**表面（边框 / 底色）+ **保留转圈** | 放大图标代替权重、opacity 呼吸压文字、整行快速闪烁 |
| 完成 / 失败 | **0ms 切换**：文字 + 图标 + 颜色一次到位 | 补过渡、淡出残留、完成时再来一次高亮脉冲 |
| hover / focus | 只走 §10（浅底 / 焦点环），**不加动效** | hover 触发放大、位移、发光 |
| 空态 / 错误态 | 无动效 | 无限脉冲当装饰（**空态脉冲 = 让人以为还在加载**） |
| 已完成的历史区域 | 无动效 | 回滚时滚动驱动动画**反复重放** |

**两条「不许用动效表达状态」的硬话**：

1. **状态档位必须由文字 + 图标 + 颜色表达，动效只是放大器**。只有动效 ⇒ 色觉障碍与动效敏感用户都读不到状态（WCAG 1.4.1 / 2.3.3）。
2. **`prefers-reduced-motion` 下状态必须仍然可辨**：动效关掉后，状态面不许退化成「与相邻态无差别」（§12.7）。

### 12.4 时长与缓动只有这 5 档（禁止任意值）

| 档 | 取值 | 缓动 | 用在哪 | 现状取值出处（2026-11-18 实测） |
| --- | --- | --- | --- | --- |
| **T0 即时** | 80–120ms | `ease` / `ease-out` | overlay、菜单、tooltip 进 / 出场 | vendor 15 处 `animate-in/out` 里 **12 处显式 `duration-100`**（覆盖 `animate-in/out` 的 150ms 默认）；`SheetContent` 与 `DialogScrollContent` 用 `duration-200`（归 T1，抽屉属结构变化）；`TooltipContent` 走 150ms 默认（**未定档，存量偏差**，见盘点报告 §7） |
| **T1 结构** | 180–250ms | `ease-out` | 抽屉、accordion、面板开合 | `animate-accordion-down/up` = **0.2s**（`tw-animate-css` 的 `--animate-accordion-*`）；`BaseModal` 0.2s |
| **T2 强调** | 300–400ms | `ease-out` | 一次性提示（**新增须在本节登记**） | 当前 **0 处** |
| **R1 循环·转圈** | 1s | `linear` | 加载 / 提交（`animate-spin`） | Tailwind 默认 1s |
| **R2 循环·呼吸** | 1.6–2.4s | `ease-in-out` | 进行中的行级呼吸（§12.3） | 当前**无实现**；新增须落此档 —— `animate-pulse`（2s / opacity 0.5）**不符合**，见 §12.5 |

**禁项（新增代码一律不许；存量在盘点报告 §7 登记）**：

- **任意值** `duration-[…]` / `ease-[…]` / `animate-[…]`：实测 `duration-[` **0 处**、`animate-[` **0 处**、`ease-[` **2 处**（同一行 vendor `MessageScrollerButton.vue:61`）⇒ **产品面必须保持 0**。
- **`transition: all` / `transition-all`**：只许**具名属性**（`transition-colors` / `transition-[opacity,transform]`）。实测 9 处（vendor 为主）+ 1 处 CSS（`BaseModal.vue:186-190`），登记为存量。
- **时长 / 缓动不得写在组件里**：新增档位先改本节表格，再改代码。

**机器判据（可跑，2026-11-18 读数即基线；2026-11-19 纠计量口径，判据未放宽）**：

```bash
cd A03-xihe/packages/ui/src
grep -ro 'duration-\[[^]]*\]' --include=*.vue --include=*.css . | wc -l   # 基线 0
grep -ro 'animate-\[[^]]*\]'  --include=*.vue --include=*.css . | wc -l   # 基线 0
grep -ro 'ease-\[[^]]*\]'     --include=*.vue --include=*.css . | wc -l   # 基线 2（vendor 同一行 2 处，逐条登记）
```

口径：**按出现次数计**——`grep -o` 让每个匹配单独成行，`wc -l` 才是次数。旧写法 `grep -rn … | wc -l` 数的是
**行**，同一行里两个任意值会读成 1，与上方散文和盘点报告 §7 的「2 处」自相矛盾（该任务实测纠口径）。 <!-- task-25 -->
执行者：`node internal/A03-xihe/scripts/check-motion-arbitrary-values.mjs`（ONE 仓、只读、~0.2 s）——
命中即 exit 1 并点名 `file:line`；面另含 `.ts`、注释不计；豁免必须**逐条 token 登记**且所在族登记在
`VENDOR.md` 族表（E1–E3，见该脚本文件头），**不许整目录放行**。

### 12.5 一通一义（同一视觉通道只承载一种语义）

§10 状态矩阵已把「**左侧 2px 指示条 + 浅底**」分配给 `selected`。⇒ **左侧 2px 竖条不得再用于「运行中 / 加载中 / 未读」** —— 同一屏里侧栏的选中态与聊天流的运行态会同时出现，
    用户只能读成「两个都被选中」。

同理 **`opacity` 呼吸只许作用在非文字、非图标表面**（`border` / `background`）。把 `animate-pulse` 打在含文字的整行或整键上，谷值会把文字 / 图标压到 50% 不透明度 ⇒
    **周期性更难读**（动效的目的相反），且 0.5 幅度 + 2s 周期已进入 WCAG 2.3.1「闪烁」的关注区。

### 12.6 禁止加动效的位置（硬清单）

| # | 位置 | 为什么禁 |
| --- | --- | --- |
| 1 | **消息气泡进出场** | 高频流 + 虚拟滚动：动画与滚动锚定抢同一帧，滚动中插入节点会被重排吞掉动画（表现为「闪一下」）；滚动本身已提供「位置变化」信息 |
| 2 | **状态文字本身**（「运行中」→「已完成」） | 必须 **0ms 切换**。加过渡会让用户**以为过渡还没结束**（状态本来就不更新时更坏，见 §12.8）；文字是信息不是装饰 |
| 3 | **已有 hover 浅底的位置** | §10 把 hover 定为 L2（只加浅底）。叠加动效 = 每次指针移动都触发重绘，且把 L2 抬成 L3 ⇒ 预算与通道双破 |
| 4 | **列表行进场 / 排序重排** | 虚拟滚动下「新行淡入」与「行被复用」无法区分，用户会看到已读过的行重新淡入 |
| 5 | **流式输出 / 日志 / 终端追加** | 每帧新增都带动画 = 闪烁源；这类内容的变化速率**本身就是**动效 |
| 6 | **完成态与历史区域** | 「完成」后再补高亮 / 脉冲 = 让人以为还有后续；历史区域回滚时滚动驱动动画会反复重放 |

> 卡面原列的 3 条候选（气泡进出场 / 状态文字 / hover 已有浅底）**全部保留**；第 4–6 条是同一判据在虚拟滚动与流式场景的推论（对应 `MessageItem` / `MessageScrollerViewport` 这类高频面）。

### 12.7 prefers-reduced-motion 是硬要求

**要求**：任何新增动效**必须落在已有多媒体查询的覆盖内**，不许新增第二套开关。

| 已有实现 | 覆盖范围 |
| --- | --- |
| `styles/main.css:253` | `*, *::before, *::after` 的 `animation-duration` / `transition-duration` 压到 `0.01ms !important`（覆盖全量） |
| `styles/shadcn-vue-tailwind.css:569` | `.shimmer` 显式 `animation: none` + `-webkit-text-fill-color: currentColor`（文字渐变回退实色） |

**新增动效 PR 必查**：

- [ ] `prefers-reduced-motion: reduce` 下**状态仍可辨**（加载中有文字、进行中有静态标识、完成态与进行态可区分）
- [ ] 没有把 `animation` 写在内联 style 或晚于 `main.css` 的 `!important` 规则里（那会绕过全局覆盖）
- [ ] 循环动效在 reduce 下**静止而不是相位抖动**（见下「已知缺口」）

**已知缺口（2026-11-18 实测，`[源码]` 硬事实）**：现行全局覆盖只写 `animation-duration`，**缺 `animation-iteration-count: 1`**（主流 reset 是两者成对）。后果：`infinite` 动画仍在无限循环、
    周期被压到 0.01ms ⇒ 浏览器每帧采到近似随机相位，期望的「静止」可能表现为**抖动**。修法二选一：补 `animation-iteration-count: 1 !important`，或对 `animate-spin` 族加
    `motion-reduce:animate-none`（63 处，宜用全局规则）。**视觉后果待浏览器实测**（本节只落源码读数）。

### 12.8 动效不能掩盖 bug（硬约束；F1 / F2 实证）

**已确认事实**：`F1` / `F2` 是**状态根本不更新** —— `e2e-1` 实测运行中锚点 25s 不变化（不是动效问题，是状态事实问题）。

⇒ **给一个不更新的状态加动画，等于用动效掩盖缺陷**：用户看到转圈 / 呼吸会读成「系统正在推进」，而真相是界面已经停了；排查时这类动效还会让人误判「链路是活的」。

**顺序写死，不许倒置**：

1. 先修**状态事实**（状态真的会 running → completed / failed）；
2. 再谈**动效表达**（该不该呼吸、权重多大）。

**PR 判据**：动效变更的 PR **不得**同时充当「状态不更新」的绕过手段 —— 若评审发现「加动效是为了让界面看起来在动」，拒收并转成状态缺陷卡。

### 12.9 判据的执行者与已知局限

- **执行者**：`internal/A03-xihe/evidence/2026-11-18-motion-audit/motion-inventory.mjs`（枚举 → 具名规则判定 → 断言「四类之和 == 实测总数」，**退出码即判据**）。**改本节判据必须同批改它**，
  否则本节又是一份没人验的文档（同该裁定）。 <!-- D-1767 -->
- **已知局限（照实写，否则下次被当缺陷）**：
  1. 盘点口径是**应用点**，不是「视觉上可见的动效数」：虚拟滚动里同一元素复用会让一处代码产生多次可见动画。
  2. `transition` / `<Transition>` 只在盘点报告旁证层登记，未逐处归类（体量更大，且一半在 vendor）。
  3. vendor 侧（`src/components/ui/**`）**只判不修**：文件头要求与上游字节对齐 ⇒ 不一致要靠改 in-house 侧，或同批改 vendor 并留记录。


## 13. 顶栏 chrome 与输入域视觉权重（2026-11-19 用户裁定）
> 依据：task-38

> 来源：用户在真机截图上指出四条 —— 顶栏两行、提示各占一行、抄送找不到、输入框随光标出现第二套方框。
> 这四条此前**没有任何判据覆盖**（`DEV-010`/`DEV-011` 全文 grep「顶栏|一行|单行|两行|导航」为空），所以自审查不出来。
> 本节把它们落成**带度量方式**的判据（该裁定：判据不写度量方式 = 等于没写）。 <!-- D-1871 -->

### 13.1 顶栏单行

**构成边界（先划边界 —— 这条比数值重要，2026-11-19 用户裁定）**：

- **顶栏 = `workspace-secondary-nav` 一条带**，承载「页面导航 + 面板开关」。
- **`workspace-container-tabs` 属容器页签行**（主栏容器自己的 chrome）**，明确不属于顶栏**（用户原话：「容器标签页仍然是容器的，不是顶栏组件的」）。此前「说了好多次 1 行却落不了地」
  的根因就是这条边界没定义：读「一行」的人无法判断要不要动容器页签，于是全部停在原地。
- **`workspace-toolbar` 不是顶栏的一部分**：它是工作台（主栏容器内）的工具带，桌面态**不得成带**。

**判据**：桌面态（≥ `md`）顶栏**只有一条**，即 `workspace-secondary-nav`；六个面板开关（files / code / changes / monitor / members / delegation）落在这条带的 x 区间内。

**度量方式**（1920×1080 真机，`getBoundingClientRect()`；不许肉眼说「看起来是一行」）：

| 元素 | 要求 |
| --- | --- |
| `[data-testid="workspace-secondary-nav"]` | `height == 32`（`h-8`）；y 与页面顶部对齐 |
| `[data-testid="workspace-secondary-nav-actions"]` | 存在且 `width > 0`，其 rect 的 x 区间**落在 nav 带的 x 区间内** |
| `[data-testid="workspace-toolbar"]` | 桌面态 `height == 0` **或不存在**；移动态仍渲染（窄屏唯一页面入口，见 `WorkspaceToolbar.vue` 的 C3 护栏注释，不许删） |
| 顶栏带计数 | 页面上方 y<40 区间内**只有一条**承载导航 + 面板开关的带 |

**实现约束**：面板开关簇用 Vue 核心 `<Teleport to="#workspace-nav-actions">` 搬进 nav 行右端 —— **props / emits / testid 一律不变**；**不得**为合并把 workbench 的 6 组 props + 6 组 emits
    上提到壳层（那会把一张视觉卡变成结构重构）。

**反例锚点（判据必须能红，否则是装饰）**：把面板开关放回 `workspace-toolbar` 那条工作台工具带 ⇒ 上述「nav-actions 存在且落在 nav 带 x 区间内」与「toolbar 桌面不成带」两条**必须同时判红**。

真实读数：`internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` §F-1 表 —— 1366×768 实测会话页 `workspace-secondary-nav` y0–32（h=32）+ `workspace-toolbar` y32–72（**h=40**）+
    容器页签 32 = **3 条带 / 104px**，其余 5 页只有 1 条 32px；复算 `node internal/A03-xihe/evidence/2026-11-19-ui-live-review/probe.mjs`，原始读数在同目录 `probe-readings.json`。

**静态守卫尚未存在（照实写）**：本条此前引用的 `packages/ui/src/features/workspace/__tests__/TopBarSingleRow.spec.ts` **在仓内不存在** —— 2026-11-19 该任务用
    `find A03-xihe/packages/ui/src -name "*TopBar*"` 与全仓 grep 核实均 0 命中；真实的挂载点是 `WorkspaceWorkbench.vue:1228` 的 `id="workspace-nav-actions"`（在容器页签行的 `#actions` 槽里，
    `:1209`）—— 该任务（该裁定 rev7）把它从 `WorkspaceSecondaryNav.vue:68` 与 `WorkspaceToolbar.vue:314` 迁出，这两处现在只剩迁移说明（`WorkspaceSecondaryNav.vue:63-64`、
    `WorkspaceToolbar.vue:52`）。⇒ 本条判红目前只能靠真机读数，别把不存在的单测当已有守卫。 <!-- task-24 task-118 D-1907 -->

### 13.2 输入域三级视觉权重

**构成边界**：本节说的「输入域」= **同一屏内**用户可直接输入的字段面 —— 主输入容器（composer 消息正文 textarea 的外框）、辅助字段行容器（发送 TO / 抄送 CC / 代发身份）、行内可点件（chips、
    `+ 抄送` 胶囊）。**不属于**本节：消息正文与已发送历史（只读）、dock 面板与设置页表单（与 composer 不同屏，各自屏内另判）、tooltip 浮层内的控件（浮层自带层级）。判「三级」
    看**同一屏的相对权重**，不看单件样式：主输入只能有**一个**一级框，任何辅助行都不得升成一级。

**判据**：同一屏内的输入域**不得同权重全包** —— 什么都重要 = 什么都不重要。三级形态与适用：

| 级 | 形态 | 适用 | 实现锚点 |
| --- | --- | --- | --- |
| **一级 · 全包** | 完整 `border` + 圆角 | 主输入区（用户真正打字的那一个：消息正文 textarea 容器） | `InputArea.vue` composer 容器 |
| **二级 · 仅淡下边框** | `border-b`（淡色），**无**侧/上边框、**无**圆角框 | 辅助字段：发送 TO / 抄送 CC / 代发身份 | `RecipientField.vue` 行容器 |
| **三级 · 仅阴影** | 无 `border`，靠 `shadow-*` 建立可点面 | 行内可点件：chips、胶囊按钮（`+ 抄送`） | `RecipientField` chip、`cc-expand` |

**为什么 vendor 默认不满足**（AGENTS 硬规则要求的答案，不许跳过）：`components/ui/input/Input.vue` 基类是 `rounded-lg border … h-8` ⇒ **vendor 本身就是一级全包**。composer
    的辅助字段是「label + chips + 输入」的一行内联形态；套 vendor Input 等于把 32px 实心框塞进每一行，**与主输入区同权重**，正是本节禁止的形态。⇒ 二级是设计系统里**新增**的形态，**只许在
    composer 这几个字段上局部实现**；**禁止**给全站 `Input.vue` 加 `secondary` 变体（那会变成一个没人管的全局开关）。

**依据**：信息层级 —— 辅助字段不该与主输入区同权重。**不是**「看起来更轻」。

**度量方式**：真机取 `getComputedStyle` 三处读数 —— 主输入容器 `borderTopWidth == 1px` 且 `borderTopLeftRadius` > 0；TO/CC/代发行容器 `borderTopWidth == 0` 且 `borderBottomWidth` ≥ 1px；chip
    `borderTopWidth == 0` 且 `boxShadow != "none"`。

**反例锚点（判据必须能红，否则是装饰）**：把 TO / CC / 代发身份行换成 vendor `components/ui/input/Input.vue`（基类 `rounded-lg border … h-8`）⇒ 度量里「TO/CC 行容器 `borderTopWidth == 0`」
    变成 `1px`，行内可点件也不再是唯一的三级形态 ⇒ **必须判红**。真实读数：`internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` §F-2 —— 修前 composer 整体高 **222px**、进输入框前
    4 行 88px；辅助行一旦升成一级框，占屏会同步涨，这两条要同批看。

### 13.3 焦点指示只许一套

**构成边界**：「焦点指示」= **键盘 Tab 落到元素、settle 之后的**可见环，来源只有两种 —— `@layer base` 的全局 `*:focus-visible { outline }`（`main.css:247`）与组件自带的
    `focus-visible:ring-*`（含 `shadow-*` 工具类铺出来的环层）。**不属于**焦点指示：hover 态、`shadow-sm` 这类投影层、alpha 为 0 的透明占位层、鼠标点击后的
    `:focus`（`matches(":focus-visible")` 为 false，读到的不是键盘态）。「一套」= 有效环层 + 有效 `outline` 层**合计 ≤ 1**；内外层按**盒子归属**判：外层是包住可聚焦子元素的那个框，
    指示由它画，内层不得自绘。

**判据**：任一可聚焦元素在同一时刻**只许有一套**焦点视觉。嵌套形态（外层容器 + 内层 `input`/`textarea`/contenteditable）里，焦点指示**由外层画**；内层**不得**自绘 `box-shadow` 环，
    也**不得**保留 UA / 全局 `outline`。

**根因（实测，别再走错方向）**：composer「随光标出现的矩形方框」**不是** UA outline —— 内层 `outline-style` 实测已是 `none`；是内层 textarea 自己画了
    `box-shadow … oklab(0.205 0 0 / 0.5) 0 0 0 3px`，而外层容器是 `1px oklch(0.922 0 0)` 淡边框 ⇒ **两套框，颜色与宽度都不一致**。
`--ring` / `--sidebar-ring` = `var(--primary)` 是**刻意偏离官方 shadcn 色值**的定制（`m2-impl.md:26/48`）；**不得**为了「diff 更干净 / 贴近上游」把这两行换回官方 `oklch(0.708 0 0)` ——
    **那不是清理，是功能回退**。

**度量方式**（键盘路径纪律见 §焦点态取证纪律，脚本 `focus()` 不算）：Tab 到目标后**先 settle 再读数**，然后读 `getComputedStyle`。

> **settle 是硬前置（2026-11-19 实测踩坑）**：焦点环带 `transition-shadow` 时，按下 Tab 后**立刻**读 `getComputedStyle` 取到的是**动画起始值** —— 环层的 alpha 还是 0（实测同一元素：即刻读
    `oklab(0 0 0 / 0) 0px 0px 0px 0px`，400ms 后 `oklab(0.205 0 0 / 0.5) 0px 0px 0px 2px`）。
> 后果是**系统性假阴**：有环被读成没环，「焦点指示缺失」读不出来。
> ⇒ **判据**：任何 `doubles` 读数（含 `doubles = 0`）必须同时给出**每站 settle 时长**，否则该 0 不算数；settle 下限 **220ms**（> vendor 默认 150ms 过渡）。本仓实测用的是 220ms。

> **第五项必填：「在哪些层读」（级联会补位，该裁定②）** —— 焦点视觉类改动**必须量结算后的最终 `outline` / `box-shadow`**， <!-- D-1880 -->
> 不许只看自己删掉的那条声明。两个已实测的反例：
>
> 1. **删 utility ⇒ base 层补位**：只删 vendor `TabsTrigger` 的 `focus-visible:outline-1 outline-ring`，
>    结果 `@layer base` 的全局 `*:focus-visible { outline: 2px solid var(--ring) }` 立刻补位，
>    `workspace-container-tab-main-*` 仍是真双层（`outline solid/2px` + 环 3px）；补 `focus-visible:outline-none` 才归零。
> 2. **同一个 Δ 由两层叠加**：composer 列与消息列左边界差 131px，第一层是 `mx-auto max-w-4xl` 居中
>    （(1158−896)/2 = 131），去掉居中后仍剩 **16px** —— 第二层是 composer 外框的 `px-4`（消息滚动面 `padding-left: 0`）。
>    只改一层就报「已修好」会把 16px 的残差当抖动。
>
> ⇒ **判据**：读数必须写明「量的是哪一层元素的盒子」（含 `padding` 与定位上下文），且**同一量要给出至少两层的对照**
> （自己这层 + 父/子一层），否则无法区分「修好了」与「被级联补位了」。
>
> **绘制层必须先定，两个属性都读（该任务实测踩坑）**：焦点环可能由 `@layer base` 的全局 `*:focus-visible { outline }`（`main.css:247`）画，也可能由组件自带的 `focus-visible:ring-*` utility
    画。读数必须**同时**给出 `outline` / `outlineStyle` 与 `boxShadow` / `--tw-ring-shadow`，并写明该面的环由哪条规则画。 <!-- task-75 -->
> 实测反例：折叠区「技术详情」触发器**没有** ring utility ⇒ `boxShadow` 恒 `none`、`--tw-ring-shadow` 恒 `0 0 #0000`，而环真实存在（`outline: 2px solid`）。**只读 `box-shadow` 会把「有环」
    判成「无环」** —— 已经发生过一次：两张交付图配着一行 `boxShadow=none` 的读数。
> **真不可见的样本是双 `none`**：`styles/dockview-theme.css:32` 记录 dockview 区域内 `outline-style:none` **且** `box-shadow:none`，那才叫焦点不可见。

1. **内层**：`outlineStyle == "none"` **且** `boxShadow == "none"`；
2. **外层**：`boxShadow` 含环**或** `outlineStyle != "none"`，二者**只取其一**；
3. **全仓扫**：键盘遍历每个 tab stop，把 `boxShadow` **逐层拆开**后再判 —— **环层** ⇔ `inset == false && offsetX == 0 && offsetY == 0 && blur == 0 && spread > 0` **且该层颜色 alpha > 0**；
    **投影层** ⇔ `blur > 0` 或 `offset ≠ 0`；alpha 为 0 的层是**透明占位**（vendor 的 `shadow-*` 工具类一次铺 5 层，多数透明），必须剔除。**双指示 ⇔ 存在有效环层 且
    `outlineStyle != "none" && parseFloat(outlineWidth) >= 1`**。
    字面式 `boxShadow != "none"` **不可当判据**（2026-11-19 独立复跑实测：**假阳 2 / 假阴 4**）—— 它把 `dock-tab-files`（5 层全透明，实际只有一套 outline）与
    `message-search-toggle`（`shadow-sm` 投影，焦点语言与它无关）记成缺陷，同时漏掉 4 个真双指示的 rail 按钮。
    **用修正式重扫的存量**：4 处 `global-rail-menu-*`（workbench / org-members / resources / settings —— `outline 2px solid` + `ring 2px` 实色环）与页签 `outline-1` + `ring-3` 并存（vendor
    `components/ui/tabs/TabsTrigger.vue:20`）。两处已同批修掉：rail 补 `focus-visible:outline-none`，vendor 删 `focus-visible:outline-1 focus-visible:outline-ring`（保留
    `border-ring + ring-3` = 本仓通用焦点语言），改后复跑为 0。

**反例锚点（判据必须能红，否则是装饰）**：把内层 textarea 自绘的 `box-shadow … 0 0 0 3px` 环放回去（回到 2026-11-19 修前）⇒ 外层 `1px` 淡边框 + 内层 `3px` 环 = 双指示，第 1 条「内层
    `boxShadow == "none"`」**必须判红**。已有真实读数：`internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` §F-4 —— 同屏 **4 套焦点语言 + 4 处双指示**（`chat-input` inner 环 3px
    `oklab(0.205 0 0 / 0.5)`；`InputArea.vue:2176` 的 `focus-visible:ring-3`、`RecipientField.vue:225` 的 `focus-visible:ring-1`，rails 与页签另两套）。第二条反例是**判据本身写错**：用字面式
    `boxShadow != "none"` 判会得到假阳 2 / 假阴 4（见本节上条实测）⇒ 红了也不能证明修好。

### 13.4 提示语不得整幅占行

**构成边界**：「整幅占行的提示语」= **常驻 chrome 里、每个字段一条、独占一整行**的说明段落（`composer-*-hint` 这类）—— 三个特征要同时成立：常驻、每字段一条、占满一行。**不属**本节：一次性
    `role="status"` 通知（可关闭、非长期 chrome）、缺控件时的解释句（`composer-workspace-less-hint`，该任务 F-A：独立会话少了两栏**必须说出来**）、空态与错误文案（§11 A 维）、tooltip
    浮层本身。**一处改动四个面**：提示语从成行改成 tooltip，等于同时动了文案来源、键盘路径、动效档与 AT 可读性，四条必须一起核。 <!-- task-547 -->

**判据**：字段说明**长期占一整行**的形态废止 —— 收进 tooltip（栈内 `components/ui/tooltip/*`，reka-ui 原语，**禁止手搓**），并四条同时成立：

1. **键盘可达**：焦点即显示，不得只 hover；
2. **文案单一来源**：仍在 `src/i18n/index.ts`，不得硬编码进组件；
3. **动效档**：按 §12.4 **T0 即时 80–120ms / `ease`|`ease-out`**，不得自造时长；
4. **AT 可读**：说明文本必须在 DOM 里常驻（`sr-only`），不得只在浮层打开时存在。

**例外（照实登记，不是放宽判据）**：`composer-workspace-less-hint`（该任务 F-A：独立会话少了两栏**必须说出来**）与一次性 `role="status"` 提示（`chat-to-empty-hint`、
    `compose-deeplink-unsat-hint`：带关闭按钮、非长期 chrome）**保持成行**。 <!-- task-547 -->

**度量方式**：真机 Tab 到 `composer-*-hint-trigger` ⇒ `[data-testid="composer-*-hint"]` 的 `getBoundingClientRect().height > 0`；且 composer 区常驻说明段落计数（`.space-y-1.5 > p` 中
    `[data-testid*="hint"]` 者）为 **0**。

**反例锚点（判据必须能红，否则是装饰）**：把任一 `composer-*-hint` 从 tooltip 还原成常驻 `<p>`（外层仍挂 `.space-y-1.5`）⇒「composer 区常驻说明段落计数」从 **0** 变 **1** ⇒ **必须判红**。
    真实读数：`internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` §F-2（修前 composer 高 **222px**、进输入框前 4 行提示各占一行 = **88px**）；§F-5（`/resources/knowledge`
    整页工程工作日志）则是**判据适用面的反例** —— 本条度量式绑在 `.space-y-1.5 > p[data-testid*="hint"]` 上时只覆盖 composer，40 行外的成行段落测不到，「没红」不等于「没问题」。

## 14. 面向用户的文案不得出现「审查者形态」的字符串

> 来源：该裁定二（2026-11-19，该任务）。**本节是判据，不是文风偏好。** <!-- D-1879 task-47 -->

**判据**：用户能读到的正文里**不得出现**下列形态 —— 类名、shell 命令、契约/规范文件名、`文件:行号`、接口路径、权限原子与枚举常量、内部票号，以及把内部黑话（「读面」「契约」）当正文用。

**为什么用「形态」而不是枚举具体词**：此前这类判据枚举的是「坏字段名」，而实际泄露的是**形态**。该任务实测同一页同时泄露类名、`grep` 命令、`openapi.yaml`、`lib/legacyRoutes.ts:34` 与
    `/api/v1/rag/*` —— **没有一条在预先枚举的清单里** ⇒ **枚举永远追不上新形态**（该任务主结论）。 <!-- task-47 task-39 -->

**类别错误（这是本条真正的成因）**：**可核验性属于测试面与证据面，不属于文案面。** 文案是给用户读的；「这条结论怎么验」是审查者读的。把审查者的验证义务写进用户正文，
    等于要求每个面向用户的句子自带出处 ⇒ **产物必然长成工程工作日志**，而且**测试会主动维持这个畸形**（该任务的 spec 曾断言 `toContain("怎么核")` / `toContain("CP")`，
    改文案不改断言会让下一个人把文案改回去）。 <!-- task-47 -->

### 14.1 度量方式（五必填： 扩的第五项，/ 裁定三）
> 依据：D-1880 · D-1876 · D-1879

| 必填项 | 本条的取值 |
| --- | --- |
| **量什么** | 渲染文本过 9 条正则的命中数，**命中项与命中串都要点名** |
| **在哪量** | 两把轴：① `document.querySelector("main").innerText`（判红轴，老账不变）；② `document.body` 直接子层里**不含 `main`** 的每棵子树（portal 族）逐块取 `innerText`，**每块带身份**（默认只报不判红，`--portals-enforce` 才并账）。取文根优先级 `main` → 面声明的 `container` → `body` 兜底，**实际用了哪一把必须落进读数**：`/members` 早期没有 `<main>`（该任务起页面根就是 `main`：`src/features/org-members/pages/OrgMembersView.vue:65`，`:54-57` 的注释记着「旧说法已过期」），旧版静默落 body，2937 字符里混着整条导航 chrome，报告却只写字符数。**不用 `textContent`** —— 它把 `sr-only`、`display:none` 子树与脚本串一起吞进来 ⇒ 假阳  <!-- task-81 --> |
| **在哪些层读** | ① **渲染文本层 = 唯一判据层**；② 组件源码层（`t()` 键引用完整性，归 `lint:i18n`）；③ i18n 源层（**仅供定位，不作判据**）。**读数必须写明读的是哪一层** |
| **何时量** | 路由 `networkidle` 后 **+ 逐个展开 `role=tab`**；一次性 `role="status"` 与 toast **不计**（按设计是临时的） |
| **红的样子** | 逐条点名「面 / 正则名 / 命中串」，例：`条目 noDocList 命中「类名」形态：RagProxyController`。**必须能红**：该任务已做变异验证 —— 把 `RagProxyController` 注回正文，2 条断言转红、其余 6 绿。该任务再加**反例锚点** `--anchor`：把一条只在 portal 内可见的泄露串注入 body 级子树，判据两侧都钉 —— 改前（`main` 一把根）必须 0 命中（证盲区真实存在），改后（portal 轴）必须报出（证收敛）。「改后 0 命中」不算通过  <!-- task-47 task-75 --> |

盲区是**视口 + 交互两个条件**一起决定的（该任务实测）：同一段代码在 1920 与 390 下挂载位置不同（移动变更 Sheet 挂 `document.body`，桌面 dock 在 `main` 内），而 portal
    **只在被点开之后存在**。所以矩阵加三个可选字段： <!-- task-75 -->

| 字段 | 作用 | 实测读数 |
| --- | --- | --- |
| `viewport` | 该面单独换视口（整轮默认仍是 `1920x1080`） | 390 下 `#mobile-changes-sheet` 才出现 |
| `open` | 该面要先点哪些选择器才存在 | 无 `open` 步骤时，1920 与 390 两轮普查里 portal 块数**恒 0** —— 是门没把门点开，不是浮层不存在 |
| `container` | 该面无 `main` 时用自己的内容根（取文根第二档） | `/members` 落到 `[data-testid=`org-members-page`]`，不再混入导航 chrome |

⇒ **判据**：新增一个 portal / 浮层面，必须同时给 `viewport` + `open`（或 `container`）；只加取文根轴不加交互步骤 = 覆盖数为 0 的假覆盖。

### 14.2 正则白名单（唯一表达方式，禁枚举字符串）

```text
类名                [A-Z][A-Za-z]*(Controller|Service|Repository|Middleware)\b
命令                \bgrep\b
契约/规范文件名      \b(openapi|swagger)\.ya?ml\b
源码 文件:行号       \b[\w./-]+\.(ts|vue|java|yaml|yml|mjs|js|json):\d+
接口路径            \/api\/v1\/
权限原子/枚举常量    \b[A-Z][A-Z0-9]+(_[A-Z0-9]+)+\b
内部票号            \b[A-Z]-\d+\b
内部术语（读面）     读面 | \bread-face\b | \bread face\b   （i）
内部术语（契约）     契约 | \bcontracts?\b                  （i）
```

**后两条必须中英同形（该任务补，2026-11-19）**：原先只写中文 `读面` / `契约`，于是英文界面跑出来是**全 0** —— <!-- task-57 -->
那不是干净，是**判据不全造成的假绿**（`The read face returned none of these fields` 就在屏上，门看不见它）。
**一般形态**：判据按语言写、读数按语言量，两者不一致时**先怀疑判据**，不要把 0 当结论。
同一教训的另一半：`findLeaks()` 原先只补 `g` 旗标、丢掉 `i` —— 大小写不敏感的英文形态照样漏。
两侧（TS 正规来源 `src/lib/copyLeakPatterns.ts` 与 Node 门脚本）由 `src/lib/__tests__/copyLeakPatterns.spec.ts` 逐条对齐，**改一侧必红**。

**实现锚点**：`packages/ui/src/views/resources/__tests__/KnowledgeResourceView.spec.ts` 的 `LEAK_PATTERNS`（9 条）与两条负断言；机器门
    `packages/ui/scripts/check-copy-leak.mjs`（`report-only`，见该任务）。 <!-- task-51 -->

### 14.3 扫描矩阵必须落盘

扫描面 = **`route × tab/layer`**，格子清单**入库**（`matrix.json`）。**只扫路由默认态会漏**：该任务实测 `/resources/skills` 的默认层是「已迁到工作区设置」提示（渲染正文仅 66 字符），面板在
    `role=tab` 之后；据此误判「9 页里只有 1 页泄露」，展开 tab 后实际 **4 个面命中**。 <!-- task-47 -->

### 14.4 反例锚点（两个方向都要钉）
> 依据：D-1876

- **扫 i18n 源会假阳**：源级命中 66 行，绝大多数是**注释**与**已迁走/未挂载**的面。实证：从源里认到的 `MANAGE_PERSONAL_SKILLS` 与内部票号 `P-189-3`，**在任何已渲染页面上都没出现** ⇒
  **源级盘点 ≠ 渲染级证据**。
- **扫默认态会假阴**：见 §14.3。**仪器看不见 ≠ 不存在。**

### 14.5 例外（照实登记，不是放宽）

**用户主动展开**的技术细节不算违规：诊断面按 `packages/ui/AGENTS.md`「错误面：错误码 → 文案」的既有口径，把 `technicalDetail` 收进**默认折叠**的控件，并带入口标签说明它是技术细节。
    判据是「**用户读到的正文**」—— 折叠里的内容不是正文，但**必须让用户看得出那是技术细节**，不得混在正文里。

**豁免只给折叠内容 ⇒ 常在屏的错误码就是违规**（Lead 2026-11-19 裁 ②，总账 §十四 `fc327a318`）。实证一手：该任务的触发者在真栈首跑就判红格子 `session`（形态「权限原子/枚举常量」，样例
    `CHECKPOINT_UNAVAILABLE`，复跑归零）—— 那是变更面板**常在屏**的码，不是构建在途噪音。 <!-- task-58 -->
现口径：**两种诊断面收敛成一种** —— `code` 与 `technicalDetail` 一起进默认折叠区（`packages/ui/AGENTS.md` §错误面）。被否决的替代 = 给门加 DOM 面白名单：那会把 §14.1
    的**唯一判据层从渲染文本换成 DOM 轴**，为了少改几个 specs 把判据自己拆掉。
副作用（文案侧）：码进折叠区后「可见可复制」只在展开后成立 ⇒ 凡要求用户「提供错误码」的文案必须同时给出动作（展开「技术详情」）；`errors.unknownCode` 中英两侧已同批改。

### 14.6 有些格子门跑不到 —— 必须显式标出来
> 依据：task-57

「资源详情 › 实例层 › 接口没返回这几个字段」这段文案，**只在 wire 少键时才渲染**。真栈上实例层三个列表全空（`credentials` 0 行、`agent-principals` 0 行、`mcp` **404**），门到不了那一格 ⇒ 由
    mock 车道 spec 覆盖（`e2e/mock/resource-detail.spec.ts`）。

矩阵里这类格子标 `via: "mock"`，门打印 **`MOCK …（门未扫，由 <spec> 覆盖）`并跳过**：

- **不许静默略过** —— 静默会让「覆盖 12 面」变成假话；
- **不许打印「命中 0 / 0 字符」** —— 那读起来像「扫过且干净」。门根本没扫它，读数就必须不是 0。

这一条是 §14.4「仪器看不见 ≠ 不存在」的**对偶**：**仪器扫到 0 也不等于扫过了**。

### 14.7 文案出处不得取自模型自述（ 提出，Lead 2026-11-19 批准入总账 F-24）
> 依据：task-59

**判据**：写进产品文案的**事实性说法**（界面做了什么、覆盖了什么、为什么没结果），出处必须是**仪器读数** —— 同轮的 CP 日志 / API 响应 / 渲染文本 / durable 记录。**不得取自模型对自己行为的自述。**

这不是该裁定的比喻，是它的**新形态**：以前是「我们替模型推定」，这次是**直接把模型的话当仪器读数**。一手实证（同轮内对照，该任务）：CP 对该 run 记 **`tools=0`**、durable 记录只有 USER +
    ASSISTANT 两条，而模型 `reasoning` 列出「workspace file tools, git, team tasks」这份**不存在的**工具清单。按自述写文案，就会产出「检索未命中你的工作区文件」这类句子 ——
    **把一件根本没做的事写成做过，还顺手给用户一个错误的下一步**。 <!-- D-1879 task-59 -->

**可操作判据（三步，第二人能复算）**：

1. 文案里每个**动作 / 能力**名词（「检索」「读取工作区」「调用工具」），都要指到**同一轮**的一条仪器记录（CP 日志行 / 响应字段 / `main.innerText` 片段）。指不到 ⇒ **不写**；
    也不许写「大概是覆盖了 X 和 Y」这种半成品猜测句 —— 只写观察到的现象。
2. 出处落在**证据面**（五必填的「在哪量 / 读数」两栏），**不写进文案正文** —— 那是 §14「类别错误」那条，别为了自证把出处塞回用户正文。
3. 「界面没这个面」和「这个面这轮没发生」是**两句不同的话**：前者要 §14.8 的寻址证据，后者要本轮记录；两句都不许由自述得出。

**反例锚点（必须能红，且红在可复算的那条轴上）**：把「当前检索只覆盖本会话与工作区文件」这句放进任一 i18n 键。

- **诚实的一半**：这句**不含九形态里的任何一条**（形式干净的中文 ⇒ `check:copy-leak` 全绿）。谁说「正则会自动拦住建模型自述的文案」，那是假绿。
- **能红的一半**：14.7 的第 1 条把判据钉在**能力轴**而不是文本轴 —— 该 run 的 CP `tools=0` 与这句话直接矛盾 ⇒ **审读卡按本条判红**，读数用同一把只读探针（列该 run 的 durable 记录与工具计数）
  即可复算。本条与 §14.6 同类：**明说自己不在九形态覆盖内**，免得下一个人以为正则兜得住。

### 14.8 仪器「取不到」不是「没有」—— 两条寻址坑与判据
> 依据：task-59 · task-64

两条都在同一晚咬过，症状都是「仪器报空 / 报 404，于是下一句结论写成『这个面不存在』」：

| 坑 | 实测症状 | 可操作判据 |
| --- | --- | --- |
| 缺 `x-workspace-id` 请求头 | CP 一律 **404，不是 403** —— 既不报「没权限」也不报「缺头」 | 任何以「取不到」为根据的结论，**先证明请求与同页面真实请求逐头逐参一致**：抓 UI 自己发的那条请求照抄 headers + query 再复现。**对照组**：同参数打一个已知存在的资源，它命中才说明寻址可用 |
| `branchId` 是必填 query | 漏它 ⇒ **404**（不是全量列表） | 写探针前先查 `docs/api/openapi.yaml` 该操作的 `required`（本例在 `openapi.yaml:4109`）。**404 的第一候选解释是「我的寻址不完整」，不是「资源不存在」** |

**一般形态**：404 / 空结果 **不构成**「产品面不存在」的证据。要写「没有」，必须给出**寻址完整**的证据 —— 同头同参 + 一个已知存在的对照组命中。
该任务的 P-9 就是这么纠正的：最初按 404 读成「没有知识库面」，补上头与 `branchId` 后面全在，真实现象是**检索这一轮根本没发生**（`tools=0`）。两个结论给出的文案完全不同，
    错的那个还会把用户支去一个不存在的入口。 <!-- task-59 -->

## 15. main landmark 四条判据（ 实测，2026-11-19，①）
> 依据：task-81 · D-1869

> 来源：该任务给 4 个缺 main landmark 的面补上原生元素（`/members`、`/login`、`/register`、`/onboarding`）；整表与读屏实测在
    `internal/A03-xihe/evidence/2026-11-19-task81-main-landmark/README.md`（A03 提交 `c7092cc007`）。业界口径 = W3C APG · Main Landmark 四则：每页**一个** main / main 是**顶层**地标 /
    一页多于一个则**每个必须有唯一标签** / **用 HTML `main` 元素**。下面四条都是**先踩后钉**，不是先想好再补证据；判据不写度量方式 = 等于没写（该裁定）。 <!-- D-1871 task-81 -->

### 15.1 清单从路由反推，不从目录反推

- **构成边界**：一个面有没有 main，由「**路由渲染了哪个组件**」决定。`App.vue` 只把一个 `<router-view>` 挂进 `ModuleStage`，而 `ModuleStage` 是裸 div（无 main）；main 可能来自组件自身，
  也可能来自祖先 layout。
- **度量方式**：用 AST 取 `routes` 数组（仓内 `typescript` 6.0.3，**不是手写大括号配对**），对每个真渲染组件的面分三档「自身给 main / 祖先给 main / 缺」，**三档相加必须等于真面数**（本轮 28
  = 9 + 19 + 4）；共 44 个路由节点，其中 16 个 redirect/通配节点不渲染组件、不参与判定。读数**必须钉在 commit 上再复算一次**（`node scan-landmark.mjs --ref c7092cc007…` ⇒ 44 面 / 缺 0）——
  工作树算出来的数只证明当时。
- **反例锚点**：按目录 `src/views/**` 反推会同时犯两个错 —— 漏掉 `features/**` 里的模块页（`/members` 的真身是 `src/features/org-members/pages/OrgMembersView.vue`），又把 layout
  的子页误判成缺。假结论「views 下 25 个文件都缺」就是这么来的，**真缺只有 4 面**。

### 15.2 注释不是代码

- **构成边界**：模板注释 / 行注释里出现的 `<main>` 或「本页没有 main」这类**自述**，既不是「有」的证据、也不是「缺」的证据 —— 那是文本，不是标记。
- **度量方式**：判据先**剥掉注释**再匹配 `<main` 或 `role="main"`；每一条「有」必须落 `文件:行 + 原文` 自证，**指不出行的「有」不算数**。
- **反例锚点**：第一版扫描器把 `OrgMembersView.vue` 注释里的「本页没有 `<main>`」**判成了「有」** —— 把自己声明的缺失读成存在（**假绿**）。剥注释后 9 个「有」全部带行号与原文。
  **同一把坑现在还在树里**：`src/views/auth/LoginView.vue:73`、`RegisterView.vue:79`、`OnboardingView.vue:63` 各有一句**注释**写着「不套 `SidebarInset`（它带 sidebar 布局语义，
  产品代码里也零引用）」⇒ 不剥注释去 `grep -rl SidebarInset` 会得 4 处命中（3 条注释 + `components/ui/sidebar/index.ts` 的 barrel），**「零引用」会被读成「有引用」**。
  计数类判据一律先剥注释再数。

### 15.3 `<main` 可以单独成行

- **构成边界**：标记允许写成 `<main` 一行、属性跟在下面几行 —— `src/layouts/AppLayout.vue:468` 就是这个形态。
- **度量方式**：匹配式的后随字符集必须包含**行尾**（空白、`>`、`/` **或换行**四者都算）；写完造一条「`<main` 单独成行」的正例自测，别只测单行闭合的写法。
- **反例锚点**：逐行匹配要求 `<main` 后必须跟空白 / `>` / `/` ⇒ 把 `AppLayout.vue:468` 这个**真有 main 的全站 layout** 判成「真缺」（**假红**）。两个方向代价不同：假绿让人不去补，
  假红让人去补已经存在的东西。

### 15.4 禁止「一把套」：在公共容器统一套 main 会造出两层 main

- **构成边界**：**不得**在 `ModuleStage`（所有路由的公共容器）里放一个统一 `<main>`；每页的 main 必须唯一且是顶层地标，一页若确有多于一个，每个都要有唯一可访问名。
- **度量方式**：数**平台无障碍树**里的 main 节点，不是数源码 —— CDP `Accessibility.getFullAXTree`，**只数 `ignored` 不为 `true` 的节点**（`display:none` / hidden 的 main 对读屏不存在，
  不能算数）。本轮 5 面各 = 1，其中 `/workbench` 是**控制面**，它存在的唯一目的就是证明改动**没冒出第二个 main**。
- **反例锚点**：候选 A（`ModuleStage` 一把套）会让**已有 main 的 24 个真渲染面出现两层 main**，直接违反 APG 第三条与「不得有多于一个可见 main」—— 这是**机器判据，不是审美**。同批否决：B
  `SidebarInset`（自带 main，但它是 sidebar 语义容器、这 4 面没有侧栏，且实测在产品代码里零引用 —— **口径 = 剥掉注释后为 0**：剩下的命中是 §15.2 列的 3 条解释性注释与 vendor barrel 本身）、C
  `role="main"`（APG 明写用原生元素；原生 `<main>` 还白送一条可检约束：不得嵌在 sectioning 内容里）、D 第三方 landmark 库（为 4 个标签付耦合与退出成本不成立）。

## 16. 地标嵌套、标签唯一与消融的四条判据（ / 实测，2026-11-19，①）
> 依据：task-84 · task-89 · D-1869

> 来源：该任务（rail 加 `navigation` 地标 + skip-link）与该任务（三处无名地标补标签 + 两个配对测试）交回来的四条，裁定入册 `5c780b6f0`（§27）。整表与读数在
    `internal/A03-xihe/evidence/2026-11-19-task89-landmark-labels/README.md`（A03 提交 `79769f95a`）。四条都是**先踩后钉**；判据不写度量方式 = 等于没写（该裁定）。 <!-- D-1871 task-84
    task-89 -->

### 16.1 顶层四则约束的是 `banner` / `main` / `complementary` / `contentinfo` 本身，不禁止 `nav` 嵌套

- **构成边界**：APG 写 “banner, main, complementary and contentinfo landmarks should be top level landmarks” —— 约束对象是**这四个角色本身**在不在顶层，**不是**「禁止 `nav` 进 banner」
  的规则；同页 APG 又写 “Landmark roles can be nested to identify parent/child relationships”。所以**面包屑嵌在 `banner` 里、导航嵌在 `complementary` 里都不是缺陷**，缺陷只有「无名」
  与「同角色重名」。**面包屑必须是带标签的 `nav`**（APG：“A nav element labeled Breadcrumb … makes it a navigation landmark”）⇒ **降成 `region` 是违反**，而移出 `banner` 要动 sticky 布局。
  判据 = 保留嵌套 + 各自唯一标签，**不移不降**。
- **度量方式**：数**平台无障碍树**（CDP `Accessibility.getFullAXTree`，只数 `ignored` 不为 `true` 的节点），每面取每个地标节点的 `role` + 可访问名 + **祖先里还有没有地标**；「这四个在顶层」
  的判据是**其祖先链上没有地标**（实测 `banner` 祖先为空）。谁的 DOM 由谁渲染**靠量不靠猜**：节点 `backendNodeId` → `DOM.resolveNode` → 沿 `parentElement` 读
  `__vueParentComponent.type.__name` —— 本卡靠这一步测出 **`/workbench` 面根本没有 `banner` 地标**（无名 `banner` 在 `settings-group` 与 `resources` 两面）。**卡面写「某面有某元素」
  是待证事实**：按实测处理优先于按转述处理。
- **反例锚点**：把**带标签**的 `nav` 塞进 `main` 内 ⇒ 仪器必须报出「navigation 嵌在 main 内」（该任务已实测）；反向的假缺陷是把 `nav` 嵌在 `banner` 内**当成违规去修** ——
  那会为字面绿把面包屑降级成 `region`，直接违反 APG 面包屑条。 <!-- task-84 -->

### 16.2 多个 `navigation` 合法，标签必须互异 —— 禁止拿「只许一个」当判据

- **构成边界**：一页可以有多个 `navigation`，APG 要求“If a page includes more than one navigation landmark, each should have a unique label”。**「只许一个 `navigation`」不是判据** ——
  按它执行会把主导航降级成 `region` 换字面绿，即**假绿**。**单实例 `main` / `form` 不必命名**：标签要求只在「同一角色用了多次」时成立，硬加名字是噪音。
- **度量方式**：每面三条同时成立才算绿 —— rail 的 `navigation` **恰 1 且带标签**、`main` **恰 1**、**同页 `navigation` 标签互不相同**；可访问名必须是 i18n **解析结果**（不是裸键、
  不是硬编码中文），标签一律走 `t()`，zh/en 同批。
- **反例锚点**：**删掉任一行新增的 `aria-label` ⇒ 仪器必须报出无名地标**（该任务实测：`settings-group` 报 `navigation` 无名，exit 1）。另一半是把「多个 `navigation`」当红点 ⇒ 会把
  `settings-group` 那 3 个合法导航压成 1 个。 <!-- task-89 -->

### 16.3 消融必须发生在装配之后：缺席不等于摘除

- **构成边界**：「改前 census 里没有这个标签」只证明**它当时没装**，不证明「装上再摘掉后仪器还抓得到」。**缺席 ≠ 摘除** —— 前者是基线，后者才是判据，所以「必现」这半**不许用改前基线顶替**。
- **度量方式**：源码级删掉那一行 → 跑仪器 → 必须 exit 1 并点名该地标 → **用内存里的原字节整份写回**，再 `git diff --quiet` `<scope>` 证**逐字节一致**（不是「看起来一样」）。禁止用 DOM
  注入造删节点：`addInitScript` 的删改在框架接管面上会被 patch 抹掉或被重渲染造回来，该任务第一版两条锚点都因此**假失败**。 <!-- task-84 -->
- **反例锚点**：该任务第一版拿改前 census 当「必现」被驳回，台账因此立一句「消融必须发生在装配之后，缺席不等于摘除」。**返工后实测**：删 `SettingsSidebar` 那行 `aria-label` ⇒ exit 1、
  判据红点恰 1 条；写回后 `git diff --quiet` 通过。 <!-- task-89 -->

### 16.4 门读数的复用与时间性：`lease` + 读数记录的 `HEAD`

- **构成边界**：门的「改前」读数**可跨卡复用**，但**必须两条同时成立**：① 同一 `lease`（`dev-stack.mjs status` 的 `startedAt` 一致）；②
  `git diff --name-only <recorded-HEAD>..HEAD -- <scope>`（即读数里记录的那个 HEAD） **= 0**。只满足一条就是拿不同字节比。**`session` 面即使同窗也不可跨时间比**：它跟服务端会话数据漂移、
  与代码无关（实测 464 / 430 / 430 / 464 四点，跨窗与同窗都变过）。
- **度量方式**：报告生成器的差集基准**必须钉在读数里记录的 `HEAD`**；拿当下 `HEAD` 作基准 ⇒ 本卡提交一落地，那条判据就永远复现不了（该任务被自己这条绊过一次，改成钉 `census.A03HEAD`）。
  门的其它读数照旧：`findings` 恒 0、portal 命中 0、`--portals-enforce` 关。 <!-- task-89 -->
- **反例锚点**：把「同窗」当「可比」⇒ 该任务交出 16/17 面逐字段相同、只有 `session` 面 464 → 430，噪声被误读成回归；把「跨卡复用」当无条件 ⇒ 上卡读数落在旧 `lease`，比出来的是两份不同字节。
  <!-- task-89 -->

## 17. 表单设计规范（2026-11-21 用户裁定）
> 依据：task-172

> 起因：对「智能体配置」弹窗的四问 —— 这是新 UI 吗 / shadcn-vue 有没有表单推荐 / 业界经验怎么说 / 这个 UI 合适吗。本节只把「表单」这一面钉成可判条目；配色、焦点环、动效仍按 §10 / §12 / §13
    判，不在这里重写。
>
> 反例全部取自 `A03-xihe/packages/ui/src/components/settings/AgentPrincipalDetailDrawer.vue`（下文简称 `APD`，行号 2026-11-21 实测）与同目录字段组件；机器化形态与门草案见
    `internal/A03-xihe/evidence/2026-11-21-form-design-standard/README.md`。

| 条 | 一句话判据 | 今天的状态 |
| --- | --- | --- |
| 17.1 | 单列优先：左标签列只留给 ≤3 个只读键 | 六块全走两列，其中四块可编辑面 |
| 17.2 | 标签在输入框上方；必填/可选显式标注 | 部分字段只有 hint 一句，placeholder 与标签同字 |
| 17.3 | 同语义组一个提交点；纯布尔开关即时生效 | 同一弹窗四个保存按钮，记忆开关另配保存 |
| 17.4 | 未保存改动要有 dirty 指示 + 离开策略 | 有 dirty 计算但无指示、无拦截 |
| 17.5 | 错误就地、按区块降级，错误块必须可重试 | 错误块就地但无重试，404 不落空态 |
| 17.6 | 枚举字段必须是选择器，禁裸文本输入 | 钩子 advisor kind 是自由文本 + placeholder |
| 17.7 | 「留空 = 继承默认」必须显式化为选项 | 配置层选择器空值即是「继承」，无显式项 |
| 17.8 | >6 语义组或跨组校验 ⇒ 整页 / 分节导航 | 单个 768px 弹窗塞 8 个语义组 |

### 17.1 单列优先

**判据**

- 可编辑面一律单列：控件独占一行（或一行内最多两个同组短控件），标签放在控件上方，区块名用 `<h3>`。
- 左标签列只允许出现在只读键块，且该块键数 ≤3。
- 机器口径：可编辑 `<section>` 的类名不得命中双列 grid 模板（今天是 `.apd-two-col`）。

**现状反例**

- `APD:1078-1083` 的 `.apd-two-col` = `grid-template-columns: 7.5rem minmax(0, 1fr)`（注释 `APD:1075` 写明是该任务为 config 档 768px 引入），被 `apd-identity:646`、`apd-persona:685`、
  `apd-model:702`、`apd-delegation:827`、`apd-memory:862`、`apd-hooks:895` 六块全量套用，其中四块是可编辑面。 <!-- task-137 -->
- 只读块内还嵌了第二层标签列：`APD:652` 与 `APD:676` 的 `dt class="w-20"`（80px），块内键 = 名称 / 状态徽标 `APD:660` / 归属徽标 `APD:664` / 创建时间 `APD:676` 共 4 个，超了 ≤3 的线。

**改后判据**

- 六块中可编辑的四块（model / delegation / memory / hooks）不再命中双列模板；只读块允许保留标签列，但键数压到 ≤3（例如状态与归属合并成一个「状态」键）。
- 静态门可判：扫组件源码里「同时出现 `grid-template-columns` 与可编辑控件（`Input` / `Select` / `Switch` / `Textarea`）」的 `<section>`。

### 17.2 标签在上 + 必填/可选显式

**判据**

- 每个可编辑控件都有可见标签，且用 `<Label :for>` 绑到控件 id；标签文案不得与 placeholder 逐字相同。
- 必填字段显式标注；可选字段写「可选」（i18n 已有 `optional` 键，见 `i18n/index.ts:2828`）。
- placeholder 只作示例，不承载唯一说明；说明走 hint 文本或 `aria-describedby`。

**现状反例**

- `DelegationPolicyFields.vue:84` 整块只有一句 hint，没有任何字段级标签 ⇒ 读者只能靠 hint 猜每个输入是什么。
- `AgentModelBindingFields.vue` 有 `<Label :for>`（`:200`、`:229`、`:260`），但同一文案又被塞进 `SelectValue` 的 placeholder（`:214`、`:244`、`:277`）⇒ 空态看起来像已经选好（同族缺陷该任务
  D7 已登记）。 <!-- task-139 -->
- 钩子 kind 是 `Select`（`ADVISOR_KINDS = ["guard"]`，`AgentPrincipalDetailDrawer.vue:174`）+ `__custom__` 项（`:176`）展开的自定义标签 `Input`（`apd-hooks-custom-tag`，`:1087-1097`）；
  控件的可访问名取 `t(K + 'hooksKindLabel')`（`:1070`，文案 `i18n/index.ts:3988`），自定义项文案 `hooksKindCustom`（`:1083`，`i18n/index.ts:3989`）⇒ 原「只有 placeholder、无标签」已不成立；
  但自定义腿仍是自由文本。

**改后判据**

- 组件单测：每个可编辑控件 `label[for]` 命中，且 placeholder 与标签文案不同；可选字段出现「可选」字样。

### 17.3 一组改动一个提交点

**判据**

- 一个语义组只有一个提交动作：要么整组 Save，要么整组即时生效，不许同一组里既有开关又有保存按钮。
- 纯布尔开关（Switch / Checkbox）必须即时生效并即时报错，不配保存按钮。
- 判据可静态化：同一 `<section>` 内同时出现 `Switch|Checkbox` 与 Save 类按钮（`data-testid` 以 `-save` 结尾）⇒ 红。

**现状反例**

- `APD` 一个弹窗里四个并列保存按钮：`apd-model-save:812`、`apd-delegation-save:847`、`apd-memory-save:880`、`apd-hooks-save:947` ⇒ 用户要判断「我刚才改的那项按哪个」。
- 记忆是纯布尔，却要另点保存：`apd-memory-switch:867`（`Switch`）与 `apd-memory-save:880` 并存（`APD:876-886` 整段）。

**改后判据**

- 每个可编辑区块 ≤1 个提交动作；`Switch` 所在区块不再出现 Save testid。
- 若坚持分区保存，必须在同一行注释里给出「为什么不能即时生效」的理由（评审可读）。

### 17.4 未保存改动：dirty 指示 + 离开策略

**判据**

- 有未保存改动时，页面或区块要有可见 dirty 指示（文案或标记），不能只靠按钮从 disabled 变 enabled。
- 离开动作（关抽屉 / 切主体 / 换路由 / 刷新）必须二选一：拦截并确认，或在界面上明写「不保存直接丢弃」。

**现状反例**

- `APD` 有 `modelDirty`（`:302`）与 `modelSaveBlocked`（`:304`），但只用于禁用保存按钮；全文件 grep `beforeunload` / `onBeforeRouteLeave` / 离开确认 = 0 命中。
- 关抽屉直接丢草稿（`resetDrafts` `:221` 在 open 变化时重算）⇒ 用户改了模型没保存、点遮罩关闭，改动无声消失。

**改后判据**

- Playwright 真栈可判：改一个字段 → 断言 dirty 指示可见 → 关闭弹窗 → 断言出现拦截提示，或（若裁定不拦截）断言关闭前有「未保存」明写文案。
- 纯静态门判不了这条，必须真栈。
- 执行者 = `mise run e2e:ui-baseline`（`e2e-host` 自起一次性原生栈，跑 `e2e/real/ui-baseline.spec.ts` 里本卡新增的 6 条 `@host` 用例：beforeunload / 路由离开守卫 / 抽屉关闭确认，各一正一负，
  收集数由 `--expect-tests=6` 钉住；任务原文见 `mise.toml:467-470`，别名 `e2e:ui-baseline` / `test:e2e:ui-baseline`）。**真跑读数（2026-11-21，两次，均为 `exit 1`）**：窗口 1 首跑
  `3 failed / 3 passed`，其中 2152/2163 是无效红（落点 `/settings` 下 `config-text-*` 计数 0 ⇒ 辅助函数抛 `NO_CONFIG_TEXT_MSG`，用例未进入用例体）；该任务把落点改为
  `/settings/instance/context-policy`、并把抽屉保存键对齐该任务统一提交点（`apd-hooks-save` → `apd-save-all`）后复跑 ⇒ **`2 failed / 4 passed (22.8s)`**：2136 ✗ 断言级（`beforeunload` 计数
  `fired` = 0，归该任务 J7）、2152 ✗ 断言级（切路由后 url 落 `/login`，归该任务 J1 **产品缺口：17.4 守卫未生效**）——**两条红均属产品缺口（J7 / J1），不是执行器或接线问题**、2145 ✓ / 2163 ✓ /
  2171 ✓（由辅助函数级红转绿）/ 2190 ✓。本卡只新增这 6 条；上面矩阵三条仍按 T-2318 人工或预览跑，不进 host 车道。前半「可见 dirty 指示」今天仓库里没有对象：**等到该任务定 testid，
  本卡补断言；在此之前该判据为 UNCOVERED（不是 PASS）**。 <!-- task-190 task-151 task-37 task-34 -->

### 17.5 错误就地、按区块降级

**判据**

- 错误提示落在出错区块内，不影响其他区块的可用性；错误块必须带重试动作。
- 404 / 空数据走空态文案（「暂无」「未找到」）加重试，禁止把原始错误码或后端 message 红卡糊在表单中间。
- 判据可静态化：`ErrorBlock` 类组件调用点必须同时出现重试回调或 `retry` 字样。

**现状反例**

- `apd-roles-error:973-977`：只读能力块一旦报错，整块列表被 `ErrorBlock` 替换，没有重试按钮；同一块的 loading（`:966-972`）与空态（`:978-983`）分支是齐的，唯独错误分支既无重试也不降级。
- 区块级错误变量用 `sectionError(cause, t(K + "saveFailed"))` 生成（`:499`、`:535`、`:560`、`:594`）⇒ 后端码被映射成一句「保存失败」，映射表在 `:420-449`，缺的是「重试」这一步。

**改后判据**

- 每个 `ErrorBlock` 调用点都要有 `@retry` 或相邻重试按钮；真栈可判「断网 → 保存 → 出现重试 → 恢复网络 → 重试成功」。

### 17.6 枚举必须选择器

**判据**

- 取值来自有限集合的字段一律用选择器（`Select` / `RadioGroup` / `Combobox`），禁止裸文本输入；受控词表由常量或 i18n 键定义，不由用户手打。
- 机器口径：字段 testid 对应元素 `tagName` 不是 `INPUT`（`type=text`），且选项集合有单一来源。

**现状反例**

- 钩子 advisor kind 的自定义腿仍是自由文本：`apd-hooks-kind` 是 `Select`（`ADVISOR_KINDS = ["guard"]`，`APD:174`）加 `__custom__` 项（`APD:176`）展开的 `Input`（`apd-hooks-custom-tag`，
  `APD:1087-1097`，placeholder `hooksCustomPlaceholder`），值 `trim()` 后入列表（`APD:568-570`）⇒ 打错一个字就是另一个「类型」；而 on 白名单今天只有 `approval.ask`（`ADVISOR_EVENTS`，
  `APD:175`，也是 `Select`），说明取值本就有限。
- 侧栏/设置页那批裸机器枚举（domain slug、action 英文）同属本条的镜像缺陷，详见该任务 D3 与 `check-ui-rulings` 的 R 规则族。 <!-- task-139 -->

**改后判据**

- 该字段不再是文本输入；选项来源可枚举（组件内常量 / i18n 数组 / 服务端目录）。
- 组件单测：该 testid 元素的 `tagName` 不是 `INPUT`。

### 17.7 「留空 = 继承默认」必须显式化

**判据**

- 分层配置里「本层未设置 ⇒ 继承上层」必须是一个显式选项（如「继承（= X）」/「未设置」），不许靠空值、空 placeholder 或空白选项暗示。
- 当前生效值必须可见（即使不可编辑），且标出来源层。

**现状反例**

- `ConfigDomainPanel.vue:786-798`、`:807`、`:817-819`：层内未覆盖时 `entries` 为空，选择器渲染空白，既无「继承」项也无 placeholder；`__unset__` 兜底项只在 `allowCustom` 时出现 ⇒ 16
  个设置页下拉打开前是一片空白（该任务 D1，P0）。 <!-- task-139 -->
- 同一病灶的旁证：「未选」与「字段标签」逐字相同（`AgentModelBindingFields.vue:214` 等），空态被读成已选。

**改后判据**

- 每个分层选择器都有显式继承项，且生效值可见；组件单测 ≥5 例（空层 / 继承 / 覆盖 / 清空回继承 / 跨层来源标注）。

### 17.8 复杂度阈值

**判据**

- 单个弹窗 / 抽屉承载的语义组 ≤6；超过 6 组，或存在跨组联动校验，必须改成整页或分节导航。
- 判据可静态化：单文件里顶级 `<section data-testid="...">` 数量 >6 且容器是 `Dialog` / `Sheet` ⇒ 红。

**现状反例**

- `APD` 一个 768px 弹窗里 8 个语义组：identity `:646` / persona `:685` / model `:702` / delegation `:827` / memory `:862` / hooks `:895` / capabilities `:962` / danger `:1011`，
  外加四个保存按钮与两处二次确认（`APD:1042`、`:1061`）。

**改后判据**

- 该弹窗拆成「主体概览 / 模型 / 授权与钩子 / 危险区」两到三个承载面，或改成独立设置页；拆分后每面 ≤6 组且组间无跨组校验。

### 17.9 业界对照（只摘与上述判据相关条目）

| 系统 | 与本节对应的做法 | 对应条目 |
| --- | --- | --- |
| GOV.UK Design System（question pages / error summary / check answers） | 一问一页、标签在输入上方、hint 与 error 就近、提交前汇总核对 | 17.1 / 17.2 / 17.8 |
| NN/g 表单可用性（web form design） | 单列布局、标签可见不靠 placeholder、错误就地在字段旁 | 17.1 / 17.2 / 17.5 |
| Material 3 text field（label / supporting text / error text 三段式） | 标签 + 支持文本 + 错误文本三段；错误替代支持文本而非叠加 | 17.2 / 17.5 |
| Atlassian Design System、Salesforce Lightning 设置页（section + autosave） | 区块化加即时保存，不设分区 Save | 17.3 / 17.8 |

> 来源为各家公开设计系统文档（GOV.UK Design System、NN/g、Material 3、Atlassian Design System、Lightning Design System），逐条链接在证据档 §3 列出；条文改写自各系统对外口径，具体页面以
    2026-11-21 版本为准（文档声称，未逐页复验）。

### 17.10 判据现状与执行者

| 条 | 今天能否机判 | 最小可执行形态 | 建议归属 | 执行者与实测读数（`check-form-contract.mjs`，2026-11-21） |
| --- | --- | --- | --- | --- |
| 17.1 | 可（静态） | `check-form-contract.mjs` 规则 A：可编辑 section 命中双列 grid | 新门草案 | **已落地** = `F1` 违规 2 / 债 2、`F2` 违规 2 / 债 0 |
| 17.2 | 可（组件单测） | 每个可编辑控件断言 label[for] 命中且 placeholder 不等于 label | 组件 spec | 静态面 = `F11` 违规 11 / 债 0（写控件缺关联 label）；「placeholder 复述标签」的组件正反例仍缺 |
| 17.3 | 可（静态） | 规则 B：同一 section 内 Switch / Checkbox 与 Save testid 并存 | 新门草案 | 该族 = `F7`，实测恒 0（违规 0 / 债 0）：判据要求开关与保存键同在一个 section 且无表单根，真实站点不是这个形状 ⇒ **判据失效**，待 rule-1 重做形状判定；不得当作「已机判」引用 |
| 17.4 | 不可静态，需真栈 | Playwright：改字段 → dirty 指示 → 关闭拦截 | 真栈 spec | **执行者已接（2026-11-21）**：`mise run e2e:ui-baseline`（任务 `[tasks."e2e:ui-baseline"]` 在 `A03-xihe/mise.toml:467`，`--expect-tests=6`，report-only，不进 lint-run / validate-run）跑本文件 6 条 `@host` 用例；同批补 `⑥E1'` 断言锚点后 `check-decision-test-map` 违规 1 → 0。6 条已在窗口 1 与窗后各真跑一次（2026-11-21，两次均 `exit 1`）：窗口 1 `3 failed / 3 passed`（2152/2163 为落点漂移导致的无效红），落点修正 + 对齐该任务提交点后 `2 failed / 4 passed (22.8s)` —— 2136 ✗ 归该任务 J7（`beforeunload` 计数 0）、2152 ✗ 归该任务 J1 产品缺口（路由守卫未拦截，url 落 `/login`），2145/2163/2171/2190 ✓；「可见 dirty 指示」= **UNCOVERED（不是 PASS）**，等到该任务定 testid 再补断言  <!-- task-190 task-151 task-34 --> |
| 17.5 | 半可（静态 + 真栈） | 规则 C：ErrorBlock 调用点缺 retry 即红；断网重试走真栈 | 新门草案 + 真栈 | 静态面已落地 = `F3` 违规 10 / 债 2、`F8` 违规 3 / 债 0（保存按钮无 disabled 兜底）；断网 → 重试成功的端到端仍需真栈 |
| 17.6 | 可（静态） | 规则 D：枚举字段 testid 落在文本输入即红 | 新门草案 | **已落地** = `F4` 违规 4 / 债 0、`F5` 违规 4 / 债 0、`F6` 违规 23（枚举词根 20 + 长度 3）/ 债 32 |
| 17.7 | 可（组件单测） | 分层选择器必须有继承项与生效值，≥5 例 | 组件 spec | 静态面 = `F9` 违规 0 / 债 10（只有输入框、无档位提示）；组件面只有 `ConfigDomainPanel.spec.ts` 的 `lockLayered` 一条（钉「锁死面不渲染档位控件」），生效值 + 继承项正例随该任务  <!-- task-155 --> |
| 17.8 | 可（静态） | 规则 E：弹窗内顶级 section 超过 6 个 | 新门草案 | 顶级 section 计数与 `F7` 同形状判定，同样恒 0 ⇒ **未落地**，待 rule-1 补计数规则 |

> 门草案的判据正文、正反自测与误报边界见 `internal/A03-xihe/evidence/2026-11-21-form-contract-gate/README.md`；本节只登记「哪条归谁、今天谁在跑」。静态门落地前，
    未落地的条目按评审清单人工执行，评审记录里要写出命中的规则编号。

> 执行者列的读数口径（2026-11-21 04:1x 实测）：门 = `internal/A03-xihe/scripts/check-form-contract.mjs`，report-only，执行者 `one/mise.toml` 的 `check:form-contract`，未进提交路径；
    `--selftest` 42/42 全过；整树 602 个文件 = 违规 26 / 债 36 / `NOT_STATIC` 2。`F6` 的条数会随并发批次改动的被扫文件浮动（rule-1 交卡 违规 27 / `F6` 24 → 本卡复跑 违规 26 / `F6` 23，差的 1
    条在长度族，不是判据漂移）。**报 0 的 `F7` 不等于仓库干净**，它是判据形状没命中，本表已按此措辞。

## 18. P-3 四维判据（信息密度 / 布局 / 可发现性 / 焦点一致性； 入册，2026-11-22）
> 依据：task-736

> 背景：MVP 验收缺口 P-3 记录「信息密度 / 布局 / 可发现性 / 焦点一致性四个维度从未入册」；产品侧已修过两处（`e721fb469` 域页层阻断提示条换 vendor Alert、`59b14f25b` 焦点轮廓搬进 base
    层并补环），但判据侧只有 §16 四条地标判据，修了也无法判定是否回归。本节把四维写成**每条三段**：判据（可度量）→ 反例（什么必须判红）→ 读数方式（testid / 命令 / 视口）。
    阈值一律沿用已入册的存量口径，不新造数字；存量读数标注测量日期，复跑前不得当成当前 `HEAD` 的读数。

### 18.1 信息密度：顶带与 composer 占视口都有上限

**判据**

- **顶带**：1920×1080 的会话面，`[data-testid="message-scroller-viewport"]` 的 `getBoundingClientRect().y` **≤ 104px**，且其上带层 **≤ 3 条**（带宽 ≥50% 视口且高 ≥20px 才算一条）。阈值沿用
  `2026-11-19-ui-density-recheck` 的 F-1，不在这里改数。
- **composer**：composer 高 / 视口高 **≤ 15%**（1920、2560）或 **≤ 22%**（1366），可见行 **≤ 3 行**。阈值沿用同一证据的 F-2。
- 两条同时成立才算绿；任一超限即判红，不许用「整体看起来不挤」替代。

**反例**

- 2026-11-19 实测同一会话面：内容区起点 **y=157**（14.5%）、其上 **5 条带 / 157px** ⇒ 顶带判红；composer **174.4px**，占 1920 的 **16.1%**、1366 的 **22.7%** ⇒ composer 判红（2560 的 12.1%
  是唯一通过档）。读数与逐带明细见 `internal/A03-xihe/evidence/2026-11-19-ui-density-recheck/README.md` §1.2–§1.3。
- **被否决的写法**：「留白不够」「信息太挤」——没有阈值、没有量具，第二人无法复算，不得入册。

**读数方式**

- 视口固定 1920×1080 / 1366×768 / 2560×1440，跑 `node internal/A03-xihe/evidence/2026-11-19-ui-density-recheck/probe-density.mjs`；读数落在同目录 `readings.json` 的 `bandsAbove` 与 composer
  行明细，截图在 `shots/`。
- 存量读数日期 = **2026-11-19**。本卡（2026-11-22）未起栈复跑；报告引用时必须写明该日期，并先按 §16.4 校验 `lease` 与 `HEAD` 再由读者决定是否重跑。

### 18.2 布局：页面级横向溢出与无裁剪出界元素都为 0

**判据**

- **页面级横向溢出 = 0**：`document.documentElement.scrollWidth ≤ window.innerWidth`，且 `scrollWidth ≤ document.documentElement.clientWidth`（两式同时成立，避免纵向滚动条吃掉 `clientWidth` 的假绿）。
- **无裁剪祖先的出视口元素 = 0**：`position: fixed` 一类不撑 `scrollWidth`，只用第一式会漏；判据是「最近裁剪祖先为空的出视口元素数」。
- **设置区内容列**：`mx-auto w-full max-w-6xl px-6`（1152px + 24px 内边距），不得出现局部字面量宽度（如 `max-w-[920px]`）或按 920/960/1010 自算的注记线。

**反例**

- `fixture-a-unclipped`：`docW=2000 > winW=1280`、无裁剪祖先 1 个 ⇒ 必须 RED；`fixture-d-shiki-plus-unclipped` 在代码块在场时仍必须 RED（例外不是免死金牌）。
- 把 `PRE.shiki` 内层长行判成页面溢出 ⇒ 假红；代码块横向滚动是标准交互，见 §11 F 维例外通道。
- 设置区用 `max-w-[920px]` 当内容宽 ⇒ 判红；现树四处设置区容器均为 `max-w-6xl`（`SettingsLayout.vue:267`、`ConfigSettings.vue:131/134`、`SettingsLayerHeader.vue:81`、
  `WorkspaceSettingsView.vue:340/353`）。

**读数方式**

- 夹具自检：`node internal/A03-xihe/scripts/check-ui-overflow.mjs --fixtures`。2026-11-22 实测 4 份夹具 **RED 2 / GREEN 2**（a、d 红；b、c 绿），探针逐条打印 `docW`/`winW`/`clientW`、
  最近裁剪祖先分组与无裁剪元素数。
- 真栈按面计数：同一探针指向真实页面，只把「无裁剪祖先的出视口元素数」当缺陷候选；读数必须同时保留 `docW`/`winW`，否则无法区分页面溢出与设计性裁剪。

### 18.3 可发现性：默认层必须有可操作出口，迁移入口必须可回落

**判据**

- **默认层可操作出口 ≥ 1**：每个资源面的默认层，`main` 内至少渲染 1 个可操作控件（`button` / `a[href]` / `input` / `select` / `textarea`）。默认层只剩说明文字、真正面板藏在页签后，即判红。
- **迁移/移除入口的回落目标仍可用**：某层被搬到别处后，深链必须静默回落到**带可操作控件**的层，且退役指路节点反查为 0（`workspace-layer-moved` 与其 action 都不存在）。「入口消失 + 空白页」判红。
- **暂不可机判的部分**：「功能存在但用户找不到」的通用检测还没有探针 —— 缺两样东西：① 每面统一的 `data-testid="<feature>-entry"` 命名约定；② 条件隐藏控件与常驻入口的映射表。**此项不可度量，
  需产品侧补 testid**；补齐前只做评审，评审记录必须写出每个 `v-if` 隐藏动作的常驻入口 testid 或「无入口」结论。

**反例**

- 2026-11-19 实测 `/resources/skills` 默认态只渲染 66 字符的「已迁到工作区设置」提示、真正面板在页签之后（§14.3）⇒ 默认层可操作出口 0，判红。该形态已由该任务改掉，留作反例而非当前缺陷。 <!--
  task-145 -->
- 深链回落层是空白或又一张提示卡 ⇒ 判红；`workspace-layer-moved` 节点重新出现却没有可点 action ⇒ 判红（现有 spec 会反查为 0）。
- **被否决的写法**：「用户应该能找到」「入口不够明显」——不可判定，不得入册。

**读数方式**

- 组件级：`pnpm exec vitest run src/views/resources/__tests__/SkillsResourceView.spec.ts`（cwd `packages/ui`）。2026-11-22 实测 **6 passed**，其中 `SkillsResourceView.spec.ts:55`
  钉住「`?layer=WORKSPACE` ⇒ 回落 USER、退役节点反查 0」，`:63` 钉住默认层 USER 渲染 `PersonalSkillsPanel`。
- 真机：1920×1080 用 `2026-11-19-ui-density-recheck/discover-1920.json` 的 `data-testid` 清单核对每面默认层的可操作控件数；该 dump 只覆盖一个会话面，**不是全站读数**，全站覆盖需补探针。

### 18.4 焦点一致性：每个焦点目标恰好一条指示

**判据**

- **全局只有一套 base 焦点**：`*:focus-visible` 的 `outline: 2px solid var(--ring)` 必须在 `@layer base` 内（`main.css:253`）；移出层会让 `focus:outline-none` 变哑弹，判红。
- **容器代聚焦不叠两条边**：凡类名出现 `:focus-visible]:ring` 的同一开标签，必须有 `:focus-visible]:border-ring`，或显式 `border-0`（静止边由 `ring-1 ring-border` 画）。两者都没有 ⇒ 常驻
  border 与焦点环同时画，判红。
- **vendor 输入族与分隔条保留自有环**：vendor `Input`/`Textarea` 必须有 `focus-visible:ring-3` 与 `focus-visible:ring-ring/50`；两个分隔条必须有
  `focus-visible:ring-2 focus-visible:ring-ring/50`，否则搬层后它们失去唯一指示。

**反例**

- 2026-11-19 修前形态（`59b14f25b` 之前）：base 规则在层外，vendor 输入族靠一条会被 utility 压掉的 outline 撑焦点；搬层后不补环即判红。证据见
  `internal/A03-xihe/evidence/2026-11-19-ui-focus-token-specs/README.md` §4。
- 同一容器同时有常驻 `border` 与 `:focus-visible]:ring` 而没有 `border-ring`/`border-0` ⇒ 双层边，判红。
- 用 `:focus` 代替 `:focus-visible`、或用颜色变化代替焦点环 ⇒ 判红（§13.3 已登记「焦点指示只许一套」）。

**读数方式**

- 静态结构门：`pnpm exec vitest run src/styles/__tests__/focusRingLayer.spec.ts`（cwd `packages/ui`）。2026-11-22 实测 **6 passed**，覆盖 base 层归属、vendor 输入族补环、分隔条补环与
  B1「环与常驻 border 不得同画」。
- 允许的例外由 spec 明确放行：composer 容器 `InputArea.vue:2176` 用 `border-0` + `ring-1 ring-border`，聚焦时只把 `ring-2` 加深，不叠第二条 border；`RecipientField.vue:217` 与 vendor
  `InputGroup.vue:16` 走 `border-ring` 合规形态。
- 真机对照：`packages/ui/e2e/real/ui-baseline.spec.ts` 的 ④ 断言聚焦后的 `borderWidthPx === 0`（`ui-baseline.spec.ts:1324`），与静态门互相约束。
