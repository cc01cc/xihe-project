# spec 类型门（typecheck-spec）

## 为什么需要它

`packages/ui/tsconfig.json` 的 `exclude` 显式排除测试文件（`src/…/__tests__/…`、
`src/…/*.spec.ts`、`src/test-setup.ts`），而默认 `vue-tsc --noEmit` 只读这份配置。
结果是：**exit 0 只证明业务源码通过，对测试代码是空集绿**。

因此「`vue-tsc --noEmit` exit 0」不能单独作为测试类型证据。判断测试代码是否被编译，
必须看本门输出的 `files=`（参与编译的 spec 文件数），而不是只看退出码。

## 覆盖口径

本门用独立的 `tsconfig.spec.json` 覆盖测试文件，并在一次编译器调用里同时取两个数：

```text
[typecheck:spec] files=455 errors=493 new=0 baseline_errors=493 missing_specs=0 compiler_exit=2
```

- `files=`：`--listFiles` 实测参与编译的 `src/**/*.spec.ts` 数；`0` 即红。
- `errors=`：本次编译的类型错误总数；存量按基线登记，新增即红。
- `missing_specs=`：基线里存在、本次却没参与编译的 spec 数；大于 0 即红（覆盖只增不减）。

**只看 exit 0 不算证据，必须同时看 `files=` 与 `errors=`。**

主 `tsconfig.json` 不改：`build` 仍只编译业务源码，测试类型检查走独立配置，
避免测试文件的 `types`（`vitest/globals`）和更宽的 spec 集合反向污染生产构建。

## 判定规则

- `files=0` ⇒ exit 1，点名「spec 命中 0」。
- 基线中的 spec 消失 ⇒ exit 1（覆盖退化）。
- 新增 `(文件, TS 码)` 组合或计数超出基线 ⇒ exit 1。
- 编译器失败但解析不出诊断，或输出含无法解析的 `error TS…` ⇒ exit 2（判不了不等于通过）。
- 存量错误在基线内、覆盖未退化 ⇒ exit 0；基线多余条目会打印「可收账」提示。

## 基线

基线文件是 `packages/ui/scripts/typecheck-spec-baseline.json`，记录每个 spec 的
`(TS 码, 计数)` 以及基线 spec 清单。规则：

- 错误只许缩小：修好一条就从基线删一条；门会打印可收账条目。
- 覆盖只许增长：新增 spec 会提示收账；删除/改名 spec 必须显式更新基线并说明理由。
- 重写基线：`node scripts/typecheck-spec.mjs --write-baseline`。写基线前必须评审，
  且 `files=0` 时脚本拒绝写入。

基线是存量债务台账，不是豁免机制：`// @ts-nocheck`、`skipLibCheck`、放宽 `strict`
都不允许用来换绿；`tsconfig.json` 的 `strict: true` 与 `skipLibCheck: true` 必须保持不变。

## 反证（门必须能证伪）

把 `tsconfig.spec.json` 的 `include` 改回只含 `src/**/*.ts`（不含 spec），门必须红：

```text
[typecheck:spec] files=0 errors=0 ...
[typecheck:spec] FAIL E_SPEC_EMPTY: spec 命中 0：...
```

若这条反证不红，说明门没有真正观察编译器输出，不能作为证据。

## 命令

```text
cd packages/ui
node scripts/typecheck-spec.mjs
node scripts/typecheck-spec.mjs --verbose
node --test scripts/typecheck-spec.test.mjs
```

`pnpm run lint` 已把 `typecheck-spec` 作为一条 gate 接入。
