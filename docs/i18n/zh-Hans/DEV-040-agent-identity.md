---
title: DEV-040 - Agent 身份（主体模型、凭据链、生命周期）
category: dev-guide
sidebar_order: 40
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-12-12
description: 按当前实现说明 XH 的 Agent 身份面：principal 模型与归属、身份来源与凭据分层、run-bound 租约、停用与启用、按主体审计、错误语义与验证入口。
tags:
  - agent
  - identity
  - security
doc_type: runbook
---

# DEV-040 Agent 身份

本文只写当前实现与验证入口。身份判定以 CP、Agent、Runtime 源码与 `spec/`、OpenAPI 为准。

## 1. 威胁模型与目标：目标是「防外部伪造 + 防跨主体冒用」，不是「防内部误用」

身份面的判据是三条同时成立：

- 凭据携带 run / session / workspace 绑定；principal 由 run 绑定反查。
- 声明与凭据不符时拒绝，不覆盖。
- 凭据缺失时 fail-closed，不回退到实例级 token。

chat 面按这三条实现：CP 在 dispatch 时签发 run 租约，Agent 每次回调携带租约，CP 以租约上下文为身份来源。

怎么验：

```text
rg -n "RUN_LEASE_" packages/agent/src/xihe_agent/run_lease.py packages/agent/src/xihe_agent/api/chat.py
rg -n "RUN_CONTEXT_MISMATCH" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp
```

## 2. 主体模型：owner / 数据分区 / 绑定，`disabled_at` 是唯一状态源

主体记录在 `agent_principals`。生命周期状态只有 `disabled_at` 一个列。

| 维度 | 现状 | 定位 |
| --- | --- | --- |
| 状态 | 单列 `disabled_at` | `AgentPrincipal.disabledAt` |
| 归属 | `agent_owner_user_id`，NOT NULL，且不得等于主体自身 | `AgentPrincipal.agentOwnerUserId` |
| 创建来源 | `created_by_user_id`，只记来源，不授予权限 | `AgentPrincipal.createdByUserId` |
| 来源类型 | `origin` = `USER` / `SYSTEM_PRESET` | `AgentPrincipal.origin` |
| 数据分区 | `data_partition` = `principal` / `acting_user` / `workspace` | `AgentPrincipal.dataPartition` |
| 内容可见性 | `content_visibility_policy` 四值，默认 `owner_metadata_only` | `AgentPrincipal.contentVisibilityPolicy` |
| 委派预算 | `delegation_policy`，NULL 走默认 8 / 3 | `AgentPrincipal.delegationPolicy` |
| 目标同意 | `accepts_delegation`，默认 true | `AgentPrincipal.acceptsDelegation` |
| 会话面 | `session_participants.disabled_at`，停用/启用时同批置位或恢复 | `session_participants` |

- `agent_owner_user_id` 是唯一问责人，不等于 Workspace Owner，也不等于 creator。
- `content_visibility_policy` 取 `owner_metadata_only`、`owner_content_with_consent`、`owner_content_always` 或 `break_glass_only`。
- 主体不能被自己拥有：`CHECK (agent_owner_user_id IS DISTINCT FROM id)`。
- `template_snapshot` 在创建时冻结；模板后续修改不回写。
- `SYSTEM_PRESET` 与 `preset_id` 成对；HTTP 创建体不提供这两个字段。
- 停用是可逆的，没有物理删除。
- 创建主体走 `POST /api/v1/agent-principals`：用户级 `CREATE_OWN_AGENT`，工作区级 `MANAGE_WORKSPACE_AGENTS`。
- 绑定 Workspace 走 `workspace_agents`；`permissions_snapshot` 是该 Workspace 的 cap。
- 使用不新增原子；没有 active binding cap 时 Agent 动作 fail-closed。
- `data_partition=acting_user` 时，CP 从已验证的租约、run 行与 Session owner 派生 `acting_for_user_id`；请求体、工具参数与模型输出不得提供或覆盖。

**禁用态是 409，不是 403**：`AGENT_PRINCIPAL_DISABLED` 是状态冲突，改状态即可解除；403 会读成「权限不足」而误导运维。

怎么验：

