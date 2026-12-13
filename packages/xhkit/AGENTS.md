# xhkit — 内部门禁脚本与本地开发辅助

本包存放 `A03-xihe` 的独立门禁脚本（`src/gates/`）、单栈本地起服脚本（`stack-run.mts`）与端口事实源（`src/lib/stack-ports.mts`）。

## 唯一入口

- 门禁与研发任务唯一真源是仓库根 [`mise.toml`](../../mise.toml)（不再套 `xhkit` CLI 壳子或 `gates.registry.json`）。
- 关键门禁：`mise run lint`、`mise run validate`、`mise run check:openapi`、`mise run check:migrations`、`mise run check:ports`、`mise run check:public-provenance`。

## 端口事实源

- 默认端口唯一事实源：`src/lib/stack-ports.mts`；镜像副本由 `check:ports` 校验。

## 权限与父级指南

- 允许修改本包源码与测试；新增门禁直接登记进 [`mise.toml`](../../mise.toml) 并跑 `mise run validate`。
- 父级指南：[`A03-xihe/AGENTS.md`](../../AGENTS.md)。
