# xhkit — 门禁注册表与端口事实源

本包承载 `A03-xihe` 的门禁注册表（`gates.registry.json`）、门禁执行器与全栈端口唯一事实源（`src/lib/stack-ports.mts`）。

## 门清单与分档

- 门清单唯一源：`gates.registry.json`；门数、档位与 report-only 名单用 `xhkit gate list --json` 现查，**不在规则文件抄写**。
- `lint` 与 `validate` 分界：`lint` = 语言/类型门（改代码就能红）；`validate` = 注册门全集 keep-going 聚合器（门段并行、test 串行，交卡前跑）。
- 关键阻断门：`check:openapi`（Redocly errors-only 基线 0、模块化源 `spec/protocol/http/src/` bundle 与 SSE schema 校验）、
  `check:migrations`（迁移编号）、`check:ports`（端口事实源）；其余见 `DEV-002 §5`。

## 门治理判据

- 新增门必须同批接线（登记 `gates.registry.json` → 决定聚合器 → 改对应 `GATES`），只交本体不接线即假绿。
- `aggregate:false` 的门不进 `validate`，仅逐条按卡面判据运行。
- report-only 子门连续两窗 findings=0 再议转阻断，转阻断须同批改 `mode` 与登记表。
- 门被拒且无合法替代路径时先补替代路径，禁止靠 `--enforce` 绕过。

## 端口事实源

- 默认端口唯一事实源：`src/lib/stack-ports.mts`；任何镜像副本必须同批修改并由 `check:ports` 校验通过。

## 权限与父级指南

- 允许修改本包源码、测试与注册表；新增/转阻断全仓门须同批接线并跑 `mise run validate`。
- 父级指南：[`A03-xihe/AGENTS.md`](../../AGENTS.md)。
