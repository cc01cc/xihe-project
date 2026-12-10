---
title: DEV-040 - Agent Identity (principal model, credential chain, gap list)
category: dev-guide
sidebar_order: 40
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-11-27
updated: 2026-12-11
description: XH agent identity as implemented: principal model, three directional service credentials plus a run-bound lease, disable and enable, audit by principal, B1-B7 gaps.
tags:
  - agent
  - identity
  - security
---

# DEV-040 Agent Identity

This page states what exists today and how to verify it. Every claim carries a reproducible location:
`file:line` or a command you can paste. External product capabilities are marked `[doc/needs re-check]`
and are never presented as measured here.

## 1. Threat model and goal: the goal is "stop forgery and cross-principal impersonation", not "stop internal misuse"

Conclusion first: the credentials in this repository target **forgery by an outside party and impersonation
across principals**. The criterion is "the credential itself carries the principal binding, and a
contradicting declaration is refused". If the goal were only "stop internal misuse", one shared service
token plus workspace isolation would be enough; the implementation is not on that path.

Criterion (all three must hold for this goal):

- The credential carries run / session / workspace binding; the principal is resolved from the run row,
  rather than the credential merely proving "came from inside".
- A declaration that contradicts the credential is **refused**, not overridden. Error code `RUN_CONTEXT_MISMATCH`.
- A missing credential is **fail-closed**; there is no fallback to the instance-level token.

How to verify:

```text
git -C A03-xihe grep -n "RUN_CONTEXT_MISMATCH" -- packages/control-plane/src/main/java
git -C A03-xihe grep -n "RUN_TOKEN_MISSING" -- packages/agent/src
```

The second command hits `api/chat.py:320` (401 `RUN_TOKEN_MISSING`); the core comment is at
`api/chat.py:311-313` and states there is no fallback to the instance service token.
This goal is **current state**, not a target: the chat face already implements it (section 3).

## 2. Principal model: scope / owner / binding, `disabled_at` is the single state source

Principals live in `agent_principals`. Status is one column, `disabled_at`; there is **no status column**.

| Dimension | Current state | Location |
| --- | --- | --- |
| Status | single `disabled_at`, no status column | `V42__agent_principal_workspace_binding.sql:8` |
| Sharing | `scope` = WORKSPACE / PERSONAL | `V90__agent_principal_scope_and_resource_limits.sql:22` |
| Ownership | `owner_user_id`, NULL for backfilled rows | `V90` header `:9` |
| Delegation budget | `delegation_policy` JSONB, NULL means code defaults 8 / 3 | `V100__agent_principal_delegation_policy.sql:14`, `:26` |
| Session relation | `session_participants.disabled_at` is the same-named column on the session face | `V92__session_participants.sql:60` |

`AgentPrincipalService` has four responsibilities, each locatable:

- Create and bind: `principal/service/AgentPrincipalService.java` (the write entry for `agent_principals`).
- Disable: `disablePrincipal` / `disableInstancePrincipal` in the same file.
- Enable: `enablePrincipal` / `enableInstancePrincipal` in the same file (delivered by task-1237).
- Query views: the `AGENT_PRINCIPAL_DISABLED` branches in the same file; search by symbol rather than line.

How to verify:

```text
git -C A03-xihe grep -n "disabled_at TIMESTAMPTZ" -- packages/control-plane/src/main/resources/db/migration
git -C A03-xihe grep -n "public boolean enablePrincipal\|public boolean disablePrincipal" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/AgentPrincipalService.java
```

The first command should hit only the column definitions in `V42` and `V92`; a `status` column would mean a
second state source, and both this page and the implementation would be wrong.

**A disabled principal answers 409, not 403**: `AGENT_PRINCIPAL_DISABLED` is a state conflict
that changes once the state changes; 403 reads as "insufficient permission" and misleads operators.

## 3. Credential chain: three directional service credentials plus a per-Run lease

### 3.1 Service entry points: three directional credentials

- CP→Runtime uses `XIHE_RUNTIME_INBOUND_TOKEN`; Runtime→CP uses `XIHE_RUNTIME_SERVICE_TOKEN`;
  CP↔Agent uses `XIHE_AGENT_API_TOKEN`. Each process reads only its own direction and never falls
  back to another service token.
