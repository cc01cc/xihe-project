---
title: DEV-034 - Contract Map for the Four Spec Surfaces
category: dev-guide
sidebar_order: 34
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-11-10
updated: 2026-11-10
description: Pointer page for cross-module work — where the single authority lives for HTTP routes, SSE event streams, MCP, and persistence, plus the known gap in event payload shapes and the code coordinates to extract them from
tags:
  - contract
  - map
  - sse
---

# DEV-034: Contract Map for the Four Spec Surfaces

> **Purpose**: before starting cross-module work, confirm in one page *where the authoritative body lives* for each contract surface. **This page only points; it never restates the body.** If this page and the authority disagree, **the authority wins** and this page gets fixed.
>
> **What it is not**: not a fifth spec, not a field manual. Field-level content is **forbidden** here (see §6). Scope is limited to the four cross-boundary contract surfaces between CP / Agent / Runtime / UI.

## 1. The four at a glance

| # | Surface | Single authority | Derived / supporting | Status |
|---|---|---|---|---|
| ① | HTTP routes and request/response schemas | [`spec/protocol/http/openapi.yaml`](../../../spec/protocol/http/openapi.yaml) | [`docs/api/inventory.md`](../../api/inventory.md) (route inventory and semantic baseline) | **Complete** |
| ② | Event stream SSE / AgentEvent | **no single schema body** | [`spec/protocol/event-stream.md`](../../../spec/protocol/event-stream.md) (lifecycle and ownership, `proposed`·`partial`) + OpenAPI descriptions + code | **Gap**: see §3 |
| ③ | MCP tool surface | `docs/api/mcp-tools.md` (**in progress**, research-2) | [DEV-016](DEV-016-mcp-architecture.md) | **In progress** |
| ④ | Persistence (schema / migrations) | [`packages/control-plane/src/main/resources/db/migration/`](../../../packages/control-plane/src/main/resources/db/migration/) | [DEV-019 (zh)](../zh-Hans/DEV-019-database-schema.md) (schema quick reference) | **Complete** |

> Status meanings: **Complete** = a single authority exists and compliance can be judged from it; **In progress** = the authoritative file does not exist yet and a supporting surface stands in; **Gap** = no body exists that can freeze payloads, so code is the only source.

## 2. ① HTTP routes

- **Body**: `spec/protocol/http/openapi.yaml` — routes, request bodies, response schemas, `ProblemDetails` errors, and auth declarations all live here. Drift is caught by `mise run check:openapi` (already a dependency of `test:cp` and `validate`).
- **Supporting**: `docs/api/inventory.md` is the **implementation baseline** (PLAN-222/230): the normalised route inventory plus cross-surface semantics (the `X-Workspace-Id` gate, error codes, role projection). It is **not** the schema body — field-level judgement always goes back to OpenAPI.
- **Common misuse**: treating inventory prose as the contract for field assertions. The fields are not there. Conversely, inventory's semantic paragraphs (e.g. which gate a missing header falls back to) are not fully in OpenAPI either — **they complement each other; neither substitutes for the other**.

## 3. ② Event stream SSE / AgentEvent — the one row that matters most

**Conclusion: payload shapes have no single body.** This is not "nobody wrote it" — the document that exists **explicitly excludes the wire schema**, so there is no frozen table to cite.

### 3.1 What already exists (do not duplicate)

| Surface | Coordinate | What it covers |
|---|---|---|
| Lifecycle and ownership | `spec/protocol/event-stream.md` (`proposed`·`partial`; `:8`, `:45`) | One emitter per session, generation increments, `done` ends a run only, `heartbeat` never enters UI, the event ownership table, the closed user-channel event set |
| Envelope-level prose | OpenAPI `GET /api/v1/events` → `chatEvents` `description` (`openapi.yaml:3064-3079`) | Event **ordering** and the field strings of **some** events: `derived_state_changed`, `run_checkpoint`, `transport_progress`, `participantId`, `runId` |
| User channel example | OpenAPI `/api/v1/user-events` (`openapi.yaml:3034`, example at `:2303`) | `text/event-stream` + `schema: {type: string}` + an `event:/data:` sample (a **sample**, not a schema) |
| Workspace channel | OpenAPI `/api/v1/workspaces/{workspaceId}/events` (`:2399`) | Same — sample level |

`spec/protocol/event-stream.md:8` states: "full event payload follows OpenAPI/code types; this document freezes lifecycle and ownership"; `:45`: "the event wire schema is not copied in this document." ⇒ **It is not the payload body; citing it for field assertions is a misreading.**

### 3.2 What is missing

A document that **freezes, field by field**, the six session events `token` / `tool_call` / `tool_result` / `approval_request` / `error` / `done`. It **does not exist**. Consequence: adding or changing an event means reading code, and a cross-module event change must be aligned manually across three sides (§3.3).

> Writing that body is **a separate card's job** — this page only records the gap and the extraction coordinates. **Do not invent an event spec inside a contract map**, or the map starts hiding a second body and the two will drift.

### 3.3 Extraction coordinates (by surface — the only option while the body is missing)

