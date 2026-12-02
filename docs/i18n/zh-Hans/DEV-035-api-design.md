---
title: DEV-035 - API 设计标准
category: dev-guide
sidebar_order: 35
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-11
updated: 2026-11-30
doc_type: standard
description: XH HTTP REST 面的设计标准：路由、认证、错误契约、命名、幂等、分页、长操作、废弃与契约治理。
tags:
  - api
  - contract
  - standard
---

# DEV-035: API 设计标准

新增一个 HTTP 端点时，需要同时回答五个问题：它放在哪个命名空间、认哪个主体、失败怎么表达、重复提交怎么处理、契约以谁为准。本文按这个顺序给出规则；照此走完，端点就不会只是“代码能返回”，而是能被 UI、测试和后续维护者共同理解。

本文只管 CP 暴露的 HTTP REST 面，公开面和服务间面都包括。SSE 事件 payload、MCP 协议面和持久化迁移不在这里定义，指路见 DEV-034。

文中的 `[已落地]` 表示现状如此；`[业界建议]` 表示尚未采纳的改进方向，不要把它当成现行强制规则。

## 1. 路由与版本

[已落地] 公开路由统一使用 `/api/v1`；服务间统一使用 `/internal/v1`。公开 token 不得混作服务认证。

[已落地] 路径段全部使用 kebab-case；禁止 camelCase 和 snake_case 段。

[已落地] Route、OpenAPI、inventory、SSE、Flyway 同波次同步，inventory.md 是清单面。

版本演进只走“同波次改契约，UI 与 CP 同批更新”，不引入 `/v2`。XH 前端和后端同仓同发，URI 版本化的成本大于收益。未来如果必须破坏兼容，先走 §8 的废弃流程，再 fork v2。

## 2. 认证与租户

[已落地] user 与 service 统一使用 Bearer；服务间请求禁止携带用户上下文。

[已落地] `X-Workspace-Id` 是权威 header；auth、health、actuator、internal 四类端点有固定豁免清单。

[已落地] 主体缺失返回 403；已认证但缺工作区上下文返回 409 `WORKSPACE_CONTEXT_REQUIRED`。

[业界建议] 凭据和敏感参数不得出现在 query string，应进 header 或 body。日志出口已经有脱敏，query 会绕过它。当前未发现违规，作为正向规则保留。

## 3. 错误契约

[已落地] 唯一错误格式是 RFC 9457 Problem Details，媒体类型为 `application/problem+json`，形状以 `spec/protocol/http/problem-details.schema.json` 为准。

[已落地] `code` 模式是 `^[A-Z][A-Z0-9_]+$`，即 SNAKE_UPPER；`requestId` 必填。

[业界建议] `type` 恒为 `about:blank`，细分语义全部走 `code`；不建站点 problem 类型 URI 注册表。单应用没有多服务共用类型的需求，这样做是 YAGNI。

[业界建议] `title` 用该 status 的标准短语，`detail` 写人能读的修复提示；机器分支只认 `code` 和 `status`。`instance` 成员继续不使用。

[已落地·服务层] 组绑定的治理白名单拒绝返回 `409 ORG_SCOPE_ROLE_FORBIDDEN`。角色的原子集合不在组治理白名单内即拒，未知角色按 fail closed 处理，未知不等于空集。实现位于 `BindingAdminService.requireOrgUnitRoleBindingsAreGovernance`。

该 409 目前还没有 HTTP 端点；组绑定写入端点属于 `PLAN-0773` `M2-11`。因此 `openapi.yaml` 只登记响应形态 `components.responses.OrgScopeRoleForbidden`，不挂到任何路径上。契约只描述存在的东西。客户端只认 `status` 和 `code`，不解析 `detail` 文本。

[内部·禁止入契约] `XH001` 是 PostgreSQL 的 SQLSTATE，来自 `V165` 环检测触发器；它属于 DB 内部码，不出现在任何 problem body 的 `code` 里，客户端不得依赖。

服务层当前还没有把它映射到 409 业务码；映射随 `M2-11` 端点落地时补，届时对外仍只暴露稳定业务码。判断原则是“不按 message 文本分支”：文本会变、会翻译，也确实不在任何契约里。

