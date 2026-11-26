# UI 包指南

## 定位与技术栈

本包是 Xihe 的 Vue 单页前端，负责 Chat、Workspace、设置与审批等界面。技术版本以 `package.json` 为准（Vue、Vite、Pinia、TypeScript、Vitest、Playwright、vue-tsc、oxlint、Tailwind CSS）。

设计、契约与测试基线：

- [DEV-010](../../docs/i18n/zh-Hans/DEV-010-ui-architecture.md)
- [DEV-011](../../docs/i18n/zh-Hans/DEV-011-ui-checklist.md)
- [DEV-020](../../docs/i18n/zh-Hans/DEV-020-e2e-test-strategy.md)
- [DEV-021](../../docs/i18n/zh-Hans/DEV-021-integration-test-strategy.md)

## 目录与命令

- `src/features/workspace/`：Workspace 页面、组件、状态与交互；`src/features/workspace/chat/`：Workspace Chat UI、ChatStore、Session 列表与 Chat SSE composables。
- `src/components/`、`src/composables/`、`src/stores/`：跨 feature 共享 UI、composables 与状态；`src/types/`：跨层类型；`src/i18n/`：本地化。
- `src/**/__tests__/`：Vitest 单测；`e2e/mock/`：Mock E2E；`e2e/real/`：真实链路 E2E；`e2e/headed/`：真实有头（单窗口串行）；`e2e/page-objects/`、`e2e/helpers/`、`e2e/fixtures/`：
  共享 Page Object、辅助与固定数据；`e2e/dual-lane/`、`e2e/scripts/`：双车道编排与脚本；`e2e/assets/`、`e2e/evidence/`、`e2e/test-results/`：素材与产物目录（后两者为产物）。
- UI 是 XH 唯一 pnpm 包；`pnpm-workspace.yaml`、pnpm 安全策略和唯一 lock 都归本目录。运行 `pnpm install` 或通过 `mise` UI 任务时使用该包根；不要加 `--ignore-workspace`。

Session/ChatRun、Workspace Job、MCP invocation、Agent 可见状态及 UI 交互 / 设计 / 无障碍的目标态见 `../../spec/` 对应 proposed SPEC，不能当作已实现事实；
UI store 只做本地视图（非权威），不拥有 CP durable lifecycle。

在本目录执行聚焦验证：

```bash
pnpm run test:unit src/features/workspace/chat/__tests__/ChatPanel.spec.ts
pnpm run typecheck
pnpm run typecheck:e2e
pnpm run lint
pnpm run build
```

## 门与判据

### typecheck 与 lint 同批

凡新增或修改 `packages/ui/src/**` 的文件，`pnpm run typecheck` **必须与** `oxfmt` / `oxlint` **同批执行**，不许「先跑格式与规则检查、typecheck 等窗口再跑」。
理由：`typecheck` 只覆盖 `src/**`，规则检查不查类型；只跑它绿不构成「类型没问题」。判据：`pnpm run typecheck` **exit 0**，且在同一批提交前完成。

### lint

`pnpm run lint` = `node scripts/lint-gates.mjs`，把 `package.json` 中 `--gate "id=命令"` 声明的全部门 **keep-going 跑完**（首门红不短路其余，红门逐条点名）。

- **门数与清单以 `pnpm lint` 末尾「共 N 门」汇总行为准 —— 禁止在本文件抄门数**（抄数必漂）。
- 判据：汇总行 0 红门；其中 oxlint 只要求 `0 error`（基线就是 0，不设基线），其余各门各自 0 命中。
- warnings 允许但必须看完整输出；warnings 是基线不是门，不因涨落判红。
- 单跑某一道用 `pnpm run lint:oxfmt` / `pnpm run lint:oxlint`，或 `node scripts/lint-gates.mjs --gate "file-size=node scripts/check-file-size.mjs"`。
- oxfmt 版本与格式参数（tabWidth / printWidth）以 `.oxfmtrc.jsonc` 与 `package.json` 为准；它忽略 Markdown 与 `AGENTS.md`。
- 新增 / 修改文件必须保持已格式化；禁止整包随意 `--write` 后不经 diff 复核入库。
- Vue template lint 目前不属于门禁（只有 `<script>` 被 lint），类型检查由 `pnpm run typecheck`（`vue-tsc --noEmit`）承担；这是已知限制，不是允许的绕过。