- Each stack also generates `XIHE_OPERATOR_TOKEN`, injected only into CP and accepted only on the
  credential-rotation surface. Service credentials cannot rotate keys.
- The retired `XIHE_CP_API_TOKEN` is no longer read by CP, Agent or Runtime.
- Startup rejects missing, blank, public-dev, or duplicate values within one stack.

### 3.2 Chat/Run face: a run-bound lease is the identity

- Issuing still goes through `auth/AgentRunTokenService` (the class name remains), but the credential is
  now an `xhlease.v1` lease signed by `RunLeaseCodec`; the database stores only its SHA-256 digest and
  revocation id, never the plaintext.
- Claims carry run / session / workspace, audience `xihe-run-bound`, an operation mask, `iat` / `exp`
  and `jti`.
- Dispatch keeps the `X-Run-Token` alias; when the Agent calls CP/Runtime run-scoped endpoints it uses
  `x-xh-run-lease` instead. CP's `InternalTokenFilter` reads the lease only from that header and rejects
  a lease-shaped Bearer value.
- CP checks signature, audience, expiry, revocation, run terminal state, disabled Agent, and the
  positive `RunLeaseEndpointPolicy` list; an unmatched path fails closed.
- Runtime checks the lease in `run_lease.rs`: HMAC with the inbound token, audience, run/workspace
  binding, operation mask, clock skew and its local revocation copy.
- Revocation is written in the run terminal transaction and copied to Runtime after commit by
  `RunLeaseRevocationNotifier`; Runtime persists the revocation id so a restart still rejects old leases.
- TTL defaults to 24 hours and is capped at 168 hours. Revocation is the control; expiry is only a backstop.
- The lease context is the identity source. `X-User-Id` is only a cross-check; a contradiction returns
  `403 RUN_CONTEXT_MISMATCH`.

How to verify:

```text
git -C A03-xihe grep -n "x-xh-run-lease\|X-Run-Token" -- packages/control-plane/src/main/java packages/agent/src
git -C A03-xihe grep -n "RUN_LEASE_MISSING\|RUN_LEASE_REVOKED\|RUN_LEASE_SCOPE_DENIED" -- packages
```

### 3.3 Runtime non-Run face and remaining egress

- Runtime's inbound/service pair still covers non-Run infrastructure surfaces; run-scoped requests additionally
  require the lease.
- Runtime currently shares the inbound HMAC key with CP, so a compromised Runtime can forge a lease.
  This is the remaining B1 hardening item and must not be described as "Runtime cannot forge".
- Provider keys still come from provider environment variables. `llm/base.py` defines `env_api_key`;
  task-1203 owns its removal and is **not complete**.

How to verify:

```text
git -C A03-xihe grep -n "env_api_key" -- packages/agent/src/xihe_agent/llm/base.py
```

## 4. Lifecycle: disable and enable exist; a Run lease is revoked with its terminal state

| Action | Current state | Location |
| --- | --- | --- |
| Disable | implemented, idempotent, writes `disabled_at` and audits | `AgentPrincipalService.disablePrincipal` |
| Enable | implemented, audits `agent_principal_enabled` | `AgentPrincipalService.enablePrincipal` |
| Authority | both paths check the atom | `requireDisableAuthority` |
| Credential rotation | run lease revoked with the run; service/operator credentials rotate per stack | `agent_run_tokens` keeps digest + revocation id |
| Principal deletion | no physical delete; disabling is the terminal state | `V42:8` has only `disabled_at` |

How to verify:

```text
git -C A03-xihe grep -n "agent_principal_enabled\|agent_principal_disabled" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/AgentPrincipalService.java
git -C A03-xihe grep -n "status\|disabled" -- packages/control-plane/src/main/resources/db/migration/V42__agent_principal_workspace_binding.sql
```

The second command should hit only `disabled_at` and its comment; a `status` column would mean a second
state source.

## 5. Audit surface: queryable by principal, and read-only

