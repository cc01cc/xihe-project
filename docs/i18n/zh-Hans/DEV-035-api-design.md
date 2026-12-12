---
title: DEV-035 - API 设计标准
category: dev-guide
sidebar_order: 35
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-11
updated: 2026-12-12
doc_type: standard
description: XH HTTP REST 面的设计标准：路由、认证、错误契约、命名、幂等、分页、长操作与契约治理。
tags:
  - api
  - contract
  - standard
---

# DEV-035: API 设计标准

新增一个 HTTP 端点时，需要同时回答五个问题：它放在哪个命名空间、认哪个主体、失败怎么表达、重复提交怎么处理、契约以谁为准。本文按这个顺序给出规则。

本文只管 CP 暴露的 HTTP REST 面，公开面和服务间面都包括。SSE 事件 payload、MCP 协议面和持久化迁移不在本文定义，指路见 DEV-034。

## 1 路由与版本

- 公开路由统一使用 `/api/v1`；服务间统一使用 `/internal/v1`。
- 公开 token 不得混作服务认证。
- 路径段全部使用 kebab-case；禁止 camelCase 和 snake_case 段。
- Route、OpenAPI、inventory、SSE 与 Flyway 同批同步；`inventory.md` 是端点清单面。
- 不引入 `/v2` 或并行版本路径。破坏性变更直接同批改契约与所有消费者。

## 2 认证与租户

- user 与 service 统一使用 Bearer；服务间请求不得携带用户上下文。
- `X-Workspace-Id` 是权威 header；auth、health、actuator、internal 四类端点有固定豁免清单。
- 主体缺失返回 403；已认证但缺工作区上下文返回 `409 WORKSPACE_CONTEXT_REQUIRED`。
- 凭据和敏感参数不得出现在 query string；必须进 header 或 body。
- 日志出口已有脱敏，query string 会绕过它。

## 3 错误契约

- 唯一错误格式是 RFC 9457 Problem Details，媒体类型 `application/problem+json`，形状以 `spec/protocol/http/problem-details.schema.json` 为准。
- `code` 模式是 `^[A-Z][A-Z0-9_]+$`，即 SNAKE_UPPER；`requestId` 必填。
- `type` 恒为 `about:blank`；细分语义全部走 `code`，不建站点 problem 类型 URI 注册表。
- `title` 用该 status 的标准短语；`detail` 写人能读的修复提示；机器分支只认 `code` 和 `status`。
- `instance` 成员不使用。
- 数据库内部错误码不得进入 problem body；对外只暴露稳定业务码。
- 判断原则是「不按 message 文本分支」：文本会变、会翻译，不在任何契约里。

## 4 命名与数据格式

- 自有 JSON 用 camelCase；协议定义的 JSON 保持原样。
- 内部字段 `pid`、`policyPath`、`mxcTier` 等不得透传公开面。
- 时间用 RFC 3339 date-time，带 `Z` 后缀；ID 字段用 `uuid` 格式；URL 字段用 `uri` 格式。
- 新增字段必须给类型、可空性与边界；不得用空字符串表达缺失。

## 5 幂等与重试

- 写操作使用 `Idempotency-Key` header；读端点禁止要求幂等键。
- 键冲突且 body 不同返回 409；body 相同返回首次结果。
- 键有效期在端点文档中写明；不得让「同键隔月复用」成为未定义行为。
- 重试只用于可安全重放的请求；非幂等副作用必须显式失败并由调用方裁决。

## 6 分页与过滤

- 集合端点使用 `limit` 与 opaque `cursor`，前进-only。
- 新端点不得引入 `page`/`size` 或第二套游标语义。
- `filter`、`sort`、`fields` 默认不开放；需要时按集合端点专用节定义，不进通用规范。
- 游标必须不透明且可校验；不得把数据库 offset 暴露给客户端。

## 7 长操作

- 异步提交返回 202 加 `runId` 或 `jobId`。
- 长操作统一为：POST 返回 202，再轮询 GET 同一资源直到 terminal 状态。
- 不得用 200 加体内 `status` 字段伪装同步。
- SSE 通知只是旁路加速，不是状态权威。

## 8 演进与废弃

- 不保留 deprecated 别名、双活路由或兼容层。
- 删除、改名或改变语义时同批更新 OpenAPI、UI、CLI、测试与文档。
- 需要时间线时只写当前契约与生效日期；不写退役过程。

## 9 契约治理

- `openapi.yaml` 是唯一 SSOT，由人工维护；代码背离契约时改代码。
- 运行时原生文档 `/v3/api-docs` 与 `/openapi.json` 降级为调试产物。
- 四道门是 `check:openapi`、`check:openapi:lint`、`check:api-docs`、`check-api-types-drift`。
- 新增端点按附录 A 的顺序走。

## 附录 A：新端点 checklist

1. 路径段用 kebab-case，挂正确 tag。
2. 先在 `openapi.yaml` 写契约。
3. `redocly lint` 与 validate 通过。
4. 错误响应挂 schema 引用。
5. 在 `inventory.md` 登记。
6. 中英 DEV 编号同批。
7. UI 四层同波次。
8. 需要页内 fetch 的 E2E 加标注。
