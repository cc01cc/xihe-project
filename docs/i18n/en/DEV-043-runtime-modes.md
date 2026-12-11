---
title: DEV-043 - Runtime Modes and Parallel Stacks
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 43
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-043: Runtime Modes and Parallel Stacks

This is the run-mode volume split from [DEV-002](DEV-002-developer-guide.md).
It covers daily development, detached stacks, a single CP on H2, parallel stacks,
and the packaged product.
Debugging is [DEV-044](DEV-044-fullstack-debugging.md); test entry points are
[DEV-045](DEV-045-test-entry-points.md); build and versioning are
[DEV-046](DEV-046-build-version-and-worktree.md).

## 1. Daily development: `mise run dev`

The normal path is the foreground task:

```powershell
mise run dev
mise run dev -- -Check
```

PostgreSQL starts in Docker; CP, Runtime and UI start natively in parallel.
Agent waits for CP readiness before it starts.
If CP never becomes ready, the task fails loudly and prints the CP log path instead of
starting Agent in a degraded state.
PostgreSQL binds loopback only and may use a blank password in dev; production still
requires a password.

`mise run dev` does not import configuration or create a provider connection by itself.
Run `mise run dev:import-config` when that is needed.
It does not treat `.env.dev` as application configuration.
`packages/xhkit/src/lib/stack-secrets.mts` generates or reads the per-stack secrets and
injects only the directional subset that each process consumes.
An explicit override must provide all four keys; a partial override is refused.
The retired `XIHE_CP_API_TOKEN` is never read.

Without an imported `llm-provider` profile, chat returns `503 LLM_NOT_CONFIGURED`.
Configuration import accepts plain JSON only.
A Session owns its root branch; chat requires an active SSE subscription first.
Access tokens use a short TTL, are not written to the database, and are refreshed through
the normal login flow.

Runtime's `XIHE_WORKSPACE_HOST_ROOT` is the process-level host storage root; workspace
paths derive from it.
`/health` is liveness only; `/ready` does not wait for every Sandbox to materialise.
A workspace is materialised lazily on its first operation.

### Build freshness

`health UP` does not mean the process is running the current commit.
Read `mise run dev:status` before restarting:

| Verdict | Action |
|---|---|
| `fresh` | May start or restart |
| `stale` or `missing` | Clean compile by default; use `--no-rebuild` only for a deliberate old-classes run |
| `dirty` | Treat as non-fresh |

CP build output is isolated by stack and commit.
Clean old slots with `node packages/xhkit/src/cli.mts dev cp-clean`; it is a dry run by
default and needs `-- --apply` to delete.
When an E2E run reuses an external stack, the runner asserts that the CP build commit
matches the expected commit and fails fast on a mismatch or unreadable build info.

Common daily commands:

| Command | Purpose |
|---|---|
| `mise run xihe -- --help` | List the operator CLI |
| `mise run dev:status` | Show build freshness and service health |
| `mise run dev:import-config` | Import non-secret configuration explicitly |
| `mise run dev:stop` | Stop PostgreSQL; stop native tasks with Ctrl+C first |
| `node packages/xhkit/src/cli.mts dev watch` | Health supervision and restart |
| `mise run dev:reset` | Dry run by default; a real reset backs up and rebuilds |
| `mise run reset-admin` | Reset the dev administrator password |

## 2. Detached full stack: `dev:stack`

`mise run dev` is a foreground task; its process tree is reaped when the terminal or
agent turn ends.
For a stack that survives the turn, use the supervisor:

```powershell
node packages/xhkit/src/dev-stack.mts start --stack 4 --with-pg
mise run dev:stack -- --stack 4 --with-pg
node packages/xhkit/src/dev-stack.mts status --stack 4
node packages/xhkit/src/dev-stack.mts stop --stack 4
node packages/xhkit/src/dev-stack.mts stop --stack 4 --with-pg
```

- `start` waits for HTTP readiness and exits 2 on timeout, pointing at
  `.xihe-stacks/<n>/logs/*.err.log`.
- Logs and pid records live under `.xihe-stacks/<n>/`; `--json` gives machine-readable output.
- `stop` kills only process trees recorded in the pid file and never kills by port blindly.
- Parallel worktrees must use different stacks because one stack owns one PostgreSQL
  database `xihe_<n>`.
- `--next` is not supported for xihe; use `--stack`.
- `start` resolves, persists and injects the dev administrator password itself, then
  upserts it into the database after all services are ready.

## 3. Single CP on H2

For CP logic that does not depend on PostgreSQL, a single CP can boot on in-memory H2
without Docker:

