# 文件长度门：为什么是自研而不是 oxlint（task-1030）

> 机器门：`node scripts/check-file-size.mjs`（`pnpm run gate:file-size`），已接进 `pnpm run lint` 的 gate 链。
> 基线：`packages/ui/file-size-baseline.json`，只能由脚本 `--write-baseline` 生成/收缩。

## 为什么不直接用 oxlint

**oxlint 1.83.0 不实现任何长度规则。** 判据是直接 grep 运行时插件表（[实测]，2026-11-24，`packages/ui`）：

```text
$ node -e "console.log(require('oxlint/package.json').version)"
1.83.0
$ Select-String -LiteralPath node_modules/oxlint/dist/plugins.js -Pattern <rule> -SimpleMatch
max-lines: 0
max-lines-per-function: 0
max-statements: 0
max-depth: 0
complexity: 0
max-nested-callbacks: 0
```

六条规则在 `node_modules/oxlint/dist/plugins.js` 中**全部零命中**：即使写进 `.oxlintrc.json`，oxlint 也不会报（未知规则被忽略），所以「配置一下就行」这条路不存在。

补充事实：

- 本门加入前，17 个 `scripts/check-*.mjs` 里没有一个量文件长度；`check-lint-rule-registry.mjs` 只管「`off` 规则要在登记册写明理由」。
- `oxlint-warning-baseline.json` 的 `byRule` 没有任何长度规则（同上，规则不存在）。
- 登记册里的 `max-statements` 是**单函数语句数**且已 `off`，与「文件长度」不是同一维度，不能替代本门。

因此本门是自研的**文件级**长度检查，不是重复 oxlint 已有的能力。若未来 oxlint 原生支持 `max-lines`，应优先删掉本门并改用规则；届时需同步删掉本文件与 `file-size-baseline.json`。

## 阈值（首版）

| 范围 | warn | error |
| --- | ---: | ---: |
| 通用 `.ts` / `.vue` | > 500 行 或 > 24,000 B | > 900 行 或 > 48,000 B |
| `src/i18n/messages/**` | > 900 行 或 > 90,000 B | > 1,200 行 或 > 120,000 B |
| `*.d.ts` | 豁免（逐项登记在基线 `$exempt`） | 豁免 |

取值理由：

- **行数是主信号**：500 行是「一个文件开始难以整体阅读」的经验线，900 行是「必须拆」的硬线。
- **字节是兜底**：单行几千字符的生成/内联数据文件行数可能不高但体积过大；24,000 / 48,000 B 约对应 500 / 900 行的常见 TS 密度（约 48–53 B/行）。
- **i18n 文案放宽**：`src/i18n/messages/**` 以键值文案为主，行数密度天然高（实测 60–65 B/行），按卡面放宽到 1,200 行 error；warn 定在 900 行作为提前信号。
- 扫描范围：`src/**` 的 `.ts` / `.vue`，整目录跳过 `__tests__`、`preview`、`e2e`（测试与预览不是产品源文件）。

## ratchet 语义

与 `oxlint-warning-baseline.json` 同一手法，但记录的是每文件 `{ lines, bytes }`：

| 情形 | 结果 |
| --- | --- |
| 不在基线，且超 error 阈值 | **exit 1**（新文件不许一上来就超标） |
| 在基线，但行数或字节变大 | **exit 1**（存量只许变小） |
| 在基线，且变小 / 文件消失 | 打印 `SHRINK` 提示，不阻断 |
| 在基线，持平且仍超 error | 允许（计入报告首行「存量 N 个允许超标」；该 N 是**当前仍超 error 的条目数**，不等于基线 `total` = 基线收录的条目总数，见「已提交增长如何裁决」§遗留判据缺口） |

基线生成/收缩：

```powershell
cd packages/ui
# 逐条吸收（唯一推荐形态，task-1068）：只有被点名的条目会写成新允许值
node scripts/check-file-size.mjs --write-baseline --only <相对路径>[,<相对路径>…]
# 显式整批重写：必须写理由，且抬高/新增后超 error 阈值的条目仍被拒
node scripts/check-file-size.mjs --write-baseline --all --reason "<为什么整批都该被接受>"
# 已消失/已变小的条目录账：点名 + --prune
node scripts/check-file-size.mjs --write-baseline --only <路径> --prune
```

