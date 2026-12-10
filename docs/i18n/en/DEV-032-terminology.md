---
title: DEV-032 - Terminology (Polysemy and Synonyms)
category: dev-guide
sidebar_order: 32
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-09-16
updated: 2026-12-10
---

# DEV-032: Terminology (Polysemy and Synonyms)

> **Usage**: SSOT for wording in XH docs and unstarted PLANs. Two problem classes: (1) **polysemy** → disambiguated canonical names; (2) **synonyms** → one canonical term plus aliases.
> **Scope**: `plans/PLAN-*-XH-*` (drafts first), `A03-xihe/docs/`, root-level `spec/` (extended by PLAN-0426), prose in project `AGENTS.md`. Completed packages and `review/` history are **not** rewritten unless the file is edited again.
> **Out of scope**: OpenAPI path literals and locked code identifiers (renames need their own PLAN, cf. PLAN-0356).

## 0. Rules

1. Never use a bare ambiguous token from §1 for a non-canonical sense.
2. One concept → one canonical term; aliases may appear once in parentheses.
3. Keep backlog IDs (`M-2`, `M-3`, `CTX-1`, …); pair ID with canonical name on first mention.
4. Chinese jargon pairs with English canonical once (§3).
5. Suggested README line: `> Terminology: DEV-032.`

## 0.1 Two opposite paths (split / merge)

This document solves two opposite problems: **polysemy** splits one bare token into several canonical names (§1), while **synonyms** converge several aliases onto one canonical name (§2). The arrows point in opposite directions, so conflating them turns "split" into "merge".

<svg viewBox="0 0 660 300" width="100%" role="img">
  <title>DEV-032: polysemy split / synonym merge</title>
  <defs><marker id="ar" markerWidth="6" markerHeight="6" refX="5" refY="3" orient="auto"><path d="M0,0 L6,3 L0,6 Z" fill="#4f46e5"/></marker></defs>
  <rect x="16" y="36" width="310" height="248" rx="6" fill="#f9fafb" stroke="#d1d5db"/>
  <text x="32" y="58" font-size="12" fill="#374151">§1 Polysemy</text>
  <rect x="121" y="72" width="100" height="24" rx="4" fill="#ffffff" stroke="#9ca3af"/>
  <text x="171" y="88" font-size="11" fill="#374151" text-anchor="middle">resume</text>
  <path d="M171,96 L108,116" stroke="#4f46e5" marker-end="url(#ar)"/><path d="M171,96 L234,116" stroke="#4f46e5" marker-end="url(#ar)"/>
  <rect x="48" y="116" width="120" height="24" rx="4" fill="#ffffff" stroke="#4f46e5"/>
  <text x="108" y="132" font-size="11" fill="#312e81" text-anchor="middle">run resume</text>
  <rect x="174" y="116" width="120" height="24" rx="4" fill="#ffffff" stroke="#4f46e5"/>
  <text x="234" y="132" font-size="11" fill="#312e81" text-anchor="middle">unpause</text>
  <rect x="121" y="164" width="100" height="24" rx="4" fill="#ffffff" stroke="#9ca3af"/>
  <text x="171" y="180" font-size="11" fill="#374151" text-anchor="middle">scope</text>
  <path d="M171,188 L108,208" stroke="#4f46e5" marker-end="url(#ar)"/><path d="M171,188 L234,208" stroke="#4f46e5" marker-end="url(#ar)"/>
  <rect x="48" y="208" width="120" height="24" rx="4" fill="#ffffff" stroke="#4f46e5"/>
  <text x="108" y="224" font-size="11" fill="#312e81" text-anchor="middle">job scope</text>
  <rect x="174" y="208" width="120" height="24" rx="4" fill="#ffffff" stroke="#4f46e5"/>
  <text x="234" y="224" font-size="11" fill="#312e81" text-anchor="middle">policy scope</text>
  <text x="32" y="266" font-size="10" fill="#9ca3af">no bare use</text>
  <rect x="334" y="36" width="310" height="248" rx="6" fill="#f9fafb" stroke="#d1d5db"/>
  <text x="350" y="58" font-size="12" fill="#374151">§2 Synonyms</text>
  <rect x="342" y="72" width="110" height="24" rx="4" fill="#ffffff" stroke="#9ca3af"/>
  <text x="397" y="88" font-size="11" fill="#374151" text-anchor="middle">materialize</text>
  <rect x="464" y="72" width="110" height="24" rx="4" fill="#ffffff" stroke="#9ca3af"/>
  <text x="519" y="88" font-size="11" fill="#374151" text-anchor="middle">provision</text>
  <path d="M397,96 L452,116" stroke="#4f46e5" marker-end="url(#ar)"/><path d="M519,96 L452,116" stroke="#4f46e5" marker-end="url(#ar)"/>
  <rect x="392" y="116" width="120" height="24" rx="4" fill="#ffffff" stroke="#4f46e5"/>
  <text x="452" y="132" font-size="11" fill="#312e81" text-anchor="middle">ensure</text>
  <rect x="342" y="164" width="110" height="24" rx="4" fill="#ffffff" stroke="#9ca3af"/>
  <text x="397" y="180" font-size="11" fill="#374151" text-anchor="middle">mask</text>
  <rect x="464" y="164" width="110" height="24" rx="4" fill="#ffffff" stroke="#9ca3af"/>
  <text x="519" y="180" font-size="11" fill="#374151" text-anchor="middle">truncation</text>
  <path d="M397,188 L452,208" stroke="#4f46e5" marker-end="url(#ar)"/><path d="M519,188 L452,208" stroke="#4f46e5" marker-end="url(#ar)"/>
  <rect x="392" y="208" width="120" height="24" rx="4" fill="#ffffff" stroke="#4f46e5"/>
  <text x="452" y="224" font-size="11" fill="#312e81" text-anchor="middle">prune</text>
  <text x="350" y="266" font-size="10" fill="#9ca3af">alias once</text>
