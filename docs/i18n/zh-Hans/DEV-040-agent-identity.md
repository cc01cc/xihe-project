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

- 凭据携带 run / session / workspace 绑定，principal 由 run 行反查，而不是只证明「来自内部」。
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

- 创建与绑定：`principal/service/AgentPrincipalService.java`（`agent_principals` 写入入口）。
- 停用：同文件的 `disablePrincipal` / `disableInstancePrincipal`。
- 启用：同文件的 `enablePrincipal` / `enableInstancePrincipal`（task-1237 交付）。
- 查询视图：同文件的 `AGENT_PRINCIPAL_DISABLED` 分支；具体行号会漂移，按符号检索。

怎么验：

```text
git -C A03-xihe grep -n "disabled_at TIMESTAMPTZ" -- packages/control-plane/src/main/resources/db/migration
git -C A03-xihe grep -n "public boolean enablePrincipal\|public boolean disablePrincipal" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/AgentPrincipalService.java
```

第一条应只命中 `V42` 与 `V92` 的列定义；若命中某个 `status` 列，说明有多状态源，文档与实现都不成立。

**禁用态是 409，不是 403**：`AGENT_PRINCIPAL_DISABLED` 是状态冲突，改状态即可解除；
403 会读成「权限不足」而误导运维。

## 3. 凭据链：三把方向性服务凭据 + 每 Run 租约

### 3.1 服务入口：三把方向性凭据

- CP→Runtime 用 `XIHE_RUNTIME_INBOUND_TOKEN`；Runtime→CP 用 `XIHE_RUNTIME_SERVICE_TOKEN`；
  CP↔Agent 用 `XIHE_AGENT_API_TOKEN`。每个进程只读取自己方向的键，禁止回退到别的服务 token。
- 每栈另生成 `XIHE_OPERATOR_TOKEN`，只注入 CP，只对 credential rotation 面生效；
  服务凭据不能执行密钥轮换。
- 旧 `XIHE_CP_API_TOKEN` 已退役，不再被 CP、Agent 或 Runtime 读取。
- 启动时校验缺省、空值、公开 dev 值、同栈重复值；任一违反即 fail-fast。

### 3.2 Chat/Run 面：run-bound Lease，凭据即身份

- 签发仍是 `auth/AgentRunTokenService`（类名保留），但内容已换成 `RunLeaseCodec` 签名的
  `xhlease.v1` 租约；DB 只存 SHA-256 摘要与吊销 id，不存明文。
- 载荷包含 run / session / workspace、audience `xihe-run-bound`、operation mask、`iat` / `exp` 与 `jti`。
- 下发：CP dispatch 保留 `X-Run-Token` 别名；Agent 再访问 CP/Runtime 的 run-scoped 接口时改用
  `x-xh-run-lease`。CP 的 `InternalTokenFilter` 只从该头读取租约，Bearer 中形似租约的值会被拒绝。
- CP 校验：签名、audience、过期、吊销、run 终态、Agent disabled，以及
  `RunLeaseEndpointPolicy` 的正列表；未命中的路径直接 fail-closed。
- Runtime 校验：`run_lease.rs` 用 inbound token 做 HMAC，验 audience、run/workspace 绑定、
  operation mask、时钟偏移与本地吊销副本。
- 吊销：run 终态在同一事务内写吊销；提交后由 `RunLeaseRevocationNotifier` 把吊销 id 复制到 Runtime，
  Runtime 持久化，重启后仍拒绝旧租约。
- TTL 默认 24 小时，上限 168 小时；吊销才是主控制，过期只是兜底。
- 身份来源仍是租约上下文；`X-User-Id` 只做交叉校验，不是身份来源。声明与租约矛盾时
  `403 RUN_CONTEXT_MISMATCH`。

怎么验：

```text
git -C A03-xihe grep -n "x-xh-run-lease\|X-Run-Token" -- packages/control-plane/src/main/java packages/agent/src
git -C A03-xihe grep -n "RUN_LEASE_MISSING\|RUN_LEASE_REVOKED\|RUN_LEASE_SCOPE_DENIED" -- packages
```

### 3.3 Runtime 非 Run 面与剩余出网面

- Runtime 的 inbound/service 两把凭据仍覆盖非 Run 基础设施面；run-scoped 请求在此基础上还要过租约。
- Runtime 当前与 CP 共享 inbound HMAC key，因此被攻陷的 Runtime 可以伪造租约；
  这是 §8 B1 的剩余加固项，不得写成「Runtime 已完全不可伪造」。
- provider key 仍按 provider 环境变量取用；`llm/base.py` 的 `env_api_key` 移除由 task-1203 负责，**未完成**。

怎么验：

```text
git -C A03-xihe grep -n "env_api_key" -- packages/agent/src/xihe_agent/llm/base.py
```

## 4. 生命周期：停用与启用已实现；Run 租约随终态吊销

| 动作 | 现状 | 定位 |
| --- | --- | --- |
| 停用 | 已实现，幂等，写 `disabled_at` 并审计 | `AgentPrincipalService.disablePrincipal` |
| 启用 | 已实现，审计 `agent_principal_enabled` | `AgentPrincipalService.enablePrincipal` |
| 授权 | 停用与启用都走原子校验 | `requireDisableAuthority` |
| 凭据轮转 | run 租约随 run 终态吊销，不跨 run 复用；服务/operator 凭据按栈生成并可轮换 | `agent_run_tokens` 只保留摘要与吊销 id |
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

本文不重复交集授权、能力原子（数量以 `PermissionAtomCatalog` 为准）与临时令牌的细节，一律链过去：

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
| B1 | 三把方向性服务凭据已拆；Run 面已有 run-bound 租约。剩余：Runtime 共享 HMAC key 可伪造租约，非 Run Runtime 入口仍是实例级 | 三项选项见下「B1 选项全量」 |
| B2 | 停用/启用已实现；无轮转、无主体删除 | 加轮转入口；或把停用当唯一终态 |
| B3 | 无凭据轮转机制 | 依赖 B1 选型；长期凭据才需要轮转 |
| B4 | 无外部身份联邦 | 接 OIDC / SAML / SCIM 或自建用户池 |
| B5 | 按主体审计视图已具备（§5） | 若要跨主体聚合报表，需另建聚合面 |
| B6 | 显式 Deny 见 DEV-037 与 task-1229 | 与本文件无关，不重复 |
| B7 | 无主体级并发/速率上限 | 复用既有并发闸；或按 principal 建配额 |

### B1 选项全量

- 每 run 短期租约 + 非对称签名（现路线的加固项；Runtime 只持公钥，不能伪造）
- 每 agent 长期凭据（可归因，但轮转成本高；不能替代 run 绑定）
- 保持共享 token + 工作区隔离（最省，最弱；已被本轮三向拆分淘汰）

## 9. 读者下一步

- 要看授权判定：读 `DEV-037`。
- 要看编排单位：读 `DEV-039`。
- 要改凭据链：先定 §1 的威胁模型，再按 §8 的 B1 选项取舍。

