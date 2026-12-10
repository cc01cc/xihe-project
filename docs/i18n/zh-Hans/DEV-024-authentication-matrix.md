---
title: DEV-024 - 模块认证与密钥矩阵
description: XH 各模块间的认证链路、方向性服务凭据与 operator 凭据矩阵、用户 JWT 与外部凭据边界，以及 MCP 逻辑入口的无会话规则。
category: dev-guide
lang: zh-Hans
sidebar_group: "开发指南"
sidebar_order: 24
status: active
created: 2026-10-19
updated: 2026-12-11
doc_type: reference
---

# DEV-024: 模块认证与密钥矩阵

> 读者：需要判断"某个请求由谁认证、用哪个密钥"的开发者与审查者。
> 内容：八条链路的凭据与校验位置、密钥清单、必须遵守的规则。
> 前置阅读：[DEV-014 CP 架构](DEV-014-control-plane-architecture.md)、[DEV-016 MCP 架构](DEV-016-mcp-architecture.md)。
> 目标态契约见 `spec/security/authentication.md`；本文是其面向开发者的展开。

## 1. 两套认证，不要混用

XH 有两条互相独立的认证面。对外面认“是谁在操作”，对内的服务面认“这个进程是否有权调用另一个进程”：

- **对外**：用户 JWT，由 `XIHE_CP_JWT_SECRET` 签发，浏览器携带 `Authorization: Bearer`。
- **对内**：三把方向性服务凭据，每把只有一个持有者与一个方向：`XIHE_RUNTIME_INBOUND_TOKEN`（CP→Runtime）、`XIHE_RUNTIME_SERVICE_TOKEN`（Runtime→CP）、`XIHE_AGENT_API_TOKEN`（CP↔Agent）。
- **运维面**：`XIHE_OPERATOR_TOKEN` 是每栈独立的凭据轮换 operator 凭据，只注入 CP；它只在 credential rotation 面生效，不能调用其他内部接口。

用户 JWT、方向性服务凭据与 operator 凭据三者互不通用。把任意两者混用，通常会在排障时表现为“认证过了但权限全错”。

此外，MCP 逻辑入口没有协议会话：CP 既不签发也不接受 `mcp-session-id`。

### 1.1 工作区上下文

access token 是用户级的，新 token 不含 `workspace_id`。工作区由逐请求的 `X-Workspace-Id` 决定。

解析优先级是：`X-Workspace-Id` → 旧 token claim（过渡）→ 该账号第一个活跃工作区。0614 起不再自动创建工作区，没有工作区时为空。header 存在时绝不回落 claim。

每个请求都校验 active 和 membership。角色矩阵是 OWNER（读写加管理）、EDITOR（读写）、VIEWER（只读）；legacy `ADMIN` 和 `MEMBER` 映射为 EDITOR。

失败语义是：非法 header 返回 `400 INVALID_WORKSPACE_ID`；非成员或已删返回 `403 WORKSPACE_FORBIDDEN`；VIEWER 写返回 `403 WORKSPACE_READ_ONLY`。

refresh 不重绑工作区；可选 `X-Workspace-Id` 只回填响应里的 `workspaceId`。

v1 没有文件或目录锁。共享工作区靠 fork/branch、先声明再改、checkpoint 协作，并避免 workspace 级 revert。

## 2. 认证链路

| # | 链路 | 方向 | 凭据 | 校验位置 | 失败语义 |
|---|---|---|---|---|---|
| L1 | 浏览器/外部 → CP 公开 API | → CP | 用户 JWT | `JwtAuthenticationFilter` + `SecurityConfig` | 401 `AUTHORIZATION_REQUIRED` / 403 `FORBIDDEN` |
| L2 | CP → Agent 内部 API | CP → Agent | `XIHE_AGENT_API_TOKEN` | Python `api/shared.py` | 403 `Forbidden: invalid API token` |
| L3 | Agent → CP 内部 API | Agent → CP | `XIHE_AGENT_API_TOKEN` | `InternalTokenFilter` | 401 / 403 |
| L4 | CP → Runtime 内部 API | CP → Runtime | `XIHE_RUNTIME_INBOUND_TOKEN` | `has_runtime_service_auth` | 401 `AUTHORIZATION_REQUIRED` |
| L5 | Runtime → CP（Channel WS 升级） | Runtime → CP | `XIHE_RUNTIME_SERVICE_TOKEN` | `ChannelHandshakeInterceptor` | 握手拒绝 |
| L6 | Runtime → 上游远程 MCP server | Runtime → 外部 | 该 server 自己的 OAuth / 资源凭据 | `runtime/src/remote_mcp.rs` | 由上游决定 |
| L7 | 用户 → 第三方 OAuth provider | 浏览器 → 外部 | Authorization Code + PKCE | `OAuthController` / `OAuthTokenBroker` | 回调错误页 |
| L8 | 管理员 / operator → CP credential rotation | → CP | `XIHE_OPERATOR_TOKEN` 或管理员 JWT | `CredentialOperatorTokenFilter` + `SecurityConfig` | 401 / 403 |

