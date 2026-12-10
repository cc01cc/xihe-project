---
title: DEV-024 - Module Authentication and Key Matrix
description: Authentication paths and the directional service/operator credential matrix between XH modules, plus external credential boundaries and the sessionless MCP endpoint.
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 24
status: active
created: 2026-10-19
updated: 2026-12-11
---

# DEV-024: Module Authentication and Key Matrix

> Audience: developers and reviewers who need to know "who authenticates this request, with which key".
> Contents: credentials and verification points for eight paths, the key list, and the hard rules.
> Prerequisite reading: [DEV-014 CP Architecture (zh)](../zh-Hans/DEV-014-control-plane-architecture.md), [DEV-016 MCP Architecture](DEV-016-mcp-architecture.md).
> The target contract lives in `spec/security/authentication.md`; this page is the developer-facing expansion.

## 1. Summary

XH uses **two** authentication mechanisms. Do not mix them:

- **External**: user JWT signed with `XIHE_CP_JWT_SECRET`, carried by the browser as `Authorization: Bearer`.
- **Internal**: three directional credentials, each with exactly one holder and one direction:
  `XIHE_RUNTIME_INBOUND_TOKEN` (CP→Runtime),
  `XIHE_RUNTIME_SERVICE_TOKEN` (Runtime→CP),
  and `XIHE_AGENT_API_TOKEN` (CP↔Agent).
- **Operator face**: `XIHE_OPERATOR_TOKEN` is a per-stack credential-rotation credential injected only into CP. It works only on the credential rotation surface and cannot call any other internal API.

User JWTs, directional service credentials and the operator credential are not interchangeable.

The MCP logical endpoint has **no protocol session**: CP neither issues nor accepts `mcp-session-id`.

### 1.1 Workspace context (PLAN-0559)

- Access tokens are **user-level**: new tokens carry no `workspace_id`; the workspace comes from `X-Workspace-Id` on each request.
- Resolution: `X-Workspace-Id` -> legacy token claim (transition) -> the account's
  **first active workspace** (since 0614 no workspace is auto-created, so this may be empty).
  A present header never falls back to the claim.
- Every request checks active + membership. Roles: OWNER (read/write/manage), EDITOR (read/write), VIEWER (read-only); legacy `ADMIN`/`MEMBER` map to EDITOR.
- Errors: malformed header `400 INVALID_WORKSPACE_ID`; non-member/deleted `403 WORKSPACE_FORBIDDEN`; VIEWER write `403 WORKSPACE_READ_ONLY`.
- Refresh never rebinds a workspace; the optional `X-Workspace-Id` only echoes `workspaceId`.
- v1 has no file/directory locks; shared workspaces rely on fork/branch, declare-before-edit, checkpoints, and avoiding workspace-wide revert.

## 2. Authentication paths

| # | Path | Direction | Credential | Verification point | Failure |
|---|---|---|---|---|---|
| L1 | Browser/external → CP public API | → CP | User JWT | `JwtAuthenticationFilter` + `SecurityConfig` | 401 `AUTHORIZATION_REQUIRED` / 403 `FORBIDDEN` |
| L2 | CP → Agent internal API | CP → Agent | `XIHE_AGENT_API_TOKEN` | Python `api/shared.py` | 403 `Forbidden: invalid API token` |
| L3 | Agent → CP internal API | Agent → CP | `XIHE_AGENT_API_TOKEN` | `InternalTokenFilter` | 401 / 403 |
| L4 | CP → Runtime internal API | CP → Runtime | `XIHE_RUNTIME_INBOUND_TOKEN` | `has_runtime_service_auth` | 401 `AUTHORIZATION_REQUIRED` |
| L5 | Runtime → CP (Channel WS upgrade) | Runtime → CP | `XIHE_RUNTIME_SERVICE_TOKEN` | `ChannelHandshakeInterceptor` | Handshake rejected |
| L6 | Runtime → upstream remote MCP server | Runtime → external | That server's own OAuth / resource credential | `runtime/src/remote_mcp.rs` | Decided upstream |
| L7 | User → third-party OAuth provider | Browser → external | Authorization Code + PKCE | `OAuthController` / `OAuthTokenBroker` | Callback error page |
| L8 | Administrator / operator → CP credential rotation | → CP | `XIHE_OPERATOR_TOKEN` or administrator JWT | `CredentialOperatorTokenFilter` + `SecurityConfig` | 401 / 403 |

L1 and L2–L5 are independent mechanisms; L6/L7 are external boundaries, not platform auth. L8 accepts only the operator credential or an administrator JWT; service credentials are refused.

