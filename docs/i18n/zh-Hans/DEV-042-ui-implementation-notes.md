---
title: DEV-042 - UI 实现约定与陷阱
category: dev-guide
sidebar_order: 42
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-11-27
description: UI 包的实现约定与陷阱：Reka patch、单测稳定性、异步组件替身、dock、截图、错误面、交付证据与设置信息架构。
tags:
  - ui
  - testing
  - implementation
  - pitfalls
---

# DEV-042 UI 实现约定与陷阱

本文承接 [DEV-010](DEV-010-ui-architecture.md) 的架构与 [DEV-011](DEV-011-ui-checklist.md) 的检查清单，
只记录实现侧的约定、反例和可复算判据。
工程门的阈值与 lint 登记见 [DEV-041](DEV-041-ui-engineering-gates.md)。
规则与判据以 `packages/ui/AGENTS.md` 为准；本文不另立第二份执行入口。

## 1. 适用范围

| 主题 | 适用场景 |
| --- | --- |
| Reka patch | 升级 `reka-ui`、处理 Select/Tab 键盘行为 |
| 单测稳定性 | 判定“本机稳定”或排查顺序依赖 |
| 异步组件替身 | 页面单测中 mock `defineAsyncComponent` |
| dock 与主列 | 工作台布局、持久化、dockview 复活 |
| 截图与交付 | UI 自审、mock 截图、脏树批次比对 |
| 错误面 | 新错误提示、错误码、技术详情折叠 |
| 设置信息架构 | 配置页、权限面、锁定链 |

## 2. Reka UI Select/Tab patch 退役

### 2.1 现行结论

`patches/reka-ui@2.11.0.patch` 让 Select 弹层里的 Tab 关闭弹层并把焦点前移到触发器之后，
而不是把 Tab 无条件吞掉。
上游已在 PR `unovue/reka-ui#3168` 修好并合入 `v3` 分支，但当前没有已发布稳定版包含它。
因此 patch 仍必须存在；退役只在“上游发布了等价稳定版本”后发生。

### 2.2 事实与判定

机器判据是：

```bash
cd packages/ui
node scripts/check-reka-select-tab-patch.mjs --registry
node scripts/check-reka-select-tab-patch.mjs --upstream
```

结论口径：

| 本地 dist | 上游 tarball | 结论 | 含义 |
| --- | --- | --- | --- |
| 关层前移 | 吞掉 | `PATCH_REQUIRED` | 是 patch 在干活，不能删 |
| 关层前移 | 关层前移 | `PATCH_OBSOLETE <版本>` | 上游自带，可退役 |
| 吞掉 | 吞掉 | `PATCH_DECLARED_NOT_APPLIED` | 声明了 patch 但没打上 |
| 吞掉 | 未对照 | `PATCH_REQUIRED` | 键盘可达性缺口 |
| 关层前移 | 未指定 | `PATCH_EFFECT_INSTALLED` | 只证现在起作用，不是退役许可 |

历史时序只用于解释为什么不能拿 alpha 试：
上游 PR 合并晚于 `3.0.0-alpha.0` 发布，所以 alpha 不可能含修复。
版本号与发布日期以 registry 现跑结果为准，不在本文固化。

### 2.3 缓存红线

`.vite/deps/reka-ui.js` 是第二个代码来源，可与 `dist` 各自独立过期：

- 缓存旧、dist 新时，行为验证会假红。
- 两者都旧时，会假绿。

因此门在 `dist` 与预打包副本结论不一致时拒绝给结论：
`exit 2`，`INCONCLUSIVE_CACHE_STALE`。
要求先运行：

```bash
node scripts/check-reka-select-tab-patch.mjs --purge-cache
```

删缓存有副作用：正在跑的 dev server 会重新优化依赖，所以不能自动执行。

### 2.4 退役动作

1. 删 `patches/reka-ui@2.11.0.patch`。
2. 删 `pnpm-workspace.yaml` 的 `patchedDependencies` 里 `reka-ui@2.11.0` 那一行；
   `source-map-resolve@0.6.0` 保留。