</svg>

How to read: the left column splits a bare token into two canonical names (§1 "bare token → canonical"); the right column merges several aliases into one canonical name (§2 "aliases → canonical"). The accent colour is used on the arrows only; all boxes stay neutral grey.

## 1. Polysemy → distinct canonical names

| Bare token | Sense | **Canonical** | Do not | Notes |
|---|---|---|---|---|
| **owner** | workspace member grant preset (owner/editor/viewer) | `workspace owner` or `grant preset=WS_OWNER` | bare `owner` for operation-lock holder | consistent with grant-preset bindings |
| | Lifecycle operation-lock holder | **`workspace operation lock holder`** | bare `owner` / unqualified `active owner`; `execution lease holder` (retired name) | |
| | C. **Resource ownership** (which name a connection, workspace or session sits under) | **resource ownership owner** (*resource owner*; fields `owner_type` / `owner_id`) | bare `owner` for ownership; mixing ownership with workspace grant-preset tiers | connection ownership ≠ member grant; the target state may allow `AGENT` in `owner_type` (see §1.1) |
| | D. **Instance ownership** (which ADMIN owns this instance; a singleton that can be transferred) | **instance owner** (table `instance_owner`, field `owner_user_id`) | bare `owner`; `super admin` / `SUPER_ADMIN` (that grant preset does not exist) | PLAN-0580; the capability set and the ownership cardinality are separate: the owner is **not** a third platform identity, it is still `ADMIN` |
| **tv** | access token epoch (the `users.token_version` copied at issue time) | **access-token epoch** (claim name fixed as `tv`) | blending with JWT `iat`/`exp`; calling `token_version` a "password version" | PLAN-0580 §4.1; a role change bumps it, so an old token gets 401 on its next request |
| **L1/L2/L3** | Context injection slots | **`context L1`** | bare `L1` | |
| | Diagnostics layers | **`diagnostic L0/L1/L2`** | bare `L1` | |
| | Checkpoint restore layers | **`checkpoint L1`** | bare `L1` | |
| **resume** | Session / ChatRun recovery | **`run resume`** | bare `resume` for unpause | |
| | Leave workspace `paused` | **`unpause`** | bare `resume` / sole name “recovery consumer” | |
| **scope** | Job lifetime boundary | **`job scope`** (`run/session/workspace`) | bare `scope` for the policy layer | |
| | Policy / tool-face layer | **`policy scope`** (`instance/workspace/user`; tool faces also `builtin`) | bare `scope` for a Job | |
| **interrupted** | Job terminal caused by Runtime restart or unconfirmed start | **`job interrupted`** | blend with run `ambiguous`; call it “recovered/replayed” | |
| **runtimeBootId** | Runtime per-process boot id | **`runtimeBootId`** | treat as a business identity | |
| **job** | Current background job | **`durable job`** | mix with deleted table | |
| | Historical table | **`runtime_jobs` (legacy, deleted)** | treat as live | |
| **ledger** | A. The retired Operation Ledger (`ledger_operations` family, retired by V56) | **`Operation Ledger (retired)`** | bare "ledger" for the current mechanism; presenting the retired lineage as live fact | PLAN-0464/0467/0486 |
| | B. The live `DiagnosticsLedger` (in-process dedupe of diagnostic items across feedback rounds) | **`DiagnosticsLedger`**; when citing its contract say "in-process, non-authoritative, eviction only loses detection" | presenting `DiagnosticsLedger` as a durable ledger or an authoritative record | PLAN-0342 |
| | C. Any new runtime record structure in general | **Forbidden**: pass the concept-inflation gate first (can an existing concept / native mechanism express it?) and only then name it; the canonical name for structures such as observation windows is **`observation window`** | naming a new structure "ledger" (e.g. the PLAN-0493 observation window) | PLAN-0493 T4.2 canonical name |
| **snapshot** | Current pre-write restore point | **`checkpoint`** | active docs using `snapshot` for restore point | |
| | Retired mechanism | **`legacy snapshot`** | blend with checkpoint | |
| **收敛 / 收口** | Many paths → one authority | **converge** | use “close” for state-machine merge | |
| | Scattered entries → one seam | **route-to-seam** (“收口”) | use “converge” for REST→executor | |
| **projection** | A. CP durable authoritative record | **`<domain> durable record`** (Job durable record = Job source of truth; checkpoint slice record) | `projection` for sense A; call B a source of truth | 0426; not rebuildable |
| | B. CP rebuildable read model | **`Context projection`** (first use: rebuilt by CP from `context_events`; not a source of truth; never executes tools) | bare `projection`; `ContextProjectionService` / `context_projections` stay as identifiers | 0426; `checkpoint projection` retired → checkpoint slice record |
| | C. API response data shape | **`<object> response` / `<object> response view`** | `<object> projection` | 0426 |
| | D. UI local display state | **`UI local view`** (non-authoritative) | UI projection, store projection | 0426 |
| | E. State / field mapping | **`state mapping` / `field mapping`** | projection fold-back, capability projection | 0426 |
| | F1. Length/time-bounded presentation | **`bounded preview`** | verbatim projection | 0426 |
| | F2. Permission/field-redacted presentation | **`redacted summary`** | security projection | 0426; F1 and F2 may stack, not exclusive |
| **ChatRun** | Machine-readable execution entity: one execution | **`ChatRun` / `run`** (code/API/DB stay `run`; never renamed) | renaming `ChatRun`/`chat_runs` to `round`; bare `Run` in primary UI copy | PLAN-0674; **why "run"**: `chat_runs` exists since the first migration (`V1__init_schema.sql`), the original design name; one execution spans multiple LLM calls, tool calls, messages, checkpoints, budget and lease, and can continue as a **child run** from an `ambiguous`/`CP_RESTARTED` source (`spec/protocol/http/openapi.yaml:1627 continueChatRun`); rename cost = 113 files for the table / 253 for the class / 82 event keys — only for a nicer name. User-facing wording: next row |
| **turn** | One complete user-perceived interaction (their message → a readable result) | **`turn`** (zh: 回合) | treating a run as a turn; coining another synonym; `Run` in primary UI narrative | PLAN-0674; **why "turn"**: it is the unit users perceive, matching the existing “本轮” wording; **mapping and exceptions**: commonly **1 turn = 1 run**, while continuation / wake / follow-up / retry may span several runs; keep `Run #id` as a detail/hover footnote only |

