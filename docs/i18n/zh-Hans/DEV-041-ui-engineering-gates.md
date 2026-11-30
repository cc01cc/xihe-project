---
title: DEV-041 - UI 工程门
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 41
status: active
created: 2026-11-24
updated: 2026-11-30
doc_type: standard
---

# DEV-041: UI 工程门

> 定位：UI 包的文件长度、lint 豁免、spec 类型与执行面。
> 视觉判据见 DEV-011；实现约定见 DEV-042。

## 1. 适用范围

适用于 `packages/ui` 的产品源码、测试与脚本：

- `src/**/*.{ts,vue}`；
- `src/**/*.spec.ts` 与 `__tests__`；
- `packages/ui/scripts/**` 的生成与检查脚本。

根 `scripts/**` 归 `mise run lint:scripts`，不归本册。

## 2. 文件长度门

| 文件类型 | warn | error | 执行者 |
|---|---:|---:|---|
| 产品 `.vue` / `.ts` | 400 行 | 500 行 | `check-file-size.mjs` |
| 测试 spec | 600 行 | 800 行 | 同上 |
| 共享判定引擎 | — | — | `scripts/file-size-shared.mjs` |

存量超限按 per-file 基线登记，只减不增。
新增超限直接 error；拆分或迁移后必须同批删基线条目。

判据不只看行数：单文件超过 32 KiB 或 400 行要拆册/拆文件；
函数级长度由 CP checkstyle、Runtime clippy、Agent ruff 各自守。

## 3. lint 豁免与棘轮

### 3.1 规则豁免登记

本册附录是 `check-lint-rule-registry.mjs` 的机器读取面。
begin/end 标记不能删；登记行与 `.oxlintrc.json` 必须一一对应。

<!-- lint-rule-registry:begin -->

登记口径：

- 「实测命中」是把规则临时置 warn 后一次全包 lint 的条数。
- 它是「恢复这条规则要付多少成本」的读数，不是「该不该恢复」的裁定。
- 规则总数与分区读数以 `check-lint-rule-registry.mjs --json` 为准。

| 规则 | 实测命中 | 为什么 off | 类 |
|---|---:|---|---|
| `no-underscore-dangle` | 114 | 允许 `__esModule`、`_internal*` 约定前缀 | S |
| `no-useless-constructor` | 1 | 有意保留的空构造 | Z |
| `sort-keys` | 8996 | 键序按语义分组；oxfmt 不排序键 | F |
| `sort-imports` | 2998 | 导入按语义分组，字母序会打散 | F |
| `func-style` | 4227 | function 与箭头混用是常态 | S |
| `no-ternary` | 2283 | 三元年用于内联表达式，且与 unicorn 规则互斥 | S |

<!-- lint-rule-registry:end -->

新增豁免必须：写明依据、给出命中读数、登记类别；禁止整目录放行。

### 3.2 warnings 棘轮

- 包级 `pnpm run lint` 的 warnings 作为基线。
- 改代码不得提高 warnings 总数；能清零的批次同批清。
- 生成物漂移门 `check:config-schema` 是 error，不是 warning。

## 4. spec 类型门

| 文件 | 允许 | 禁止 |
|---|---|---|
| `*.spec.ts` | 纯单元测试，jsdom | 起真实后端、写盘证据 |
| `e2e/mock/**` | Playwright mock lane | 依赖真实 provider |
| `e2e/real/**` | host E2E | 在页内直连 API 而不标注 |

spec 必须能单独跑；共享 setup 只能做环境初始化，不藏断言。
新测试禁用 dynamic import；存量逐步迁移。

## 5. 验收命令

```powershell
mise run lint
cd packages/ui; pnpm run lint
cd packages/ui; pnpm run typecheck
mise run test:ui
mise run check:length-gates
mise run check:gate-executors
```

- 包级 lint 只覆盖 UI 包；仓根脚本归 `mise run lint:scripts`。
- `check:length-gates` 是元门：逐模块读原生配置，缺门即红。
- `check:gate-executors` 检真孤儿门：有脚本无执行入口即红。

## 6. 附录：规则查询

```powershell
node packages/ui/scripts/check-lint-rule-registry.mjs --json
node scripts/lint-run.mjs --list
```

一次性扫描读数与例外登记放 `evidence/`；正文只留规则与执行入口。