3. 升 `reka-ui` 到含修复的版本并 `pnpm install`，lock 的 `patch_hash` 应消失。
4. 同批跑 `packages/ui/e2e/real/select-tab-apg.spec.ts`，必须仍绿。

反证要求：
删 patch 后若 spec 红在 `expect(locator).toBeHidden()` 的 `Received: visible`，
说明上游语义不等价；恢复 patch 并停下报告，不许改成“接受差异”。

### 2.5 同型待办

`patches/source-map-resolve@0.6.0.patch` 是 ESM default 导出兼容补丁，上游包已 deprecated。
可固化的同类判据是“装上的包是否已自带等价导出”，形态与本文一致：
读安装树并对照上游 tarball。
当前没有 reconfirm 机会，先登记待办，不写脚本。

### 2.6 为什么不接进 lint

1. 它读 `node_modules/` 与 npm registry，不是本仓源码；干净检出或 CI 无依赖，只能 `NOT_EVALUATED`。
2. 它红表示“上游发版了该退役”，不是本仓缺陷，不应阻断无关改动的 lint。
3. 正确触发点是升级卡与巡检，不是每次提交。

接线点：升 `reka-ui` 的依赖升级卡必须跑 `--upstream` 并把结论贴进卡面；巡检用 `--registry`。

## 3. 单测稳定性

### 3.1 本机稳定判据

同 commit、同机、`CI=1`、串行连跑 3 轮，以下四条同时满足才叫“本机稳定”：

| 判据 | 要求 |
| --- | --- |
| `Test Files` / `Tests` | 三轮计数一致 |
| `failed` | 三轮恒为 0 |
| `skipped` | 三轮恒等 |
| `Duration` | 极差 ≤ 5% |

一次全绿不算。

### 3.2 能测与不能测

能测出：

- 顺序性 / 随机 flake。
- 明显性能回归。
- “修完只跑一次”的假绿。

测不出：

- 慢机器或 CI 上的真实墙钟。
- 并发与分片 flake。
- 时区、日期、随机种子边界。
- 跨文件全局状态污染。
- 真实网络与 DB（当前全 mock）。

### 3.3 排查顺序

先用 `--maxWorkers=1` 判断是否多 worker 污染，再用 `--sequence.shuffle` 复现顺序依赖。
单种子通过不构成证据；至少跑 3 个种子，全部通过才算 shuffle 干净。

`sleep(...)` 的真墙钟与 `nextTick()` 的“够用”轮数都是经验值，慢机会崩。
改它们前先看文件内注释与历史证据，不按本地绿色直接推广。

## 4. 异步组件替身

### 4.1 症状

`defineAsyncComponent` 的替身形状给错时，子组件不会挂载，渲染成空注释节点，并打印：

```text
[Vue warn]: Component is missing template or render function: { default: … }
```

此时业务断言不是在测页面，是在测一个不存在的元素。
它可能一路绿，也可能红得莫名其妙。

### 4.2 约定

`defineAsyncComponent` 的 loader 返回值必须是模块形状：

```ts
async () => ({ __esModule: true, default: comp })
```

只写 `{ default: comp }` 会被当成“组件本身”，只对 `__esModule` 或
`Symbol.toStringTag === "Module"` 解包 `.default`，结果就是空注释节点。

组件用 `setup() + h()`：与生产构建一致，不依赖模块解析条件。

### 4.3 可执行判据

spec 里出现 `defineAsyncComponent` 替身时，必须先断言目标子组件真的挂上：

```ts
expect(wrapper.findComponent(Target).exists()).toBe(true)
```

再断言业务行为。
差别是可读性，不是“会不会红”：没有这条时，同一个错误替身会让红落在业务断言上，把排查引向页面。

### 4.4 一条纠正

