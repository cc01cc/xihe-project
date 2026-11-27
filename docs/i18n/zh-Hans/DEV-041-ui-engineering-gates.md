---
title: DEV-041 - UI 工程门（文件长度、lint 豁免、spec 类型）
category: dev-guide
sidebar_order: 41
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-11-27
description: UI 包的三道工程门：文件长度、lint 豁免登记、spec 类型检查，以及基线棘轮、反证与排障方式。
tags:
  - ui
  - lint
  - typecheck
  - engineering-gates
---

# DEV-041 UI 工程门

本文覆盖 `packages/ui` 的三道工程门：文件长度、lint 豁免登记与 spec 类型检查。
路由、组件和交互规则见 [DEV-010](DEV-010-ui-architecture.md) 与 [DEV-011](DEV-011-ui-checklist.md)；
UI 实现约定与历史读数见 [DEV-042](DEV-042-ui-implementation-notes.md)。

## 1. 适用范围

| 门 | 入口 | 主要产物 |
| --- | --- | --- |
| 文件长度 | `node packages/ui/scripts/check-file-size.mjs` | `packages/ui/file-size-baseline.json` |
| lint 豁免登记 | `node packages/ui/scripts/check-lint-rule-registry.mjs` | 本文附录 A |
| spec 类型 | `node packages/ui/scripts/typecheck-spec.mjs` | `packages/ui/scripts/typecheck-spec-baseline.json` |

三道门都采用同一条基线纪律：存量可以缩小，新增必须解释；门的退出码只表示当前树是否越过判据，不表示存量债务已经清零。

## 2. 文件长度门

### 2.1 门的职责

文件长度门量的是单个产品源文件的行数与字节数，不是单函数复杂度。
它已接进 `pnpm run lint` 的 gate 链，也可以单独运行：

```bash
cd packages/ui
node scripts/check-file-size.mjs
pnpm run gate:file-size
```

### 2.2 为什么自研而不依赖 oxlint

oxlint 当前不提供文件级长度规则。写进配置的未知规则会被忽略，不会报错，也不会产生 warning。
复查时直接读取运行时插件表，而不是记忆版本号：

```bash
cd packages/ui
node -e "console.log(require('oxlint/package.json').version)"
node -e "const p=require.resolve('oxlint/dist/plugins.js');console.log(p)"
rg -n 'max-lines|max-lines-per-function|max-statements|max-depth|complexity|max-nested-callbacks' \
  node_modules/oxlint/dist/plugins.js
```

判断口径：

- 六类长度规则在运行时插件表中零命中 ⇒ oxlint 不能替代本门。
- `oxlint-warning-baseline.json` 没有长度规则 ⇒ warnings 基线也不覆盖这一面。
- 登记册里的 `max-statements` 是单函数语句数，和文件长度不是同一维度。
- 若未来 oxlint 原生支持 `max-lines`，优先删本门并改用规则；届时同步删除基线。

### 2.3 阈值

| 范围 | warn | error |
| --- | ---: | ---: |
| 通用 `.ts` / `.vue` | > 500 行或 > 24,000 B | > 900 行或 > 48,000 B |
| `src/i18n/messages/**` | > 900 行或 > 90,000 B | > 1,200 行或 > 120,000 B |
| `*.d.ts` | 逐项登记在基线 `$exempt` | 逐项登记在基线 `$exempt` |

取值理由：

- 行数是主信号，字节是兜底；生成式或内联数据文件可能行数低但体积大。
- i18n 文案以键值为主，行密度高，因此单独放宽。
- 扫描范围是 `src/**` 的 `.ts` / `.vue`；`__tests__`、`preview`、`e2e` 整目录跳过。

### 2.4 ratchet 语义

| 情形 | 结果 |
| --- | --- |
| 不在基线，且超 error 阈值 | `exit 1`，新文件不许一上来就超标 |
| 在基线，但行数或字节变大 | `exit 1`，存量只许变小 |
| 在基线，且变小或消失 | 打印 `SHRINK`，不阻断 |
| 在基线，持平且仍超 error | 允许，计入“存量 N 个允许超标” |