### 1.1 Principals and grant presets (2026-09-17)

XH's target shape is **multi-principal collaboration**: the Agent is an independent principal (with its own account and grant presets) that **collaborates** with developers and is **not bound to one user**. **Collaboration ≠ delegation** — "the Agent executes on behalf of some user" is not the target model; if a trust relationship is genuinely needed, it becomes an explicit *delegation* concept.

This section describes the target model. The current user-only schema and independent Agent principals still differ, and the unified contract for authentication, principals, authorization, capability policy, approval and audit lives in the root-level `spec/security/` (PLAN-0386, currently proposed).

| Term | Canonical | Values / notes | Do not |
|---|---|---|---|
| principal | **principal** | `human` (developer / user), `agent` (own account and grant presets), `service` (CP/Agent/Runtime internal pipeline, not a collaborator); `system` = platform-triggered, not a login-able principal | call an Agent "an actor acting for `user`"; use `user` as a generic word for principal |
| membership | **membership** | `principal × workspace + grant preset`; Agents and developers are both workspace members. **Implementation (2026-11-22 reconciliation)**: there is no standalone membership table — the carrier is `grant_preset_bindings` (`entity/GrantPresetBinding.java:25`, preset × subject × scope, built-ins `WS_OWNER` / `WS_EDITOR` / `WS_VIEWER`); `workspace_users` was dropped by V89 and `policy/WorkspaceMembershipService.java:42,52` is only a grant-preset projection | hard-code the membership table / field as `user_id`; look for a `memberships` table that does not exist |
| grant preset | **grant preset** | see the `grant preset` rows in the §1 table | bare `role` without a domain |
| ownership | **resource ownership owner** | `(owner_type, owner_id)`; the target state may include `AGENT` | confuse it with the workspace grant-preset owner or the lifecycle operation-lock holder |

Historical shapes (they do not block the target, but new code must not deepen them): `sessions.user_id`, `workspace_users.user_id` and `provider_connections.owner_id` are all user-only; `ledger_operations.actor_type` (historical table name `session_operations`, renamed by V33) already includes `agent` (`V2`), so its direction agrees.

The constraints and the landing entry point are unchanged: `xh-backlog-and-debt.md` this backlog item "identity and permission model" in the workspace internal repo (not distributed); on 2026-09-23 G2 froze this backlog item into PLAN-0407 (in progress, not finished). <!-- BL-18 -->
#### 1.1a Principals, session participants and policies (2026-11-02; PLAN-0622 backfill + PLAN-0623)

> The Chinese edition grew this section in PLAN-0622 and this English edition had not been backfilled; the 0622 rows are added here together with the 0623 ones so both editions stay aligned. **English/code identifiers are the only source of vocabulary for code, CLI and field names** — do not coin a second translation.