L1 与 L2 到 L5 是两套独立机制；L6 和 L7 是外部边界，不属于平台认证；
L8 只接受 operator 凭据或管理员 JWT，服务凭据一律拒绝。
排障时先判断请求处在哪条链路，再决定查 JWT、方向性服务凭据还是 operator 凭据。

## 3. 密钥与调用方

| 变量 | 持有者 | 校验者 | 作用域 | 必需性 |
|---|---|---|---|---|
| `XIHE_CP_JWT_SECRET` | CP | CP | 用户 access/refresh JWT | prod fail-fast（弱默认值被拒） |
| `XIHE_RUNTIME_INBOUND_TOKEN` | 部署注入 / 栈生成 | CP、Runtime | CP→Runtime 入站 | 每环境必需，且三值互不相同 |
| `XIHE_RUNTIME_SERVICE_TOKEN` | 部署注入 / 栈生成 | CP、Runtime | Runtime→CP 基础设施 | 每环境必需，且三值互不相同 |
| `XIHE_AGENT_API_TOKEN` | 部署注入 / 栈生成 | CP、Agent | CP↔Agent 内部 API | 每环境必需，且三值互不相同 |
| `XIHE_OPERATOR_TOKEN` | 部署注入 / 栈生成 | CP | credential rotation operator 面 | 可选；缺省时轮换走管理员 JWT，设置后必须与三把服务凭据不同 |
| `XIHE_CP_OAUTH_ENCRYPTION_KEY` | 部署注入 | CP | OAuth refresh token 加密 | prod 必需 |
| `XIHE_CP_PROVIDER_CREDENTIALS_KEY` | 部署注入 | CP | Provider API key 加密 | prod 必需 |
| `XIHE_CP_CREDENTIALS_KEY` / `_KEY_RING` | 部署注入 | CP | 用户级凭据加密 | prod 必需（二者之一） |

## 4. 必须遵守的规则

- **不得互换**：用户 JWT、方向性服务凭据、operator 凭据与 provider access token 互不通用。
- **一把钥匙一个方向**：每个服务只读取自己方向的键，禁止回退到其他服务 token，禁止重新引入 `XIHE_CP_API_TOKEN`。
- **operator 面收窄**：`XIHE_OPERATOR_TOKEN` 只允许命中 `/internal/v1/credentials/rotation/**`；Runtime service token 永远不能执行密钥轮换。
- **不落日志**：任何 token 不得进入普通日志、审计 payload 或文档示例。
- **MCP 入口无会话**：`/api/v1/mcp` 接受 `USER`/`ADMIN`/`INTERNAL_SERVICE`；携带 `mcp-session-id` 一律 403 `MCP_SESSION_INVALID`。
- **Runtime 边界分离**：L4/L5 的 `Authorization` 是 CP↔Runtime 服务认证；L6 的 `mcp-session-id` 是 Runtime 与上游 MCP server 的会话，同名不同义。
- **登录限流（PLAN-0558）**：`POST /api/v1/auth/login` 按账号 + 客户端 IP 双维度失败计数，
  达到阈值返回 429 `AUTH_RATE_LIMITED` + `Retry-After`；未知账号同形并执行 dummy BCrypt。
  `X-Forwarded-For` 默认忽略，仅 `cp.auth.login.trusted-proxies` 命中的来源才解析。
  本地模式与 `/refresh` 豁免，`/register` 按 IP 限流且默认豁免回环。

## 5. 排障入口

| 现象 | 先看 |
|---|---|
| 浏览器 401 | JWT 是否过期；`XIHE_CP_JWT_SECRET` 是否与签发方一致 |
| CP ↔ Agent 403 | CP 与 Agent 的 `XIHE_AGENT_API_TOKEN` 是否同值 |
| CP → Runtime 401 | CP 与 Runtime 的 `XIHE_RUNTIME_INBOUND_TOKEN` 是否同值 |
| Runtime → CP 401 | CP 与 Runtime 的 `XIHE_RUNTIME_SERVICE_TOKEN` 是否同值 |
| credential rotate 401/403 | 是否设置了本栈 `XIHE_OPERATOR_TOKEN`；或改用管理员 JWT（`XIHE_TOKEN` / `xihe auth login`）；旧 `XIHE_CP_API_TOKEN` 会被拒绝 |
| MCP 403 `MCP_SESSION_INVALID` | 调用方擅自携带了 `mcp-session-id`；本平台已无会话语义 |
| 启动即失败 | 检查 `spec/config-env-target.md` §6 的危险默认清单 |

## 6. 历史变更

- PLAN-0308 M2（2026-09-13）：逻辑 MCP 改为无会话，CP 停止签发/回传/转发 `mcp-session-id`。
- PLAN-0407 T1.3（2026-09-24）：HMAC 签名密钥外置为必需环境变量。
- PLAN-0537（2026-10-19）：该密钥整体退役（签发端已不存在），入站携带改为显式 403；Agent 侧 token 解析统一。
- task-2281 / commit `09ce6629`（2026-12-11）：共享服务 token 退役为三把方向性凭据；credential rotation 改由独立 operator 凭据或管理员 JWT 授权。
- task-2288（2026-12-11）：operator 凭据进入 launcher / stack secrets 生成与 compose、配置校验；CLI 不再读取旧 `XIHE_CP_API_TOKEN`。


