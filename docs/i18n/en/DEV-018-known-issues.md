---
title: DEV-018 - Current Known Issues
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 18
status: active
created: 2026-09-02
updated: 2026-11-30
doc_type: reference
---

# DEV-018: Current Known Issues

This reference records issues that are still reproducible or unresolved. It does not
keep fixed histories or full incident narratives. The maintenance rule is simple: after
an issue is fixed, remove it from this book and leave a one-line archive pointer. For
history, look up the PLAN number in `plans/archive/` or the internal evidence store.

## Current Issue Index

| Category | Included | Handling |
|---|---|---|
| Module contracts | OpenAPI 405 drift, context epoch residual | Reproducible and not fixed; remove after closure |
| Workspace capability | checkpoint self-store residue, Docker freeze/thaw surfaces | Keep only reproducible boundaries; never present thaw steps as done |
| Runtime and observability | Runtime zero logs, Docker blind spot in workspace resource release | Recheck with the DEV-015 and DEV-020 acceptance rules |
| Technical debt | Test baseline, build identity, in-process ledger | Put in backlog or a dedicated card; do not pretend this book fixed them |

## 1. OpenAPI and MCP Entry 405 Drift

`spec/protocol/http/openapi.yaml` declares that `mcpStream` (GET) and `mcpDisconnect` (DELETE)
return `200` or `204`, but the code always returns 405.

Contract readers implementing from the YAML get the wrong expectation. Runtime behavior
itself is unaffected. Closure is to revise the OpenAPI contract and run
`check:openapi` in the same batch; do not change runtime behavior. Evidence: .

## 2. Context Epoch Contract and Implementation Mismatch

`epoch.started`, `epoch.replaced`, and the epoch branch of `session.created` have no
production producer. Only the L1, env, and compaction sub-slots are actually updated.

The impact covers synthetic sessions that bypass source refresh, test fixtures, and
snapshots taken before the first chat turn; those paths read an empty epoch. Normal paths
are masked by `context.source_changed`, so the problem rarely appears in ordinary use.

Closure is one of three choices: register a known issue without changing the spec;
revise the spec to state that it is not implemented; or create a task that adds the
producer. Evidence:
`evidence/host-verification-2026-10-13.md`. Recovery-path expression mismatches have
already been closed; this item leaves only the producer and payload key mapping.

## 3. Checkpoint Self-Store Residue

`self` is the default checkpoint storage: the store is the main path and the git shadow
is only a best-effort backup. The `Opaque` and `Reject` nested-repo policies still
capture through the git path and mirror the slice into the store.
The migration-period `dual` mode (double write plus shadow cross-checks) was removed.

When git is missing, only the backup is downgraded with a WARN; capture is not blocked.
`self.cleanup` deletes only the shadow; the store slice and sidecar remain, so disk
growth needs explicit handling.
Pending audit records under `index/dual/pending` are still written (they are the
recovery source for a failed refs sidecar) but nothing promotes them to `done`, so they
accumulate until their manifests are collected as reachable by GC.

Real-machine migration and the store-cleanup policy have not been executed and need a
separate card. V3 symlink restore parity is a registered exception. Evidence:
.

## 4. Runtime Observability Gap

Runtime has no per-request trace, `map_error` does not log, and the problem `requestId` is
fabricated. CP sees only a static WARN.

As a result, file-read failures and non-file-read 403s produce zero logs on the Runtime
side; triage depends on CP and browser evidence. This is a separate observability debt
and does not close with the 403-to-404 semantic fix. Evidence: .

## 5. Docker Blind Spot in Workspace Resource Release

The active-Job gate covers only host and MXC execution managed by the Job engine. Jobs
inside Docker containers are not represented in that table.

In Docker mode the Runtime side cannot see in-flight container jobs. CP durable
`hasRunningForWorkspace` still rejects first, but the two paths share no lock, leaving a
check-then-act window.

Add a shared lock with the Docker thaw batch, or explicitly register the unavailable
surface. `cleanupFailed` is currently always false and is a contract placeholder.
Evidence: .

## 6. Docker Backend Freeze Scope

The product, test, and default surfaces are frozen together. `storageMode` has no default;
an explicit `managed_import` returns 409 before persistence.

Existing Docker workspaces return 503 for materialize, Job, upload, and chat. Read
surfaces and the execution-mode migration exit remain available.

Thaw according to DEV-031 §7; do not describe the freeze as a Runtime defect. Evidence:
 `evidence/m3-frozen-tests.md`.

## 7. Tool Capability and Multimodal Residue

`capability.tools` is already the only decision source; unsupported apiTypes fail before
dispatch, and model-level differences still fall back to the provider's 400 response.

Capability data needs manual evidence maintenance. Changing `catalogRevision` must carry
an evidence pointer. `supports.toolsPartial` expresses mixed states.

Model-level differences are not subdivided inside the capability gate; add evidence in
the same batch when adding an apiType. Evidence:
[DEV-013 §5.3](../zh-Hans/DEV-013-agent-architecture.md) (zh).

## 8. Test and Build Identity Debt

There is no `test:cp:baseline` task any more (it was removed with the known-red baseline in 2026-12):
`mise run lint:cp` is `mvn checkstyle:check` plus `scripts/gates/check-cp-baseline.mts --checkstyle`,
which only reconciles the `<!-- baseline: -->` checkstyle exemptions (currently zero entries).
Build identity needs both a sidecar next to the jar and a tree hash.

Read-only stage reports drift. Old jars without a manifest use content criteria.
`target/test-classes` shared-write contention has a runtime guard but still needs serial
discipline.

Baselines may only shrink; delete entries when they turn green. New build-identity
artifacts must be listed by the producing path. Evidence: DEV-045
DEV-020 §3.6.1, .

## 9. In-Process Ledger and No-Scheduler Boundary

`DiagnosticsLedger` and login-failure counters live in process memory and reset on
restart. User Q&A has no background scheduler; overdue rows settle lazily only on reads
or run terminal states.

The impact is that deduplication can repeat once, and Q&A rows that are never read and
never reach a terminal state can remain `pending` for a long time.

Before multi-instance deployment, add an external ledger or explicitly declare a
single-instance boundary. Q&A settle needs a scheduler or read-face coverage. Evidence:
`evidence/v13-asktimed.md`.