| Term | English / code identifier | One-line definition | **Counter-example: do not use it for** |
|---|---|---|---|
| agent (zh: 智能体) | `agent` (never translated; zh canonical **智能体**) | Umbrella term for the software actor that does work / holds authority; in any specific context use one of the derived terms below, never bare | In Chinese never 「代理」 (means HTTP proxy / delegation here) or 「AI 成员」; do not coin UI synonyms |
| agent principal | `agent principal` (`agent_principals`; `agentPrincipalId`) | An independently authorizable subject with its own grants/cap; may be bound to many Workspaces and used by many Sessions; not owned by a user (`created_by_user_id` only records the creator) | a spawn instance; an `agent-templates` template; "an actor acting for a user"; "a user account of another kind"; **a disabled principal is not a crashed process** (see agent runtime) |
| agent runtime | `agent runtime` (Python package `packages/agent`; log module `moduleAgent`) | The **process component** running orchestration / tool calls | **Two words, two things**: a disabled/removed/unauthorized principal leaves the runtime process alive and well, and a live process does not make the principal usable. Never say "the agent is down" for a disabled principal; never "restart the agent" for re-enabling one |
| agent management | `agent management` (UI surface `agentManagement`, zh label 「智能体管理」) | The UI/API surface managing agent principals (create/bind/cap/disable) within a scope | Not a new capability: it is the management surface of agent principals; "manage" ≠ "speak as" (`MANAGE_WORKSPACE_AGENTS` vs `speakAs` are independent, D23-08) |
| human principal | `human principal` (`users`; JWT `role=USER\|ADMIN`; there is **no `humanPrincipal` class**) | A human account with login credentials; one of the three authorizable subject kinds | a Workspace member (that is `membership`); an Agent-path reader of `user_id` |
| service principal | `service principal` (capability **`CAP_INTERNAL_SERVICE`**; `ROLE_INTERNAL_SERVICE` is a legacy alias) | Internal pipeline identity between CP/Agent/Runtime: not a collaborator, cannot log in, produces no user-visible behavior | an agent principal; a "super user" token |
| session participant | `session participant` (table **`session_participants`**, `V92__session_participants.sql:50`; polymorphic `principalKind` (`HUMAN`/`AGENT`) + `principalId`, **no FK** — `grant_preset_bindings` precedent) | A subject's participation in one session: the same principal may hold different grant presets/policies per session; a session may have several participants | Workspace `membership`; bare `participant` (Mermaid keyword); "session owner" (`sessions.user_id` is ownership only) |
| wake policy | `wake policy` (`wakePolicy`; enum **`ALL_MESSAGES`** / **`MENTION`**, default `MENTION`) | Which events wake this participant (every message, or only on @); **visible ≠ woken** | visibility/permission; respond policy; notification settings |
| respond policy | `respond policy` (`respondPolicy`; enum **`ALWAYS`** / **`WHEN_MENTIONED`** / **`JUDGE`** / **`MUTED`**, default `WHEN_MENTIONED`; `JUDGE` reserved for 0624, `MUTED` is the 0623 mute switch) | Whether/how it answers once woken, independent of capability limits | visibility; part of cap ("cap decides what is allowed, policy decides what is volunteered"); personality |
| guard agent | guard agent (`guard_agent` in local drafts; final identifier pending CP) | A **preset** agent principal (system preset): read-only cap, may speak, verdicts go through approval; not an editable persona | path/HardGuard/authorization guards; a workspace grant-preset "guardian" |
| principal scope | `principal scope` (`agent_principals.scope`, values **`PERSONAL` / `WORKSPACE` / `INSTANCE`**; **REMOVED** — 2026-11-05 / V126 dropped the column and both CHECKs; the row stays only to keep connection scope distinct) | Three-tier ownership/visibility label; **not** an authorization scope carried by the principal (this backlog item binding-style scope) | "the principal's own permission range" (effective range = binding ∩ grants); authorization/OAuth scopes; a fourth tier  <!-- D-174 BL-29 --> |
| default TO set | `delivery_defaults` containing `to`; 0..N participants | The Session's default recipients when a send omits `toParticipantIds`: every enabled AGENT in the set answers; the set may be empty | a single "main" participant; a stored role; an immutable row; "session owner" (`sessions.user_id` is ownership only) |
| member / guard | `MEMBER` / `GUARD` (`role` enum, constraint `ck_session_participants_role`) | Current stored roles; both are one surface: mentionable, policy-editable, removable. `OWNER` is derived from `sessions.user_id`, never stored | claiming GUARD has extra powers; adding a fourth session role |
| participant cursor | `participant cursor` (`session_participant_cursors`; `lastReadEventSeq` is the only stored fact, `mentionCount` is derived at read time — PLAN-0660 T5.3 / V112 dropped that column) | Server-side read position: **a pointer, not a counter** (counts recompute from `context_events`); the client never accumulates; `readCursor=null` when no row exists | treating client-side read state as truth; "unread count" as the stored truth; `{}` instead of `null` |
| soft disable | `soft disable` (`disabledAt`; `DELETE` or `PATCH` `disabled=true`) | Removing a participant only **disables** it: row, cursor and audit stay, `GET` still returns it (with `disabledAt`); not a hard delete (D23-26) | "delete participant"/hard delete; assuming the row disappears; Workspace member removal (`grant_preset_bindings`) |
| display name | `displayName` (**derived at read time, never stored**; no `display_name` column) | AGENT → `agent_principals.name`; HUMAN → the account `username` (NOT NULL since V82; the **sole** display source after PLAN-0684/this ruling — the legacy `name` and the email are never projected); `null` when unresolvable ⇒ UI shows "unknown user" | using a UUID as a person name; an editable field; falling back to `name` or the email (single source: username, no fallback chain)  <!-- D-183 --> |
| speak as | `speakAs` (`capabilities`) / `asParticipantId` (`GET /events` participant view) / `selfOwned` (per-row projection) | **Speaking as ≠ mentioning**: speaking as **sends a message as** that participant; mentioning only points the topic at them (`@name`). Chat no longer accepts `asParticipantId` (task-1864): a send addresses recipients via `toParticipantIds`, it does not speak as them. An admin may add participants but **not** speak as them (D23-08); `speakAs` = at least one row with `selfOwned=true` (same predicate; the UI must not decide itself) | "mention"/"@"; assuming `manage` implies speaking as; "switch speaker" as an authorization concept |
| observer view | observer view (`GET /api/v1/events` **without** `asParticipantId`) | Receives **all** participants' events; the opposite is the participant view (only that participant) | rendering a multi-subject stream as single-subject (D23-28); a compatibility layer; faking "current speaker" |
| run-level attribution | run-level attribution (`chat_runs.agent_principal_id`) | Each run records **who answered this run** (not a session-level property); without an explicit TO target it is the first enabled Agent in the default TO set; null when none is resolved | the session-level principal column was dropped by V133; do not invent a default-TO answer when the run value is null |
| conversation thread | conversation thread (table `conversation_threads`; the wire/UI term stays **thread**) | A conversation line continued across sessions; one thread : N sessions, and the session remains the working site (files / checkpoints / run isolation) | not a message table or a group concept; do not say "a session must/only has one thread" (at most one; existing sessions may have none) |
| message scope | message scope (`conversation_threads.scope_type` in `user` / `agent` / `workspace`, lowercase) | Which layer a thread is **addressed by** (who can read / write); it is **not** an authorization scope. MVP resolves user/agent only and fails closed for workspace | do not confuse it with `agent_principals.scope` (uppercase PERSONAL/WORKSPACE/INSTANCE), `grant_preset_bindings.scope_type`, or `policy.AccessScope` (instance/workspace) |
| participant source | `participant source` (`source` ∈ `workspace` / `personal` / `instance`, **lowercase**) | The ownership source of the participant's subject, derived at read time | agent `scope` (**uppercase** `PERSONAL`/`WORKSPACE`/`INSTANCE`); unifying the casing — different columns, different enums; renaming needs a CP ruling |