### test:unit 形态

`pnpm run test:unit <spec…>` —— 脚本名后**直接**跟 spec 路径与 / 或 Vitest 参数；**禁止写 `--`**。pnpm 会把 `--` 原样拼进命令，vitest 收到裸 `--` 会**丢掉过滤条件跑全量**且**零告警**。
等价写法 `pnpm exec vitest run <spec>`。完整 `pnpm run test:unit` 与全量 E2E 只在测试波次或里程碑执行。

### e2e 类型门

`e2e/` 不在 `tsconfig.json` 的 `include` 内，所以另立 `pnpm run typecheck:e2e` （`tsconfig.e2e.json` + `scripts/typecheck-e2e.mjs`）：跑 `tsc --noEmit` 后与
`e2e-typecheck-baseline.json` 比对，**只拦新增错误**。

- 基线**只允许缩小**：修好存量后用 `node scripts/typecheck-e2e.mjs --write-baseline` 收账。
- 新增文件不得照搬旧写法，门会红灯。
- 基线条数会随 e2e 文件增删漂移，不是单调递减的债务指标，不能当成进度看。

## lint 规则豁免登记与 warnings ratchet

口径：直接 `off` 是掩耳盗铃，既有 style `off` 也要逐步规范化减少 warning；错的不是规则本身，而是「一句 `off` 没有登记」。本节 = 登记册 + 反掩耳盗铃的机器门。

判据（两条，都能跑）：

1. **登记条数 == `off` 条数**：在 `packages/ui` 跑 `node scripts/check-lint-rule-registry.mjs` exit 0（不一致会逐条点名「未登记」与「登记已过期」）。**新增 `off` 必须先加登记行**。
2. **warnings 只许降不许升**：`node scripts/check-lint-warnings.mjs` 打印「warnings N / 基线 B / Δ」；`--enforce` 时超出基线 exit 1 并点名新增了哪些族。
   默认 report-only；基线 `oxlint-warning-baseline.json` 只由 `--write-baseline` 生成 / 收缩、勿手改；基线只许变小，变大必须在卡面写原因。

**收账边界 —— `--write-baseline` 不许收「别人在途」的新增**：多人并行时基线会把别人还没合入的新警告一并收进来，那批 WIP 从此变成「合法存量」、门不再响。
所以收账默认只吸收**自己写面内**的增长。

- `--scope <前缀>`（可重复）声明本次收账的写面；**未给 `--scope` ⇒ 任何族增长都算越界**。
- 越界 ⇒ **拒写并 exit 3**，逐条打印「族 / 文件 / file:line」，基线保持原样。
- `--allow-foreign` 显式放行边界外新增：写盘前先打印留痕，并把放行清单写进基线的`foreignAbsorbed`（为空则省略该键，保持幂等）。
- 归属单位是 **(族, 文件)**：按每文件计数差找贡献文件；行号漂移不算新增；「族没长但换了文件」（净零）不拦。
- 退出码分层：`0` 正常 / `1` 门红 / `2` 环境问题或 `errors>0` 拒写 / `3` 收账边界拒绝。
- 自检：`node scripts/check-lint-warnings.mjs --selftest`
  （覆盖区域链点名与 added 不参与判定等红线用例）；改动旗标后必须跑。

**登记册外置**：完整登记册（主块 / 文件级 / 三档 / 测试块的表与 fence）在[`docs/lint-rule-registry.md`](docs/lint-rule-registry.md)；`check-lint-rule-registry.mjs` 读该文件。
本文件只留分类判据与计数哨兵，计数以门读数为准。

**范围与恢复**：