报告首行的“存量 N 个允许超标”是当前仍超 error 的条目数，不等于基线 `total`。
读门输出时以报告行为准，不拿 `total` 当超标数。

### 2.5 基线写入

```powershell
cd packages/ui
# 逐条吸收：只有被点名的条目会写成新允许值
node scripts/check-file-size.mjs --write-baseline --only <相对路径>[,<相对路径>…]

# 点名录账：条目消失或变小后收账
node scripts/check-file-size.mjs --write-baseline --only <路径> --prune

# 显式整批重写：必须写理由；抬高或新增后越过 error 的条目仍被拒
node scripts/check-file-size.mjs --write-baseline --all --reason "<理由>"
```

不给 `--only` 也不给 `--all`，门直接拒绝。原因是一次整树重写会把未裁决增长永久吸收，门从此失明。

`--only` 的四条判据由门执行：

- 未点名条目与 `$exempt` 从旧基线原样复制。
- 点名但既不在基线也没扫到 ⇒ `E_ONLY_UNKNOWN`，`exit 1`。
- 抬高或新增后越过该路径的 error 阈值 ⇒ `E_ABSORB_OVER_ERROR`，基线不动。
- 实际改写条目数为 0 ⇒ `E_ABSORB_EMPTY`，`exit 1`。

写盘前打印 `ABSORB-MANIFEST`，逐条给出旧值、新值、命中的阈值和 `over-warn` / `over-error` 分区。
这份清单就是证据文件内容。

### 2.6 什么时候允许重生成基线

`--write-baseline` 是裁决动作，不是收尾动作。必须同时满足四条：

1. 逐文件写明为什么必须变大。
   只接受结构性必需，并且已经被替换掉的旧实现抵扣过。
2. 增长必须有测试钉住。
   测试要按 `data-testid`、导出名或其他可定位锚点选中新增的那一处。
3. 增长后仍低于 error 阈值。
   超 error 的增长只能拆，不能靠重生成基线消化。
4. 只重生成裁决过的那几条。
   由 `--only` 强制，禁止顺手吸收别的增长。

反例：加注释、加日志、加参数拼装、复制粘贴第二段分支、纯格式换行，都不算“结构性必需”。

唯一例外通道是 `--allow-over-error --reason "<文本>"`，且只能与 `--only` 同用。
它只放行被点名的条目，清单打 `OVERRIDE`，stderr 打 `WARN E_ABSORB_OVER_ERROR_OVERRIDE` 并回显理由。
没有这个开关时，跨 error 一律拒写。

### 2.7 已提交增长如何裁决

适用场景：增长已经进了主干历史，但门在 HEAD 上因此变红。
典型成因不是有人洗绿，而是基线收缩与增长提交的时序。

固定步骤：

1. 先定基准 rev，再取证。
   主检出被多方共用时 HEAD 会漂，必须用固定 sha 的树复算。
2. 逐条判定。
   四要素是 diff 摘要、必要还是冗余、处置、吸收理由。
3. 用 `--only` 选择性吸收。
   未点名条目从旧基线原样复制，因此“其余条目不变”是构造性事实。
4. 双向复跑。
   剩余 FAIL 必须恰好等于未裁决项；连续两次同样命令的产物必须逐字节相同。

只有逐条裁决过这些增长的卡有权跑 `--write-baseline`。
实施增长本身的卡不得自己吸收自己的增长；要么先拆小，要么把门红如实交给独立裁决卡。

### 2.8 裁决案例

| 案例 | 结论 |
| --- | --- |
| `api.ts` 与 `i18n/index.ts` 按域拆分后低于 warn | `--prune` 移出基线 |
| `Sidebar.vue` 为“新建工作区”增加直达按钮 | 新增独立控件，测试钉住，且仍低于 error ⇒ 吸收 |
| `WorkspaceMembersPanel.vue` 增加 a11y 标签与空态提示 | 新控件被测试选中，且仍低于 error ⇒ 吸收 |
| `ChatPanel.vue`、`WorkspaceAgentsPanel.vue`、`WorkspaceEnvironmentView.vue` 超 error | 内容必要也必须拆小，不能靠基线吸收 |

