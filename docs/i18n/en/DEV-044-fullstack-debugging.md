---
title: DEV-044 - Full-stack Debugging
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 44
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-044: Full-stack Debugging

This is the debugging volume split from [DEV-002](DEV-002-developer-guide.md).
It covers logs, the shortest real chat chain, the one-shot verifier, stack leases
the dev administrator password, and the springdoc debug surface.
Run modes are [DEV-043](DEV-043-runtime-modes.md); tests are
[DEV-045](DEV-045-test-entry-points.md).

## 1. Logs and levels

Each `mise run dev:*` task writes to the repo-root `logs/` directory:

- `logs/ui.log`
- `logs/agent.log`
- `logs/cp.log`
- `logs/runtime.log`

Log level precedence, highest first:

1. `XIHE_RUNTIME_LOG_FILTER`
2. Module-specific `XIHE_LOG_LEVEL_UI` / `XIHE_LOG_LEVEL_AGENT` /
   `XIHE_LOG_LEVEL_CP` / `XIHE_LOG_LEVEL_RUNTIME`
3. Global `XIHE_LOG_LEVEL`

Vite supports only `info | warn | error | silent`; `debug` or `trace` for UI falls back
to `info`.
Set `XIHE_LOG_DIR` to change the directory.
File logging is disabled only by `XIHE_LOG_TO_FILE=0`.
`mise run clean` clears file logs and build artifacts permanently; confirm that nothing
still uses them first.

```powershell
cd packages/control-plane
$env:XIHE_LOG_LEVEL_CP = 'DEBUG'
mvn spring-boot:run
```

```powershell
$env:XIHE_RUNTIME_LOG_FILTER = 'xihe_runtime=debug,rmcp=info'
cd packages/runtime
cargo run
```

Chat requests go through `ApiChatModel` + `ApiSender` per apiType: the request body is
rendered from the request template and sent over httpx directly, with no SDK
reconstruction or automatic retry.
`litellm` remains only for summarise, embedding, tokenizer and the price/window map.
Provider switching happens in the UI settings page or through environment variables.

## 2. Shortest real chat chain

Walk the chain in order to separate authentication, workspace, session and streaming
failures:

1. `POST /api/v1/auth/login` and take `accessToken`.
2. `GET /api/v1/auth/me` and take the current workspace.
3. `GET /api/v1/workspaces/{id}/agents` and choose a principal.
4. `POST /api/v1/sessions` with `agentPrincipalId`.
5. `GET /api/v1/sessions/{id}/branches` and take the root branch.
6. Keep `GET /api/v1/events?sessionId=` open as the SSE subscription.
7. `POST /api/v1/chat` with session, branch and content; token and done events arrive
   over SSE.

Common failure map:

| Symptom | Check |
|---|---|
| 404 | Public routes use `/api/v1`; service-to-service uses `/internal/v1` |
| SSE 401 | Log in again; do not retry in a loop after the UI clears the token |
| `409 SSE_SUBSCRIPTION_REQUIRED` | Open the SSE subscription before sending chat |
| SSE closes after `done` | Only disconnect, session deletion or an unwritable stream should complete it |
| First token stalls | Hint tokens append; the no-hint path replaces parser output |
| Secret in logs | Check `litellm.suppress_debug_info` and the redactors in `DEV-004 §6.3` (the old `scan-log-secrets` gate is gone: it only scanned git-tracked `logs/`) |

## 3. One-shot verification

```powershell
$env:XIHE_VERIFY_PASSWORD = '<admin-password>'
mise run xihe -- verify --stack 2 --email admin@xihe.local --workspace <wsId> --yes
```

`--stack`, `--email` and `--workspace` are required; the CLI never falls back to the
workspace from the login response.
`--yes` only confirms the prompt and never replaces a target flag.
The password comes from `XIHE_VERIFY_PASSWORD`, then `XIHE_DEV_ADMIN_PASSWORD`, then a
no-echo TTY prompt; a missing password exits 2 and the token is never echoed.

Tier A must pass: CP health, login, workspace access, principal, session and branch
messages, SSE, model list and Agent health.
Tier B requires chat acceptance and a returned `runId`.
Exit codes: `0` success, `1` failure, `2` missing target or credentials, `4` tier B
precondition missing, `5` run wait timeout.

The verifier creates an Agent principal when needed, a session, and a chat run, and it
really calls the model provider.
Use an isolated stack and a test workspace.
On completion or failure it closes SSE and deletes the session it created; a principal
created by the run is retained and reported.
Diagnostics print whitelisted status fields only.

