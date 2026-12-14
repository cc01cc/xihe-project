# HTTP Contract

> 契约状态：`active`
> 实现状态：`partial`
> Owner：XH 项目维护者
> 消费者：CP、Agent、Runtime、UI、跨语言研究实现、审查者

## 文件

- `openapi.yaml`：HTTP route、请求/响应 schema、错误与鉴权声明。
- `problem-details.schema.json`：RFC 9457 Problem Details 的 JSON Schema。
- `docs/api/inventory.md`：人工维护的路由/调用方/错误语义清单。
- `docs/api/inventory.generated.md`：由 `openapi.yaml` 生成的历史快照；生成门（`packages/xhkit/.../gen-api-docs.mts`）已随 xhkit 退役，**当前无重建入口，勿手改**。

## 边界

- OpenAPI 是 HTTP wire contract 的唯一正文；`spec/` 其他文件只解释语义与不变式。
- `docs/` 不保留 OpenAPI 副本；生成物只写 `docs/api/`，不复制契约。
- UI 生成类型 `packages/ui/src/types/generated/openapi.d.ts` 是消费方，不是契约源。
- 数据库 schema 仍由 CP 的 Flyway 迁移和 `spec/data/` 的 manifest/invariants 共同约束。

## 门禁

- `check:openapi`：结构、冻结切片与 Problem Details（`mise run check:openapi`）。
- `check:api-docs` / `check:api-types-drift`：**已随 `packages/xhkit` 退役，当前无执行者**；`docs/api/inventory.generated.md` 冻结在退役前的快照，改契约时只更新 `docs/api/inventory.md` 叙述面。
- `RouteContractParityTest`：live CP route 与本文档双向对账。