```text
rg -n "agent_owner_user_id|data_partition|content_visibility_policy|accepts_delegation" packages/control-plane/src/main/resources/db/migration
rg -n "getAgentOwnerUserId|getDataPartition|getContentVisibilityPolicy" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/principal/entity/AgentPrincipal.java
```

## 3. 凭据链：三把方向性服务凭据 + 每 Run 租约

### 3.1 服务入口：三把方向性凭据

- CP→Runtime 用 `XIHE_RUNTIME_INBOUND_TOKEN`，头 `X-Runtime-Inbound-Token`。
- Runtime→CP 用 `XIHE_RUNTIME_SERVICE_TOKEN`，`Authorization: Bearer`。
- CP↔Agent 用 `XIHE_AGENT_API_TOKEN`，`Authorization: Bearer`。
- 每个进程只读自己方向的键；三者在所有环境必填且互不相同。
- 公开 dev 值 `dev-token-not-secure` 在任何环境都拒绝。
- `XIHE_OPERATOR_TOKEN` 只注入 CP，只对 `/internal/v1/credentials/rotation/**` 生效；服务凭据不能做密钥轮换。
- operator 可选；缺省时 instance admin JWT 仍可进入 rotation 面。

怎么验：

```text
rg -n "XIHE_RUNTIME_INBOUND_TOKEN|XIHE_RUNTIME_SERVICE_TOKEN|XIHE_AGENT_API_TOKEN" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/SecurityDefaultsValidator.java
rg -n "INBOUND_ENV|SERVICE_ENV|INBOUND_HEADER" packages/runtime/src/runtime_auth.rs
rg -n "PATH_PREFIX|CAP_CREDENTIAL_OPERATOR" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/config/CredentialOperatorTokenFilter.java
```

### 3.2 Chat/Run 面：run-bound 租约，凭据即身份

每个 run 在 dispatch 时由 CP 签发一个 `xhlease.v1` 租约。租约是 Agent 访问 CP/Runtime run-scoped 面的身份；DB 只存 SHA-256 摘要、吊销时间与绑定列，不存明文。

- 载荷：`jti`、`runId`、`sessionId`、`workspaceId`、`aud=xihe-run-bound`、`ops`、`iat`、`exp`。
- 下发：CP→Agent 的 dispatch 请求用 `X-Run-Token`。
- 回调：Agent→CP/Runtime 用 `x-xh-run-lease`。
- CP 只从 `x-xh-run-lease` 读租约；Bearer 中形似租约的值会被拒绝（`401 RUN_LEASE_MISSING`）。
- 端点白名单：`RunLeaseEndpointPolicy` 的正列表；未命中直接 `403 RUN_LEASE_SCOPE_DENIED`。
- CP 校验：签名、audience、过期、吊销、run 终态、Agent disabled，以及签名声明与 DB 行一致。
- Runtime 校验：同一 HMAC key、audience、run/workspace、operation mask、60 秒未来偏移与本地吊销副本。
- 吊销：run 终态在同一事务内写 `revoked_at`；提交后 `RunLeaseRevocationNotifier` 把 `jti` 复制到 Runtime 并持久化。
- 同一 run 重派发复用同一 token 行，更新摘要，不新增第二行。
- TTL 默认 24 小时，上限 168 小时；吊销是主控制，过期只是兜底。
- 身份来源是租约上下文；run-scoped 回调的 user 由 Session owner 或 Workspace owner 派生，`X-User-Id` 只做一致性校验。
- 租约门交叉校验声明的 run/workspace/session；不符返回 `403 RUN_LEASE_SCOPE_DENIED`。
- MCP 代理与工具桥在租约通过后再核对归属；矛盾返回 `403 RUN_CONTEXT_MISMATCH`。

怎么验：

```text
rg -n "PREFIX|AUDIENCE|MAX_CLOCK_SKEW" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/auth/RunLeaseCodec.java
rg -n "MAX_TTL_HOURS|revokeForRun|verifyFor" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/auth/AgentRunTokenService.java
rg -n "RUN_LEASE_HEADER|DISPATCH_LEASE_HEADER" packages/agent/src/xihe_agent/run_lease.py
rg -n "LEASE_HEADER|RevocationStore" packages/runtime/src/run_lease.rs
```