> **不给 `--only` 也不给 `--all` ⇒ 门直接拒绝（exit 1）**，不再「顺手生成」。原因见判据 4：
> 旧行为会把扫描树里所有未裁决增长一次吸收，门对这类增长永久失明（task-1054 实测 `CHANGED_COUNT=6`）。
> 写盘前一律先打印 `ABSORB-MANIFEST`（每条：旧值→新值、命中的 error 阈值、`over-warn`/`over-error` 分区），
> 这份清单同时就是证据文件的内容。

**基线于 2026-11-24 生成时同时扫描了 `HEAD` 与工作树的并集**（`--root . --root <HEAD 快照>`，同路径取最大值）：当时工作树里 task-1027 正在把 `src/i18n/index.ts` 拆成 `src/i18n/messages/**`，若只按工作树写基线，`HEAD`（`i18n/index.ts` 9,431 行）会立刻被判成「新超标」。并集保证基线对两棵树都成立；等 task-1027 合入后，`src/i18n/index.ts` 条目会以 `SHRINK 已消失` 提示，届时用 `--prune` 收账。

## 什么情况允许重生成基线（task-1041，2026-11-25）

`--write-baseline` 会把扫描树里的**当前值**写成新的允许值，对「基线内变大」的文件等于**永久放行这类增长**。
所以重生成不是收尾动作，而是**裁决动作**，必须同时满足下面四条；缺任何一条 ⇒ 不重生成，改成把文件拆小。

1. **逐文件写明「为什么必须变大」**，落在卡面或本文件，不接受「功能需要」这类空泛理由。
   可接受的理由形态只有**结构性必需**：新增了一个独立的交互控件 / 能力实体，无法用改写既有行表达，
   且**已经**用它替换掉的旧实现的删行抵扣过（判据：`git diff --numstat <commit>^ <commit> -- <file>` 的净增数
   与 diff 里的新增实体一一对得上）。
   反例（一律不允许写进基线）：加注释、加日志、加参数拼装、复制粘贴第二段分支、纯格式换行。
2. **该增长必须有测试钉住**——新增的控件/分支要有断言引用它，否则它属于可删项，应先删再重生成。
   判据不是「有测试文件」，而是测试里真的按 `data-testid` / 导出名选中了新增的那一处。
3. **增长后仍低于 error 阈值**。超 error 的增长只能拆，不能靠重生成基线消化——本门的存量豁免只发给
   「历史遗留」，不发给「刚刚变胖」。