[已裁定·待排期] 错误码集中登记。把散在 DEV-014 和 inventory 散文里的全部 code 收进本文附录码表，OpenAPI 按端点引用。落盘时先建表，DEV-014 改引用随窗口排期。

## 4. 命名与数据格式

[已落地] 自有 JSON 用 camelCase；协议定义的 JSON 保持原样。

[已落地] 内部字段 `pid`、`policyPath`、`mxcTier` 等不得透传公开面。

[业界建议] 时间一律用 RFC 3339 date-time，带 Z 后缀；ID 类字段用 uuid 格式；URL 字段用 uri 格式。新增字段照此，存量不动。

## 5. 幂等与重试

[已落地] 写操作使用 `Idempotency-Key` header。当前 jobs start、workspaces 创建和 guidance 共 17 处。

统一规则有三条：

1. 幂等键只对写端点是 MUST；读端点禁止要求。
2. 键冲突且 body 不同返回 409；body 相同返回首次结果。
3. 键有效期建议 24 小时，并写进文档，避免“同键隔月复用”的歧义。

## 6. 分页与过滤

现状有 4 种分页参数名混用：`cursor`、`limit`、`page`、`size`。已裁定采用方案乙：`limit` 加 opaque `cursor`，前进-only，实现最简。

既有 4 处端点改名属于破坏性批次，随 DEV-035 落盘后按窗口排期；同波次改 UI、CLI 和测试。

`filter`、`sort`、`fields` 暂不开放。现有 24 个参数没有这类需求；未来需要时按“集合端点专用节”补，不进通用规范。

## 7. 长操作

[已落地] 异步提交返回 202 加 runId 或 jobId；chat 和 OpenAPI 中共有 14 处。

长操作统一为：POST 可能长跑时返回 202，再轮询 GET 同一资源直到 terminal 状态。不得用 200 加体内 `status` 字段伪装同步。SSE 通知只是旁路加速，不是状态权威。

## 8. 废弃与演进

废弃按三步走：OpenAPI 标 `deprecated: true`；响应加 `Deprecation` 与 `Sunset` 头，日期语义按 RFC 9745；到期删除时同波次改消费者。当前没有已登记的废弃规范。

本文自身修订也走“同波次改，加台账 D 号”，因为它就是契约的一部分。

## 9. 契约治理

[已落地] `openapi.yaml` 是唯一 SSOT，由人工维护；代码背离契约时改代码。

[已落地] 运行时原生文档 `/v3/api-docs` 与 `/openapi.json` 降级为调试产物。

[已落地] 四道门是 `check:openapi`、`check:openapi:lint`、`check:api-docs`、`check-api-types-drift`。

新增端点按附录 A 的顺序走；把“同波次”从口号变成步骤。

## 10. 已裁定的冲突

| 条目 | 与什么冲突 | 裁定 |
|---|---|---|
| 保留 `/api/v1` 前缀 | Zalando 建议不要使用 `/api` | 2026-11-11 维持现状 |
| 平铺 RFC 9457 形状 | Microsoft ARM 嵌套 error、Google `google.rpc.Status` | 2026-11-11 维持现状；XH 已全面实现平铺，7 个 Controller |
| 统一分页参数 | 既有 4 个端点的 cursor/limit/page/size | 2026-11-11 选方案乙；改名随落盘后排期 |
| 错误码集中登记 | 码表散在 DEV-014 与 inventory，OpenAPI 只枚举 3 个 | 2026-11-11 登记；三处联动随窗口排期 |
| Deprecation/Sunset 头 | 现状 0 处规范 | 2026-11-11 不引入；未来接外部开发者再重开 |

以上取舍归用户，不在本文自行扩展。

## 附录 A：新端点 checklist

1. 路径段用 kebab-case，挂正确 tag。
2. 先在 `openapi.yaml` 写契约。
3. `redocly lint` 与 validate 通过。
4. 错误响应挂 schema 引用。
5. 在 `inventory.md` 登记。
6. 中英 DEV 编号同批。
7. UI 四层同波次。
8. 需要页内 fetch 的 E2E 加标注。

## 附录 B：证据索引

调研证据（task-126 三件套）在 `plans/PLAN-0763-XH-api-contract-docs/evidence/task-126-dev-035/`，包含碎片清单、业界来源和复算命令。裁定批次是 D-909（2026-11-11）。