```powershell
$env:XIHE_CP_DATASOURCE_URL = 'jdbc:h2:mem:xihe;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1'
$env:XIHE_CP_DATASOURCE_DRIVER = 'org.h2.Driver'
$env:XIHE_CP_DATASOURCE_USERNAME = 'sa'
$env:XIHE_CP_DATASOURCE_PASSWORD = ''
$env:XIHE_CP_JPA_DIALECT = 'org.hibernate.dialect.H2Dialect'
$env:SPRING_FLYWAY_ENABLED = 'false'
$env:SPRING_JPA_HIBERNATE_DDL_AUTO = 'create-drop'
mvn -f packages/control-plane/pom.xml spring-boot:run
```

H2 is only for CP logic without PostgreSQL-specific features.
Tests that depend on JSONB or Flyway still use Testcontainers or a real PostgreSQL.

## 4. Parallel stacks

`XIHE_STACK_ID` (`stack-1`..`stack-8`, default `stack-1`) selects a stack.
The launcher derives ports, the PostgreSQL database, the sandbox container prefix and
the workspace/log/state roots from it; modules only read the derived `XIHE_*_PORT`
environment.
The 1263x values below are the stack-1 defaults.

| Stack | UI | CP | Agent | Runtime | PG |
|---|---|---|---|---|---|
| stack-1 | 12630 | 12631 | 12632 | 12633 | 12634 |
| stack-2 | 12640 | 12641 | 12642 | 12643 | 12644 |
| stack-3 / 4 | 12650 / 12660 blocks | same block | same block | same block | same block |
| stack-5..8 | 12700 / 12710 / 12730 / 12740 blocks | same block | same block | same block | same block |

```powershell
mise run dev:stack -- --stack 2
node packages/xhkit/src/stack-run.mts env-json --stack 2
```

- stack-1 keeps the legacy roots (`.xihe-workspaces`, `logs`, `.xihe-state`);
  stack 2 and above use `.xihe-stacks/<n>/{workspaces,logs,state}`.
- Each stack also has `.xihe-stacks/<n>/secrets.env` with the three directional
  service credentials and `XIHE_OPERATOR_TOKEN`.
  CP, Agent and Runtime receive only their own directional subset.
- Start stacks on demand; do not keep two resident stacks for routine work.
  Parallel development still uses the four resident module branches.
- An unknown or unregistered stack id fails at startup and never falls back to stack-1.
- `mise run dev:stop` and `mise run dev:reset` touch only the current stack.
- Port defaults come from `packages/xhkit/src/lib/stack-ports.mts`; the ONE-side
  `scripts/ports.mjs` is only a mirror and must change in the same batch.
  `node packages/xhkit/src/cli.mts gate run check:ports` verifies both sides and fails closed when the mirror is missing.
- E2E uses its own build target and does not require stopping dev stacks.

The cargo target family is documented in
[DEV-046](DEV-046-build-version-and-worktree.md).
`CARGO_TARGET_DIR` outranks `XH_CARGO_TARGET_ROOT`; non-default stacks derive their own
target so two stacks cannot overwrite one executable.

## 5. Packaged product

The packaged path is for "double-click the installer, services start, browser opens
localhost"; daily development stays on `mise run dev`.

```powershell
node packages/pkg/launcher.mjs start --install <install-dir>
node packages/pkg/launcher.mjs status --stack 1 --json
node packages/pkg/launcher.mjs stop
node packages/pkg/build-installer.mjs
```

The start order is the contract: PostgreSQL accepts TCP, CP
`/actuator/health` returns 200, Agent starts, Runtime starts, then UI serves the same
origin.
Every step uses a readiness probe with an explicit timeout; fixed sleeps are forbidden.

There are two launchers with different jobs:

- `packages/pkg/launcher.mjs` is the dev/smoke supervisor.
  It does no first-run work; an uninitialised data directory fails explicitly.
- The bundled Java launcher owns the product first run: extract PostgreSQL, `initdb`,
  generate secrets, choose the data root, bootstrap JDBC and open the browser.

Build artifacts land only under `.tmp/pkg/` and are never committed.
On a dev machine `launcher.mjs status` reports the `mise run dev` listeners as
`foreignListeners` and returns `ok:false`; that is the correct answer, not a failure.

For a second package instance, isolate the five ports in `app/ports.json`, the
`LOCALAPPDATA` data root and the install directory.
The payload may be junction-shared read-only.
Windows PostgreSQL has no `SO_REUSEADDR`, so use a clean port range that has not just
failed.

Known limitations:

- The NSIS `Setup.exe` shell is not verified on this host; the usable path is the stage
  plus the Java launcher.
- The launcher still hardcodes stack-1 and `xihe_1`; separate data roots keep instances
  isolated, but proper multi-stack packaging needs the launcher to read the stack id.
- `status` may print "stack is up" while exiting 1; judge liveness by the text.

## 6. Frozen Docker Compose

Full-service Docker Compose and the Docker workspace backend are frozen.
Only the PostgreSQL container remains in daily use.
Workspace, MCP and screenshot verification must run on the host path.
A Compose failure must never be attributed to host v1.