超长文件在并行开发下是冲突放大器。
若某文件已被多张卡声明写域，即使这次增长合理，也优先拆小。

### 2.9 豁免与已知边界

- `*.d.ts` 一律豁免；生成器会把扫描到的每个 `.d.ts` 写进基线 `$exempt` 并附理由。
- 其他豁免必须逐项写明理由，且理由由 `--write-baseline` 原样继承。
- 本门只做文件级长度，不做单函数长度、复杂度或有效代码行扣除。
- 行数口径为 `wc -l`，末尾无换行补 1。

## 3. lint 豁免登记与 warnings 棘轮

### 3.1 两道门

| 门 | 判据 |
| --- | --- |
| `check-lint-rule-registry.mjs` | `.oxlintrc.json` 的每条 `off` 都在附录 A 有登记行，且没有过期登记 |
| `check-lint-warnings.mjs` | 任一 rule 族的 warning 数不得超过 `oxlint-warning-baseline.json` 的 `byRule` |

登记门回答“为什么关”；warnings 棘轮回答“关了以后有没有继续恶化”。
两者都不能替代 review，也不表示规则本身永远不会恢复。

### 3.2 规则分类

| 类 | 含义 | 恢复条件 |
| --- | --- | --- |
| F | 与格式化器轴冲突 | 先做一次性机械重排并单独提交，再用样本证明 oxfmt 不反向改写 |
| S | 风格取向，或两条规则互斥 | 先定仓库口径并写进指南，再一次性重排 |
| Z | 当前零命中 | 直接打开，同批删登记行 |
| V | 测试专用块 | 收敛测试风格时逐条打开 |

“修起来麻烦”不能当关闭理由。坏的规则留在共享档，不因“这是测试”就变成好事。

### 3.3 oxlint 与 oxfmt

oxlint 启用 `typescript`、`import`、`unicorn`、`oxc` 插件。
Vitest 插件只作用于测试文件，阻断 `require-mock-type-parameters` 与 `require-to-throw-message`。
门的判据只有 `0 error`；warnings 是基线不是门，不因涨落判红。

Vue template lint 当前不属于门禁，只有 `<script>` 被 lint；类型检查由 `vue-tsc --noEmit` 承担。
这是已知限制，不是允许绕过。

oxfmt 的版本与参数以 `package.json` 和 `.oxfmtrc.jsonc` 为准。
新增或修改文件必须保持已格式化；禁止整包随意 `--write` 后不经 diff 复核入库。

### 3.4 测试区与互斥对

测试专用块只作用于 `src/**/__tests__/**`、`src/**/*.spec.ts`、`src/**/*.test.ts`。
它只阻断 `require-mock-type-parameters` 与 `require-to-throw-message`，其余不强制。

`no-console` 不是风格偏好，而是规则作用域与代码性质不匹配：
CLI、测试与 E2E 的 stdout 就是接口；产品面不豁免，改用 `logger.warn`。

互斥对必须同时定口径，单侧打开会让存量大面积红：

| 互斥的两族 | 症状 | 正解 |
| --- | --- | --- |
| `no-ternary` ↔ `unicorn/prefer-ternary` | 一侧禁三元，另一侧要求用三元 | 先定口径再一次性重排 |
| `import/no-named-export` ↔ `import/prefer-default-export` | 禁具名导出 vs 要默认导出 | 同左 |
| `import/no-namespace` ↔ `consistent-type-imports` | type-only 命名空间两侧相反 | 前者收窄到值形态 |
| `oxc/no-map-spread` ↔ `prefer-object-spread` | map 内浅拷贝两族互报 | 抽具名函数让 spread 离开回调体 |

`max-params` / `max-nested-calls` 在测试区的放宽不是 `off`，不进登记表，只按测试常态拉开阈值。

### 3.5 新增或恢复规则

