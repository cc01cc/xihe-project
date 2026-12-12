---
title: DEV-034 - 契约地图
category: dev-guide
sidebar_order: 34
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-10
updated: 2026-12-12
doc_type: reference
description: 跨模块改动开工前的指路页：HTTP、事件流、MCP 与持久化四类契约各自的单一权威与验证入口。
tags:
  - contract
  - map
  - sse
---

# DEV-034: 四类规范契约地图

> 定位：跨模块改动开工前，确认「这类契约的权威正文在哪」。
> 读者：改 route、SSE、MCP 或持久化的开发者。
> 不负责：契约正文与门实现；本页只指路，冲突时以权威为准。

本页不是字段手册，也不复制 schema。范围只覆盖 CP、Agent、Runtime、UI 之间的四类跨边界契约面。

## 1 四类速查

| 契约类 | 单一权威 | 辅助入口 |
|---|---|---|
| HTTP 路由与请求/响应 schema | `spec/protocol/http/openapi.yaml` | `docs/api/inventory.md`、`docs/api/mcp-protocol-matrix.md` |
| 事件流 SSE / AgentEvent | `spec/protocol/event-stream.md` 的生命周期与 ownership；字段以 OpenAPI 与代码类型为准 | `docs/api/inventory.md` |
| MCP 工具面 | `tools/list` 握手；描述见 `docs/api/mcp-tools.md` | `docs/api/mcp-protocol-matrix.md` |
| 持久化（表、迁移、RLS） | `packages/control-plane/src/main/resources/db/migration/` | `spec/persistence/README.md`、`persistence-manifest.json` |

## 2 HTTP 路由

- `spec/protocol/http/openapi.yaml` 是路由、请求体、响应 schema、`ProblemDetails` 与鉴权声明的唯一正文。
- 模块化源在 `spec/protocol/http/src/`；bundle 由 `check:openapi --bundle` 生成，禁止手改。
- `docs/api/inventory.md` 是实现基线，记录规范化后的路由清单与跨面语义（`X-Workspace-Id` 门、错误码、角色投影）。
- Inventory 不是 schema 正文；字段级判定一律回 OpenAPI。

## 3 事件流 SSE / AgentEvent

- `spec/protocol/event-stream.md` 负责一 Session 一 emitter、generation 递增、`done` 只结束 run、`heartbeat` 不进 UI、事件 ownership 与用户通道封闭事件集。
- 事件 payload 字段以 `spec/protocol/http/openapi.yaml` 与代码类型为准；`event-stream.md` 不复制 wire schema。
- 新增或改动事件时，必须同批更新 OpenAPI 描述、生产者、消费者与测试。
- 用户通道与工作区通道的 SSE 示例只用于说明，不是 schema。

## 4 MCP 工具面

- 运行时权威是 `tools/list` 握手；客户端不得依赖静态快照判断某工具是否存在。
- `docs/api/mcp-tools.md` 是工具面说明与参数入口。
- `docs/api/mcp-protocol-matrix.md` 记录请求路径、wire 规则与后台进程工具。
- MCP JSON-RPC 字段遵守当前 MCP 版本；XH 自有 JSON 用 camelCase。

## 5 持久化

- Flyway `V*.sql` 是表结构与迁移的唯一权威。
- `spec/persistence/README.md` 定义表清单、所有权、workspace 边界、RLS 目标与事务边界。
- `persistence-manifest.json` 从迁移静态派生表清单、哈希、索引、唯一约束与 RLS 枚举；`verify.mjs` 校验新鲜度。
- 新增表、索引、唯一约束或迁移时必须重新生成 manifest，不得手写派生清单。

## 6 读取顺序

改一个跨模块字段时按以下顺序确认：

1. OpenAPI 或 Flyway 中的权威定义。
2. 对应 `spec/` 的语义与失败规则。
3. 生成物与 inventory 是否同 HEAD。
4. 代码类型与消费者是否一致。

## 7 四道契约门

| 门 | 覆盖 |
|---|---|
| `check:openapi` | 模块化源 lint、bundle 对账、切片与 SSE 同步 |
| `RouteContractParityTest` | live `RequestMappingHandlerMapping` 与契约的路由读数 |
| `check:api-docs` | 生成物与契约一致 |
| `check:api-types-drift`（已移除） | UI 生成类型对账改由 `check:openapi` 覆盖 |

各服务原生文档（`/v3/api-docs`、`/openapi.json`）只用于调试与对账，不是 SSOT。

## 8 变更顺序

1. 先改 `spec/protocol/http/openapi.yaml` 或 Flyway。
2. 再改代码、生成物与消费者。
3. 最后跑四道契约门。

顺序反转等于先上车后补票。破坏性变更同批更新 UI、CLI、测试与文档，不保留 deprecated 别名。