Tier B needs a published API-request-template triple and a `READY` chat provider
connection.
The CLI resolves both; a missing template reports `VERIFY_TEMPLATE_MISSING` and a
missing connection reports `VERIFY_CONNECTION_MISSING`, both with actionable guidance.

## 4. `mise run dev` vs `dev:stack`: leases

| Entry | Foreground/background | Writes a lease | Use |
|---|---|---|---|
| `mise run dev` | Foreground | No | Daily development; dies with the terminal |
| `dev:stack` | Detached | Yes | Survives the turn; E2E and parallel work |

After a `mise run dev` session, a leftover pid record may point at a dead pid.
That is not a fault; `mise run dev:stop` reclaims the recorded process trees for the
current slot.

`--stack` has two meanings:

- `scripts/stack-run.mts --stack 1` takes a stack number and writes `.xihe-stacks/1/`.
- `scripts/cp-build-clean.mts --stack stack-1` takes a directory name; passing `1`
  silently does nothing and exits 0.

### Lease contract

`.xihe-stacks/<n>/lease.json` records who started a stack.
The direction of trust is one-way: facts beat intent.
A lease field matters only after pids, ports, PostgreSQL and the heartbeat verify it.

- Exit `0`: healthy, or `status --all` found no non-healthy stack.
- Exit `1`: a hard problem, a `gc` candidate, or residual ports/pid records after
  `stop`.
- Exit `2`: argument or environment error, including an unknown option or stack id.
- `ok = factsOk && checks.allOk`.
- A dead pid incarnation, a port that is not listening, or a declared/actual mismatch
  blocks `healthy`.
- `cp-version-mismatch` and `lease-cold` are informational and do not change the verdict.
- `heartbeatAt` is the last time every fact was green, not process uptime; `status`
  refreshes it only after a successful verification.
- `version: 2` is compared strictly; a future v3 must migrate the read side in the same
  batch.

The port space is global while the lease space is per checkout.
A live stack started by another checkout can look like a ghost here.
`gc --dry-run` reports `serving` and `ownTrace`; confirm ownership before stopping
anything, and run `stop` in the owning checkout.

## 5. Dev administrator password

Source precedence, highest first:

1. Explicit OS environment `XIHE_DEV_ADMIN_PASSWORD`; never persisted.
2. `.local/dev/admin-password` (directory `0700`, file `0600`); the persisted truth.
3. The `.env` chain, used only as the first seed when no persisted file exists.
4. Generate 24 bytes of base64url and persist it.

`mise run dev` writes the value into the child environment before spawning anything
so CP `DataSeeder` seeds `admin@xihe.local` with it on an empty database.
After all services pass readiness, it reuses the reset-admin entry point for an UPDATE;
`DataSeeder` creates but never updates.

Logs print only `source`, `file` and `persisted`, never the value, its length or a hash.
The value reaches the entry point through the child environment, not argv.

The `.env` chain is seed-only: once a persisted file exists, editing `.env.local` no
longer takes effect.
Rotate with `mise run reset-admin`, which writes the same value back to the persisted
file.
Calling `scripts/reset-admin.ps1` directly does not write back by default.

If a bare CP boot has `XIHE_SEED_ADMIN=true` but no password, `DataSeeder` generates a
random value and no channel discloses it.
Run `mise run reset-admin` before logging in.
If the account row does not exist, create it first by restarting CP with
`XIHE_SEED_ADMIN=true` and `XIHE_DEV_ADMIN_PASSWORD`, then reset.

Clearing development data is irreversible:
`mise run dev:reset` is a dry run by default, and `mise run clean` does not use the
recycle bin.
State the target stack and database identity before dropping anything.

## 6. springdoc debug surfaces

`spec/protocol/http/openapi.yaml` is the single source of truth for the wire contract.
CP `/v3/api-docs` and Swagger UI are debug artifacts, not the contract, and are off by
default (`XIHE_SPRINGDOC_ENABLED=false`).

```powershell
$env:XIHE_SPRINGDOC_ENABLED = 'true'
mise run dev
```

| Path | Off | On |
|---|---|---|
| `/v3/api-docs` | 404 | 200 |
| `/v3/api-docs.yaml` | 404 | 200 |
| `/swagger-ui/index.html` | 404 | 200 |
| `/swagger-ui.html` | 404 | 302 |

The `dev`, `e2e` and `test` profiles enable it automatically; the default profile used
by `mise run dev` does not.
springdoc under-reports routes compared with the live mapping and does not include
`/internal/**`.
Never use it as a contract denominator; reconciliation goes through
`RouteContractParityTest`.