“`vue` 是 runtime-only，所以替身不能写字符串 `template`”这半句在本包单测里不成立。
Vitest 在 `node` 解析条件下把 `vue` 落到带编译器的开发构建，字符串 `template` 能正常编译。
runtime-only 的是 `package.json` 的 `module` 字段，那是给浏览器打包用的。

第 2 条保留，但理由是“与生产构建一致、不依赖解析条件”。

## 5. 工作台 dock 与主列

### 5.1 浮窗退场

浮窗两模式在旧设计里是有效设计，只是用户后来改判了产品形态。
“判据被推翻”不等于“floating 是 bug”。

随之作废的历史结论：

- 浮动态底边让开 composer。
- 浮动态不得带 `h-full`。
- 只有 floating 允许阴影。
- floating 不是模态。

不要再把这些当现行约束引用；pinned 态的 flex 让位语义仍然有效。

代码现状：

- `DockMode = "pinned"` 单值。
- `deriveDockMode` 与 `dockModeManual` 已删除。
- `dockMode` 字段只为解析旧键而保留。
- `WorkspaceDockviewDock.vue` 的 `mode` prop 与 `addFloatingGroup` 分支同批删除。
- 相关 locale 键已删。

### 5.2 主列提示线

`computeWorkbenchSqueeze` 不再返回 `forceSingleColumn`；字段物理删除，复活即编译失败。
主列低于提示线时原样返回；`WorkspaceWorkbench` 桌面恒两栏，`containerMode` 只看 `isMobile`。

首次破线只提示一次：

- `toast.info` 使用 `workspace.mainFloorHint`。
- 标记落 `xihe-main-floor-hint-shown`。
- 登出随 `clearLayoutStorage` 清。

单栏只剩移动壳（`isMobile`）一个入口。

页签栏高度按实际渲染核对，不要沿用名义值记账；布局算式先核实量纲再写。
该高度链断裂曾造成两个回归：

- 消息视口不限高，长会话滚不动。
- dock 底部被裁一整条页签栏。

### 5.3 dockview 设计史与复活约束

两个渲染分支并存，持久面单一 writer 不变：

`xihe-layout-ws:<id>` 的 `dockTabs`、`activeDockTab`、`dockWidth`、`dockMode`、
`activeColumn`、`openTarget`。
dockview 序列化只作投影，往返纯函数在 `src/lib/dockview.ts`。

三条硬约束：

1. `DOCKVIEW_OPTIONS.proportionalLayout` 必须为 `false`。
2. `theme` 只能传 `dockview-core` 的 `themeLight` 对象；字符串会抛 `TypeError`。
3. jsdom 不能测 dockview；集成验证一律 Playwright，单测只覆盖 `lib/dockview.ts`。

复活面：
`features/workspace/components/WorkspaceShellDockview.vue` 是一个实例横跨中栏与右栏的壳，
树是可关可重开的面板。
`useDockview` prop 与 `globalThis.__xhUseDockview` 默认 false。
dockview 的基础 CSS 已在该壳内引入，排在 `styles/dockview-theme.css` 之前；
宿主加 `.dockview-host` 类让变量映射生效。

sash 键盘契约由 `components/dockSashA11y.ts` 承担。
量纲是相邻两组占比，不是 dock 像素宽；后者有持久键，前者没有，塞进同一手柄会让
`aria-valuenow` 播错值。

树宽只在折叠态锁死，展开态是产品夹取区间。
单栏投影用库自身的 `api.maximizeGroup(panel)`；面板级 `setVisible` 被 dockview 显式
Omit，不可用。
已知边界：树是独立 group，单栏右 active 时投在右栏的树会被一起遮，翻旗时须 Playwright 裁。

## 6. 截图自审读数

### 6.1 rem 轴与 spacing 轴

| 轴 | 基数 | 例子 |
| --- | --- | --- |
| rem 轴（字号、行高） | 16 px | `--text-sm` = 0.875rem = 14 px |
| spacing 轴（padding、gap、size） | `--spacing` = 0.25rem = 4 px | `gap-2` = 8、`size-4` = 16、`h-8` = 32 |

