---
title: DEV-039 - Principal Orchestration
category: dev-guide
sidebar_order: 39
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-11-27
updated: 2026-12-11
description: How XH orchestrates agents at the principal level today: the unit is the ChatRun, not a graph node; objects, edges, awaiting_child boundaries, authorization, idempotency and scope.
tags:
  - agent
  - orchestration
---

# DEV-039: Principal Orchestration

> This document describes the **current implementation only**. Every claim carries an evidence level:
> `[source]` with `file:line`, `[measured]` with the command and reading, `[doc]` with the contract.
> Anything without an implementation basis is written as "not implemented", never as a target state.

## 1. One-line conclusion: the unit is the run

- `[source]` ChatRun is the durable unit of orchestration and authorization: one user submission or one
  spawn produces one row, and the Session is only the container
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/entity/ChatRun.java:151`).
- `[source]` The Session carries the spawn provenance fields `kind='spawn'`, `spawned_from_session_id`
  and `spawned_from_run_id`
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/entity/Session.java:21`,
  `packages/control-plane/src/main/resources/db/migration/V37__session_provenance.sql:8`).
- `[doc]` Therefore "multi-agent" in XH is **parent/child and wake edges between runs**, not several
  nodes inside one graph (see section 7).

## 2. Three object types and two edges

### 2.1 The three object types

| Object | Role | Key fact |
| --- | --- | --- |
| principal | the authorization subject; a user or an agent principal | rights attach to subject and resource, see section 4 |
| Session | container and identity scope for runs | carries `kind`/`spawned_from_*` provenance (`Session.java:21`) |
| ChatRun | smallest unit of execution and metering | state machine and terminal ownership, see section 3 |

- `[source]` The active status set of a ChatRun is fixed at seven values in the repository layer:
  `accepted` / `queued` / `running` / `streaming` / `awaiting_approval` / `awaiting_child` / `dispatching`
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/repository/ChatRunRepository.java:40`).
- `[source]` The cancellation path adds `cancelling` to the same set, for eight non-terminal values
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java:52-53`).

### 2.2 Two edges: spawn and wake

- `[source]` The spawn edge is the child run's `waiting_on_run_id` plus `waiting_tool_call_id`;
  V191 mirrors it on the parent through `awaiting_child_run_id` and `awaiting_child_tool_call_id`.
  It is written when the child run is created and read at
  `packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunReadService.java:251`.
- `[source]` The wake edge is `chat_runs.parent_run_id`, introduced by V105. The migration comment says
  explicitly that spawn runs keep their parent on `waiting_on_run_id` and that the same fact is never
  written into two columns
  (`packages/control-plane/src/main/resources/db/migration/V105__chat_run_parent_run.sql:3-7`).
- `[source]` Depth and chain root are not persisted: the V105 comment states that both readings walk
  the edge on every derivation
  (`packages/control-plane/src/main/resources/db/migration/V105__chat_run_parent_run.sql:17-18`).

## 3. State machine and `awaiting_child` join

### 3.1 The state machine today

- `[source]` The terminal set is `succeeded` / `partial` / `failed` / `cancelled` / `ambiguous`
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunTerminalService.java:688`).
- `[source]` The non-terminal set is the seven values listed in 2.1 (including `cancelling`)
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java:52-53`).
- `[source]` Terminal writes are concentrated in `ChatRunTerminalService`: the child terminal notice
  lands in the inbox inside the same transaction
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunTerminalService.java:571-576`).

### 3.2 `awaiting_child` and multi-child joins are implemented

- `[source]` The durable projection is `chat_run_child_joins`: one row per parent/child run and toolCallId.
  V191's `awaiting_child_run_id` / `awaiting_child_tool_call_id` remain only as single-child compatibility columns.
- `[source]` The spawn transaction writes the join row and sets the parent to `awaiting_child`
  (`SpawnSubmissionCoordinator` + `SpawnChildJoinProjection.register`).
- `[source]` V3 adds `child_summary`, `child_error_code`, `child_terminal_state` and
  `child_summary_truncated`; the child terminal transaction writes the summary in the same transaction.
- `[source]` When the last child becomes terminal, `claimLastChildWake` CASes the parent from
  `awaiting_child` back to `queued` and clears the compatibility columns; a live child keeps it suspended.
- `[source]` `RunWakeupService` reads `childResultsForParent` and validates the seven fields, at most 32
  results, and a 4000-code-point summary. A malformed set keeps the parent `awaiting_child` rather than
  inventing a result.
- `[source]` `SpawnJoinDispatch` resumes the same `parentRunId` from its latest safe checkpoint with
  `childResults` as the side channel; it never creates a second parent run.
- `[source]` On restart, `ChatRunDispatchRecoveryService` rebuilds queued spawn joins; `CP_RESTARTED`
  cannot bury a queued parent.
- `[source]` `SessionRunSummary.parentRunId` exposes nested runs to readers.

### 3.3 Join result and remaining boundaries

- `[source]` The seven `childResults` fields are `toolCallId`, `childSessionId`, `childRunId`, `state`,
  `summary`, `errorCode` and `truncated`; `state` accepts only the five terminal values.
- `[source]` The child terminal notice still writes into the parent Session inbox as a collaboration hint;
  the authoritative result is the join row and `childResults`, so the parent no longer has to re-read the child.
- `[source]` `WakeFanOutService` still keeps generic `terminalAwaiters` in memory; that is distinct from
  the durable join.
- `[doc]` Remaining boundaries are runtime de-duplication of "one run, one child" and multi-agent inside
  one graph; see appendix A2/A3.

## 4. Where the authorization decision lives

- `[source]` Capability atoms are defined and evaluated on the CP side: `PermissionAtomCatalog` holds
  the action atom list, and `ACTION_SPAWN_AGENT` is one of them
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/PermissionAtomCatalog.java:160`).
- `[source]` The spawn hierarchy check is not a separate descendant check; it is a **resource on the
  normal grant axis**. The resource is `agent-unit:<subtree>` and coverage is decided by
  `ResourceNamespaces.Matcher#TREE`
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/AgentSpawnAuthorizationService.java:156-192`).
- `[source]` With an explicit target the target principal's subtree is the resource; otherwise the
  caller's own subtree is used
  (`AgentSpawnAuthorizationService.java:167-192`).
- `[source]` Notification tools (TO/CC, `team_task_*`) never pass through this spawn hierarchy gate
  (`AgentSpawnAuthorizationService.java:160-162`).
- `[doc]` The judgement text and nine-step evaluation chain live in DEV-037; see its section 5.6.
- `[source]` Evaluation happens on the CP submission path; the agent side does not decide whether a
  spawn is allowed
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatSubmissionService.java:620`).

