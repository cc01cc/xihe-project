---
title: DEV-040 - Agent 身份（主体模型、凭据链、缺口清单）
category: dev-guide
sidebar_order: 40
lang: zh-Hans
sidebar_group: "开发指南"
status: active
created: 2026-11-27
updated: 2026-12-11
description: 按当前实现说明 XH 的 Agent 身份面：主体模型、凭据链（chat 面 per-run、runtime 面实例级）、停用与启用、按主体审计视图，以及 B1–B7 缺口清单。
tags:
  - agent
  - identity
  - security
doc_type: runbook
---

# DEV-040 Agent 身份

本文只写「现在是什么」与「怎么验」。所有断言后跟可复现定位：`文件:行` 或可直接粘贴的命令。
外部产品能力一律标 `[文档·需复核]`，不当实测。

## 1. 威胁模型与目标：目标是「防外部伪造 + 防跨主体冒用」，不是「防内部误用」

结论先给：本仓的凭据设计对准的是**外部伪造与跨主体冒用**，判据是「凭据本身携带主体绑定，且矛盾的声明被拒绝」。
若目标只是「防内部误用」，一个共享 service token 加工作区隔离就够；现在的实现不是那条路线。

判据（三条同时成立才算这个目标）：

- 凭据携带 run / session / workspace / principal 绑定，而不是只证明「来自内部」。
- 声明与凭据不符时**拒绝**，不是覆盖。错误码 `RUN_CONTEXT_MISMATCH`。
- 凭据缺失时 **fail-closed**，不回退到实例级 token。

怎么验：

```text
git -C A03-xihe grep -n "RUN_CONTEXT_MISMATCH" -- packages/control-plane/src/main/java
git -C A03-xihe grep -n "RUN_TOKEN_MISSING" -- packages/agent/src
```

第二条命令命中 `api/chat.py:320`（401 `RUN_TOKEN_MISSING`）；第三条核心判据的注释在 `api/chat.py:311-313` 明写「没有回退到实例 service token」。
这条目标是**现状**，不是目标态：chat 面已按它实现（§3）。

## 2. 主体模型：scope / owner / 绑定，`disabled_at` 是唯一状态源

主体记录在 `agent_principals` 表，状态只有 `disabled_at` 一个列，**没有 status 列**。

| 维度 | 现状 | 定位 |
| --- | --- | --- |
| 状态 | 单列 `disabled_at`，无 status | `V42__agent_principal_workspace_binding.sql:8` |
| 共享面 | `scope` = WORKSPACE / PERSONAL | `V90__agent_principal_scope_and_resource_limits.sql:22` |
| 归属 | `owner_user_id`，回填行为 NULL | `V90` 文件头 `:9` |
| 委派预算 | `delegation_policy` JSONB，NULL 走代码默认 8 / 3 | `V100__agent_principal_delegation_policy.sql:14`、`:26` |
| 与会话的关系 | `session_participants.disabled_at` 是会话面同名列 | `V92__session_participants.sql:60` |

`AgentPrincipalService` 的职责分四段，逐段可定位：

- 创建与绑定：`service/AgentPrincipalService.java`（`agent_principals` 写入入口）。
- 停用：`:1685 disablePrincipal`、`:1702 disableInstancePrincipal`。
- 启用：`:1708 enablePrincipal`、`:1714 enableInstancePrincipal`（task-1237 交付）。
- 查询视图：同文件 `AGENT_PRINCIPAL_DISABLED`（`AgentPrincipalService.java:942`、为免歧义另两处 `:990`、`:2413` 同属该文件）。

怎么验：

```text
git -C A03-xihe grep -n "disabled_at TIMESTAMPTZ" -- packages/control-plane/src/main/resources/db/migration
git -C A03-xihe grep -n "public boolean enablePrincipal\|public boolean disablePrincipal" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/AgentPrincipalService.java
```

第一条应只命中 `V42` 与 `V92` 的列定义；若命中某个 `status` 列，说明有多状态源，文档与实现都不成立。

**禁用态是 409，不是 403**：`AGENT_PRINCIPAL_DISABLED` 是状态冲突（`:990`、`:2413`），改状态即可解除；403 会读成「权限不足」而误导运维。

## 3. 凭据链：chat 面是 per-run 凭据，runtime 面仍是实例级

这一节是本轮变化最大的一处，务必按现状读。