4. **只重生成裁决过的那几条，禁止顺手吸收别的**。**由门强制，不再靠人自觉**（task-1068）：
   ```powershell
   cd packages/ui
   node scripts/check-file-size.mjs --write-baseline `
     --only src/components/settings/RoleBindingsPanel.vue `
     --only src/views/settings/RolesView.vue
   ```
   判据由门自己执行，四条都是**机器判据**而不是纪律：
   - `--only` 未点名的条目与 `$exempt` **从旧基线原样复制**（构造性事实，不是事后比对）；
   - 点名了但既不在基线也没扫到 ⇒ `E_ONLY_UNKNOWN` **exit 1**（禁止静默忽略，否则「以为吸收了」是假绿）；
   - **抬高 / 新增**后越过该路径命中的 error 阈值 ⇒ `E_ABSORB_OVER_ERROR` **exit 1** 且基线不动
     （判据 3 的机器化）；收窄与删除不受此限——棘轮本来就要往下压；
   - 实际改写条目数 0 ⇒ `E_ABSORB_EMPTY` **exit 1**（「什么都没吸收」不算成功）。

   **判据 3 的唯一例外通道（可审计，不是绕过）**：`--allow-over-error --reason "<文本>"`，
   且**只能与 `--only` 同用**（禁止给 `--all` 开口子）。它只放行被点名的那几条，清单里打
   `OVERRIDE`、stderr 打 `WARN E_ABSORB_OVER_ERROR_OVERRIDE` 并逐条回显理由。
   缺 `--reason` ⇒ exit 2；没有这个开关时跨 error 一律拒写。使用场景仅限「Lead 明确裁定
   某条已 delivered 的他卡增长必须吸收以解除阻塞」——`task-1068` 用过一次（见下文
   `settings.ts` 那条），属**登记在案的例外**，不是常规路径。

   吸收前先打印 `ABSORB-MANIFEST`：每条给出旧值→新值、命中的 error 阈值与 `over-warn`/`over-error` 分区，
   跨 error 线的条目带 `BLOCKED` 标记。这份 stdout 直接落证据文件。

   > **历史背景（task-1054，2026-11-25）**：在 `--only` 落地之前，`buildBaseline()` 没有任何逐路径选择参数，
   > 「只重生成裁决过的那几条」用单条命令**做不到**——只能靠 `git archive` 导出快照树、把未获吸收的文件
   > 回退到增长前的 blob，再整树重生成（即下一节的「裁决树」）。那条通道**依赖执行体自觉构造正确的树**，
   > 一旦漏回退一个文件就静默吸收未裁决增长。`--only` 把这层自觉换成门内判据，裁决树流程随之退役。
   > 快照树仍有一个用途：在**固定 rev** 上复算基线读数（主检出被多方共用时 HEAD 会漂）。

   吸收后必须**双向复跑**留证：① 对被吸收的那棵树，剩余 `FAIL` 必须**恰好等于未裁决/未吸收项，一条不少**；
   ② 连续两次同样命令的产物必须逐字节相同（第二次因 `E_ABSORB_EMPTY` 拒写也算自证：
   文件 SHA256 不变，且它不会「多吸收」任何东西）。

另外两条自证要求：同一输入状态连续两次 `--write-baseline` 的**内容**必须逐字节相同（`generatedAt`
除外——脚本在内容等值时保留旧值；task-1068 起第二次会以 `E_ABSORB_EMPTY` 拒写，文件 SHA256 不变，
证明它不会「多吸收」任何东西）；`$exempt` 的理由由脚本原样继承，**不接受**为了过门往 `$exempt`
里手工加路径。

> **禁止的做法**：改 `THRESHOLDS` 常量来「让门变绿」。「基线变小」和「阈值放宽」是两回事——
> 前者是把某个文件的历史读数往下压（收紧），后者是对全仓所有文件一次性放行（放宽）。
> 阈值变更属独立裁决，不在任何收缩卡的写域内。

本次（task-1041）据此重生成，逐条去向：

| 条目 | 变化 | 依据 |
| --- | --- | --- |
| `src/composables/api.ts` | 6,682 / 283,793 → **移出基线**（实 210 行） | task-1032 按域拆分，已低于 warn，`--prune` 收账 |
| `src/i18n/index.ts` | 9,431 / 587,587 → **移出基线**（实 111 行） | task-1027 按 32 域拆分，同上 |
| `src/components/settings/SettingsSidebar.vue` | 644 / 35,751 → 639 / 35,675 | task-1023 净变小（+63/−68），纯收缩 |
| `src/components/sidebar/Sidebar.vue` | 620 / 30,872 → **626 / 31,413** | 见下条裁决，满足判据 1–3 |

`Sidebar.vue` 的 +6 行裁决（`583ce8326`，2026-11-24 用户裁定「新建工作区」一步直达）：

- 构成是 `+1` 图标 import、`+2` 注释净增、`+10` 新增独立 `+` 按钮、`−7` 删除被取代的菜单项、
  触发器改属性 `±0`，`git diff --numstat` 实测 `19/13` ⇒ 净 **+6**，与 +541 B 同源。
