# @xihe/xhkit

A03 公开仓的开发与验证入口。一个 bin，五类命令：门、开发栈、E2E、L2、日志。

## 1. 定位

**xhkit 维护 A03 公开仓（`A03-xihe/`）的开发与验证工具。**

| 对象 | 归属 |
|---|---|
| A03 门实现与执行（`src/gates/`） | xhkit |
| A03 开发栈、E2E、L2、日志 | xhkit |
| 门清单 | `packages/devkit-core/gates.registry.json`（唯一源） |
| ONE 工作区的提交与治理 | `onekit`（ONE 私有 CLI） |
| A03 产品命令（API、登录、部署） | `@xihe/cli` |
| 共享 markdown 判据 | `onekit check <id>`，xhkit 不复制实现 |

判据是**被治理的对象属于哪个仓**，不是工具叫什么名字。

## 2. 目标形态

```text
src/
  cli.mts         命令分发：gate / dev / e2e / l2 / log
  gate.mts        门执行壳：list / run
  registry.mts    注册表加载与校验
  runner.mts      子进程执行、并发、退出码聚合
  gates/          门实现 + 聚合器 + 基线
  dev/            开发栈：start / status / stop / acquire / release / gc
  e2e/            host E2E：host / preflight / detached / first-install
  l2/             L2 阶段、分片、报告
  lib/            共享原语：端口、租约、密钥、构建信息
  log.mts         日志关联工具
```

现状：`dev-*.mts`、`e2e-*.mts` 仍在 `src/` 顶层扁平。按域收进 `dev/` 与 `e2e/` 是独立批次，不顺手做。

## 3. 依赖方向

只向下，同层不互相依赖。

```mermaid
block-beta
  columns 2
  cli["cli<br/>命令分发"]:2
  gate["gate<br/>执行壳"] dev["dev / e2e / l2 / log"]
  gates["gates<br/>门实现"] lib["lib<br/>共享原语"]
```

- `cli` 只登记命令面，不含判据。
- `gate`、`dev`、`e2e`、`l2`、`log` 互不 import。
- `gates/` 的门自包含，只 import `lib/`。
- `lib/` 是叶子，不 import 上层。

## 4. 门怎么执行

- 门清单只有一份：`packages/devkit-core/gates.registry.json`；`xhkit gate list` 现查。
- 每条门声明 `mode`（`enforce` / `report-only`）、`category`、`executor`、`dir`。
- 加载时校验 `executor.file` 存在；缺失 exit 2，不出现「能 list 不能 run」。
- 门在注册表 `dir` 指定的目录执行；门失败 exit 1，结构或启动错误 exit 2，用法错误 exit 4。
- 聚合器（`check:docs`、`check:ui-hygiene`、`lint:e2e`、`check:arch-ci`）只组合成员，不改判据。
- `report-only` 保留真实退出码；WARN 照常打印，由门自己决定是否阻断。
- 共享 markdown 门委派 `onekit check <id>`；独立 clone 缺 onekit 时非静默 skip。

## 5. 命令面

```text
xhkit gate list [--json]
xhkit gate run <id>... [--json] [--concurrency <n>] [--fail-fast]
xhkit gate run --all [--json] [--concurrency <n>] [--fail-fast]
xhkit dev <stack|host|ui|agent|cp|runtime|watch|stop|reset|...>
xhkit e2e <host|preflight|detached|real-stack|first-install-packaged>
xhkit l2 <stages|stages-run|batch-plan|run-shards|...>
xhkit log [--run <id> | --request <id> | --session <id>]
```

`xhkit --help` 是命令面唯一真相；帮助文本与本表同批改。

## 6. 不变式

1. 门清单只有一份，注册表是唯一源。
2. 门实现住在 `src/gates/`，不复制 onekit 判据。
3. 新门必须同批接线：注册表 + 聚合器 + 测试 + mise；只交本体不接线即假绿。
4. 子进程一律 `windowsHide`，不弹窗。
5. 新增代码只写 `.mts`，不新增 `.mjs`。

## 7. 不做的事

- 不接管 A03 产品 API、登录、部署，那是 `@xihe/cli`。
- 不接管 one 的提交与治理，那是 `onekit`。
- 不新增 `scripts/` 平级入口；开发工具只从这里出。
- 不重写上游（`remark-lint`、`string-width`）已有的判据。

## 8. 开发与验收

```powershell
pnpm --dir packages/xhkit test
pnpm --dir packages/xhkit typecheck
node packages/xhkit/src/cli.mts gate list --json
```

验收必须覆盖：

- 未知门、未知命令、缺参数与非法参数。
- 门 exit 三态：通过 0、失败 1、结构错误 2。
- 聚合器 keep-going，失败不截断后续成员。
- 注册表缺 `executor.file` 时 `gate list` 即失败。

## 9. 维护

实现约束、迁移批次与事故依据随改动写进本包 `AGENTS.md`；本文件只写定位、结构与命令面。
门数、档位与 report-only 名单用 `xhkit gate list --json` 现查，不在规则文件里抄写。
