# UI 规则参考册

本册承载 `packages/ui/AGENTS.md` 的考据、历史沿革与实测读数，供追溯与复查；**规则与判据以 `../AGENTS.md` 为准**，本册不另立第二份规则。

## 1. lint 门与 warnings 基线

`pnpm run lint` 用 keep-going 跑完 `package.json` 声明的全部门；门数与清单以汇总行为准，本册也不复制门数（抄数必漂）。

### 1.1 oxlint

- 启用 `typescript`、`import`、`unicorn`、`oxc` 插件。
- Vitest 插件作用于 `src/**/__tests__/**`、`src/**/*.spec.ts`、`src/**/*.test.ts`，阻断 `require-mock-type-parameters` 与 `require-to-throw-message`，其他 Vitest 规则保持关闭。
- 门的判据只有 `0 error`；warnings 是基线不是门，不设阈值、不因涨落判红。
- warnings 的当前基线由 `oxlint-warning-baseline.json` 记录；读数随文件增删与规则集变化漂移，引用前先现跑一次，并带上命令与时刻。
- Vue 插件与 template lint 不属于当前门禁，TypeScript / SFC 类型检查由`pnpm run typecheck`（`vue-tsc --noEmit`）负责。
- template lint 是**已知限制**（现状仅 `<script>` 被 lint）：等待 oxlint 原生支持，跟踪 oxc language-plugins umbrella #23207 / Phase-1 #24597 与
  [oxc compatibility 页](https://oxc.rs/compatibility.html)；复查触发条件为 oxlint 版本升级或出现真实 template 结构缺陷（`v-for` 缺 key、重复属性等）。

### 1.2 oxfmt

- 版本固定在 `package.json`；`.oxfmtrc.jsonc` 显式设置 `tabWidth: 4`、`printWidth: 100`，忽略 Markdown 与 `AGENTS.md`，`proseWrap` 保持未设置以维持原有零漂移行为。
- 全包格式已在 formatter 波次全量应用；新增 / 修改文件必须保持已格式化，禁止整包随意 `--write` 后不经 diff 复核入库。

### 1.3 豁免登记册与互斥对

完整登记册（主块 / 文件级 / 三档 / 测试块的表与 fence，含 begin/end 标记）在[`lint-rule-registry.md`](lint-rule-registry.md)；`check-lint-rule-registry.mjs` 读该文件，
`AGENTS.md` 只留分类判据与计数哨兵。

分类：

- **类 F · 与格式化器轴冲突**：oxfmt 已接管该面（或规则会让代码变差）。恢复条件 = 先做一次性机械重排并单独提交（diff 全审），且用 2 例样本证明 oxfmt 不会反向改写。
- **类 S · 风格取向**（仓库与规则方向相反，或规则对互斥）：恢复条件 = 先定仓库口径并写进指南（含互斥对处理），再一次性重排。
- **类 Z · 当前 0 命中**：恢复条件 = 直接打开（零存量成本），同批删掉登记行。
- **类 V · 测试专用块**：只作用于测试文件；恢复条件 = 收敛测试风格时逐条打开。

互斥对登记表（任一侧单独打开都会让存量大面积红，**必须同时定口径**）：

| 互斥的两族 | 症状 | 正解 | 被否决方案 |
| --- | --- | --- | --- |
| `no-ternary` ↔ `unicorn/prefer-ternary` | 一侧禁用三元、另一侧要求用三元 | 先定口径再一次性重排 | 单侧打开 |
| `import/no-named-export` ↔ `import/prefer-default-export` | 禁具名导出 vs 要默认导出 | 同左 | 单侧打开 |
| import/no-namespace ↔ consistent-type-imports | type-only 命名空间两侧相反 | 前者收窄到值形态 | 单侧打开 |
| oxc/no-map-spread ↔ prefer-object-spread | map 内浅拷贝两族互报 | 抽具名函数让 spread 离开回调体 | assign / clone / 本地 helper 均撞另一族 |

登记计数哨兵：主块、文件级 / 工具面、测试区三档、测试块四段合计为一个总数；与登记册不符时**以 `check-lint-rule-registry.mjs` 读数为准**并回改哨兵行，不手改数字。

## 2. 单测稳定性基线

`AGENTS.md` 给的是判据；本节是历史读数与对照片，用于判断漂移方向。

- 取样口径：同 commit、同机、`CI=1`、串行，每轮起前与止后 HEAD 相同且 `dirty=0`。
- 旧文档里的 `test:unit -- <spec>` 是历史用法（当时确实那样跑），不可复制到现行流程。
- 历史读数记录过 `Test Files` / `Tests` / `skipped` / `Duration` 及其极差，并记录时间构成（transform / setup / import / tests / environment）。
- 结论：耗时涨的主要是 import 与环境开销，不是用例本身变重 ⇒ 抱怨「单测变慢」时先看加载与环境，不要默认是用例变重。
- 顺序依赖：`--sequence.shuffle` 曾暴露少量文件的顺序依赖（可复现），而 `--maxWorkers=1` 全绿 ⇒ 污染只在多 worker 场景；隔离单跑那些文件也全绿。
- 种子敏感性：单种子 shuffle 通过不构成证据；实测出现过 2/3 通过，其中一条是已知偶发、另一条换种子才照出来。
- 经验值例子：`SessionMonitorPanel.spec.ts` 的 `sleep(...)` 与`MessageListVirtual.spec.ts` 的 `for (round < 4) nextTick()` 都是经验值，慢机会崩；改它们前先看文件内注释。

## 3. async 组件替身

- 自检脚本在内部证据库（一次性探针）：四例为正例绿、负例 A（裸对象 + 有存在性判据）红在判据上、负例 C（同一错误替身 + 没有判据）红在业务断言上、另一例是被证伪的假设。
  退出码 0 = 四个都对上，1 = 与预期不符，2 = 环境问题或仓库里残留临时 spec。
- 被证伪的假设：「`vue` 是 runtime-only，所以替身不能写字符串 `template`」。实测 Vitest 在 `node` 解析条件下把 `vue` 落到带编译器的开发构建（`dist/vue.cjs.js`），
  字符串 `template` 能正常编译；探针两例通过就是这条读数。runtime-only 的是 `package.json` 的 `module` 字段（`dist/vue.runtime.esm-bundler.js`），那是 Vite 给浏览器打包用的。
- 旧说法已在 `WorkspaceResourcesView.spec.ts` 内逐条收口，不是并列保留；该文件注释里留了哨兵 fixture 路径，解析条件真变了它会红。

## 4. 工作台 dock 与主列

### 4.1 浮窗退场

- 浮窗两模式在旧设计里是有效设计（视口断点 + 手选优先 + 非模态），只是用户后来改判了产品形态；「判据被推翻」不等于「floating 是 bug」。
- 随之作废的历史结论：浮动态底边让开 composer、浮动态不得带 `h-full`、「只有 floating 允许阴影」、「floating 不是模态」——不要再当现行约束引用；pinned 态的 flex 让位语义仍然有效。
- 代码现状：`DockMode = "pinned"` 单值；`deriveDockMode` 与 `dockModeManual` 字段已整段删除；`dockMode` 字段只为解析旧键而保留；`WorkspaceDockviewDock.vue` 的 `mode` prop 与
  `addFloatingGroup` 分支同批删除；相关 locale 键已删。

### 4.2 主列提示线

- `computeWorkbenchSqueeze` 不再返回 `forceSingleColumn`（字段物理删除，复活即编译失败），主列低于提示线时原样返回；`WorkspaceWorkbench` 桌面恒两栏（`containerMode` 只看 `isMobile`）。
- 首次破线 `toast.info` 一次（`workspace.mainFloorHint`），标记落`xihe-main-floor-hint-shown`、登出随 `clearLayoutStorage` 清。
- 单栏只剩移动壳（`isMobile`）一个入口。
- 页签栏高度按实际渲染核对，不要沿用名义值记账；布局算式先核实量纲再写。
- 该高度链断裂曾造成两个症状：消息视口不限高（`clientH == scrollH`，长会话滚不动）与
  dock 底部被裁一整条页签栏。两者都应视为回归，不是样式偏好。
- 历史裁决与证据见内部决策台账与内部证据库，不在公开文档复述编号。

### 4.3 dockview 设计史

- 两个渲染分支并存、**持久面单一 writer 不变**（`xihe-layout-ws:<id>` 的`dockTabs` / `activeDockTab` / `dockWidth` / `dockMode` / `activeColumn` / `openTarget`）；
  dockview 序列化只作投影，往返纯函数在 `src/lib/dockview.ts`。
- 三条硬约束：① `DOCKVIEW_OPTIONS.proportionalLayout` **必须 false**；② `theme` 只能传 `dockview-core` 的 `themeLight` **对象**（字符串抛 `TypeError`）；
  ③ **jsdom 不能测 dockview**，集成验证一律 Playwright，单测只覆盖 `lib/dockview.ts`。
- 复活面：`features/workspace/components/WorkspaceShellDockview.vue` （一个实例横跨中栏 + 右栏，树是可关可重开的面板）；`useDockview` prop 与 `globalThis.__xhUseDockview` 注入面已复活但默认 false。
  dockview 的基础 CSS 已在该壳内引入（排在 `styles/dockview-theme.css` 之前，宿主加 `.dockview-host` 类让变量映射生效）。
- sash 键盘契约由 `components/dockSashA11y.ts` 承担：量纲是**相邻两组占比**，不是 dock 像素宽（后者有持久键、前者没有，塞进同一手柄会让 `aria-valuenow` 播错值）。
- 树宽只在折叠态锁死，展开态是产品夹取区间；单栏投影用库自身的`api.maximizeGroup(panel)`（面板级 `setVisible` 被 dockview 显式 Omit，不可用）。
- 已知边界：树是独立 group，单栏右 active 时投在右栏的树会被一起遮，翻旗时须 Playwright 裁。

## 5. 截图自审的两条读数注脚

两条注脚都是「名义值 vs 实渲染」的坑，判据必须能被第二人复算。

### 5.1 双轴：rem 轴 ≠ spacing 轴

- **rem 轴**（字号 / 行高，基数 16 px）：`--text-sm` = `0.875rem` = 14 px；`--text-sm--line-height` = Tailwind 默认 `calc(1.25 / 0.875)` ⇒ 20 px；这条轴与 `--spacing` 无关。
- **spacing 轴**（`p-*` / `gap-*` / `size-*` / `m*-*`，基数 `--spacing` = Tailwind 默认 `0.25rem` = 4 px；`main.css` 的 `:root` 不再覆盖它）：
  `p-2` / `gap-2` ⇒ 8、`size-4` ⇒ 16、`h-8` ⇒ 32、`ml-3.5` ⇒ 3.5 × 4 = 14。
- 所以「图标 12/16/20 档」是**名义档**：实渲染走 spacing 轴乘积，`size-4` ⇒ 16 px；名义 16 档在 4 px 栅格下可达（更早的 3.5px 栅格下是 14）。
- 反例：`GlobalRail.vue` 旧注释把 3.5 单位的乘积当像素值，实测小于名义值，已改成固定左内距修掉。**注释里的算式同样是读数，也得能被复算。**
- 判据脚本：内部证据库的 rail-metrics 脚本（`channel: chrome-beta` / 1920×1080 / dpr 1）读 `rail-metrics.json`：`rows[*].box.h` = `h-8` = 8 × `--spacing`；
  行内 `svg` 盒 = 4 × `--spacing`；`fontSize` = 14px（rem 轴，与 `--spacing` 无关）。拿旧栅格时代的读数去对图即判为假缺陷。

### 5.2 rail footer 动作组与框架控件组的间距

- `SidebarFooter` 是 vendor 的 `gap-2 p-2 flex flex-col` ⇒ 子项间距 = `gap-2` = 8 px； 在「动作组（设置 / 退出登录）」与「框架控件（收起）」之间插 vendored
  `SidebarSeparator`（`Separator` 的 `h-px`）⇒ 组间 = 8 + 1 + 8 = 17 px，末行 centerY 相对上一行 = 导航行高 + 17。
- **判据：钉公式，不钉派生数** —— `footer` 末行 centerY − 上一行 centerY = 导航行高 + (2 × `gap-2` + 1)，其中 `gap-2` = 2 × `--spacing`。行高变了而派生数留在文档里 ⇒ 静默过期。
- 两条独立基准（不随行高变）：`[data-sidebar="separator"]` 的 rect `h` = 1，其上下 `gap` = `gap-2`。跑法与 rail-metrics 同口径，取数时刻写进报告。
- 四条「看起来像微调」的非法改法：① `gap-2` 改任意值；② 去掉 separator 只留间距； ③ **重新覆盖 `--spacing`**；④ 把 `SidebarSeparator` 换成 `my-[8px]` / `mt-[…]`
  任意值 class（把 token 换成魔数，却看起来像微调）。出现任一条即判回归。

## 6. 错误面实证

- 门曾在真栈判红过一次「权限原子 / 枚举常量」形态，样例是常在屏的 `CHECKPOINT_UNAVAILABLE`：那不是 HMR 噪音，是**两把尺子在同一面上打架**；码进折叠区后该面已收敛。
- 曾出现「文案要求用户出示一个界面藏起来的东西」：码进折叠区后，要求「提供 / 报出错误码」的句子必须同时给出展开动作。

## 7. 截图执行器

- 探活：两条路径都先探活，候选列表**并行**打 —— vite 自己打印的 `Local:` host → `127.0.0.1` → `localhost` → `[::1]`，**每个请求各自短超时**，所以一个挂住的请求吃不掉整个预算。
- 探不通时 exit 2 并打印每个 URL 的尝试次数 / 最后一次耗时 / 错误码 + 一层 TCP 直连诊断（区分「没人听」与「听了但 HTTP 不应答」）+ vite 输出尾部；`--url` 复用模式在 TCP 也连不上时快速失败。
- manifest 记 `server: { mode: "spawned"|"reused", base, readyVia }` —— 图是自起拍的还是复用拍的，事后可从 manifest 读。
- 自检：`node packages/ui/scripts/ui-mock-shot.mjs --selftest`（不开浏览器、不起 server）。
- 浏览器指纹：manifest 记 `browser: { channel, version, chromiumArgs }`，控制台也打一行。 换浏览器整张图就会变，而在此之前产物里没有任何字段能说明这件事 —— **靠反推才能知道的事实等于没有记录**。
- `--chromium-arg` 可重复传、原样进 `chromium.launch` 的 `args` （例：`--chromium-arg=--disable-gpu` 强制软件合成），用于把「同一 commit 两批图不一样」的变量逐个关掉。

## 8. 脏树交付与批次比对

### 8.1 脏树交付的判据是「证明」而不是「树干净」

- 脏树仍然默认拒拍（`git status --porcelain` 非空即 exit 1），但可用 `--allow-dirty --dirty-proof <json>` 出交付批次。
- **每个**脏路径必须给一条**可复算命令**，脚本亲自跑它，把 `command` / `exit` / 实际 `output` 一起写进 `manifest.dirtyNonRendering`；缺一条就 exit 1 点名缺哪条。
- 证明里写 `expect: "empty"` 时「命令有输出」直接报错。
- 旧口径「交付图不得带 `allowDirty: true`」已废止：它把手段（干净树）当目的， 结果是任何队友的未提交 WIP 都能永久卡死交付，而唯一出路（动别人的文件）恰是被禁止的 ——
  **一条会把人逼去做被禁止之事的门是负价值门**。
- 证明文件本身通常不进 git，所以 manifest 只能钉住它的 `sha256_16`（`dirtyProof`）：那个 `path` 只是当时的位置，丢了证明文件就无法复算；要留证据就把证明 JSON 一起归档。

### 8.2 批次比对

- 旧判据「逐字节相同才对」隐含「截图是纯确定性的」这个假设，而滚动帧的抗锯齿覆盖率取整会受合成路径影响 ⇒ **判据会假红**；一条会假红的判据会被绕过，且绕过它的人是对的。
- 现行判据：**通过 = 逐字节相同达到多数张，且差异张必须给出「坐标清单 + 每点通道与 Δ + 差异像素占全图比例 + 该位置是否落在文本字形 / 布局 / 位移上」**；
  差异落在内容（字形 / 布局 / 位移 / 颜色语义）⇒ 不通过；只落在抗锯齿覆盖率最低位（每通道 ≤1 LSB）⇒ 通过，但必须记为「**合成级差异**」。
- **注意**：判「通过」与「机制已查明」是两件事 —— 前者靠四条互相独立的排除证据（内容 / 浏览器构建 / 服务路径 / 树内 WIP 各自堵死一条替代解释），后者才需要合成假设被验证。

## 9. 设置信息架构与锁定

- 层只由路由 `meta.settingsLayer` 定；域宇宙 / 矩阵以 `settingsIa.ts` 唯一 SSOT；组页 = `SETTINGS_GROUPS` 注册表（组 id ≠ 域 id）。
- 权限两面不混用：`no-atom`（照常取数）vs `atom-denied`（403 卡、不挂载）。
- 管理员锁定页是独立 ADMIN 路由，锁记录只存 flag + reason + actor，值落 instance 行；生效链 env > lock > workspace > user > instance > code。
- env 锁定与管理员锁定必须用不同徽标与文案；普通配置页只显示徽标与原因并禁用控件。