| Surface | Coordinate | Note |
|---|---|---|
| Wire type | `packages/agent/src/xihe_agent/interfaces/agent_runner.py:23` | `class AgentEvent` — the real event type |
| Producer mapping | `packages/agent/src/xihe_agent/adapters/sse_adapter.py` | Framework events → `AgentEvent`; `SUPPRESSED_HUMAN_WAIT_TOOLS` decides which tools emit **no** `tool_call`/`tool_result` |
| CP relay / emit | `.../cp/chat/SseEmitterManager.java`, `.../cp/event/WorkspaceEventManager.java`, `.../cp/event/UserChannelSseManager.java` | One dispatch point per channel |
| UI consumer | `packages/ui/src/features/workspace/chat/composables/useStreamParser.ts` | Parses those envelopes into message parts |

**⚠️ Same name, different thing (easiest trap)**: `packages/agent/src/xihe_agent/interfaces/event.py` is **not** the SSE event type — it holds **context event-sourcing domain events** (`EventType = session.created / prompt.admitted / llm.token / ...`) persisted into the CP Event Store and projected into `AgentContext`. The two "events" are not interchangeable.

**⚠️ Two counter-intuitive facts** (from `spec/protocol/event-stream.md`, saving a debugging round):

1. `session_question_asked` is **not** a session SSE event (`:17`): it exists only on the CP ↔ Agent internal stream; CP persists a durable row plus a user-channel hint and does **not** forward it to `GET /api/v1/events`. Looking for it in the session stream will always fail.
2. `heartbeat` is a transport event and **must not** enter a UI MessagePart (`:13`).

## 4. ③ MCP tool surface

- **Body (in progress)**: `docs/api/mcp-tools.md` — as of 2026-11-10 this file **does not exist yet** (being built by research-2). Once it lands it is the single authority.
- **Current stand-in**: [DEV-016](DEV-016-mcp-architecture.md) (MCP architecture and boundaries) plus the `/api/v1/mcp/*` paths in OpenAPI. They cover different things: DEV-016 covers **protocol and trust boundaries** (why there is no `mcp-session-id`, who owns OAuth); OpenAPI covers **wire**. The tool **inventory** and per-tool input semantics have no authority until mcp-tools.md lands.
- **When it lands**: point the first column of §1 at it and flip the status to "Complete".

## 5. ④ Persistence

- **Body**: `packages/control-plane/src/main/resources/db/migration/` — the Flyway migration directory **is** the schema source of truth ([DEV-019 (zh)](../zh-Hans/DEV-019-database-schema.md) `:19` says so explicitly). Currently `V1..V150`, 142 scripts (verified 2026-11-10).
- **Supporting**: DEV-019 is a **domain-grouped schema quick reference** (conclusions first, constraints, indexes, local inspection). Good for "what columns does this table have", not for "what did a given migration change".
- **Known drift**: DEV-019's migration table covers up to `V75` plus `V133/V134` rows; later migrations (e.g. `V148__plan0750_create_own_agent_atom.sql`, `V150__message_reasoning.sql`) exist **only in the directory** and are not listed row by row ⇒ for "when was this schema introduced", use **the migration filename and the directory**.

## 6. Maintenance rules

