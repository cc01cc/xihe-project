---
title: DEV-041 - UI 工程门
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 41
status: active
created: 2026-11-24
updated: 2026-12-12
doc_type: standard
---

# DEV-041: UI 工程门

> 定位：UI 包的文件长度、lint 豁免、spec 类型与执行面。
> 视觉判据见 DEV-011；实现约定见 DEV-042。

## 1. 适用范围

本册适用于 `packages/ui` 的产品源码、测试与脚本：

- `src/**/*.{ts,vue}`；
- `src/**/*.spec.ts` 与 `__tests__`；
- `packages/ui/scripts/**` 的生成与检查脚本。

根 `scripts/**` 归 `mise run lint:scripts`，不在本册范围。

## 2. 文件长度门

长度门按文件类型分档。

| 文件类型 | warn | error | 执行者 |
|---|---:|---:|---|
| 产品 `.vue` / `.ts` | 400 行 | 500 行 | `check-file-size.mjs` |
| 测试 spec | 600 行 | 800 行 | 同上 |
| 共享判定引擎 | — | — | `scripts/file-size-shared.mjs` |

- 超限文件登记在 per-file 基线，基线只减不增。
- 新代码超出 error 线直接判红；拆分文件后同批删除对应基线条目。
- 单文件超过 32 KiB 或 400 行要拆册或拆文件。
- 函数级长度不归本门：CP 走 checkstyle，Runtime 走 clippy，Agent 走 ruff。

## 3. lint 豁免与棘轮

### 3.1 规则豁免登记

本节是 `check-lint-rule-registry.mjs` 的机器读取面：begin/end 标记不能删，登记行与 `.oxlintrc.json` 必须一一对应。

<!-- lint-rule-registry:begin -->

登记口径：

- 「实测命中」是把规则临时置 warn 后一次全包 lint 的条数。
- 它是「恢复这条规则要付多少成本」的读数，不是「该不该恢复」的结论。
- 规则总数与分区读数以 `check-lint-rule-registry.mjs --json` 为准。

| 规则 | 实测命中 | 为什么 off | 类 |
|---|---:|---|---|
| `no-underscore-dangle` | 114 | 允许 `__esModule`、`_internal*` 约定前缀 | S |
| `no-useless-constructor` | 1 | 有意保留的空构造 | Z |
| `sort-keys` | 8996 | 键序按语义分组；oxfmt 不排序键 | F |
| `sort-imports` | 2998 | 导入按语义分组，字母序会打散 | F |
| `func-style` | 4227 | function 与箭头混用是常态 | S |
| `no-ternary` | 2283 | 三元用于内联表达式，且与 unicorn 规则互斥 | S |

<!-- lint-rule-registry:end -->

新增豁免必须同时满足三条：

- 写明依据；
- 给出命中读数；
- 登记类别。

禁止整目录放行。

### 3.2 warnings 棘轮

- 包级 `pnpm run lint` 的 warnings 总数是基线。
- 改代码不得提高 warnings 总数；能清零的同批清零。
- `check:config-schema` 等生成物门已在 2026-12-13 精简中移除；生成物一致性以构建与 `pnpm run typecheck` 为准。

## 4. spec 类型门

不同类型的测试跑在各自的 lane，允许与禁止写在表里。

| 文件 | 允许 | 禁止 |
|---|---|---|
| `*.spec.ts` | 纯单元测试，jsdom | 起真实后端、写盘证据 |
| `e2e/mock/**` | Playwright mock lane | 依赖真实 provider |
| `e2e/real/**` | host E2E | 在页内直连 API 而不标注 |

spec 必须能单独跑；共享 setup 只做环境初始化，不藏断言。

新测试禁用 dynamic import；既有用例逐步替换。

## 5. 验收命令

```powershell
mise run lint
cd packages/ui; pnpm run lint
cd packages/ui; pnpm run typecheck
mise run test:ui
node packages/xhkit/src/cli.mts gate list
```

- 包级 lint 走 `pnpm run lint`，只覆盖 UI 包；仓根脚本走 `mise run lint:scripts`。
- 门清单用 `xhkit gate list` 现查；本文不再抄写门名。

## 6. 附录：规则查询

```powershell
node packages/ui/scripts/check-lint-rule-registry.mjs --json
node packages/xhkit/src/cli.mts gate list
```

一次性扫描读数与例外登记单独归档；正文只留规则与执行入口。