### 3.1 Chat 面：每 run 一枚凭据，凭据即身份

- 签发：`chat/ChatController.java:2048` 调 `agentRunTokens.issue(...)`，入参含 run / session / workspace / principal。
- 下发：同文件 `:2075` 以 `X-Run-Token` 头下发；同一 dispatch 的重试复用同一枚 token（`:2046-2047` 注释）。
- 存储与吊销：`V190__agent_run_tokens.sql`；随 run 终态在同一事务内吊销。
- 校验：`config/InternalTokenFilter.java:60` 识别 run token，`:68` 绑定 `AgentRunTokenAuthentication`。
- ttl 上限：`auth/AgentRunTokenService.java:50` 为 168 小时；注释 `:30` 明确「吊销才是真控制，过期只是兜底」。
- 下游使用：`api/chat.py:314-321` 读取并 fail-closed；`:678`、`:782`、`:893` 把该 token 作为 `service_token` 传给 checkpoint / guidance 客户端。
- 身份来源：`mcp/McpProxyController.java:3479-3482`，凭据上下文覆盖声明的 workspace / session，否则 `403 RUN_CONTEXT_MISMATCH`。
- `X-User-Id` 只做交叉校验，从不作为身份来源：`McpProxyController.java:3470-3471`、`:3502`、`:3508`。

怎么验：

```text
git -C A03-xihe grep -n "X-Run-Token" -- packages/control-plane/src/main/java packages/agent/src
git -C A03-xihe grep -n "RUN_CONTEXT_MISMATCH\|RUN_TOKEN_MISSING" -- packages
```

### 3.2 Runtime 面：仍是实例级凭据（未隔离）

`packages/runtime/src/runtime_auth.rs` 只读两把方向性凭据：
`XIHE_RUNTIME_INBOUND_TOKEN`（CP→Runtime）与 `XIHE_RUNTIME_SERVICE_TOKEN`（Runtime→CP）。
旧 `XIHE_CP_API_TOKEN` 已退役，不再被读取。
这条链**没有** per-run 绑定，也没有 run 级吊销；属于 §8 的 B1 剩余面，不得写成「已隔离」。

怎么验：

```text
git -C A03-xihe grep -n "XIHE_RUNTIME_INBOUND_TOKEN\|XIHE_RUNTIME_SERVICE_TOKEN" -- packages/runtime/src/runtime_auth.rs
```

### 3.3 其余出网面：仍按 provider 环境变量取 key

`llm/base.py:166` 定义 `env_api_key`，`:379`、`:423` 使用。task-1203 负责移除，**未完成**。

怎么验：

```text
git -C A03-xihe grep -n "env_api_key" -- packages/agent/src/xihe_agent/llm/base.py
```

## 4. 生命周期：停用与启用都已实现；缺的是凭据轮转与吊销

| 动作 | 现状 | 定位 |
| --- | --- | --- |
| 停用 | 已实现，幂等，写 `disabled_at` 并审计 | `AgentPrincipalService.java:1685`、`:1733`、`:1738` |
| 启用 | 已实现，审计 `agent_principal_enabled` | `:1708`、`:1752` |
| 授权 | 停用与启用都走原子校验 | `:1857 requireDisableAuthority` |
| 凭据轮转 | **无**：run 凭据随 run 终态吊销，无「同主体换凭据」路径 | `V190` 只有 issue / revoke |
| 主体删除 | 无物理删除；停用即终态 | `V42:8` 只有 `disabled_at` |

怎么验：

```text
git -C A03-xihe grep -n "agent_principal_enabled\|agent_principal_disabled" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/AgentPrincipalService.java
git -C A03-xihe grep -n "status\|disabled" -- packages/control-plane/src/main/resources/db/migration/V42__agent_principal_workspace_binding.sql
```

第二条只应命中 `disabled_at` 及其注释；若出现 `status` 列即为多状态源。

## 5. 审计面：可按主体查询，且是只读视图

- 端点：`GET /api/v1/audit/entries/principals/{principalId}`，见 `audit/AuditController.java:150`（HEAD 版；该文件当前有他人在办的未提交改动）。
- 列表面：`GET /api/v1/audit/entries` 支持 `principalId` 过滤，见 `AuditController.java:29`、`:72`。
- 行模型：`audit/AuditReadService.java:107` 的 `PrincipalAuditRow`、`:114` 的 `PrincipalAuditSummary`。
- 归属聚合：`AuditReadService.java:137` 的 `list(...)` 接受 `principalId` 参与 `listWhere`（`:143`、`:166`）。