1. 先在 `.oxlintrc.json` 做最小改动，确认命中的文件族与规模。
2. 在附录 A 对应表加行，写清类、实测命中和为什么 `off`。
3. 同步 `packages/ui/AGENTS.md` 的计数哨兵；计数以门读数为准，不手改数字。
4. 运行 `node scripts/check-lint-rule-registry.mjs --json`，要求 `missing=[]`、`stale=[]`。
5. 恢复规则时同批删登记行；零命中规则直接打开，不留“以后再说”。

### 3.6 warnings 棘轮

`check-lint-warnings.mjs` 按 `(族, 文件)` 计新增，总数只打印、不拦。
原因是一个族 +2、另一个族 −2 时，总数会被抹平。

默认 report-only；`--enforce` 时超出基线 `exit 1` 并点名新增族与文件。
`--write-baseline` 默认只吸收自己写面内的增长：

- `--scope <前缀>` 可重复，声明本次收账写面。
- 未给 `--scope` 时，任何族增长都算越界，拒写并 `exit 3`。
- `--allow-foreign` 才放行边界外新增，必须留痕并写入 `foreignAbsorbed`。
- 退出码：`0` 正常，`1` 门红，`2` 环境或 errors，`3` 收账边界拒绝。

改动旗标后必须跑 `node scripts/check-lint-warnings.mjs --selftest`。

## 4. spec 类型门

### 4.1 为什么需要

`packages/ui/tsconfig.json` 的 `exclude` 显式排除测试文件：

- `src/**/__tests__/**`
- `src/**/*.spec.ts`
- `src/test-setup.ts`

默认 `vue-tsc --noEmit` 只读这份配置。
因此 `exit 0` 只证明业务源码通过，对测试代码是空集绿，不能单独作为测试类型证据。

### 4.2 覆盖口径

本门用独立 `tsconfig.spec.json` 覆盖测试文件，并在一次编译器调用里同时取三项：

| 字段 | 含义 | 红线 |
| --- | --- | --- |
| `files=` | 参与编译的 `src/**/*.spec.ts` 数 | `0` 即红 |
| `errors=` | 本次编译的类型错误总数 | 新增即红 |
| `missing_specs=` | 基线中存在、本次却没参与编译的 spec 数 | 大于 0 即红 |

只看 `exit 0` 不算证据，必须同时看 `files=` 与 `errors=`。

### 4.3 判定规则

- `files=0` ⇒ `exit 1`，点名“spec 命中 0”。
- 基线中的 spec 消失 ⇒ `exit 1`，覆盖退化。
- 新增 `(文件, TS 码)` 组合或计数超出基线 ⇒ `exit 1`。
- 编译器失败但解析不出诊断，或输出含无法解析的 `error TS…` ⇒ `exit 2`。
- 存量错误在基线内、覆盖未退化 ⇒ `exit 0`；基线多余条目会打印“可收账”。

### 4.4 基线纪律

基线文件是 `packages/ui/scripts/typecheck-spec-baseline.json`，记录每个 spec 的 `(TS 码, 计数)` 与 spec 清单。

- 错误只许缩小；修好一条就从基线删一条。
- 覆盖只许增长；新增 spec 提示收账，删除或改名必须显式更新基线并说明理由。
- 重写基线用 `node scripts/typecheck-spec.mjs --write-baseline`；写前必须评审，`files=0` 时拒绝写入。
- `// @ts-nocheck`、`skipLibCheck`、放宽 `strict` 都不允许用来换绿。
- `strict: true` 与 `skipLibCheck: true` 必须保持不变。

### 4.5 反证与命令

把 `tsconfig.spec.json` 的 `include` 改回只含 `src/**/*.ts`，门必须红：

```text
[typecheck:spec] files=0 errors=0 ...
[typecheck:spec] FAIL E_SPEC_EMPTY: spec 命中 0：...
```

若这条反证不红，说明门没有真正观察编译器输出，不能作为证据。

```text
cd packages/ui
node scripts/typecheck-spec.mjs
node scripts/typecheck-spec.mjs --verbose
node --test scripts/typecheck-spec.test.mjs
```