### 3.3 Runtime 非 Run 面与边界

- Runtime 的 inbound/service 两把凭据覆盖非 Run 基础设施面；run-scoped 请求还要过租约。
- CP 与 Runtime 共用 `XIHE_RUNTIME_INBOUND_TOKEN` 作为租约签名 key；Runtime 不是独立签发边界。
- 被攻陷的 Runtime 可以伪造 Runtime 本地接受的租约；CP 仍以摘要行与吊销记录拒绝未登记租约。
- provider 出网由 CP 代理：CP 持有 provider 凭据、端点校验与 auth header。
- Agent 只用 per-run provider credential lease 引用 provider key，默认 TTL 5 分钟，不持久化明文。
- judge 与 template probe 没有 run 上下文，走显式 service-token 白名单；带 `run_id` 时 service token 被拒绝。

怎么验：

```text
rg -n "redeem_provider_lease|lease_headers" packages/agent/src/xihe_agent/config_lease.py packages/agent/src/xihe_agent/config_client.py
rg -n "DEFAULT_TTL|decryptForDelivery" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/provider/ProviderCredentialLeaseService.java
```

## 4. 生命周期：停用、启用与租约吊销

| 动作 | 现状 | 定位 |
| --- | --- | --- |
| 停用 | 写 `disabled_at`、吊销租约、停用 participant、提交后取消在飞 run | `AgentLifecycleService.disable` |
| 启用 | 清 `disabled_at`、恢复 participant、写 `agent_principal_enabled` 审计 | `AgentLifecycleService.enable` |
| 授权 | 五个通道，见下 | `requireLifecycleAuthority` |
| 租约 | run 终态同事务吊销，不跨 run 复用 | `AgentRunTokenService.revokeForRun` |
| 删除 | 无物理删除；停用可逆 | `agent_principals` |

- 授权通道：instance super。
- 授权通道：`AGENT_LIFECYCLE_MANAGE`（instance）。
- 授权通道：`MANAGE_AGENT_PRINCIPALS`（instance）。
- 授权通道：绑定 Workspace 的 `MANAGE_WORKSPACE_AGENTS`（逐 binding 求值）。
- 授权通道：`AGENT_OWNER_STOP`（agent 资源）。
- 无权限返回 `403 AGENT_LIFECYCLE_FORBIDDEN`。
- 停用幂等：第二次停用返回 false，不改行。
- 停用只取消该 Agent 自己的非终态 run，不取消同 Session 其他 Agent 的 run。
- 停用还取消该主体的 scheduled tasks、pending trigger deliveries 与 calendar reminders。
- 租约吊销与停用同事务；run 取消在提交后执行，失败不回滚停用。
- 启用不复活已停的 run 或 token；新 run 必须重新签发租约。

怎么验：

```text
rg -n "public boolean disable|public boolean enable|requireLifecycleAuthority" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/principal/service/AgentLifecycleService.java
rg -n "agent_principal_disabled|agent_principal_enabled" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/principal/service/AgentLifecycleService.java
rg -n "AGENT_PRINCIPAL_DISABLED|AGENT_PRINCIPAL_MISSING" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/submit
```

## 5. 审计面：可按主体查询，且是只读视图

- 端点：`GET /api/v1/audit/entries/principals/{principalId}?from=&to=`。
- 列表面：`GET /api/v1/audit/entries` 支持 `principalId` 过滤。
- 权限：需要 `read` 原子；结果只统计调用者自己 `user_id` 名下、可归因到该主体的 activity。
- 无可归因 activity 返回 `403 PRINCIPAL_NOT_VISIBLE`；拒绝探测记 `principal_summary_denied`。
- 行模型：`PrincipalAuditRow` 与 `PrincipalAuditSummary`。
- 这是只读视图：不写审计表，也不参与授权判定。

请求与响应形态：

```text
GET /api/v1/audit/entries/principals/{principalId}?from=2026-11-01T00:00:00Z&to=2026-12-01T00:00:00Z
```