所以“图标 12/16/20 档”是名义档，实渲染走 spacing 轴乘积。
名义 16 档在 4 px 栅格下可达；更早的 3.5 px 栅格下是 14。

反例：旧注释把 3.5 单位的乘积当像素值，实测小于名义值。
注释里的算式同样是读数，也得能被复算。

判据脚本读取 `rail-metrics.json`：

- `rows[*].box.h` = `h-8` = 8 × `--spacing`。
- 行内 `svg` 盒 = 4 × `--spacing`。
- `fontSize` = 14 px，属 rem 轴，与 `--spacing` 无关。

拿旧栅格时代的读数去对图，即判为假缺陷。

### 6.2 rail footer 间距

`SidebarFooter` 是 vendored `gap-2 p-2 flex flex-col`，子项间距 = `gap-2` = 8 px。
在“动作组（设置 / 退出登录）”与“框架控件（收起）”之间插 `SidebarSeparator`
（`Separator` 的 `h-px`）：

```text
组间 = 8 + 1 + 8 = 17 px
末行 centerY 相对上一行 = 导航行高 + 17
```

判据钉公式，不钉派生数：

```text
footer 末行 centerY − 上一行 centerY = 导航行高 + (2 × gap-2 + 1)
```

两条独立基准：

- `[data-sidebar="separator"]` 的 rect `h` = 1。
- 其上下 `gap` = `gap-2`。

四条“看起来像微调”的非法改法：

1. `gap-2` 改任意值。
2. 去掉 separator 只留间距。
3. 重新覆盖 `--spacing`。
4. 把 `SidebarSeparator` 换成任意值 class。

出现任一条即判回归。

## 7. 错误面

### 7.1 唯一入口

`src/lib/errorMessages.ts#presentCauseError(t, cause, fallback)` 返回：

```ts
{ copy, code, technicalDetail }
```

新增或修改任何错误面都不得手拼 `` `${code}: ${detail}` ``，
也不得把 `ApiError.message` 当文案用。
它就是 CP `detail`，可能是英文，或客户端兜底的 `API error 500`。

### 7.2 两档处置

| 面 | 例子 | 处置 |
| --- | --- | --- |
| 诊断面 | 设置、配置、数据控制、工具面、变更面板、文件树、定时任务、弹窗持久错误条 | 渲染 `copy`；`code` 与 `technicalDetail` 进默认折叠的 vendor Collapsible |
| 瞬时面 | toast、弹窗瞬时提示、聊天气泡、SSE 错误帧 | 只渲染 `copy`；原文交 logger 留痕 |

弹窗内那条要同时满足三件才算诊断面：
持久在屏、给出下一步动作、错误码是用户能报给管理员的凭据。
缺一就走瞬时面。

错误码不许删，只挪进折叠区。
“可复制”的语义随裁变了：码进折叠区后，“可见可复制”只在展开后成立。
凡文案要求用户“提供 / 报出错误码”，同一句必须给出展开动作。

### 7.3 断言判据

新错误面的单测三件事齐判：

- 可读文案在。
- 不含错误码。
- 不含 `API error \d+`。

挪码进折叠区时再加第四件：
折叠态码节点未渲染（不是 `display:none`），展开后出现并含码。

## 8. 截图执行器

`packages/ui/scripts/ui-mock-shot.mjs` 是交付图的唯一拍法。
它自起自关 dev server，或通过 `--url` 复用已起的实例；连拍两次比 sha，抖动即非 0 退出。

### 8.1 探活

探活候选并行打：

1. vite 自己打印的 `Local:` host。
2. `127.0.0.1`。
3. `localhost`。
4. `[::1]`。

每个请求各自短超时，所以一个挂住的请求吃不掉整个预算。
探不通时 `exit 2`，并打印每个 URL 的尝试次数、最后一次耗时、错误码，
加一层 TCP 直连诊断，区分“没人听”与“听了但 HTTP 不应答”。
`--url` 复用模式在 TCP 也连不上时快速失败。