`pnpm run lint` 已把 `typecheck-spec` 作为一条 gate 接入。

## 5. 验收命令

```bash
cd packages/ui
node scripts/check-file-size.mjs
node scripts/check-lint-rule-registry.mjs --json
node scripts/typecheck-spec.mjs
```

成功条件：

- 文件长度门无新增 FAIL。
- 登记门 `missing=[]`、`stale=[]`。
- spec 类型门覆盖未退化，错误未超基线，`files > 0`。

## 附录 A：lint 规则豁免登记册

本附录是 `check-lint-rule-registry.mjs` 的机器读取面。
begin/end 标记不能删；登记行与 `.oxlintrc.json` 必须一一对应。

<!-- lint-rule-registry:begin -->

### A.1 登记口径

“实测命中”是把该规则临时置 warn 后，一次全包 lint 的条数。
它是“恢复这条规则要付多少成本”的读数，不是“该不该恢复”的裁定。
规则总数与分区读数以 `check-lint-rule-registry.mjs --json` 为准。

### A.2 主块

| 规则 | 实测命中 | 为什么 off（依据） | 类 |
| --- | ---: | --- | --- |
| `no-underscore-dangle` | 114 | 允许 `__esModule`、`_internal*` 这类约定前缀 | S |
| `no-useless-constructor` | 1 | 1 处是有意保留的空构造（子类占位） | Z |
| `sort-keys` | 8996 | 键序按语义分组；oxfmt 不排序键 ⇒ 规则只带来重排 | F |
| `sort-imports` | 2998 | 导入按语义分组，字母序会打散分组 | F |
| `func-style` | 4227 | function 与箭头混用是常态，无统一取向 | S |
| `no-ternary` | 2283 | 三元用于内联表达式与模板，且与 `unicorn/prefer-ternary` 互斥 | S |
| `no-magic-numbers` | 9995 | 数值字面量在颜色、尺寸、超时里就是语义 | S |
| `no-nested-ternary` | 101 | 与 `unicorn/no-nested-ternary` 重复 | S |
| `arrow-body-style` | 11 | 与 oxfmt 输出一致（单表达式直接返回） | F |
| `capitalized-comments` | 3450 | 中文注释没有大小写概念 | S |
| `curly` | 3135 | 单行 `if (x) return;` 是主流写法，强制花括号要整仓重排 | F |
| `id-length` | 1365 | i/j/el/x 等短名在循环与数学表达里是惯用法 | S |
| `init-declarations` | 195 | 允许 `let x;` 先声明后赋值 | S |
| `max-statements` | 1657 | 函数长度由 review 把关，不做机械化条数上限 | S |
| `no-await-in-loop` | 585 | 串行 await 常是语义要求，并行化会改行为 | S |
| `no-continue` | 131 | guard-clause 循环里 continue 比嵌套更清楚 | S |
| `no-implicit-coercion` | 33 | `!!x` / `+x` 是惯用法 | S |
| `one-var` | 12448 | 与 oxfmt 方向相反；本仓一行一声明 | F |
| `prefer-destructuring` | 281 | 解构与否按可读性取舍 | S |
| `prefer-exponentiation-operator` | 0 | 当前零命中 | Z |
| `prefer-named-capture-group` | 238 | 手写解析正则用具名捕获组会加噪音 | S |
| `prefer-template` | 524 | `+` 拼接多用于空值兜底，模板字符串不总是更清楚 | S |
| `import/no-unassigned-import` | 10 | 需要副作用导入（样式、polyfill） | S |
| `import/no-named-export` | 1791 | 仓库约定具名导出；规则要求默认导出，方向相反 | S |
| `import/prefer-default-export` | 52 | 同上相反 ⇒ 两者都不强制 | S |
| `import/no-named-as-default-member` | 0 | 当前零命中 | Z |
| `import/consistent-type-specifier-style` | 547 | type 说明符 inline / exports 两种风格混用 | S |
| `import/exports-last` | 638 | 导出靠近定义，不强制堆到文件末尾 | S |
| `import/group-exports` | 1425 | 同上 | S |
| `no-duplicate-imports` | 159 | 同一意图已由 `import/no-duplicates: error` 把守 | S |
| `import/no-nodejs-modules` | 406 | `e2e/**` 与 `scripts/**` 必须用 Node 内置模块 | S |
| `import/no-namespace` | 59 | 判据过宽 ⇒ 改由 `check-value-namespace.mjs` 只报值命名空间 | S |
| `unicorn/filename-case` | 895 | 文件名按 Vue/TS 惯例混用 | S |
| `unicorn/no-null` | 3315 | wire 契约用 null；强制 undefined 会与 API 语义冲突 | S |
| `unicorn/prefer-global-this` | 216 | 浏览器、Node、测试三环境差异 | S |
| `unicorn/no-nested-ternary` | 94 | 与 `eslint/no-nested-ternary` 同义重复 | S |
| `unicorn/catch-error-name` | 302 | `err` / `e` 是惯用名 | S |
| `unicorn/consistent-existence-index-check` | 45 | `indexOf(...) !== -1` 与 `includes` 混用 | S |
| `unicorn/no-await-expression-member` | 180 | `(await x).y` 可读 | S |
| `unicorn/no-zero-fractions` | 15 | `1.0` 等写法在数值常量里有意义 | S |
| `unicorn/numeric-separators-style` | 311 | 长数字分组风格未统一 | S |
| `unicorn/number-literal-case` | 6 | 与 oxfmt 方向相反：oxfmt 小写 hex，规则要求大写 | F |
| `unicorn/prefer-array-find` | 12 | `filter(...)[0]` 与 `find` 混用 | S |
| `unicorn/prefer-optional-catch-binding` | 0 | 当前零命中 | Z |
| `unicorn/prefer-response-static-json` | 50 | `Response.json` 与手写 JSON 响应混用 | S |
| `unicorn/prefer-spread` | 68 | `concat` / `apply` 与展开混用 | S |
| `unicorn/prefer-ternary` | 12 | 与 `eslint/no-ternary` 相反 ⇒ 两者都不强制 | S |
| `unicorn/switch-case-braces` | 201 | case 里是否加块按需要 | S |
| `unicorn/consistent-function-scoping` | 231 | 内部函数就地定义便于阅读 | S |
| `unicorn/no-array-sort` | 84 | 局部副本上的就地 `sort()` 安全且直接 | S |
| `unicorn/no-useless-fallback-in-spread` | 8 | `...(x ?? [])` 是防御写法 | S |
| `unicorn/prefer-add-event-listener` | 6 | Vue 模板 `@event` 之外的赋值写法 | S |
| `typescript/array-type` | 405 | `T[]` 与 `Array<T>` 混用 | S |
| `typescript/consistent-generic-constructors` | 0 | 当前零命中 | Z |
| `typescript/consistent-type-definitions` | 92 | interface 与 type 按语义选择 | S |
| `typescript/method-signature-style` | 22 | 方法签名简写与属性函数混用 | S |
| `typescript/no-misused-new` | 1 | 1 处为声明合并必需 | Z |

