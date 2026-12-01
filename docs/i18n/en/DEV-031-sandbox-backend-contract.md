---
title: DEV-031 - Sandbox Backend Contract
category: dev-guide
sidebar_order: 31
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-09-15
---

# DEV-031: Sandbox Backend Contract

> For Runtime developers and backend-swap evaluations: the `SandboxBackend` required interface (verbs plus the capability query), capability declaration, and cross-backend semantic constraints (§1–5); the three-tier mapping for long-running stdio MCP (§6); and the Docker backend status map (§7). Capability snapshots also distinguish stable backend identity, maturity, Runtime/execution platforms, and provider version. Design principles live in the `sandbox-backend-abstraction` skill; the leak audit record is in PLAN-0329.

> PLAN-0389 Workspace/Sandbox proposed SPEC only cites this contract's capability/fail-closed semantics; it does not treat the current Docker implementation as Windows MXC/host evidence.

## Runtime ExecutionRoot and Backend Policy

The Runtime's unified execution abstraction uses `ExecutionRoot`/`ExecutionRoots`/`ExecutionSpec`, not MXC's `binding`.

- `workspace` is the default `ExecutionRoot`; additional directories must be configured explicitly by Runtime/CP and carry read/readwrite permissions.
- The Runtime side owns root/path preflight, capability, policy assembly, worker lifecycle and audit; the execution backend only receives the translated policy.
- MXC maps ExecutionRoots to `readwritePaths`/`readonlyPaths`; Docker maps them to mounts; Host only performs path guards and must not claim process-level isolation.
- `ExecutionRoot` and host absolute paths must not leak into the Agent/UI public contract; expose capability/availability summaries (permission-trimmed responses) and workspace-relative paths instead.
- In v1 a cross-ExecutionRoot `move/copy` returns `UNSUPPORTED`; long-running watchers, PDF transforms and the Docker file worker are owned by BL-62, the follow-up transform plan and PLAN-0380 respectively.
## 1. Scope and Boundaries

- The contract describes *how upper layers request an execution environment*; Docker, port publishing, and in-sandbox HTTP never cross this layer.
- Current seam (the interface boundary between upper-layer calls and backend implementations): `execute` is converged in `WorkspaceExecutionRouter` (per-request exec); `ensure/destroy` still live in the `WorkspaceManager`/`WorkspaceRegistry` dual path, to be converged by the workspace lifecycle initiative — this contract describes the **target state**.
- Six invariants (constraints that every backend implementation must always satisfy):
  1. Every required interface has a non-empty implementation on all backends;
  2. A missing capability returns an explicit `UNSUPPORTED` (not supported) result and never silently degrades (see §3); explicit unrestricted host execution is a separate user-selected mode, not a fallback;
  3. No Docker concepts above the seam;
  4. The public capability result must provide final `available/reason`; a backend may keep declared/measured layers internally, but they must not become a second public state source (see §3); `profile` is backend-scoped and Docker profiles do not automatically apply to Windows backends;
  5. Connections may drop and clients must be able to reconnect (see §5);
  6. Destroying the execution entity must not delete workspace data (see §5).

## 2. Required Interface

| Interface | Semantics | Boundaries |
|---|---|---|
| `ensure(spec) -> handle` | Ensure the execution environment exists and return a handle (provision: create or activate the execution environment; idempotent: repeated calls yield the same result) | Rebuildable; rebuild/destroy MUST NOT delete WorkspaceStorage; an unsatisfiable spec fails closed (refuse rather than allow) instead of substituting local defaults |
| `destroy(handle)` | Destroy the execution entity (container/VM/process tree) | Repeatable; failures must be distinguishable (`cleanup_failed`) and never masked by exit code 0 |
| `execute(op) -> result` | Operation-scoped execution: explicit argv/cwd/env; streaming output; cancellable; timeout and exit code | Bounded and cancellable; no implicit shell state |
| `capabilities() -> map` | Capability query: returns declared support and measured results (defined in §3) | Required on every backend; calling an undeclared capability returns `UNSUPPORTED` |