### 8.2 manifest

manifest 至少记录：

- `server: { mode: "spawned"|"reused", base, readyVia }`。
- `browser: { channel, version, chromiumArgs }`。

图是自起拍的还是复用拍的，事后从 manifest 读；换浏览器整张图会变，靠反推等于没有记录。
`--chromium-arg` 可重复传，原样进 `chromium.launch` 的 `args`。

自检：

```bash
node packages/ui/scripts/ui-mock-shot.mjs --selftest
```

它不开浏览器、不起 server。

## 9. 脏树交付与批次比对

### 9.1 脏树交付判据

脏树默认拒拍：`git status --porcelain` 非空即 `exit 1`。
可用 `--allow-dirty --dirty-proof <json>` 出交付批次。

每个脏路径必须给一条可复算命令，脚本亲自跑它，把 `command`、`exit`、实际 `output`
一起写进 `manifest.dirtyNonRendering`。
缺一条就 `exit 1` 点名缺哪条；证明写 `expect: "empty"` 时，命令有输出直接报错。

旧口径“交付图不得带 `allowDirty: true`”已废止：
它把手段（干净树）当目的，结果是任何队友的未提交 WIP 都能永久卡死交付。

证明文件本身通常不进 git，所以 manifest 只能钉住它的 `sha256_16`（`dirtyProof`）。
那个路径只是当时位置；丢了证明文件就无法复算，要留证据就把证明 JSON 一起归档。

### 9.2 批次比对

旧判据“逐字节相同才对”隐含“截图纯确定性”这个假设。
滚动帧的抗锯齿覆盖率取整会受合成路径影响，所以旧判据会假红。

现行判据：

- 通过 = 逐字节相同达到多数张。
- 差异张必须给出坐标清单、每点通道与 Δ、差异像素占全图比例、该位置是否落在文本字形 / 布局 / 位移上。
- 差异落在内容（字形 / 布局 / 位移 / 颜色语义）⇒ 不通过。
- 只落在抗锯齿覆盖率最低位（每通道 ≤ 1 LSB）⇒ 通过，但记为“合成级差异”。

“通过”与“机制已查明”是两件事。
前者靠四条互相独立的排除证据：内容、浏览器构建、服务路径、树内 WIP 各自堵死一条替代解释。
后者才需要合成假设被验证。

## 10. 设置信息架构与锁定

### 10.1 层与 SSOT

- 层只由路由 `meta.settingsLayer` 定。
- 域宇宙与矩阵以 `settingsIa.ts` 唯一 SSOT。
- 组页是 `SETTINGS_GROUPS` 注册表；组 id ≠ 域 id。
- 后端缺口 = 标缺口的按钮。

权限两面不混用：

| 面 | 行为 |
| --- | --- |
| `no-atom` | 照常取数 |
| `atom-denied` | 403 卡，不挂载 |

### 10.2 锁定链

锁记录只存 flag、reason、actor，值落 instance 行。
生效链：

```text
env > lock > workspace > user > instance > code
```

管理员锁定页是独立 ADMIN 路由，锁记录只存 flag + reason + actor，值落 instance 行。
env 锁定与管理员锁定必须用不同徽标与文案。
普通配置页只显示徽标与原因，并禁用控件。

## 11. 验收清单

- Reka patch 仍存在且 `--upstream` / `--registry` 的结论已解释。
- 单测稳定性读数按四条判据成组出现，不以一次全绿代替。
- async 替身先断言组件存在，再断言业务行为。
- dock 持久面与 `pinned` 单值未被复制出第二份。
- 截图 manifest 记录 server 与 browser 指纹。
- 脏树交付每个路径都有可复算证明。
- 错误面按诊断 / 瞬时两档处置，码只挪不删。
- 设置页层、SSOT、权限两面与锁定链未被混用。