重点登记说明：

- `import/no-namespace` 的唯一选项 `ignore` 是模块 glob，`allowTypeOnly` 会被配置解析拒绝。
  因运行时的 type-only 命名空间被完全擦除，规则立法目的不适用；值形态才需要单独检查。
  恢复条件 = 上游能按形态豁免时，删本行与窄门，并把规则打开。
- `unicorn/number-literal-case` 没有 options，oxfmt 也强制小写 hex，二者无法调和。
  6 处命中都是 UUID 位掩码、哈希或 PRNG magic，十进制化会毁可读性。
  数字格式 SSOT 归 oxfmt；上游能配 lowercase 或保留大小写时再开。

### A.3 文件级与工具面

| 规则 | 作用域 | 实测命中 | 为什么 off | 类 |
| --- | --- | ---: | --- | --- |
| `no-console` | `e2e/**`、`scripts/**`、`src/**/__poc__/**`、`vite.config.ts` | 217 | 脚本与构建配置的 stdout 就是接口 | S |
| `no-console` | `src/lib/logger.ts` | 3 | logger 实现本身要落到 `console.*` | S |
| `no-console` | `src/**/__tests__/**`、`*.spec.ts`、`*.test.ts` | 5 | 测试日志是失败现场诊断 | V |
| `no-console` | `src/test-utils/**` | 1 | 测试夹具的告警同为诊断面 | V |
| `unicorn/prefer-dom-node-text-content` | `e2e/real/**`、`e2e/mock/**` | 21 | E2E 断言常比对 `textContent` | S |