- 测试专用块只作用于 `src/**/__tests__/**`、`src/**/*.spec.ts`、`src/**/*.test.ts`，只阻断 `require-mock-type-parameters` 与 `require-to-throw-message`，其余不强制。
- `no-console` 不是风格偏好，而是规则作用域与代码性质不匹配：CLI / 测试 / E2E 的 stdout 就是它们的输出接口。**产品面不豁免** —— 那里改用 `logger.warn`。
- 「修起来麻烦」不能当关闭理由；坏的规则（`no-shadow`、`no-map-spread`、`prefer-set-has` 等）留在共享档，不因「这是测试」变成好事。
- 判据一句话：这条规则在测试域报的那一条，是不是真的坏。
- `max-params` / `max-nested-calls` 在测试区的放宽不是 `off`，不进登记表，只是阈值按测试常态拉开。
- 分类（格式化器冲突 / 风格取向 / 零命中 / 测试专用）与互斥对登记的完整细则见[`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。

## 单测稳定性判据

- **判据**：同 commit、同机、`CI=1`、串行连跑 **3 轮** —— ① `Test Files` / `Tests` 计数一致 ② `failed` 三轮恒 0 ③ `skipped` 恒等④ `Duration` 极差 ≤5%。四条同时满足才叫「本机稳定」，**一次全绿不算**。
- **能测出**：顺序性 / 随机 flake、明显性能回归、「修完只跑一次」的假绿。
- **测不出**：慢机器 / CI（真实 `sleep` 类等待会先崩）、并发与分片 flake、时区 / 日期 / 随机种子边界、跨文件全局状态污染、真实网络 / DB（全 mock）。
- **进阶检查**：`--sequence.shuffle`（随机顺序，可配 `--sequence.seed=<n>` 复现）与 `--maxWorkers=1`（单 worker）。
- **至少跑 3 个种子**：单种子通过不构成稳定性证据；**3 个种子全绿**才算 shuffle 干净。
- **经验值 ≠ 推导值**：`sleep(...)` 的真墙钟与 `nextTick()` 的「够用」轮数都是经验值，慢机会崩；改它们前先看文件内注释。
- 本机基线读数与历史对照见 [`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。

## 测试替身与浏览器验证

### async 组件替身（`defineAsyncComponent`）

**症状**：替身形状给错时子组件不会挂，渲染成空注释节点并打`[Vue warn]: Component is missing template or render function: { default: … }`。
此时业务断言不是在测页面，是在测一个不存在的元素 —— 红得莫名其妙，也**可能一路绿**。这条红被误判成页面 bug 已发生过多次，成本是把人引到错误的文件里。

约定（`defineAsyncComponent` 的 loader 返回值）：

1. **必须是模块形状**：`async () => ({ __esModule: true, default: comp })`。 只写 `{ default: comp }` 会被当成「组件本身」—— 它只对 `__esModule` /
   `Symbol.toStringTag === "Module"` 解包 `.default` ⇒ 空注释节点 + 上面的警告。
2. **组件用 `setup()` + `h()`**：与生产构建一致、不依赖模块解析条件。

**可执行判据（先判替身，再判业务）**：spec 里出现 `defineAsyncComponent` 替身时，**必须先**断言目标子组件真的挂上（`find(...).exists()` 或 `findComponent(...).exists()`），
**再**断言业务行为。差别是可读性而非「会不会红」：没有这条时，同一个错误替身会让红落在业务断言上（消息指向「元素找不到」⇒ 你会去查页面）；有这条时红落在替身判据上。

**自检**：正负两侧都钉着，别只跑正例；四例覆盖正例、负例 A（裸对象 + 有存在性判据）、负例 C（同一个错误替身 + 没有判据）、以及一条被证伪的假设。脚本与读数落在内部证据库，路径不写进公开文档。

**一条纠正**：「`vue` 是 runtime-only，所以替身不能写字符串 `template`」这半句在本包单测里不成立。Vitest 在 `node` 解析条件下把 `vue` 落到带编译器的开发构建 ⇒ 字符串 `template` 能正常编译。
runtime-only 的是 `package.json` 的 `module` 字段，那是给浏览器打包用的。⇒ 第 2 条保留，但理由是「与生产构建一致、不依赖解析条件」。

### 真实浏览器

- 新增或修改 UI 合同、焦点 / 键盘行为、弹窗、流式交互或动画 / 过渡时，必须用真实浏览器验证；组件单测不能替代 Playwright 证据。
- 新 E2E 禁止固定 `sleep` / `waitForTimeout`；用显式 timeout、readiness、事件或轮询。具体命令与超时策略见 `command-execution-strategies`。
- E2E 必须覆盖代表性移动 viewport；响应式改动至少检查移动与桌面。
- 截图断言只证明接近 baseline，不能不经 actual/diff 与 DOM/computed-style 复核就更新 snapshot。
- 不得无审查执行 snapshot 更新；必须先做视觉 diff review，并记录为何接受差异。
- 跨模块 API/SSE/持久化改动按 `xc-cross-cutting-checklist` 对齐契约、实现、测试与证据。

## 跨层与交互规则

- API、SSE 事件、TypeScript types、Pinia store、i18n 四层必须同波次同步；字段以 API/inventory 契约为准，不在 UI 私自重命名或猜测。
- 设置页 Provider 侧（ProviderHub、API 请求模板面板）与 Embedding 面板：层选择与「清除以继承」语义见 DEV-003 §3b；保存必须等真实 PUT 200；模板发布诊断来自 CP validator，UI 不得自动修复原文；
  embedding 固定模型与维度从 CP `contract` 读取，不硬编码；连接选择器按 `operation=chat` 过滤；连接名称 trim 后 1–40 个 code point 且不得含控制字符，DB 列宽仍为 128。
  连接弹窗不提供 scope 选择：新建取当前页 scope，编辑沿用连接自身 scope；实例层只给用户 / 工作区层的跳转入口，工作区层入口指向`/workspace/:id/settings?tab=config`。
- 工作区设置页：四 tab `config|mcp|skills|general` + 成员一级页 `/workspace/:id/members`；凭据 / 知识库在资源区（MCP / 技能层只给 `WorkspaceLayerMovedNotice` 指路卡）；
  `PUT /config/workspace/{domain}` 仍 `deprecated`；上下文逐 tab、禁写 localStorage（`workspaceContext` 唯一 SSOT）；历史链见 `settings-m2-migration-matrix.md`。
- 工作区成员**页**（不再是设置页 tab）：一级页 `/workspace/:id/members`， `WorkspaceMembersView.vue` 壳 + `WorkspaceMembersPanel` 承载列表 / 添加（按 username）/
  改角色 / 移除（AlertDialog 确认）；设置页成员 tab 已撤，`?tab=members` ⇒ 200 + watch 立即 `router.replace` 到成员页（e2e `toHaveURL` 钉终态）；
  `canViewMembers` 过滤渲染（VIEWER 不渲染）；readonly 传 `!canManageWorkspace`（EDITOR 只读）；错误按 `ApiError.problem.code` 映射，CP 权威、前端不复制授权逻辑。
- Composer 模型标签三段展示**已废止**（用户裁定：移除 composer 模型选择器）：`ModelPopover` 与工具栏入口已删除，composer 不再展示模型 / 连接段；
  模型绑定改为发送时自动补绑（`bind-defaults`）+ 引导弹窗，`modelDisplay.ts` 仅作为「发送时会用什么」的只读解析器保留。
- 凭据页：连接弹窗凭据三态 —— `inline` 输入 key 快捷新建 USER lease 凭据、`bind` 选择已有凭据（`credentialId`）、编辑态默认 `keep` 不动；互斥由 UI 保证（只发 `apiKey` 或只发 `credentialId`），
  CP 400 `apiKey and credentialId are mutually exclusive` 原文照显示；快捷新建成功后回填选中。 凭据页「关联到连接」反向入口（`PATCH /provider-connections/{id}` 换绑 + 引用计数 +
  删除 409 提示）仍在，两方向并存。
- **i18n 域文件的顶层键根在同一 locale 下必须全局唯一**：`src/i18n/index.ts` 按域合并，两个 `messages/<域>.ts` 写同一个根键时后者会整棵覆盖前者，叶子静默丢失而类型、单测、
  页面都不报。大域分片一律走深合并，或显式改 `scripts/i18n-key-baseline.json` （`node scripts/check-i18n-key-invariant.mjs --write-baseline`，丢键默认拒绝）；
  机器判据 `pnpm run gate:i18n-key-invariant` （同键集合变化会逐条点名 `lost=` / `added=`，另有不依赖基线的 `E_TOP_LEVEL_COLLISION`）。
- Vue `t()` 消息不得包含 `{...}` placeholder；locale 文本按实际插值参数编写。 机器判据：`mise run lint:i18n`（`scripts/i18n-scan.mjs`，只读三查：两侧键差集 /
  同键占位漂移 / 源码 `t("…")` 静态引用；通过时零输出）。改 locale 前后都跑它。
- 语言切换：唯一入口 `src/i18n/locale.ts#applyLocale` （同时写 `i18n.global.locale` 与 `<html lang>`）， 持久化经 `useSettingsStore().setLanguage` 落到 `xihe-language`
  （VueUse 字符串序列化 = raw 字符串，不是 JSON）；启动期由 `main.ts` 的 `initLanguage()` 统一应用。业务代码**禁止**直接写 `i18n.global.locale` 或改 `<html lang>`；
  新增语言只加 `SUPPORTED_LOCALES` 与两侧资源。
- **注意力预算**：视觉权重按注意力的用途分配，不按元素身份。判定新元素该不该上彩色先问三题：多常用 / 多不可逆 / 多难发现 —— **会误操作才值得上色**（例：「新建对话」低频可逆 ⇒ 中性）。
  层级：L0 表面 / L1 内容 / L2 可操作（中性）/ L3 强调（主 CTA、选中指示、焦点环，每屏 ≤2）/ L4 危险（红，每屏 ≤1，只在确认时出现）。状态矩阵：hover 只加浅底；
  **focus 必须环形轮廓且与 hover 可区分**；selected 用左侧指示条 + 浅底不整行填色；disabled 保持 ≥3:1；danger 红只染危险元素。判定细则见 DEV-011 §10。
- **页面高度链不变式**：`AppLayout` 在有页签栏（桌面 `/workspace/*`）时把 `main` 变 flex 列， 路由页放入 `min-h-0 flex-1 overflow-y-auto` 容器（`data-testid=workspace-route-viewport`）——
  **页面拿到的是页签栏以下的剩余高度**。会话列与 `ChatPanel` 必须逐层 `min-h-0` / `flex-1`；`h-full` 会因页签栏多出一整屏。全局路由（`/settings/*` 等）仍由 `main` 自身滚动，行为不变。
- 布局持久化：键与语义固定 —— 全局 `xihe-layout-global` = `{ navOpen, navWidth }`； 每 workspace `xihe-layout-ws:<id>` = `{ treeCollapsed, treeWidth, dockCollapsed, dockWidth,
  dockTabs, activeDockTab, dockMode, dockFocus, openTabs, activeColumn, openTarget }` （`dockMode` 恒 `"pinned"`，字段只为解析旧键而留；`dockModeManual` 已删）。
  **折叠态与宽度分开存**（收起不改宽度、展开回原宽）；登出清理 workspace 键。唯一实现入口 `composables/useWorkspaceLayout.ts`，不要另建第二份布局状态。
- **dock 恒为正常列**（pinned 语义），**不是** absolute overlay；浮窗两模式已退场。`DockMode = "pinned"` 单值 ⇒ 任何地方写 `"floating"` 编译失败，这就是防复活的门闩；
  `deriveDockMode` 与 `dockModeManual` 已删；读侧把旧值 `"floating"` 归一为 pinned，写侧恒落 `"pinned"`。浮窗在旧设计里曾有效，但用户已改判产品形态；
  随之作废的历史结论不要再当现行约束引用。历史与证据指针见[`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。
- 主列 640 是**提示线**不是硬底线：右栏开着且主列低于 `MAIN_COMFORT_MIN_WIDTH` 时先让导航面板，仍窄则主列破线两栏同行，首次破线一次性 `toast.info`，标记落 `xihe-main-floor-hint-shown`、登出随
  `clearLayoutStorage` 清。出口不是浮窗、不关 dock、也不切单栏；单栏只剩移动壳一个入口。派生规则与公式见 [`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。
- `--xh-composer-h` 发布链已整段删除，消费方为 0 ⇒ 别再把它当现行契约引用，也不要补一个「假消费方」续命。
- dockview 依赖保留但产品默认不使用：`WorkspaceDock.vue` 的 dockview 分支整段注释、`dockviewEnabled` 恒 false ⇒ 产品路径只有手写 dock 一条；
  `useDockview` prop 与 `globalThis.__xhUseDockview` 注入面默认 false。保留未删：`WorkspaceDockviewDock.vue`、`src/lib/dockview.ts`（含单测，仍须绿）、
  `styles/dockview-theme.css`、`dockview-vue` / `dockview-core` 依赖、`e2e/mock/pl0756-dockview.spec.ts`（已 skip）。**重新启用三步**：① 取消 import 与模板分支注释；
  ② 接 `import "dockview-vue/dist/styles/dockview.css"`（产品侧尚未引，且须排在`dockview-theme.css` 之前）；③ 先定键盘语义（dock 整体宽度 vs dockview 组边界）。
  设计史、序列化往返与三条硬约束见 [`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。
- 三处栏宽一律引用 `useWorkspaceLayout.ts` 常量（导航面板 / 文件树 / dock），不写字面量。
  分隔条统一：`role="separator"` + `aria-valuenow/min/max`、方向键走 `*_KEYBOARD_STEP`、
  `Home`/`End` 到边界、**双击复位默认宽**、拖拽时显示实时宽度浮标。
  窄屏夹取（`clampNavWidthForViewport`）**只影响渲染，不得写回**用户原值。防挤压按 spec §1.5-C；
  树不再进挤压模型（它是右栏的一个页签，宽度含在 `dockWidth` 里）；
  移动端抽屉开态宽度走 `mobileDrawerWidth`（永不负宽、永不出视口）。
- 工作区选择面：`/workspace` 在**无 tab 上下文**时渲染 `components/WorkspacePicker.vue` （角色取 `GET /workspaces` 权威值）；`WorkspaceView` 收到
  `400 WORKSPACE_CONTEXT_CONFLICT` / `409 WORKSPACE_CONTEXT_REQUIRED` 时**回选择面**，不得只弹 toast 成死路。
- **I6：登录响应里的 workspace 只是 fallback**，绝不写进 tab 上下文—— `stores/auth.ts` 的 `hydrateWorkspace` 不再用 `/workspaces/current` 回填；
  新建会话走路径形式 `POST /api/v1/workspaces/{workspaceId}/sessions`。本地模式免密自动登录分支删除后，I6 无例外。

## 错误面：错误码 → 文案

**唯一入口**：`src/lib/errorMessages.ts#presentCauseError(t, cause, fallback)` —— 返回 `{ copy, code, technicalDetail }`。新增或修改任何错误面**不得**手拼
`` `${code}: ${detail}` ``，也**不得**把 `ApiError.message` 当文案用（它就是 CP `detail`：可能是英文，或客户端兜底的 `API error 500`）。DEV-011「不得直显 CP 英文 detail」在代码侧就靠这一条收紧。

**两种面两种处置**（不要一律塞折叠控件；只有两档，别再开第三档形态）：

- **诊断面**：**持久在屏**的错误条 —— 设置 / 配置页（数据控制、工具面、变更面板、文件树、定时任务）与弹窗内的持久错误条都在这一档。弹窗内那条要同时满足三件才算诊断面：
  ① 持久在屏（不是自动消失的 toast）② 给出下一步动作③ 错误码是用户能报给管理员的报障凭据；三件缺一就走瞬时面。 处置：渲染 `copy`；`code` 与 `technicalDetail` 一起收进同一个 vendor `Collapsible`
  （**默认折叠**；两者都空时 `v-if` 不渲染空壳）。**码不许删、只挪进折叠区** —— DEV-011 §14.5 只豁免折叠内容，常在屏的码不在豁免内。
- **瞬时面**：toast、弹窗内的瞬时提示、聊天气泡（ChatPanel / SessionList / ApprovalModal / SSE 错误帧）—— 弹窗内持久错误条归上一档，不在此列。
  处置：只渲染 `copy`；原文交给同处 `logger.warn/error` 的 cause 留痕。

**「可复制」的语义随裁 ② 变了，文案必须跟着变**：码进折叠区后，「可见可复制」 只在**展开后**成立 ⇒ 凡文案要求用户「提供 / 报出错误码」，同一句就必须给出**动作**
（展开「技术详情」）。实做：`errors.unknownCode` 中英两侧同批改成「请展开「技术详情」，把其中的错误码报给管理员」—— 改前那句要求用户出示一个界面藏起来的东西。

**断言判据**：新错误面的单测三件事齐判 —— 可读文案在 + 不含错误码 + 不含 `API error \d+`。改既有断言同理：把「记录缺陷」的 `toContain("CODE")` 换成这一套，**不许只删不加**。
**挪码进折叠区时还要加第四件**：折叠态码节点**未渲染**（不是 `display:none`）、展开后出现并含码 —— 这是「不删只挪」的机器判据。

## Reka UI 交互陷阱

- `ComboboxContent position="popper"` 的触发器必须由 `ComboboxAnchor` 包裹，否则内容可能定位到视口外且没有报错。
- `CollapsibleTrigger` 已自带切换行为，不得再绑定一次 click，否则会双重翻转。
- `AlertDialogAction` 点击后**无条件关闭**（它是 `DialogClose` 的包装）；需要「校验失败保窗」或「确认后要执行副作用」时都别用它，改用普通 destructive `Button` + 显式控制关闭顺序。
  机制：点击 → 关闭先同步触发 `@update:open` → 待确认 payload 被清空 → 自己的 click handler 才跑、读到 `null` ⇒ 表现为「点了确认但一个请求都没发」。
  症状：确认框文案断言全过、请求计数 0，最容易被误判成「mock 没接上」；排查方向：先在 click handler 里打印它收到的 payload，是 `null` 就是本陷阱。
- MenuItem 的程序化选择不由 jsdom 覆盖；交互行为用 Playwright 验证。

## UI 预览（mock）工作流

- **禁止手写静态 HTML 预览稿**。所有 UI 预览、评审稿、宣传配图稿必须用**真组件 + mock 数据** 渲染——手写 HTML 只仿外形，组件、图标、间距与真实不一致。
- 载体优先 `preview.html` + `src/preview/main.ts`（Vite 多入口，独立 `createApp`，**不进产品路由**）；退路 `/__ui-preview` 路由且必须用 `import.meta.env.DEV` 守卫，生产不可达。
- 图标用 `@lucide/vue`；样式只用产品 token 与 `components/ui/*`；**不新增色阶、不引入第二套设计语言**。
- 全部 mock（本地对象 / ref），**不调任何 `/api/v1/**`**；每个区块在 1920×1080（最小）下单屏可截图、不跨屏截断；1440×900 只作为「窄屏不塌」的附加检查，不作为交付尺寸。
- 覆盖面为常态维护项：工作台主面板（含 TO / CC）、智能体面板、记忆面板、配置页（ProviderHub + API 请求模板）、凭据与角色页、审批卡与工具调用卡、空 / 加载 / 错误 / 无权限四态。
- 「页面上点了保存没反应」这类问题，真栈 E2E 才能发现；预览页只解决「看」，不替代 E2E 证据。
- **截图执行器** `packages/ui/scripts/ui-mock-shot.mjs` 是交付图的唯一拍法（自起自关 dev server，或 `--url` 复用已起的；连拍两次比 sha，抖动即非 0 退出）。
  **禁止手拍交付图**：手拍的 PNG 无法用「commit sha + 一条命令」重建。
- 探活、脏树证明、批次比对判据等执行细节见 [`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。

## UI 交付前自审（截图五维）

用户口径：UI 开发完成后先截图自审 ——「各个按钮的布局以及是否有意义；字体，图标，整体交互以及静态元素」。交付前（合入前）必须过这一遍；可 Lead 自审或派独立审阅卡，但**图与人眼判据都要留证**。

**五维 ↔ 六维映射**（两套口径并存，审阅时先声明用哪套）：按钮布局→B 一致性 + F 布局；按钮有意义→A 反馈与可用性；字体→C 层级与排版；
图标→B 一致性 + D 无障碍；交互与静态元素→E 内容与真实性 + A。六维判据全文见根池`ui-review` skill。

**五维判据（每条都要落到具体图 + 具体位置）**

| 维 | 要看什么 |
| --- | --- |
| 按钮布局 | 同组对齐、主次分明、间距一致、无孤立按钮 |
| 按钮有意义 | 每个按钮点下去都有可观察结果；无「点了没反应」与重复入口 |
| 字体 | 字阶连续、行高不拥挤、数字 / 代码用等宽、无中英混排错位 |
| 图标 | 同一语义同一图标、尺寸一致、有 `aria-label` / `title`、不用纯 emoji |
| 交互与静态元素 | 四态都有文案与出口；徽标计数与数据一致；描边 / 圆角同档 |

**做法**（钉在 commit 上，别用脏树）：

```text
1. node packages/ui/scripts/ui-mock-shot.mjs --url http://127.0.0.1:5199   # 复用已起的 mock 实例
2. 逐页看五维，每个问题写「页码 + 坐标/元素 + 现象 + 判据」，不写“感觉不好看”
3. 问题分三档：P0 阻断（点不动/数据矛盾）/ P1 明显（布局或语义错）/ P2 打磨（字阶/间距）
4. P0/P1 一律转卡，不许口头放过；P2 攒批
```

两条读数注脚（rem 轴 vs spacing 轴、rail footer 间距公式）与配套判据脚本见[`docs/ui-rules-detail.md`](docs/ui-rules-detail.md)。

## Session / Agent Principal

- 新建 Session 必须显式携带已绑定 Agent 的 `agentPrincipalId`（`POST /api/v1/sessions`）； principal-null 空 Session **不再**在首次发送前于 UI 选择 principal—— 会话身份绑定在创建时确定。
- Workspace Agent 管理面板读写 `/api/v1/workspaces/{id}/agents`，principal 创建走 `/api/v1/agent-principals`；创建与绑定分别授权（`CREATE_ACCOUNT` / `MANAGE_WORKSPACE_AGENTS`）。
  契约见根级 `spec/agent/principal-workspace-binding.md`。

## 权限边界

允许修改本包源码、测试与本包构建配置；新增依赖、破坏式 API、跨包协议变更和生产部署须先获批准。不得把 Mock E2E 当作真实链路完成证据，不得提交本地截图工件或凭据。

测试策略见 `test` 与 `playwright` skill；跨层契约同步见上方 checklist。

父级指南：[`A03-xihe/AGENTS.md`](../../AGENTS.md)。

## 配置页与设置信息架构

- 配置页来源展示：使用 `GET /config/{domain}/meta`，只读展示 source / 继承 / env 锁定；不出现锁定开关；Provider 连接的新建只在 User/Workspace 层。
- 管理员锁定：锁定页是独立 ADMIN 路由 `/settings/config-locks`，导航项仅 ADMIN 可见，非 ADMIN 直链渲染 403 视图；普通配置页只显示「由管理员锁定」徽标与原因并禁用控件，
  不提供锁定 / 解锁入口；env 锁定与管理员锁定必须用不同徽标与文案。
- 设置信息架构：层只由路由 `meta.settingsLayer` 定；域宇宙 / 矩阵以 `settingsIa.ts` 唯一 SSOT；组页 = `SETTINGS_GROUPS` 注册表（组 id ≠ 域 id）；后端缺口 = **标缺口的按钮**；权限两面不混用：
  `no-atom`（照常取数）vs `atom-denied`（403 卡、不挂载）。工作区层入口 = tab，计数以 `settingsIa.ts` 为准，不在此抄数；依据 `settings-m2-migration-matrix.md` §8.2。
- 管理员 Principal 授权：`/settings/principal-grants` 是独立 ADMIN 路由（nav 仅 ADMIN 可见，非 ADMIN 直链渲染 403 视图）；
  按 **username 精确匹配**（不折叠大小写）寻址，只写目标账号的 `source='direct'` 授权行； `CREATE_ACCOUNT` 的 resource 固定 `*`，`MANAGE_WORKSPACE_AGENTS`
  必须填具体 workspace UUID（禁 `*`，UI 负责格式校验与去重）；保存走 PATCH 差集，按回显 `changed:true|false` 展示（false = 幂等重放、无新审计）；
  错误按 `ApiError.problem.code` 映射本地化文案，**不得直显 CP 英文 detail**；无权限的 Agent 创建 / 绑定入口必须给出指向本页的可操作提示。
