---
title: DEV-041 - UI 工程门
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 41
status: active
created: 2026-11-24
updated: 2026-12-13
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

长度门按语言用各自的成熟工具，不再有一个跨语言自建引擎。四格口径一致：
源文件 ≤ 500 行，测试文件 ≤ 800 行；存量登记进基线，只许变小。

| 语言 | 执行者 | 产品 / 测试 | 语义 |
|---|---|---|---|
| TS / Vue | oxlint `max-lines` | 500 / 800 | 绝对阈值（`overrides` 放宽测试目录） |
| Java | checkstyle `FileLength` | 500 / 800 | 绝对阈值 + per-file `baseline:` 抑制 |
| Python | pylint `too-many-lines` | 500 | 绝对阈值（只启用这一条，其余 `disable=all`） |
| Rust | `check-rust-length.mts`（rust-code-analysis） | 500 / 800 | 绝对阈值 + 基线只许变小 |

- 行数 = 源码总行数（含空行与注释）；Rust 取解析树根节点的 `end_line`。
- 函数级长度各归其主：Rust `clippy::too_many_lines`、Python `C901`/`PLR0915`、Java `MethodLength`；TS / Vue 无函数级规则。
- Rust 依赖工具 `rust-code-analysis-cli`（`cargo install rust-code-analysis-cli --locked`），`mise [tools]` 已钉 `cargo:rust-code-analysis-cli = "0.0.25"`。
- 基线只由各门的 `--write-baseline` 生成或收紧，禁止手改，也禁止借收账吸收新增长。
- 原 xhkit 的 `file-size-shared.mts` 家族（2026-12 删除）不恢复；跨语言口径以本表为准。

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