**Equivalence surface between HUMAN and AGENT (user ruling 2026-11-17, this ruling)** <!-- D-1780 D-1783 -->

"Human and agent are equivalent" is decided **per operation**, not as one universal claim: the equivalence surface = being an **addressable member** (same table, same delivery / cursor / addressing); the non-equivalence surface = being a **self-multiplying subject** (structurally asymmetric). Each row below carries its `file:line` evidence; the fifth row's asymmetry must be visible on the operation surface (landing: this task, not expanded here). <!-- task-130 task-134 -->

| Operation | HUMAN | AGENT | Equivalent (on which surface) | Evidence |
| --- | --- | --- | --- | --- |
| Join `session_participants` as a member | row (`KIND_HUMAN`) | row (`KIND_AGENT`) | Yes — **membership surface**: same table and column, no kind-branched fields | `SessionParticipant.java:28,31-32` |
| Addressed via @ / receives delivery | yes (`wakePolicy` / `deliveryDefaults` on the same row) | yes (same row, same two fields) | Yes — **delivery-policy surface**: carried on the same participant row, not forked by kind | `SessionParticipant.java:67,83` |
| Has read cursor / unread count | yes | yes (not branched by kind) | Yes — **cursor surface**: one cursor row per participant, primary key is only `participant_id` | `V92__session_participants.sql:107-113` |
| Can act as a run responder | yes | yes (branched by kind but both branches legal: the HUMAN branch **clears the agent stamp** rather than "forbidden to respond"; human attribution is carried by PLAN-0669 participant attribution) | Yes — **responder-qualification surface**: equivalent qualification, different notation | `ChatSubmissionService.java:219-223,962-966` |
| Replicate itself (`spawn`) | **no** | yes (`KIND_SPAWN` child sessions; canonical 「派生会话」 / "spawned child session", never "avatar") | **No** — **multiplication surface**: the only structural asymmetry | `Session.java:21-22`; `ChatSubmissionService.java:706-712` |

Caution: do not read "membership equivalence" as "fully interchangeable" — a human can join the table, be @-addressed, hold a cursor and act as responder, but **cannot spawn**; this is exactly this ruling's model (equivalence surface = being addressed; non-equivalence surface = being able to multiply). <!-- D-1780 -->