### A.4 测试区档位

| 规则 | 作用域 | 档 | 为什么 |
| --- | --- | --- | --- |
| `new-cap` | `src/**/__tests__/**`、`src/**/*.spec.ts`、`src/**/*.test.ts`、`src/test-utils/**` | T-O 关闭 | 测试里大写名是 API 调用与工厂，不是构造器 |
| `new-cap` | `e2e/**` | T-O 关闭 | e2e 与 src 内测试同为测试区，避免两边不一致 |

测试里的大写名例子：`KEYDOWN()` 造键盘事件，`Mount(...)` 包组件。
规则语义在测试域不成立，所以关闭；不是因为“修起来麻烦”。

### A.5 测试块

测试块的 `files` 统一为：
`["src/**/__tests__/**", "src/**/*.spec.ts", "src/**/*.test.ts"]`。
下列规则当前全部零命中；恢复时按类 V 逐条打开。

```text
no-console
vitest/consistent-each-for
vitest/consistent-test-filename
vitest/consistent-test-it
vitest/consistent-vitest-vi
vitest/expect-expect
vitest/hoisted-apis-on-top
vitest/max-expects
vitest/max-nested-describe
vitest/no-alias-methods
vitest/no-commented-out-tests
vitest/no-conditional-expect
vitest/no-conditional-in-test
vitest/no-conditional-tests
vitest/no-disabled-tests
vitest/no-duplicate-hooks
vitest/no-focused-tests
vitest/no-hooks
vitest/no-identical-title
vitest/no-import-node-test
vitest/no-importing-vitest-globals
vitest/no-interpolation-in-snapshots
vitest/no-large-snapshots
vitest/no-mocks-import
vitest/no-restricted-matchers
vitest/no-restricted-vi-methods
vitest/no-standalone-expect
vitest/no-test-prefixes
vitest/no-test-return-statement
vitest/no-unneeded-async-expect-function
vitest/padding-around-after-all-blocks
vitest/padding-around-test-blocks
vitest/prefer-called-exactly-once-with
vitest/prefer-called-once
vitest/prefer-called-times
vitest/prefer-called-with
vitest/prefer-comparison-matcher
vitest/prefer-describe-function-title
vitest/prefer-each
vitest/prefer-equality-matcher
vitest/prefer-expect-assertions
vitest/prefer-expect-resolves
vitest/prefer-expect-type-of
vitest/prefer-hooks-in-order
vitest/prefer-hooks-on-top
vitest/prefer-import-in-mock
vitest/prefer-importing-vitest-globals
vitest/prefer-lowercase-title
vitest/prefer-mock-promise-shorthand
vitest/prefer-mock-return-shorthand
vitest/prefer-snapshot-hint
vitest/prefer-spy-on
vitest/prefer-strict-boolean-matchers
vitest/prefer-strict-equal
vitest/prefer-to-be-falsy
vitest/prefer-to-be-object
vitest/prefer-to-be-truthy
vitest/prefer-to-be
vitest/prefer-to-contain
vitest/prefer-to-have-been-called-times
vitest/prefer-to-have-length
vitest/prefer-todo
vitest/require-awaited-expect-poll
vitest/require-hook
vitest/require-local-test-context-for-concurrent-snapshots
vitest/require-test-timeout
vitest/require-top-level-describe
vitest/valid-describe-callback
vitest/valid-expect-in-promise
vitest/valid-expect
vitest/valid-title
vitest/warn-todo
```

<!-- lint-rule-registry:end -->
