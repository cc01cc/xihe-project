---
title: DEV-045 - 测试入口
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 45
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-045: 测试入口

本文是 [DEV-002](DEV-002-developer-guide.md) 拆出的测试入口册，只列命令与边界；
测试分层与断言纪律见 [DEV-020](DEV-020-e2e-test-strategy.md)
[DEV-021](DEV-021-integration-test-strategy.md) 与
[DEV-022](DEV-022-unit-test-strategy.md)。
本页不抄实测用例数、门数或路由数。

## 1. 默认入口

```powershell
mise run test
mise run lint
node packages/xhkit/src/cli.mts gate run check:types
mise run validate
```

- `test` 是串行聚合：ui → agent → cp → runtime:lib → cli，任一失败即停。
  `test:parallel` 只用于快速探测，不作为验收判据。
- `lint` 是 keep-going 聚合器：第一道门红也会继续跑完，最后给出逐门 PASS/FAIL
  与耗时。
- `check:types` 覆盖 UI `vue-tsc` 与 e2e spec typecheck。
- `validate` 也是 keep-going 聚合器：门段全部跑，test 放串行末段；任何一段红都使
  整体非 0。

门清单与数量以执行器为准：

```powershell
node packages/xhkit/src/cli.mts gate list
```

## 2. 按模块测试

| 面 | 命令 | 备注 |
|---|---|---|
| UI 单测 | `cd packages/ui; pnpm test:unit` | Vitest + jsdom |
| UI lint | `cd packages/ui; pnpm run lint` | 只覆盖 UI 包 |
| UI 增量 | `mise run test:ui:changed` | report-only 增量入口 |
| CP 单测 | `mise run test:cp` | 默认 H2，不跑冻结 Docker 车道 |
| CP 基线 | `mise run test:cp:baseline` | 失败集合必须是已知基线的子集 |
| Agent | `mise run test:agent` | 默认排除 integration |
| Runtime | `mise run test:runtime` | 只跑 `--lib` |
| 仓根脚本 | `mise run test:cli` | 显式清单，新增测试要同批登记 |
| 集成 | `mise run test:integration` | T2；T3 需要 Docker |
| host E2E | `mise run test:e2e:host:real` | 自举隔离栈与独立构建 target |
| mock 快车道 | `pnpm exec playwright test --config e2e/playwright.config.ts --workers=4 <spec…>` | `XIHE_UI_PORT` 必须显式设置 |
| 夹具自测 | `mise run test:e2e:fixtures` | 不起栈，秒级 |

host E2E 的参数语义、重试旋钮与证据规则由 DEV-020 所有。
compose E2E 车道已冻结，不得用于验收。

## 3. 门与执行者

门的权威注册表是 `packages/xhkit/gates.registry.json`。
只有脚本、没有执行入口、owner 与自测的门，按真孤儿处理。

| 门 | 判据 | 执行面 |
|---|---|---|
| `lint` | 语言 lint 聚合（ui / agent / cp / runtime / scripts / log-secrets） | `mise run lint` |
| `lint:ui` | UI 包 lint | `mise run lint` |
| `lint:agent` | mypy 对 `src/` 真实阻断 | `mise run lint` |
| `lint:cp` | Checkstyle 全部规则按 error | `mise run lint` |
| `lint:runtime` | clippy `-D warnings` | `mise run lint` |
| `lint:scripts` | 仓根脚本 oxlint | `mise run lint` |
| `lint:log-secrets` | 日志与证据中的 secret 扫描 | `mise run lint` |
| `check:types` | UI 类型检查（含 e2e 类型） | `mise run typecheck` |
| `check:openapi` | OpenAPI bundle lint 与 SSE schema 同步 | `mise run check:openapi` |
| `check:migrations` | 迁移编号唯一且连续 | `mise run validate` |
| `check:ports` | 端口事实源镜像副本一致 | `mise run validate` |
| `check:runtime-target` | Runtime target 规则 | `mise run validate` |
| `check:public-provenance` | 公开仓来源与敏感面基线 | `mise run validate` |
| `check:ci` | 阻断门聚合 | `mise run validate:ci` |

规则：

- 不得为了聚合变绿而降低判据。
- 基线只许缩小；修好的条目必须从基线删除。
- 结构性失败或"什么都没扫到"是 exit 2，不是通过。
- 紧急绕过必须显式、默认 false、留审计，且只限 hotfix。

## 4. CP 构建目录参数

CP 的 `-Dxihe.target.dir` 必须用正斜杠。
Git Bash 会把反斜杠路径转义成 `H:` 加控制或私用区字符，Maven 随后把它当成仓内
相对目录。

直接在 PowerShell 调用时，值必须整体引在一个参数里：

```powershell
cd packages/control-plane
mvn -o -q "-Dxihe.target.dir=C:/zeotmp/cp-build-a" test-compile
```

从 Git Bash 或其它 shell 调用时，先过 `scripts/cp-mvn.ps1`：

```powershell
cd packages/control-plane
& ../scripts/cp-mvn.ps1 -TargetDir C:/zeotmp/cp-build-a test-compile
```

POM 的 `validate` 阶段先执行 Enforcer guard，再执行 Checkstyle，因此裸 `mvn` 也不能
绕过。
默认 `target/` 路径不激活该 profile，普通构建行为不变。

回归：

```powershell
node --test ../scripts/__tests__/cp-mvn.test.mjs
```

## 5. CP GraalVM Native Image

GraalVM native-image 构建是实验性的 Windows x64 车道，不属于 `validate`。
当前命令与已知限制以构建脚本及其 README 为准；本页不抄工具链版本或产物大小。