### 1.2 Workspace storage and checkpoints (2026-10-25)

| Bare token | Sense | **Canonical** | Do not |
|---|---|---|---|
| **root** | Runtime process storage base | **host root**; `XIHE_WORKSPACE_HOST_ROOT` is a historical name | bare `root` for one workspace directory |
| | managed workspace content directory | **workspace path** (`<hostRoot>/<storageRef>`) | call host root a workspace path |
| | multiple physical roots in one Workspace | **multi-root (this backlog item)** | fake it with multiple Workspaces  <!-- BL-94 --> |
| **storage mode** | XH-owned copy | **`managed_import`** (**frozen, restored after unfreezing**: since PLAN-0618 it cannot be used to create or execute) | describe it as opening a user directory in place |
| | user directory mounted in place | **`direct_attach`** | call it a subdirectory of host root |
| **reason** | Runtime capture reason | **capture reason** | bare `reason` mixed with gate/durable |
| | CP `unrollable_reason` value | **durable reason** | treat capture reason as durable |
| | CP gate verdict reason | **gate reason** (`EXPIRED`/`MISSING`/`DEGRADED`/`TOO_LARGE`) | put gate reasons in the capture allowlist |
| **absolute path** | configured source value | **source path** (may be relative; launcher resolves) | require absolute paths in config files |
| | value injected into Runtime | **resolved host root (absolute)** | treat a relative value as a normal contract |

### 1.3 User questions and refresh hints (2026-11-06)

| Term | English / code identifier | One-line definition | **Counter-example: do not use it for** |
|---|---|---|---|
| user question | `user question` (table `user_questions`; routes `/api/v1/user-questions`; Agent tool name **`ask_user`**, never translated) | A **blocking question** one run asks one human subject: a row bound to `(session_id, run_id)`, four states `pending`/`answered`/`expired`/`cancelled` | a message (it never enters `messages` or the Chat SSE); an approval (an approval authorizes a tool call; a question asks a human) |
| pending count | `pendingCount` (field of `GET /api/v1/user-questions`) | A derived count over the **same filter** as the list, used for the badge | an unread count (that is the participant cursor); a stored counter (it is derived, nothing is persisted) |
| user channel | `user channel` (`GET /api/v1/user-events`; `UserChannelPort`) | A user-level SSE channel: subscribed per user, **not bound to a workspace**, no replay | the session channel / Session SSE (that one has replay and participant semantics); a carrier of business facts |
| refresh hint | `refresh hint` (channel events `user_question` / `participant_notified`) | Only says "some projection changed, re-read it"; **never a source of truth** | a notification you may depend on; building state from hints; assuming a lost hint is redelivered (no replay) |
| question response view | `UserQuestionView` (shape wording `<object> response view`, see §1 `projection` row C) | The projection returned by `GET /{id}` and `answer`: identical fields for the addressee and for a session-visible reader | `<object> projection`; "a trimmed view for readers" (the contract has no field trimming; only the answering right differs, this ruling)  <!-- D-197 --> |
| child-run refusal | `SUBAGENT_QUESTION_REFUSED` (`code` field) | The fixed refusal code when a non-root run calls `ask_user`: the same code on the CP relay gate and the Agent door gate | a free-form prose error; a UI-only check (the server fails closed) |

## 2. Synonyms → canonical + aliases

### 2.1 Still live (unstarted / in-flight PLANs use canonical)

| Concept | **Canonical** | Aliases | Where |
|---|---|---|---|
| Ensure execution environment ready (contract verb) | **`ensure`** | materialize (prose), provision | 0329/0345; tests use `ensure` |
| HTTP path for async ready | **`materialize` (API path)** | do not rename URL to `ensure` | prose: “trigger ensure (API: materialize)” |
| Merge concurrent ensure per workspace | **`ensure single-flight`** | **M-3** (ID), materialize dedupe | 0345; first mention `M-3 (ensure single-flight)` |
| Drop old tool outputs outside window | **`prune`** | mask, truncation as prune duty | 0341; 20-msg cap = assembly fuse, not prune |
| Rule-based summary + one rerun | **`compaction`** | auto-summary; “shrink” = prune∪compaction | 0341 |
| Code path leaving `paused` | **`unpause activation path`** | recovery consumer, resume consumer | 0345 M-2 |
| Bypass executor, hit host FS | **`executor-bypass`** | raw host FS direct | 0329 |
| Resume long-running job output | **`durable job continuation`** | job resume | 0344 |

### 2.2 Already migrated (active docs: canonical only)

| Concept | **Canonical** | Retired | PLAN |
|---|---|---|---|
| Pre-write restore point | **checkpoint** | `revert_snapshot`, active snapshot restore | 0356 |
| Old snapshot surface | **legacy snapshot** (retirement prose only) | blending with checkpoint | PLAN-0357 |

### 2.3 Confusable but **not** synonyms (do not merge)