Rule: if an interface can only raise "unsupported" on some backend, it cannot be required — demote it to that backend's capability declaration.

## 3. Capability Declaration and `UNSUPPORTED`

```
capabilities() -> { available, reason, diagnostics? }
```

The identity portion of a capability snapshot includes at least:

```json
{
  "contractVersion": "v1",
  "backendKind": "windows-mxc",
  "backendRevision": "git:<revision-or-package-version>",
  "maturity": "experimental",
  "profile": "strict",
  "platform": {
    "runtimeOs": "windows",
    "runtimeArch": "x86_64",
    "executionOs": "windows",
    "executionArch": "x86_64"
  },
  "engineVersion": "<provider-version>"
}
```

`backendKind` is stable and must not contain `beta` or `preview`; `maturity` describes product maturity. `backendRevision`, platform, and `engineVersion` are optional diagnostics and do not participate in the v1 public availability result. Windows Docker Linux containers and Linux Docker both use `backendKind: "docker"`; diagnostics can distinguish the topology when needed.

`profile` exists only where a backend needs it: Docker uses `strict/coding/isolated`; Windows MXC/host execution uses the Workspace `executionMode` in v1 and does not require an image/profile. Public UI/CP must not treat `profile` as cross-backend security semantics.

- Runtime may track `declared` support and `probed` results internally, but public consumers read only final `available` and `reason`.
- Probe failure or unimplemented capability → explicit degradation or refusal; silent degradation is forbidden (evidence: Claude defaults to fail-open, i.e. allowing instead of blocking on failure; Landlock `BestEffort` silently filters; Codex on Windows silently downgrades `workspace-write` to read-only when its sandbox is disabled).
- Calling an undeclared capability → returns `UNSUPPORTED` with `reason`; callers branch **on capabilities, not backend names**.

## 4. Optional Capabilities

| Capability | Semantics |
|---|---|
| `session` | Durable session (multiple executions keeping process state): duplex stream + process lifetime + `reconnect` (connections necessarily die after snapshot/restore/rebuild; clients must reconnect) |
| `fs_transfer` | Upload/download; prefer workspace mount when available, transfer as fallback |
| `network(policy)` | Expressiveness tier: `none` / on-off / domain-or-IP lists / port-level |
| `snapshot_revert` | Dimensions are separate: **fs / memory / boot-template**; `in-place revert` (roll back the same environment) vs `clone-from-snapshot` (start a new environment from a snapshot) are distinct semantics |
| `pause_resume` | Must state what is retained: fs only (processes die) or fs+memory (processes continue) |
| `endpoint(port) -> URL` | Port to reachable URL; must declare **reachability scope** (local / host / public) |
| `pty` | Interactive terminal (execute semantics plus TTY, i.e. a terminal device) |
| `watch` | File/directory change events |

**Reserved names (no semantics, no implementation binding)**: `host_tools`, `display`, `gpu`, `identity`, `fs_view`, `checkpoint`. Reserved only to avoid future renames; do not pre-build mechanisms on them.

## 5. Cross-Backend Semantic Constraints

> Seven constraints the upper layers must know when replacing Docker with another backend (microVM / remote execution). Terms are explained at first occurrence.