- **必需性**：旧实现是 `+` → 菜单 →「添加 Workspace」两步。要一步直达就必须让 `+` 成为
  **直接触发** `openAddWorkspace` 的 `button`，而原来的 `+` 是 `DropdownMenuTrigger`，同一次点击
  不能既是直达又是开菜单 ⇒ 两个控件必须并存，`+10` 属新增实体而非改写；紧邻的 chevron 菜单
  承接导入源，被取代的菜单项 `−7` 已抵扣。抽公共 class 常量不会减少行数（+1 常量 −0 模板行），
  且属源码重构，不在本卡写域。
- **测试钉住**：`src/components/__tests__/Sidebar.spec.ts` 13 处断言按 `sidebar-new-workspace` /
  `sidebar-workspace-actions` / `sidebar-import-source` 选中新增控件；
  `e2e/mock/task-1023-first-click.spec.ts` 断言直达后 `sidebar-add-workspace` 数量为 0。
- **仍低于 error**：626 行 / 31,413 B « 900 行 / 48,000 B，属「比基线大」而非「超限」。

## 已提交增长如何裁决（task-1054，2026-11-25）

适用场景：增长**已经进了 develop 历史**（引入提交已 delivered），但门在 HEAD 上因此变红。
典型成因不是有人洗绿，而是**时序**——基线收缩卡与增长卡并行，收缩发生在增长入库之前。

### 三步固定流程