| A | B |
|---|---|
| Ledger single-writer (0326) | ensure single-flight (M-3) |
| ensure single-flight | chat `409 CHAT_IN_PROGRESS` — sandbox readiness vs the per-session concurrent-run cap (since PLAN-0645 this is `maxConcurrentRunsPerSession`, default 2; only a full cap yields 409, and setting it back to 1 restores single-flight) |
| workspace operation lock holder | workspace grant-preset owner; retired alias: `execution lease holder` |
| run resume | unpause |
| **durable job continuation** | **Workspace `unpause` / `run resume`** — reading existing Job output (`job-output`, read-only cursor) is not reactivating execution |
| **job `interrupted`** | **run `ambiguous`** — Job judged dead by a Runtime restart (never replayed) vs run terminal still undecided |
| converge | route-to-seam |

### 2.4 Retired and UI-banned wording (2026-12-10)

The Chinese edition records the ledger retirement in §6.1.
This section is the English counterpart; historical archives are not rewritten.
The `ledger` senses in §1 stay in force, including the live `DiagnosticsLedger` and the ban on new "ledger" structures.

#### 2.4.1 Ledger-family retirement

| Retired | Canonical |
|---|---|
| run ledger | run record |
| step ledger | step list |
| task ledger | task record |
| budget ledger | budget pool |
| proxy-decision ledger (代决账本) | record of decisions on the user's behalf |
| operation ledger | operation record |
| time ledger | time record |
| undispatched ledger | undispatched record |
| card ledger (卡账) | task-card record |
| ledger / 台账 (generic) | record / list, by context |

#### 2.4.2 UI banned / rewrite families (22 families)

Ordered P0 → P1 → P2; P2 rows group related words.
"Banned" means the user interface must not show it; code identifiers, DTOs and historical table names are out of scope.

| Priority | Banned / rewrite (UI) | Canonical | Notes |
|---|---|---|---|
| P0 | slice (checkpoint sense) | checkpoint | Keep `slice`, `sliceRef`, DTOs; RAG uses "chunk" |
| P0 | proxy decision (代决) | decision on the user's behalf | Never a bare noun; keep `DECIDE_ON_BEHALF` |
| P0 | proxy read (代读) | read on the user's behalf | Never a bare noun; keep the `proxy` contract |
| P0 | close-out (收口) | close / archive / mark | Always name the object and terminal state |
| P0 | orphan / orphaned (孤儿) | disconnected | Resource sense: "unowned resource" |
| P0 | accounting (记账) | billed usage / metering | Money → billing; tokens → metering |
| P0 | caliber / basis (口径) | metering method / explanation | Not bare in UI |
| P0 | clamp (钳制) | limit / cap | Avoid the mechanical metaphor |
| P0 | raw enums | localized display name | See 2.4.3; never render `to`, `cc`, `mention_only`, `PRIMARY`, `MEMBER`, `GUARD` |
| P1 | align / realign (对齐) | matches template / sync from template | Authorization diff; state added/removed grants; "sync" is not a bidirectional merge |
| P1 | guard (bare, 守卫) | built-in member / approval suggestion rule / route interception | Split senses; ordinary badge says "Built-in" |
| P1 | fallback (bare, 兜底) | default fallback / standby estimate | Say what it falls back to |
| P1 | link (product copy, 链路) | path / connection | Architecture docs may keep "link" |
| P1 | stalled / rerun (停摆 / 补跑) | stopped / run again | Avoid colloquial operations wording |
| P1 | read face / write face / permission face (读面 / 写面 / 权限面) | read API / write API / authorization scope | Internal architecture only; banned in UI |
| P1 | slot (bare, 槽位) | variable placeholder / position | Worktree slot stays in the internal glossary |
| P2 | enforcement layer / IO face (执法层 / IO 面) | I/O enforcement layer / I/O interface boundary | Architecture docs only |
| P2 | watermark (水位) | threshold / current level | No monitoring metaphor |
| P2 | handle / granularity (抓手 / 颗粒度) | entry point, means / granularity, detail level | Do not add |
| P2 | align up / connect through / empower (拉齐 / 拉通 / 赋能) | align / connect / support | Do not add |
| P2 | pinned target / station (钉靶 / 工位) | pinned commit / role | Internal docs only; never in UI |
| P2 | lane (bare) | module branch / parallel group | `lane` is retained; UI must qualify it |

#### 2.4.3 Raw enum display names

| Raw value | Chinese display | English display |
|---|---|---|
| `to` | 收件人（TO） | Recipient (TO) |
| `cc` | 抄送（CC） | Copy (CC) |
| `mention_only` | 仅在被 @ 时通知 | Notify only when mentioned |
| `PRIMARY` | 主智能体 | Primary agent |
| `MEMBER` | 成员 | Member |
| `GUARD` | 系统内置成员 | Built-in member |

Implementation rule: templates render the display name only; a new enum value must add both language mappings and tests in the same change.

#### 2.4.4 Retained terms and boundaries