- Endpoint: `GET /api/v1/audit/entries/principals/{principalId}`, see `audit/AuditController.java:150` (HEAD version; the file currently has another lane's uncommitted work).
- List surface: `GET /api/v1/audit/entries` accepts a `principalId` filter, see `AuditController.java:29`, `:72`.
- Row models: `audit/AuditReadService.java:107` (`PrincipalAuditRow`), `:114` (`PrincipalAuditSummary`).
- Ownership aggregation: `AuditReadService.java:137` (`list(...)`) takes `principalId` into `listWhere` (`:143`, `:166`).

Request and response shape:

```text
GET /api/v1/audit/entries/principals/{principalId}?from=2026-11-01T00:00:00Z&to=2026-12-01T00:00:00Z
```

```json
{
  "principalId": "3f2b...",
  "principalName": "reviewer",
  "ownership": "PERSONAL",
  "from": "2026-11-01T00:00:00Z",
  "to": "2026-12-01T00:00:00Z",
  "count": 12
}
```

How to verify:

```text
git -C A03-xihe grep -n "principals/{principalId}" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit/AuditController.java
git -C A03-xihe grep -n "PrincipalAuditRow\|PrincipalAuditSummary" -- packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/audit/AuditReadService.java
```

This is a read-only view: it does not write the audit table and does not take part in authorization decisions.

## 6. Relation to DEV-037: reference only, no restatement

This page does not repeat intersection-grant, capability-atom counting (authoritative in
`PermissionAtomCatalog`), or temporary-token details; it links to them:

- Intersection-grant and the atom catalog: `DEV-037-authorization-model.md` sections 3 and 5.
- Session-level temporary capability tokens: `DEV-037-authorization-model.md` section 11 (TTL, revocation via `revoked_at`, evaluation as a SQL predicate).

This page only covers the boundary with agent identity: a temporary token grants extra capability inside a
session, while a run credential proves who a single run is. They are orthogonal: one widens, one proves.

How to verify:

```text
Select-String -Path A03-xihe/docs/i18n/zh-Hans/DEV-037-authorization-model.md -Pattern '^## 11\.'
```

## 7. External comparison and the gap

All of the following is `[doc/needs re-check]`: taken from vendor documentation, not verified on this machine.

| Product family | Public claim | Gap versus this repo |
| --- | --- | --- |
| Alibaba Cloud Agent Identity / IDaaS Agent ID | `[doc/needs re-check]` issues an independent identity and credential per agent | chat face already per-run; runtime face still instance-level |
| Microsoft Entra Agent ID | `[doc/needs re-check]` a first-class principal in a directory plus credential lifecycle | principals here have no directory-level lifecycle or rotation |
| SPIFFE / WIMSE | `[doc/needs re-check]` workload identity and verifiable credentials | no workload-identity federation and no SVID-style short-lived certificates here |

Quantified: this repo has principal records and per-run credentials; it does **not** have credential
rotation, external federation, or per-principal rate limits.

## 8. Gap list B1-B7 (current state and options only, not decided here)

B1 and B2 are architecture trade-offs; this page lists options and costs only.

| ID | Current state | Options and costs |
| --- | --- | --- |
| B1 | three-way split + run lease; Runtime HMAC key and non-Run entries remain | see "B1 options in full" |
| B2 | disable and enable exist; no rotation, no principal delete | add a rotation entry point; or treat disabling as the only terminal state |
| B3 | no credential rotation mechanism | depends on B1; only long-lived credentials need rotation |
| B4 | no external identity federation | add OIDC / SAML / SCIM or build a user pool |
| B5 | audit view by principal exists (section 5) | cross-principal reporting would need a separate aggregation surface |
| B6 | explicit Deny is covered by DEV-037 and task-1229 | out of scope here, not repeated |
| B7 | no per-principal concurrency or rate limit | reuse the existing concurrency gate; or build a per-principal quota |

### B1 options in full

- per-run short-lived lease with asymmetric signing (hardening of the current path; Runtime holds only the
  public key and cannot forge)
- per-agent long-lived credential (attributable, but costly to rotate; cannot replace run binding)
- keep a shared token with workspace isolation (cheapest, weakest; retired by this round's three-way split)

## 9. Where to read next

- For authorization decisions: read `DEV-037`.
- For the orchestration unit: read `DEV-039`.
- To change the credential chain: settle the threat model in section 1 first, then pick a B1 option in section 8.