```json
{
  "principalId": "3f2b1c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d",
  "from": "2026-11-01T00:00:00Z",
  "to": "2026-12-01T00:00:00Z",
  "principals": [
    {
      "principalId": "3f2b1c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d",
      "principalName": "reviewer",
      "origin": "USER",
      "runCount": 12,
      "toolCallCount": 34,
      "runOutcomes": {"success": 10, "error": 2},
      "toolOutcomes": {"allow": 30, "tool_error": 4},
      "firstEventAt": "2026-11-03T08:00:00Z",
      "lastEventAt": "2026-11-28T09:30:00Z"
    }
  ]
}
```

怎么验：

```text
rg -n "PRINCIPAL_NOT_VISIBLE|principalSummaryForCaller" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit
rg -n "PrincipalAuditRow|PrincipalAuditSummary" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit/AuditReadService.java
```

## 6. 与 DEV-037 的关系：只引用，不复述

本文不重复交集授权、能力原子与临时令牌的细节：

- 交集授权与原子目录：`DEV-037-authorization-model.md` §3、§5。
- 会话级临时能力令牌：`DEV-037-authorization-model.md` §11。

本文只说明交界：临时令牌解决「会话内临时加能力」，run 租约解决「一次 run 证明自己是谁」。两者正交：前者扩权，后者验身。

怎么验：

```text
rg -n "^## 11" docs/i18n/zh-Hans/DEV-037-authorization-model.md
```

## 7. 错误语义

| 面 | 条件 | 结果 |
| --- | --- | --- |
| chat admission | 主体已停用 | `409 AGENT_PRINCIPAL_DISABLED` |
| chat admission | run 没有 principal | `403 AGENT_PRINCIPAL_MISSING` |
| principal API | 主体不存在 | `404 AGENT_PRINCIPAL_NOT_FOUND` |
| lifecycle | 无管理权 | `403 AGENT_LIFECYCLE_FORBIDDEN` |
| run 租约 | 缺失 | `401 RUN_LEASE_MISSING` |
| run 租约 | 过期 | `401 RUN_LEASE_EXPIRED` |
| run 租约 | 吊销或 run 已终态 | `401 RUN_LEASE_REVOKED` |
| run 租约 | 无效、audience 错、Agent 已停用 | `401 RUN_LEASE_INVALID` |
| run 租约 | 端点不在白名单或 ops 不足 | `403 RUN_LEASE_SCOPE_DENIED` |
| MCP/工具桥 | 声明的 run/workspace/session 与租约矛盾 | `403 RUN_CONTEXT_MISMATCH` |
| 审计面 | 无可归因 activity | `403 PRINCIPAL_NOT_VISIBLE` |

## 8. 验证入口

在 `A03-xihe` 仓库根执行；命令只读。

```text
rg -n "disabled_at|agent_owner_user_id|data_partition" packages/control-plane/src/main/resources/db/migration
rg -n "boolean enable|boolean disable|requireLifecycleAuthority" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/principal/service/AgentLifecycleService.java
rg -n "x-xh-run-lease|RUN_LEASE_MISSING|writeRunLeaseProblem" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/config/InternalTokenFilter.java
rg -n "MAX_TTL_HOURS|revokeForRun|verifyFor" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/auth/AgentRunTokenService.java
rg -n "LEASE_HEADER|MAX_CLOCK_SKEW_SECS|RevocationStore" packages/runtime/src/run_lease.rs
rg -n "principalSummaryForCaller|PrincipalAuditRow" packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit
```

- 主体面：`AgentPrincipalService` 只做 facade；状态与副作用在 `AgentLifecycleService`。
- 租约面：`agent_run_tokens.run_id` 唯一，同一 run 不产生第二行。
- 审计面：主体验证读 `AuditReadService.principalSummaryForCaller`。

## 9. 读者下一步

- 要看主体与绑定契约：`spec/agent/principal-workspace-binding.md`。
- 要看 HTTP 形态：`spec/protocol/http/openapi.yaml` 的 `AgentPrincipalView`、`AgentPrincipalCreateView` 与 disable/enable 路径。
- 要看授权判定：读 `DEV-037`。
- 要看编排单位：读 `DEV-039`。
- 要改凭据链：先看第 3 节的边界，再按第 7 节的错误语义验证。