## 5. Idempotency and fail-closed

### 5.1 Spawn idempotency: the key is the parent run's tool call id

- `[doc]` Contract: the spawn event key is the canonical `toolCallId` of `spawn_agent` under the parent
  run, and it becomes the child ChatRun `idempotency_key`. Same event with the same request hash returns
  the existing run; a different hash conflicts (`spec/session/chat-run-operation.md:33`).
- `[source]` Concurrency is fenced by a unique index:
  `(user_id, idempotency_key) WHERE origin='spawn'`
  (`packages/control-plane/src/main/resources/db/migration/V39__chat_run_origin.sql:15-17`).
- `[doc]` Spawn must verify that the parent run, the parent MCP invocation row and the child Session
  agree on user/workspace/parent provenance (`spec/session/chat-run-operation.md:34`).

### 5.2 Runtime de-duplication is not implemented

- `[source]` "At most one spawn per run" is currently an **evaluation-time assertion**: the evaluator's
  `delegation_budget_no_retry` observes the invocation count with `at_most`
  (`packages/agent/src/xihe_agent/evaluation/evaluator.py:88-91`).
- `[measured]` There is no runtime interception in the CP main sources:

  ```text
  rg -n 'SPAWN_ALREADY|already spawned' packages/control-plane/src --glob '*.java'
  => exit 1, 0 matching lines
  ```

- `[source]` So the runtime allows several spawns in one run; de-duplication only happens on replay with
  the same idempotency key (5.1)
  (`packages/control-plane/src/main/resources/db/migration/V39__chat_run_origin.sql:15-17`).

### 5.3 Depth and cycles: computed per derivation, fail-closed

- `[source]` The delegation budget is computed on each derivation, the traversal node count has a cap and
  going over it is treated as exhausted (fail-closed)
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/DelegationBudgetService.java:63`、
  `DelegationBudgetService.java:174`).
- `[source]` The wake chain computes both wake depth and spawn depth, each against its own ceiling, both
  fail-closed; cycle detection is keyed on the principal
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/WakeChainService.java:40`、
  `WakeChainService.java:194`).
- `[doc]` A missing ancestor is judged fail-closed, not by a DB foreign key
  (`spec/session/chat-run-operation.md:34`).

### 5.4 Session-level concurrency gate: waiting does not hold a slot