1. **Separate workspace data from the execution entity**: workspace data (code and files) lives in a WorkspaceStorage root (an XH-managed directory or an explicitly selected and validated `host_directory`); the sandbox is a replaceable execution entity. Deleting or rebuilding a container, MXC instance, or host execution entity does not affect workspace data — `destroy` only removes the execution entity and never the workspace directory.
2. **Connections will drop; reconnection is required**: snapshot, pause/resume, and rebuild invalidate existing connections by backend design, not as failures: E2B interrupts all WebSocket/PTY/command streams on snapshot; Firecracker resets vsock (a virtual socket) on restore; gVisor peers receive `ECONNRESET` (the connection-reset error code) after restore. Long-lived channels (MCP bridges, event streams) must therefore reconnect and resume sessions; `session` treats `reconnect` as part of its definition and assumes no persistent connection.
3. **Snapshots are declared by dimension**: a snapshot must state its restore scope; never assume it is a full capture:
   - fs snapshot (filesystem): files remain, processes are lost (equivalent to a reboot);
   - memory snapshot: processes continue, but connections still drop (reconnect per item 2);
   - boot template: only a starting point, no runtime state.
   Backends differ (e.g., Runloop disk-only, E2B includes memory); callers expect exactly the declared dimension.
4. **Network policy is declared by expressiveness**: "can it reach the network" is not a boolean; granularity varies by backend:
   - network namespace (Linux network isolation unit): on/off only;
   - HTTP proxy: domain allowlists (XH's audit-proxy is this tier);
   - microVM: egress goes through a tunnel (a host-side forwarding channel) with its own granularity.
   The contract declares the expressiveness tier; callers choose accordingly.
5. **Workspace file access mode**: how files enter the sandbox is backend-defined; the contract only promises that workspace data is visible inside the sandbox and is not lost with the sandbox lifecycle. The three modes have distinct semantics:
   - mount (e.g., bind mount, virtiofs): host and sandbox share the same files, changes visible immediately (XH today);
   - sync: a copy is pushed in and synced back to workspace storage, with delay and conflict handling;
    - copy: one transfer in and out; simplest, slowest.
When the sandbox files and workspace storage diverge, workspace storage wins. `windows-host/unrestricted` is an explicit host execution mode, not a constrained sandbox; it uses the same WorkspaceStorage root but does not provide workspace-outside write protection.
6. **No implementation fields on the wire**: Runtime implementation fields (`pid`, `wrapperPid`, `policyPath`, `mxcTier`, ...) stay inside the runtime and local logs and **must not be passed through to the API**; CP/API views must filter internal and sensitive fields explicitly (through an allowlist, not by "remembering to delete").
7. **Runtime env is resolved above the execution layer; the backend receives explicit keys and values**:
   CP resolves the Job's effective env from the instance allowlist, the workspace declaration
   and the Job overrides, then sends it explicitly. An execution backend must never read the
   host environment to fill gaps.
   - The host path keeps `env_clear` + `INHERITED_ENV_KEYS` + allowlist; unauthorized keys fail
     before spawn.
   - MXC's `process.env` is replacement semantics; it must include the `SANDBOX_ENV_ALLOWLIST`
     startup keys and must not receive the whole host environment.
   - The Docker backend is frozen and currently ignores Job `env`; this contract does not treat
     it as supported.
   - `secretRefs` never enter Runtime; CP resolves them only immediately before Job start.
   - In v1 only the host path can resolve secretRefs while keeping values in process memory.
   - MXC's `policy.json` is a JSON file on disk; non-empty `secretRefs` fail closed on that path
     until a safe delivery and cleanup path exists.
   - No backend may write secret plaintext into `sandboxSpec`, `policy.json`, logs, API responses
     or audit records.

## 6. Long-Running stdio MCP: Three Tiers

> stdio (standard input/output pipes) is the default MCP transport for local processes.
> These server processes need the files and environment of the execution environment they live in.
> The current implementation selects a lane by `executionMode` (`mcp_session.rs`):
> `windows-host` / `windows-mxc` start a host child process; the `docker` lane is retired and fails
> explicitly instead of falling back to the host (D-1983).
> "Three tiers" below means the support level the contract defines for such long-running processes.

| Tier | Condition | Behavior |
|---|---|---|
| 1. session | Backend declares `session` | Host acts as the client and exchanges messages over the session's duplex stream; process lifetime is carried by the session |
| 2. per-call execute | Only `execute` | A new process per call (MCP itself carries no session state; the cost is cold start and no in-process state) |
| 3. Unsupported | Neither | Returns `UNSUPPORTED` (fail-closed; no silent rerouting) |

Status: the stdio MCP host-child carrier is live (`windows-host` / `windows-mxc`, `McpExecutionLane`).
The Docker `exec attach` lane is retired and is not a current product path.
Driven interactive PTY is a separate capability and is wired through the `terminal_*` face
(D-1985, `task-1726`): MXC `spawn_in_container_with_pty` on an IsolationSession sandbox.
The `mxc-sdk-isolation-session` Cargo feature is required; without it the face fails closed.
A one-shot execution must never pretend to be a long-lived terminal.

## 7. Docker Backend Status Map

| Contract item | Current implementation | Note |
|---|---|---|
| `execute` | per-request exec (`xihe-container-runtime --oneshot`) | Above the seam already |
| `ensure` / `destroy` | Container lifecycle + hydration rebuild; `WorkspaceManager`/`Registry` dual path | Convergence owned by the workspace lifecycle initiative |
| `session` | host-child session (`mcp_session.rs`, `windows-host` / `windows-mxc`); Docker lane retired | PTY is a separate IsolationSession face (`terminal_*`) |
| `endpoint(port)` | no published port (the former 39001 publish scheme is retired) | "Vestigial" |
| `network(policy)` | `network_mode` none/bridge + proxy env | Below-seam implementation |
| Snapshot/rollback | Not in the sandbox layer (belongs to the workspace file-change layer, owned by PLAN-0328) | Kept separate from the execution entity |
| Runtime env | Contract fixed (task-1663); host declaration/injection lands in task-1664; MXC in task-1665 | The frozen Docker path ignores env |

Current backend direction: PLAN-0379 owns `windows-mxc`, reported with `maturity: "experimental"`;
`windows-host/unrestricted` is an explicitly user-selected host-execution fallback and does not claim
workspace-outside write protection; `docker` remains the stable backend identity, while the Docker
volume/guard line is deferred by PLAN-0377/0380.
All three share `contractVersion: "v1"`; consumers branch on `available/reason` and execution mode,
while platform/provider versions remain diagnostics, not on backend-specific transport names.

MXC has two capabilities that must not be conflated (D-1984):

- `ProcessContainer` + `readwritePaths`/`readonlyPaths` is path-prefix authorization.
- `IsolationSession` provisions a separate Windows agent user and Windows session per run, rejects all
  `policy.filesystem` fields, and has no mapping to XH application principals.
- `ephemeralWorkspacePath` is a staging directory shared between the calling user and the sandbox agent
  user; the caller can reach every concurrent sandbox workspace, so a per-sandbox OS boundary is not a
  per-XH-member file boundary.
- Path/write conflict detection belongs to the agent/CP orchestration layer, not the sandbox.

`docker` is not retired but is **currently unavailable**: it remains the only execution backend for `managed_import` (backend identity kept, code not deleted), yet PLAN-0618 (user ruling, 2026-11-01) **freezes it completely** — product surface (create/execute/chat), test surface and defaults are frozen together, CP fails closed with `503/409 BACKEND_DISABLED`, and there is no silent fallback to the host. Unfreezing restores the previous behaviour (set `XIHE_WORKSPACE_DOCKER_BACKEND` and re-enable the frozen test group; see [DEV-018 (zh)](../zh-Hans/DEV-018-known-issues.md) "docker backend freeze scope"). See USER-001 §2.6 for the user-facing entry (creating direct-attach workspaces, mounting existing directories, MXC vs host capability/risk, and the non-convertibility of managed workspaces).

## 8. Change Rules

- The contract evolves by adding capabilities, never by introducing backend-name branches; once frozen, changes must be recorded as a supersede entry in the owning PLAN.
- New backends implement the contract plus `capabilities()`; consumers branch on capabilities and fail with `UNSUPPORTED` where support is missing.
