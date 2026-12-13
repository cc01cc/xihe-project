# scripts — 门禁脚本与本地开发辅助

本目录存放 `A03-xihe` 的独立门禁脚本（`gates/`）、单栈本地起服脚本（`stack-run.mts`）与端口事实源（`lib/stack-ports.mts`）。

## 唯一入口

- 门禁与研发任务唯一真源是仓库根 [`mise.toml`](../mise.toml)。
- 关键门禁：`mise run lint`、`mise run validate`、`mise run check:openapi`、`mise run check:migrations`、`mise run check:ports`、`mise run check:public-provenance`。
- 脚本测试与类型检查：`mise run test:scripts`、`mise run typecheck:scripts`。

## 端口事实源

- 默认端口唯一事实源：`lib/stack-ports.mts`；镜像副本由 `check:ports` 校验。

## 权限与父级指南

- 允许修改本目录源码与测试；新增门禁直接登记进 [`mise.toml`](../mise.toml) 并跑 `mise run validate`。
- 父级指南：[`A03-xihe/AGENTS.md`](../AGENTS.md)。