- `[source]` `SessionRunConcurrencyGate` is the authoritative decision point for "how many ChatRuns may one
  Session have"; it counts while the caller already holds the Session row lock, inside the same
  transaction (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/SessionRunConcurrencyGate.java:20-28`).
- `[source]` Runs waiting for human input hold no execution slot; admission requires
  executing + parked below the cap (`SessionRunConcurrencyGate.java:30-39`).
- `[source]` The cap key is `agent-runtime.maxConcurrentRunsPerSession`, default 2, range 1-4
  (`SessionRunConcurrencyGate.java:41-46`).

### 5.5 Resuming a run: three-way consistency check

- `[source]` There are only two continuation modes: `resume_pending` and `append_user_turn`
  (`packages/agent/src/xihe_agent/agent_runner/langgraph_runner.py:267`).
- `[source]` Before continuing, `threadId`, `lineageId`, `sourceRunId` and `branchId` must match CP
  admission; otherwise a `RuntimeError` is raised
  (`langgraph_runner.py:274-281`).
- `[source]` The checkpoint `checkpointId`, completed tool calls and event sequence are checked next
  (`langgraph_runner.py:282-286`).
- `[source]` `resume_pending` may not carry a user prompt; `append_user_turn` requires exactly one
  (`langgraph_runner.py:287-290`).

## 6. Cancellation and recovery

- `[source]` Cascade cancellation starts from the root run, finds first-level child sessions by
  `spawned_from_run_id`, then descends by `spawned_from_session_id`; a `visited` set prevents repeats
  and self-cycles
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java:262-278`).
- `[source]` Each level only cancels in-flight runs of that Session; it does not delete the Session or
  historical runs (`ChatRunCancellationService.java:275-277`).
- `[source]` When a cancellation happens, a `spawn_cancel_propagation` log records the session count and run count
  (`ChatRunCancellationService.java:279-281`).
- `[source]` The recovery-side projection is provided by `SessionDerivedStateService` with two lists,
  `activeChildren` and `terminalNotices`
  (`packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/service/SessionDerivedStateService.java:60`,
  `SessionDerivedStateService.java:74-90`).
- `[source]` `terminalNotices` entries come from the inbox payload, with the same fields as 3.3, so they
  also carry no result body (`SessionDerivedStateService.java:86`).

## 7. Division of labour with LangGraph

- `[doc]` The split: LangGraph runs the graph and tool loop **inside one run**; CP owns **cross-run**
  creation, authorization, state and wake-up.
- `[source]` The supervisor graph and workspace tool mode are mutually exclusive today: enabling both
  raises `ApprovalExecutorUnsupportedError`
  (`packages/agent/src/xihe_agent/api/chat.py:582-583`).
- `[source]` The CP-mediated checkpointer accepts only a fixed node-name set:
  `__input__` / `__start__` / `__end__` / `__interrupt__` / `model` / `tools`
  (`packages/agent/src/xihe_agent/agent_runner/checkpoint_saver.py:84`).
- `[source]` Conclusion: a multi-node graph cannot attach this CP-mediated checkpointer, so multi-agent
  inside one graph is unreachable today (appendix A3)
  (`packages/agent/src/xihe_agent/agent_runner/checkpoint_saver.py:84`).

## 8. What this document does not cover

- **Cross-run join**: durable multi-child waiting, result summaries and same-parent continuation are
  implemented; more than 32 results or a summary beyond 4000 code points is rejected or truncated by
  contract (3.2, 3.3).
- **Multi-agent inside one graph**: blocked by the two source constraints in section 7 (appendix A3).
- **Explicit Deny**: this document only describes the allow side of intersection grants; denial
  semantics are owned by DEV-037.
- **Formal proof**: this document gives implementation facts and mechanically checkable readings, not a
  formal model.
- **Data-plane IO enforcement**: run IO and sandbox boundaries belong to the sandbox and storage
  contracts (DEV-031, DEV-017) and are out of scope here.

## 9. Reader map

- Contract body: `spec/session/chat-run-operation.md` (three objects, relation and idempotency, state and
  terminal ownership, recovery).
- Authorization: DEV-037 "Authorization Model" section 5.6, `action:spawn x agent-unit:<subtree>`.
- Session model: DEV-017 "Session Architecture" section 1.
- CP implementation: DEV-014 "Control Plane Architecture" section 6, ChatRun and error terminals.
- Sandbox boundary: DEV-031 "Sandbox Backend Contract".

## Appendix A: Gap list (no priority ruling)

- **A1** Remaining join work: closed by `chat_run_child_joins` + `childResults`; only summary
  truncation and the 32-result cap remain as operational readings.
- **A2** Runtime spawn de-duplication: promote "one child per run" from an evaluation assertion to a
  runtime constraint.
- **A3** Multi-agent inside one graph: settle multi-node checkpoint semantics first, then wiring.
- **A4** Documentation overview (this document).
- **A5** Decision-chain explain.
- **A6** Three-source snapshot sync.
- **A7** Revocation delay.
- **A8** Atom coverage: capability atoms versus tool-face entry points.

## Appendix B: Reproduction readings

```text
rg -n 'awaiting_child|AWAITING_CHILD' packages/control-plane/src --glob '*.java'
=> non-empty hits (V191, spawn writer, RunWakeupService, recovery scan)

rg -n 'SPAWN_ALREADY|already spawned' packages/control-plane/src --glob '*.java'
=> exit 1, 0 matching lines (no runtime spawn de-duplication)

rg -c 'NON_TERMINAL_STATUSES' packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/chat/ChatRunCancellationService.java
=> 3 (definition plus two references)
```