- `run`, `session`, `checkpoint`, `approval`, `steer`, `lane`, `sink` and `dispatch` are domain terms and stay; Chinese uses 回合、会话、检查点、审批、插话、并行组 / 模块分支、汇、分派.
- `slice`, `sliceRef`, DTOs and table names stay; only "slice" as the checkpoint display name is banned.
- The `DECIDE_ON_BEHALF`, `proxy` and `acting user` contracts behind proxy decision / proxy read stay; only user-facing copy changes.
- `ledger` survives only as `DiagnosticsLedger` and in historical identifiers; no new structure may be called a ledger.
- The delivery concept (投递) stays; fix the `to / cc / mention_only` display only.
- `lease` (租约) stays in technical details; primary UI says "temporary access credential (lease)".
- `station` (工位) and `pinned target` (钉靶) stay in internal docs and never reach the UI.

#### 2.4.5 Documentation-only cautious terms

`闭环`, `落地`, `沉淀`, `打通`, `复盘`, `切面` and `破窗` do not enter the 22-family table.
New docs prefer "completed / resolved", "implemented / shipped", "record / organize", "connect / support", "review / summarize", "aspect" and "emergency access (break-glass)".
The UI must not bring them back.

## 3. Recommended phrasings

- “Runtime **ensures** readiness; CP exposes **materialize**.”
- “**ensure single-flight (M-3)** → one entity creation.”
- “One **workspace operation lock** is shared by ensure materialization and explicit delete; its guard is released when the operation ends.”
- “`paused` requires an **unpause activation path**.”
- “REST file surface is **routed to the executor**; no **executor-bypass**.”
- “**context L1** injection; **diagnostic L1** deferred.”

## 4. Rollout

| Phase | Action |
|---|---|
| 2026-09-16 | Align unstarted XH PLAN README/spec to §1–§3 |
| 2026-09-17 | Add §1.1 (principal / membership / collaboration ≠ delegation), the third sense of `owner` (resource ownership) and the `role` split; unstarted PLANs and docs follow the new canonical names; implementation stays with backlog this backlog item (originally not implemented; on 2026-09-23 G2 froze it into PLAN-0407, in progress)  <!-- BL-18 --> |
| 2026-09-21 | Add `scope` / `interrupted` / `runtimeBootId`; §2.3 separates **durable job continuation** from Workspace `unpause` / `run resume` (PLAN-0390) |
| 2026-09-30 (PLAN-0426) | Add `projection` six senses (A durable record / B read model / C response view / D UI local view / E mapping / F1 bounded preview / F2 redacted summary); scope extended to root-level `spec/`; bare `projection` banned in prose, identifiers and history excepted |
| 2026-10-10 (PLAN-0474) | Rename the Runtime concept to workspace operation lock in this glossary and the proposed Security/Workspace glossary; no authorization semantics change |
| 2026-11-02 (PLAN-0622 backfill) | Add §1.1a so the English edition matches the Chinese one: `agent principal` / `human principal` / `service principal`, `wake policy`, `respond policy`, guard agent, `principal scope` |
| 2026-11-02 (PLAN-0623, historical) | Add §1.1a 0623 rows: the then-current single-value session participant role, `MEMBER`/`GUARD`, `participant cursor`, soft disable, `displayName`, `speakAs`/`asParticipantId`/`selfOwned`, observer view, run-level attribution (`chat_runs.agent_principal_id`), `participant source` (lowercase enum, distinct from uppercase `scope`); enums per `V92__session_participants.sql`. V295 (task-2197) later replaced the single-value role with the 0..N default TO set |
| 2026-11-02 (zh canonical: agent = 智能体, user-approved) | Add the umbrella row (zh canonical **智能体**; ban 「代理」「AI 成员」), rename agent principal's zh label to 智能体主体 (a disabled principal ≠ a crashed process), and add **agent runtime** (process component) and **agent management** (manage ≠ speak as); zh UI locale sweep replaced descriptive "Agent" with 「智能体」 (57 sites in the zh block of `packages/ui/src/i18n/index.ts`; `AGENTS.md` file names, identifiers, keys and the en block untouched) |
| 2026-11-10 close-out (PLAN-0750 M4 / this task) | Terminology consistency: 智能体主体 / agent principal verified consistent with the M3 rename in both editions (**no change needed**); the `principal scope` row is marked **REMOVED** (2026-11-05 / V126 dropped the column and both CHECKs) and the original wording stays so it keeps distinguishing connection scope  <!-- D-174 task-226 --> |
| Completed / archive / review | No historical rewrite; align when file is edited |
| Code identifiers | PLAN-0474 renames the internal Runtime type `ExecutionLease` to `WorkspaceOperationLock`; no compatibility alias without an in-repo consumer |

## 5. Related

Principals / membership / ownership and Agent principalization: workspace internal `xh-backlog-and-debt.md` this backlog item (not distributed; carried by PLAN-0407, in progress); DEV-031 / PLAN-0329 (`ensure`); PLAN-0345 (workspace operation lock, unpause); PLAN-0341 (prune, compaction); PLAN-0356 (checkpoint); DEV-030 (doc layout); PLAN-0390 + `spec/workspace/execution-job.md` (`job scope` / `interrupted` / `runtimeBootId`). <!-- BL-18 -->