1. **先定基准 rev，再取证**。主检出被多方共用时 HEAD 会漂；本卡开工到收尾期间 develop 前进了 8 个提交。
   做法：`git archive` 导出**固定 sha** 的 `packages/ui` 到 `H:\zeotmp\<任务>\`，用**该快照自带的**
   `check-file-size.mjs` 与**该快照内的**基线跑门。这样读数是「某个 commit 的事实」，
   与谁在改工作树无关。若基准与卡面写下的 sha 不同，必须核 `git diff --stat <卡面 sha> <实际 sha> -- <文件>`
   证明差异不改变裁决，并留在 `drift-note.txt`。
2. **逐条按上面判据 1–3 判定，产出裁决表**（四要素：diff 摘要 / 必要还是冗余 / 处置 / 吸收理由）。
   `git diff --numstat <commit>^ <commit> -- <file>` 给净增，逐 hunk 看净增的**是什么**（新控件？注释？文案键？）。
   「内容必要」与「该文件不该再长」是两个独立问题——**判据 3 回答后者**，
   超 error 阈值的增长一律判「必须拆小」，不接受「功能需要」作为吸收理由。
3. **用 `--only` 实现选择性吸收**（task-1068 起由门强制，不再需要构造裁决树）：
   ```powershell
   cd packages/ui
   node scripts/check-file-size.mjs --write-baseline --only <获吸收路径> [--only <路径>…]
   ```
   未点名的条目从旧基线原样复制，所以「其余条目逐字节不变」是构造性事实；跨 error 线的抬高/新增会被
   门直接拒写。旧流程（`git archive` 导出快照树 + 把未获吸收文件回退到增长前 blob）已退役，
   只保留「在固定 rev 上复算读数」这一用途。
   验收：① 吸收前打印的 `ABSORB-MANIFEST` 里获吸收项是 `raise`/`add`，其余项不出现或不带 `BLOCKED`；
   ② 吸收后同一棵树剩余 `FAIL` **恰好等于未裁决/未吸收项，一条不少**（反洗绿的正面证据）；
   ③ `git diff -- file-size-baseline.json` 只出现被吸收项（+ `generatedAt`）。

### 谁有权重生成基线

- **只有逐条裁决过这些增长的卡**有权跑 `--write-baseline`，且必须写清「本卡吸收了哪几条、为什么」。
- **实施增长本身的卡不得自己吸收自己的增长**（自己给自己发豁免）。它们的正确动作是：
  要么在卡面把文件拆小后再提交，要么把增长如实留在门红里并把裁决交给一张独立的门卡。
- 「门在 HEAD 上红」不是把工作树改脏来掩盖的理由，也不是让**别的卡**代为吸收的理由。

### 什么情况下允许吸收（收紧表述）

| 条件 | 允许吸收 | 必须拆小 |
| --- | --- | --- |
| 判据 3（增长后仍低于 error 阈值） | 满足 ⇒ 才进入下面两行 | **不满足 ⇒ 一票否决**，与改动是否必要无关（唯一例外：判据 4 里的 `--allow-over-error` 可审计通道，须 Lead 明确裁定并写理由） |
| 判据 1（结构性必需，已抵扣删行） | 独立控件/能力实体，且新增行与被取代旧实现一一对应 | 加注释、加日志、加参数拼装、复制粘贴分支、纯格式换行 |
| 判据 2（测试钉住） | 测试按 `data-testid` / 导出名**选中了新增那一处** | 只有「同目录存在测试文件」不算 |
| 并行冲突面 | 该文件被少量卡声明写域 | 该文件已是多卡热点 ⇒ 优先拆，别加行 |

最后一行是 task-1054 补的判据：超长文件在并行开发下是**冲突放大器**（用户裁定
「代码超长会导致并行开发冲突」）。[实测] 判据方式 = 对 `internal/A03-xihe/cards/active/*.md` 的
`write_scopes` 统计各热点被声明次数；本轮 `WorkspaceAgentsPanel.vue` 被 10 张卡、`ChatPanel.vue` 被 6 张卡声明，
与已拆的 `i18n/index.ts`（9,431 行）、`composables/api.ts`（6,683 行）是同一形态。
⇒ 这类文件**即使这次增长合理，也判「必须拆小」**，因为它已经越过「靠基线豁免继续长」的临界点。

### 本次（task-1054）逐条去向

裁决表全文：`internal/A03-xihe/evidence/2026-11-25-gate-red-at-head/adjudication.txt`
（基准 rev `5adff46b6`；卡面写下的是 `0aa91a21e`，除 `messages/workspace.ts` +171 B 外逐字节相同）。

| 条目 | 变化 | 处置与依据 |
| --- | --- | --- |
| `WorkspaceMembersPanel.vue` | 505 / 22,264 → **520 / 23,114** | **吸收**。判据 1–3 全过：新增 `<label>` + `aria-labelledby` 与空态提示两个 a11y 控件；被 `WorkspaceMembersPanel.spec.ts:437/447/453` 按键名与 `data-testid` 选中；520 行 « 900 行 error，余量 380 行 |
| `ChatPanel.vue` | 2,154 → 实 2,193，**基线不动** | **必须拆小**。+39 行内容必要（F21 失败条点名连接/模型，`ChatPanel.spec.ts:1700` 已钉住），但 2,193 行是 error 900 的 2.4 倍 ⇒ 判据 3 一票否决。去向：**task-1069**（`blocked_by: task-1058`） |
| `WorkspaceAgentsPanel.vue` | 3,231 → 实 3,266，**基线不动** | **必须拆小**。同上，且为全 UI 最大源文件（error 的 3.6 倍）；测试已钉住（`WorkspaceAgentsPanel.spec.ts:140/2691/2694`）。去向：**task-1069** |
| `WorkspaceEnvironmentView.vue` | 1,252 → 实 1,285，**基线不动** | **必须拆小**。指纹折叠属必要改造（`WorkspaceEnvironmentView.spec.ts:1270` 已钉住），但已超 error。它是 5 条里唯一「切出约 400 行即可降到 error 线下」的，单位收益最高。去向：**task-1069** |
| `messages/chat.ts` | 1,295 → 实 1,297，**基线不动** | **必须拆小**（+2 行是上一条的配套文案，抽掉即功能坏）。1,297 « i18n error 1,200。去向：**task-1062 已存在**，不新建卡 |
| `messages/workspace.ts` | 2,238 → 实 2,254，**基线不动** | **必须拆小**。8 个新键 × 2 locale + 3 处去术语化改写，逐条必要；2,254 行 = i18n error 的 1.88 倍，只靠基线豁免才是绿的。去向：**task-1062** |

⇒ **本卡不产生「门变绿」**。吸收 1 条后 develop 上仍有 5 处红，且**必须**仍有——
这 5 处是「尚未拆分」的事实，不是「还没重生成基线」的事实。

### 本次（task-1068）逐条吸收

task-1016（`0ea1b9d3e`，设置区表格图标按钮补可访问名称）让门从 5 红变 7 红。
两条都判 **吸收**（判据 1–3 全过，且都远低于 error 900 行），用 `--only` 落盘，其余 59 条逐字节不变：

| 条目 | 变化 | 依据 |
| --- | --- | --- |
| `src/components/settings/RoleBindingsPanel.vue` | 591 / 24,132 → **592 / 24,266** | 新增 a11y 属性 1 行 / 134 B；592 行 « error 900，余量 308 行 |
| `src/views/settings/RolesView.vue` | 552 / 23,823 → **560 / 24,463** | 新增表格图标按钮可访问名称 8 行 / 640 B；560 行 « error 900，余量 340 行 |
| `src/i18n/messages/settings.ts` | 3,070 / 193,845 → **3,070 / 193,849** | **判据 3 例外（`--allow-over-error`，Lead 明确裁定）**：+4 字符来自 **task-1051**（已 delivered）把 en `configGroupBudget` 由 `Run budgets` 改成 `Per-run budgets`，**不是本卡增长、不是 task-1016**。该文件 3,070 行 / 193,849 B 早已是 i18n error（1,200 行 / 120,000 B）的 2.56 / 1.62 倍，属既存超 error 存量；这次只 +4 B，门默认按判据 3 拒写，本卡用例外开关吸收以解除所有 lane 的 L1/L2 阻塞，**不改变「该文件必须拆小」的事实**（拆分去向 task-1062 的 i18n 域拆分线）。 |

吸收判据（`[实测]` 证据 `internal/A03-xihe/evidence/2026-11-25-file-size-only-absorb/`）：
固定 rev 树 `32acbb3c2` 上 `FAIL` 7 → 5；其余 5 条（task-1054 判「必须拆小」，去向 task-1069）
的条目值逐字节不变；对超 error 文件跑 `--write-baseline --only` 被门拒写（`E_ABSORB_OVER_ERROR`）。

### 遗留判据缺口（缺口已由 task-1068 关闭）

- ~~[源码] 共享门缺 `--only <path>` 与「吸收前打印将要改写的条目清单」~~ ⇒ **task-1068 已补**：
  `--only` 逐条吸收 + `ABSORB-MANIFEST` 吸收前清单 + 跨 error 线拒绝 + `E_ONLY_UNKNOWN` /
  `E_ABSORB_EMPTY`。判据 4 因此从「靠构造快照树 + 靠自觉」改为「由门强制」；旧的裁决树流程退役。
- [实测] `pnpm run lint`（`packages/ui`）的其余红门不属本节，归属对应在办卡（`oxlint` /
  `write-invalidate` 属 task-1058 的「让 lint 链在 HEAD 变绿」；`file-size` 剩下的 5 条属 task-1069）。
- **本卡更正一句旧表述**（原「ratchet 语义」节末行）：基线 `total` 记的是**条目数**，
  报告首行的「存量 N 个允许超标」记的是**当前仍超 error 的条目数**，两者不等价（本次 `total=61`
  而报告为「存量 17」）。读门输出时以报告行为准，别拿 `total` 当超标数。

## 豁免

- `*.d.ts` 一律豁免（纯类型声明，无运行时代码）；生成器会把扫描到的每个 `.d.ts` 写进基线 `$exempt` 并附理由。
- 其他需要豁免的路径必须手工在基线 `$exempt` 里逐项写明理由 —— 但基线本体仍只由脚本生成；给已有的 `$exempt` 条目保留理由由 `--write-baseline` 原样继承。
- 豁免项只跳过判定，不隐藏读数：报告里会打印 `exempt N`。

## 已知边界

- 只做**文件级**长度，不做单函数长度/复杂度（oxlint 无对应规则，自研 AST 分析不在本卡范围）。
- 行数口径为 `wc -l`（换行符计数，末尾无换行补 1），不做「有效代码行」扣除。
- 本门不要求消除存量；存量拆分由 task-1031（i18n 二次拆）与后续卡推进。