请求与响应形态：

```text
GET /api/v1/audit/entries/principals/{principalId}?from=2026-11-01T00:00:00Z&to=2026-12-01T00:00:00Z
```

```json
{
  "principalId": "3f2b…",
  "principalName": "reviewer",
  "ownership": "PERSONAL",
  "from": "2026-11-01T00:00:00Z",
  "to": "2026-12-01T00:00:00Z",
  "count": 12
}
```

怎么验：

```text
git -C A03-xihe grep -n "principals/{principalId}" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit/AuditController.java
git -C A03-xihe grep -n "PrincipalAuditRow\|PrincipalAuditSummary" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit/AuditReadService.java
```

这是只读视图：不写审计表，也不参与授权判定。

## 6. 与 DEV-037 的关系：只引用，不复述

本文不重复交集授权、42 个能力原子与临时令牌的细节，一律链过去：

- 交集授权与原子目录：`DEV-037-authorization-model.md` §3、§5。
- 会话级临时能力令牌：`DEV-037-authorization-model.md` §11（TTL、撤销写 `revoked_at`、判定读 SQL 谓词）。

本文只说明它与 Agent 身份的交界：临时令牌解决「会话内临时加能力」，run 凭据解决「一次 run 证明自己是谁」。
两者正交：前者扩权，后者验身。

怎么验：

```text
Select-String -Path A03-xihe/docs/i18n/zh-Hans/DEV-037-authorization-model.md -Pattern '^## 11\.'
```

## 7. 外部对标与差距

以下均为 `[文档·需复核]`：来自厂商公开文档，未在本机验证。

| 产品族 | 对外口径 | 与本仓的差距 |
| --- | --- | --- |
| 阿里云 Agent Identity / IDaaS Agent ID | `[文档·需复核]` 为 Agent 发独立身份与凭据 | 本仓 chat 面已有 per-run 凭据，runtime 面仍实例级 |
| Microsoft Entra Agent ID | `[文档·需复核]` 目录内一等主体 + 凭据生命周期 | 本仓主体无目录级生命周期与轮转 |
| SPIFFE / WIMSE | `[文档·需复核]` 工作负载身份与可验证凭据 | 本仓无工作负载身份联邦，无 SVID 类短期证书 |

差距的量化口径：本仓有主体记录与 per-run 凭据，**没有**凭据轮转、外部联邦与按主体的速率上限。

## 8. 缺口清单 B1–B7（只列现状与选项，不在此裁决）

B1 与 B2 属架构取舍，这里只给选项与代价。

| 编号 | 现状 | 选项与代价 |
| --- | --- | --- |
| B1 | chat 面 per-run 已落地；runtime 面仍实例级 | 三项选项见下「B1 选项全量」 |
| B2 | 停用/启用已实现；无轮转、无主体删除 | 加轮转入口；或把停用当唯一终态 |
| B3 | 无凭据轮转机制 | 依赖 B1 选型；长期凭据才需要轮转 |
| B4 | 无外部身份联邦 | 接 OIDC / SAML / SCIM 或自建用户池 |
| B5 | 按主体审计视图已具备（§5） | 若要跨主体聚合报表，需另建聚合面 |
| B6 | 显式 Deny 见 DEV-037 与 task-1229 | 与本文件无关，不重复 |
| B7 | 无主体级并发/速率上限 | 复用既有并发闸；或按 principal 建配额 |

### B1 选项全量

- 每 run 短期凭据（现路线，续做 runtime 面）
- 每 agent 长期凭据（可归因，但轮转成本高）
- 保持共享 token + 工作区隔离（最省，最弱）

另有一条与本文件相邻的已知失真：

- `check-api-types-drift` 因生成物缺失恒 `exit 2`（`E_NO_ARTIFACT`），不是「无漂移」。

怎么验：

```text
cd A03-xihe && node packages/xhkit/src/gates/check-api-types-drift.mts
```

输出首行即 `判不了（exit 2）: E_NO_ARTIFACT`。

## 9. 读者下一步

- 要看授权判定：读 `DEV-037`。
- 要看编排单位：读 `DEV-039`。
- 要改凭据链：先定 §1 的威胁模型，再按 §8 的 B1 选项取舍。