## 3. Keys and callers

| Variable | Holder | Verifier | Scope | Requirement |
|---|---|---|---|---|
| `XIHE_CP_JWT_SECRET` | CP | CP | User access/refresh JWT | prod fail-fast on weak default |
| `XIHE_RUNTIME_INBOUND_TOKEN` | deploy injection / stack generation | CP, Runtime | CP→Runtime inbound | required; distinct |
| `XIHE_RUNTIME_SERVICE_TOKEN` | deploy injection / stack generation | CP, Runtime | Runtime→CP infrastructure | required; distinct |
| `XIHE_AGENT_API_TOKEN` | deploy injection / stack generation | CP, Agent | CP↔Agent internal API | required; distinct |
| `XIHE_OPERATOR_TOKEN` | deploy injection / stack generation | CP | credential rotation | optional; else admin JWT |
| `XIHE_CP_OAUTH_ENCRYPTION_KEY` | deploy injection | CP | OAuth refresh token encryption | required in prod |
| `XIHE_CP_PROVIDER_CREDENTIALS_KEY` | deploy injection | CP | Provider API key encryption | required in prod |
| `XIHE_CP_CREDENTIALS_KEY` / `_KEY_RING` | deploy injection | CP | User-level credential encryption | required in prod (one of them) |

## 4. Hard rules

- **No substitution**: user JWT, directional service credentials, the operator credential, and provider access tokens are not interchangeable.
- **One key, one direction**: each service reads only its own directional key. Falling back to another service token and reintroducing `XIHE_CP_API_TOKEN` are forbidden.
- **Narrow operator surface**: `XIHE_OPERATOR_TOKEN` may hit only `/internal/v1/credentials/rotation/**`; a Runtime service token can never perform key rotation.
- **Never logged**: no token may appear in ordinary logs, audit payloads, or documentation examples.
- **Sessionless MCP**: `/api/v1/mcp` accepts `USER`/`ADMIN`/`INTERNAL_SERVICE`; any `mcp-session-id` returns 403 `MCP_SESSION_INVALID`.
- **Separate Runtime boundaries**: the `Authorization` header in L4/L5 is CP↔Runtime service auth; `mcp-session-id` in L6 is a Runtime ↔ upstream MCP session — same name, different meaning.
- **Login throttling (PLAN-0558)**: `POST /api/v1/auth/login` counts credential failures per
  account and per client IP, returning 429 `AUTH_RATE_LIMITED` + `Retry-After` at the threshold.
  Unknown accounts share the same shape and run a dummy BCrypt.
  `X-Forwarded-For` is ignored unless the source is covered by `cp.auth.login.trusted-proxies`;
  local mode and `/refresh` are exempt, while `/register` is IP-limited with loopback exempt by default.

## 5. Troubleshooting

| Symptom | Check first |
|---|---|
| Browser 401 | JWT expiry; whether `XIHE_CP_JWT_SECRET` matches the issuer |
| CP ↔ Agent 403 | Whether CP and Agent use the same `XIHE_AGENT_API_TOKEN` |
| CP → Runtime 401 | Whether CP and Runtime use the same `XIHE_RUNTIME_INBOUND_TOKEN` |
| Runtime → CP 401 | Whether CP and Runtime use the same `XIHE_RUNTIME_SERVICE_TOKEN` |
| credential rotate 401/403 | Whether this stack's `XIHE_OPERATOR_TOKEN` is set; or use an administrator JWT (`XIHE_TOKEN` / `xihe auth login`). The retired `XIHE_CP_API_TOKEN` is refused |
| MCP 403 `MCP_SESSION_INVALID` | The caller sent `mcp-session-id`; the platform has no session semantics |
| Startup failure | Review the dangerous-default list in `spec/config-env-target.md` §6 |

## 6. History

- PLAN-0308 M2 (2026-09-13): logical MCP became sessionless; CP stopped issuing, echoing, and forwarding `mcp-session-id`.
- PLAN-0407 T1.3 (2026-09-24): the HMAC signing key was externalized into a required environment variable.
- PLAN-0537 (2026-10-19): that key was retired entirely (the issuing side no longer exists); inbound headers now fail closed with 403; Agent-side token resolution was unified.
- task-2281 / commit `09ce6629` (2026-12-11): the shared service token became three directional credentials; credential rotation moved to an independent operator credential or an administrator JWT.
- task-2288 (2026-12-11): the operator credential joined launcher / stack secret generation, Compose and config validation; the CLI no longer reads the retired `XIHE_CP_API_TOKEN`.