1. **Change the authority first, then one line here**: any contract surface added or renamed updates both in the same batch; touching one side guarantees drift.
2. **No field-level content on this page**: only "coordinate + one line on what it covers". If you want a field table, that is the missing body (a new card), not the map.
3. **Links must really exist**: confirm a file exists before linking it; `mise run lint:links` catches broken links (③'s mcp-tools.md is in progress, so this page names the path without an inline link).
4. **Flip status when a gap closes**: the "Gap / In progress" markers in §1 are **todos**; when fixed, flip to "Complete" and add the link in the same batch — do not leave the map stale.
5. **Do not casually add a fifth class**: adding one (e.g. a gRPC/WebSocket-only surface) requires first confirming it does not overlap the existing four.

## 7. Relationship to other documents

- [DEV-001](DEV-001-system-architecture.md): global architecture and module boundaries (this page refines its **contract entry point** and does not repeat the architecture narrative).
- [DEV-030](DEV-030-documentation-layout-and-frontmatter.md): document ownership and frontmatter rules (this page follows it).
- `spec/README.md`: project-level SPEC entry (this page does not replace SPEC; it states which SPEC/body owns which contract class).
- [DEV-018 (zh)](../zh-Hans/DEV-018-known-issues.md): Known Issues entry; the missing payload body in ② is **not** registered there (that is a defect ledger — this is a documentation gap), and §3.2 here is its registration point.

## 8. `RouteContractParityTest` exemption rules (task-9; moved here from `AGENTS.md` on 2026-11-15)

This guards the **contract ↔ code** axis: it diffs the live `RequestMappingHandlerMapping` against `spec/protocol/http/openapi.yaml` and reports five classes `implemented / documented / missing / extra / unexpected`. **`unexpected` must be 0 on both sides** — a new route without a contract entry is red, not a warning.

Exemptions are **literal entries only; regex scanning is forbidden** (regex would whitewash “no docs yet” in bulk):

| Exemption table | Scope (which side) | What each entry's comment must state |
| --- | --- | --- |
| `EXEMPT_IMPLEMENTED` | missing side: routes registered by the framework/container/springdoc that never face clients (e.g. `/v3/api-docs`, `/error`) | who registers it + that no consumer exists (**not** “no docs yet”) |
| `EXEMPT_DOCUMENTED` | extra side: paths implemented by **another service** (the contract spans the platform: runtime `/internal/v1/runtime/**`, agent `/internal/v1/agent/**`) plus a few kept-by-design forms | which service / which design; cross-service entries must name that service package |
| `KNOWN_GAPS` | missing side: **existing** gaps, frozen one by one; self-cleaning (remove the entry once documented — the test asserts set equality) | gap owner and batch; **never add new gaps here** |
| `PLANNED_APIS` | extra side: contract-registered paths whose implementation is pending (D-932) | implementation batch and expected window; **never park “forgot to implement” here** |

`KNOWN_GAPS` and `PLANNED_APIS` point in opposite directions (implemented-but-undocumented vs documented-but-unimplemented) and have opposite lifecycles (`PLANNED_APIS` entries arrive with the contract change and are deleted when the code lands).

**Measured reading (2026-11-13, `develop 542217e1d`, `mvn test -Dtest=RouteContractParityTest`, window `VW-20261113-02`)**: `implemented=289 documented=347`; missing `total=5 framework=5 frozen-gap=0 unexpected=0`; extra `total=63 cross-service/kept-by-design=59 frozen-gap=0 planned=4 unexpected=0`; `param-name-exempt=0`. Both sides `unexpected=0`.

**Superseded reading (do not cite)**: on 2026-11-11 `develop 5da8cc2dd` it was `implemented=219 documented=270`, extra `total=56`; the contract surface grew to **347** operations within two days (`docs/api/inventory.generated.md` self-report line) ⇒ citing the old numbers yields the false conclusion “77 gaps”. The committed evidence byte-identical to this window's output: `internal/A03-xihe/evidence/2026-11-12-parity-rerun/README.md`.

## 9. The four contract gates and their governance (task-99; moved down from `AGENTS.md` on 2026-11-15)

**The order for changing an API is fixed**: edit `spec/protocol/http/openapi.yaml` first (`requestBody`, error codes, examples) → then the code → then run the contract gates. **Reversing the order means boarding the train and buying the ticket later.**

**Each of the four gates owns exactly one axis; mixing them is forbidden** (mixing yields the false conclusions "there is a gap" or "already covered"):

| Axis | Gatekeeper | What it covers / what it does not |
| --- | --- | --- |
| Syntax + frozen slice | `check:openapi` (`xhkit gate run check:openapi`) | Syntax and frozen slice; oxfmt parses YAML, so duplicate keys are not reported |
| contract ↔ code | `RouteContractParityTest` (BL-320) | the five reading classes between live `RequestMappingHandlerMapping` and the contract; exemption rules are in §8 |
| Spec-level self-consistency (`$ref` resolvable / `operationId` unique / no unused) | `check:openapi:lint` (redocly, dev-only) | **starts as report-only**: it always exits 0 by default and blocks only with an explicit `--enforce` |
| doc ↔ contract | `check:api-docs` (generator `--check`) | PLAN-0763 M4; it only proves the generated artefact matches the contract, never that the semantics are right |

**Every service-native document is demoted to a debugging/reconciliation artefact**: CP `/v3/api-docs` is off by default (only with `XIHE_SPRINGDOC_ENABLED=true` or under the dev/e2e/test profile, PLAN-0763 M6); **measured, it reports 15 fewer routes than live mapping and does not include `/internal/**` at all**; the Agent's HTTP surface SSOT is likewise `spec/protocol/http/openapi.yaml` (§1 ①②), and its `/openapi.json` exists only for drift reconciliation.

**Grouping and snapshots**: `openapi.yaml` uses `tags` + `x-tagGroups` (public 17 / internal 3 — **a 2026-11-10 reading**; both numbers change as the contract surface grows, so count before citing); the MCP tool surface's authority is the `tools/list` handshake, and `docs/api/mcp-tools.md` is only a snapshot (§4, flip the status when the file lands).

**`proposed` is not a runtime fact**: `spec/README.md` is the project contract entry; Security is the **single prose owner** for authentication / principal / role / scope / authorization; one root SPEC is carried by exactly one active PLAN at a time, and an XH PLAN must declare its Spec Impact and sync DEV/OpenAPI/tests in the same batch.

**Decision basis**: the governance wording above comes from the user ruling **D-800** (2026-11-10, "API contract governance", see the ledger); the split between this section and §8 is "which axis a gate owns (here)" vs "how exemptions are collected (§8)".

**Config domains and env registration**: the authority for the legal `{domain}` set is `ConfigService.DOMAINS` (14 domains; **the set of schema files is not the authority**) ⇒ DEV-014 "配置域权威与新增域流程" (zh only); registering `XIHE_*` variables ⇒ the workspace skill `xc-cross-cutting-checklist` §env 变量登记 (the `check-mise-env` SSOT).
