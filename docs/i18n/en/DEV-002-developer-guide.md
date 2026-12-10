---
title: DEV-002 - Developer Setup and Guide
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 2
status: active
created: 2026-05-28
updated: 2026-12-11
---

# Developer Guide — xihe Agent Platform

Related documents:
- [DEV-001 System Architecture](DEV-001-system-architecture.md)
- [USER-001 User Guide](USER-001-user-guide.md)

This page covers repository layout, installation and the first-boot environment.
Run modes are [DEV-043](DEV-043-runtime-modes.md); debugging is
[DEV-044](DEV-044-fullstack-debugging.md); test entry points are
[DEV-045](DEV-045-test-entry-points.md); build and versioning are
[DEV-046](DEV-046-build-version-and-worktree.md).
Configuration fields are in DEV-003; logging is DEV-004.
Only current commands, criteria and boundaries stay here; measured readings and incident
history live in the evidence store.

## 1. Project Structure

The tree below shows the current reference assembly. Module boundaries are defined
by `spec/`, not by these implementation directories. The Go and MoonBit control-plane
directories are alternate CP research tracks, not extra system modules.

```text
xihe/
├── packages/
│   ├── ui/                    # Vue 3 + Vite + Tailwind CSS + reka-ui
│   │   ├── src/
│   │   │   ├── components/    # Sidebar / Chat / Multimodal / Settings
│   │   │   ├── composables/   # SSE / Theme / API / LangChain adapter
│   │   │   ├── stores/        # Pinia: session / chat / settings / agent
│   │   │   ├── views/         # Settings pages
│   │   │   ├── router/        # Vue Router
│   │   │   ├── i18n/          # Internationalization (zh-Hans / en)
│   │   │   ├── styles/        # HSL CSS variables / Tailwind v4
│   │   │   ├── mocks/         # MSW test mocks
│   │   │   └── types/         # TypeScript type definitions
│   │   ├── e2e/               # Playwright E2E tests
│   │   └── vitest.config.ts
│   ├── control-plane/         # CP reference implementation: Java + Spring Boot
│   │   └── src/
│   │       ├── main/java/.../cp/
│   │       │   ├── auth/      # JWT authentication (login/register/refresh)
│   │       │   ├── chat/      # SSE streaming chat
│   │       │   ├── config/    # Security / Jackson / TenantContext
│   │       │   ├── entity/    # JPA entities
│   │       │   ├── repository/# JPA repositories
│   │       │   ├── mcp/       # MCP reverse proxy
│   │       │   └── audit/     # Audit logging
│   │       └── resources/
│   │           └── db/migration/  # Flyway migrations
│   ├── control-plane-go/      # Go CP research track (partial HTTP/auth/event/trigger)
│   ├── control-plane-moonbit/ # MoonBit CP research track (partial HTTP/JWT/conformance)
│   ├── agent/                 # Python + LangChain + LangGraph
│   │   └── src/xihe_agent/
│   │       ├── adapters/      # SSE adapter / MCP client / approval tools
│   │       ├── agent/         # Executor / Prompts
│       │       └── llm/           # LLM abstraction (ApiChatModel + ApiSender per apiType)
│   └── runtime/               # Rust + rmcp + Tokio + Axum
│       └── src/
│           ├── main.rs        # rmcp MCP server + Axum router
│           ├── executor.rs    # WorkspaceExecutionRouter (docker / windows-mxc / windows-host)
│           ├── backend.rs     # SandboxBackend seam + capability snapshot
│           ├── mcp_session.rs # long-lived stdio sessions (exec attach)
│           ├── fs.rs          # File operations (ignore/walkdir/globset)
│           ├── sandbox.rs     # Docker sandbox (bollard)
│           └── error.rs       # Error types
├── docs/
│   └── i18n/
│       └── en/
│           ├── DEV-001-system-architecture.md
│           ├── DEV-002-developer-guide.md
│           ├── DEV-004-logging.md
│           ├── DEV-011-ui-checklist.md
│           ├── DEV-016-mcp-architecture.md
│           ├── DEV-020-e2e-test-strategy.md
│           ├── DEV-021-integration-test-strategy.md
│           ├── DEV-022-unit-test-strategy.md
│           ├── DEV-030-documentation-layout-and-frontmatter.md
│           └── USER-001-user-guide.md
├── internal/
│   └── SPRINTS/                      # Sprint design documents
├── scripts/                          # Development helper scripts
├── postgres-init/                    # Docker PostgreSQL initialization
└── docker/                           # Container image builds
    └── images/workspace/             # xihe/workspace container image
```

**Architecture design — protocol notes (SSOT: `DEV-001` §1.5, `DEV-016`, `DEV-004` §6.3)**

**Communication protocol**

- UI ↔ CP: HTTP + SSE, for chat message streaming
- Agent ↔ CP: HTTP + SSE, for Agent streaming responses
- CP ↔ Runtime: a per-request Runtime executor boundary for tool invocation; the tracked executor owns process readiness and health probing. The boundary is backend-agnostic — the same HTTP call dispatches to `docker` / `windows-mxc` / `windows-host` inside Runtime by `ExecutionSpec.executionMode` (see DEV-001 §1.3).

**MCP reverse proxy**

CP acts as an HTTP reverse proxy without depending on any MCP SDK:

```text
Agent → POST /mcp → CP (JSON parsing + permission check + request rewriting) → Runtime
```

See `internal/SPRINTS/SPRINT-001-cs-agent-mvp/DESIGN-007-mcp-gateway-reverse-proxy.md`

**Tool name namespace**

CP adds prefix during tools/list and removes prefix during tools/call:

- Runtime returns: `read_file`
- CP returns to Agent: `runtime__read_file`
- Agent calls: `runtime__read_file`
- CP removes prefix and forwards: `read_file` → Runtime

See `internal/SPRINTS/SPRINT-001-cs-agent-mvp/DESIGN-009-tool-namespace.md`

**SSE event protocol**

UI ↔ CP communicates through SSE with 7 event types:

| Event | Direction | Description |
|-------|-----------|-------------|
| `token` | CP→UI | LLM output token |
| `tool_call` | CP→UI | Tool execution started |
| `tool_result` | CP→UI | Tool execution result |
| `approval_request` | CP→UI | Request user confirmation |
| `status` | CP→UI | Agent status change |
| `error` | CP→UI | Error message |
| `done` | CP→UI | Completion (with token statistics) |

LangChain events are automatically mapped through the SSE adapter layer (`packages/agent/src/xihe_agent/adapters/sse_adapter.py`).

## 2. Development Environment

**Prerequisites**

Using `mise` in the root directory is recommended for toolchain management and cross-module commands:

```bash
mise install
```

If the current shell hasn't executed `mise activate`, root tasks are recommended to use `mise run ...` format. `task` / `Taskfile.yml` have been removed; `mise run ...` is the only entry point.

> **This repository runs from a single clone** — no parent ONE workspace required. `mise run check:standalone` exports a parent-less copy and verifies `stack-run` / `dev check` do not need the one root. Port defaults are **sourced from this repository** (`packages/xhkit/src/lib/stack-ports.mts`); the ONE-side `scripts/ports.mjs` is only a mirror for orchestration (see [DEV-043](DEV-043-runtime-modes.md)).

```bash
node --version  # v22+
pnpm --version  # v10+

# Python (Agent)
python --version  # 3.12+
uv --version

# Java (CP)
java --version   # 25+
mvn --version    # 3.8+ (system) / 3.9.x via mise

# Rust (Runtime)
rustc --version  # 1.97.1+
cargo --version  # 1.97.1+
```

**Install dependencies**

Running directly from the root directory is recommended:

```bash
mise run setup
# .env / .env.dev / .env.test / .env.prod are committed with non-secret placeholders — do not copy or overwrite them.
# Put machine-specific overrides (ports/DB/JWT/workspace root) in the gitignored .env.local.
```

The root directory now uses `XIHE_ENV` to select environment files:

- `XIHE_ENV=dev`: Sequentially loads `.env`, `.env.dev`, `.env.local`, `.env.dev.local`
- `XIHE_ENV=test`: Sequentially loads `.env`, `.env.test`, `.env.local`, `.env.test.local`
- `XIHE_ENV_FILE=/path/to/file`: Explicitly specify a single env file

`mise run dev:*` uses `XIHE_ENV=dev` by default.
If the merged result of these files contains `XIHE_DEEPSEEK_API_KEY` and `XIHE_LLM_PROVIDER` is not explicitly set, the Agent automatically switches to `deepseek`; if no key is present, falls back to `mock`.

> **Checkpoint storage**: `XIHE_CHECKPOINT_STORAGE=git|dual|self`, **default `git`**; `self` must be set explicitly and requires `XIHE_ENV=dev|staging` plus `XIHE_CHECKPOINT_SELF_ACK=1` (an installed image must not pre-set `self`). `XIHE_CHECKPOINT_STORE_PATH` points at a dedicated directory outside the workspace (default `<hostRoot>/.xihe-store`). Under `self`, **the store is the primary path and the git shadow is a best-effort backup**: a missing git only degrades the backup (WARN + `shadowBackupFailures`) and never blocks capture/startup, so **the self lane no longer treats git as a hard prerequisite** (git mode, `dual`, and the `Opaque`/`Reject` policies still need it). Migration and rollback notes live in the internal evidence store.

Equivalent module-level commands:

```bash
# UI
cd packages/ui && pnpm install

# Agent
cd packages/agent && uv sync --all-extras

# CP
cd packages/control-plane && mvn dependency:resolve

# Runtime
cd packages/runtime && cargo fetch
```

**Root directory tasks**

> Dev hot-loop policy (dev channel "edit → see effect ≤30 s", verification channel keeps per-sha build roots, two prohibitions) lives in the ONE workspace: `internal/A03-xihe/docs/archive/deprecated/dev-hot-loop.md` — a cross-repo historical path, not part of this repo's body.

```bash
mise run dev:ui
mise run build:ui
mise run build:runtime
mise run dev:agent
mise run dev:cp
mise run dev:runtime
```

Test entry points, gate wiring and evidence commands live in
[DEV-045](DEV-045-test-entry-points.md); do not duplicate their measured counts here.

If you prefer not to use root tasks, you can enter the module directory and execute manually; however, the root `.env` and corresponding profile env files will not be automatically loaded — you need to export environment variables yourself.

The root directory no longer uses pnpm workspace. `packages/ui/` is itself the pnpm root: it owns `pnpm-workspace.yaml`, the pnpm security policies (cooldown, build-script whitelist, overrides, patches) and the single lock file. Because it is a workspace root, pnpm commands run under `packages/ui/` must NOT pass `--ignore-workspace` — that flag is install-only and does not apply to `run`, and it would skip the package's own workspace policy. You can also use the root `mise run *` tasks, which are already wired to the UI root.

### 2.1 First-boot administrator


CP defaults to `cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false}`, so a fresh install has an empty `users` table, `GET /api/v1/auth/bootstrap-status` returns `{"initialized": false}`, and the UI sends the first user to `/onboarding` where the first registered account carries the admin duty (user ruling: keep first-run account creation). To get a ready-made `admin@xihe.local` for dev/test/demo, export `XIHE_SEED_ADMIN=true` plus `XIHE_DEV_ADMIN_PASSWORD` **before starting the stack**; seed insert is idempotent (`findByEmail` reuses an existing row and never overwrites the password), so a restart never creates a second account. Supersede (current behavior): the generated-password branch no longer prints the value (logs are a permanent-retention surface) — it only points at `mise run reset-admin`, and `DataSeeder` writes no persistent file, so "an account exists but nobody knows the password" **does happen** and the remedy is `mise run reset-admin` (an accepted cost, not a malfunction). `mise run reset-admin` is **not** a substitute for the switch: it only UPDATEs and exits 3 when the row is missing. The packaged launcher below opts in for you.

### 2.2 Model defaults and configuration management

**Architecture overview**

CP ConfigService is the unified configuration management entry point, using a two-layer model:

| Layer | Purpose | Modification Method |
|-------|---------|---------------------|
| **Environment Variables** | Pre-runtime fixed (port/DB/JWT) | `.env.dev` (committed baseline; personal overrides in gitignored `.env.local`) |
| **ConfigService** | Runtime modifiable (API key/model/logging) | UI Settings / `PUT /config/admin/{domain}` / `POST /config/import` |

**Priority**: ConfigService values override environment variable keys with the same name.

**Phase 3 Changes**:
- `XIHE_LOAD_DOTENV=0` — Modules no longer read application-layer configuration from `.env`/`.env.dev`
- All application-layer configuration (LLM provider, API key, model, log level, embedding, etc.) managed through CP ConfigService
- Only bootstrap variables retained for infrastructure startup (`XIHE_CP_URL`, the directional service tokens,
  `XIHE_RUNTIME_HOST/PORT`, `XIHE_DATASOURCE_*`, etc.)

**Configuration methods**

**Method A: CP API** (runtime modification, takes effect immediately)

```bash
# Set admin-level configuration (the default identity is the whole profile unit)
curl -X PUT http://localhost:8080/config/admin/llm-provider \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"profile": {"providerId": "deepseek", "connectionKey": "default", "model": "deepseek-flash"}}'

# Read current effective configuration
curl http://localhost:8080/config/llm-provider \
  -H "Authorization: Bearer $TOKEN"
```

Provider API keys are not ConfigService values. Manage them through the Provider Connection commands below; `config import` accepts non-secret settings only.

**Method B: Explicit JSONC Import** (for non-secret settings)

```bash
# Import configuration to admin layer (canonical path: /api/v1/config/import)
curl -X POST http://localhost:12631/api/v1/config/import \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d @config.import.local.jsonc
```

`mise run dev` does **not** import config or create/update Provider Connections. After CP is ready, explicitly run `mise run dev:import-config` (or `mise run xihe -- config import <file>`) for non-secret JSONC settings. The one-off full-Docker Compose entrypoint **is retired (2026-10-07: only PostgreSQL remains in Docker; services run on host) and is no longer defined in mise.toml**; it remains historical reference only. The freeze covers service containerization and image builds only; workspace execution backends are unchanged: `managed_import` still allows `docker` only, and `direct_attach` still allows `windows-mxc`/`windows-host` (see DEV-031).

JSONC supports comments and trailing commas; you can directly copy MCP configuration snippets from Claude Desktop / Cursor.

**Development workflow**

1. **`cp config.import.example.jsonc config.import.local.jsonc`** — Fill in non-secret settings only (PowerShell: `Copy-Item`); API keys belong in Provider Connections, not JSONC.
2. **`mise run dev`** — Start the daily host stack; config import remains separate.
3. **`mise run dev:import-config`** — Explicitly import local non-secret config after CP is ready.
4. **`mise run xihe -- provider add xiaomi --scope USER --label xh-local --api-key-env XIHE_XIAOMI_API_KEY`** — Create or reuse and verify a local provider connection.
5. **`mise run test:e2e:host:real -- e2e/real/real-tool-roundtrip.spec.ts --route openai-compat`** — Run one real MiMo host test; requires `XIHE_E2E_REAL_XIAOMI_KEY`.

**Host-stack bootstrap and scripted-path notes (2026-10-18):**

- **`mise run dev` does not load `.env.dev` as application config**: the three directional service credentials
  and the per-stack operator credential are generated or read from `.xihe-stacks/<n>/secrets.env` by
  `packages/xhkit/src/lib/stack-secrets.mts`, and each target receives only its own direction.
  Explicit overrides must supply all four keys; partial overrides are refused, and the retired
  `XIHE_CP_API_TOKEN` is never read. For automation, launch each service as a tracked background process
  and probe readiness on ports 12631/12632/12633. Module auth and keys: see
  [DEV-024](DEV-024-authentication-matrix.md).
- **Runtime target guard**: before starting services, `mise run dev` runs `mise run check:runtime-target`; the watch level only prints, while the FORCE line blocks startup. The script also prints one line `default-stack runtime binary: … classification=present|migrated-away|unverifiable` (JSON field `runtimeBinary`): **a missing binary is a legal post-migration state** (`migrated-away` = a root is configured but that root has no `main/debug/xihe-runtime.exe` yet, back on the next build/restart; `unverifiable` = no root configured and no binary at any known root). It is **informational only and never changes `verdict` or the exit code** — the check must not report a failure for something that was legitimately moved away.
- **LLM readiness prerequisite**: without an imported `llm-provider` profile the Agent reports `llmReady=missing_credentials` and `POST /api/v1/chat` returns 503 `LLM_NOT_CONFIGURED`; `POST /api/v1/config/import?layer=instance` accepts **plain JSON only** (strip the line comments from `config.import.local.jsonc`, or just use the CLI above).
- **Scripted path, three points**: a new session already owns a root branch (`POST /sessions/{id}/branches` is fork semantics requiring `sourceBranchId` + `anchorMessageId` — reuse the root branch instead); `POST /api/v1/chat` requires an active SSE subscription for the session first (otherwise 409 `SSE_SUBSCRIPTION_REQUIRED`); Bearer tokens are short-lived, so keep the `reset-admin` → `login` token in a temp file and refresh it per batch (never in the repo).

The CLI is an operator entry point. It calls CP's authenticated HTTP API for Provider Connections; Agent execution continues to use its own lease/protocol path. The real E2E key is injected directly into the isolated Agent process and does not test a Provider Connection lease.

`--api-key-env` reads a variable already present in the CLI process. An interactive terminal prompts without echo when needed; non-interactive tasks must inject the environment variable. The CLI entry point **fills missing keys** from the `.env` → `.env.$XIHE_ENV` → `.env.local` chain (`loadEnvFileChain`; an existing OS env value is never overwritten by a file); secrets are still read only from env or a TTY, never from argv, logs, or reports.

`real-tool-roundtrip` may send up to two model prompts and can incur provider charges. Playwright retries are disabled for this command; decide manually whether to rerun after a failure.

6. **Runtime debugging** — `PUT /api/v1/config/admin/{domain}` or UI settings page modification, takes effect immediately

**Configuration clients**

Each module accesses CP ConfigService through local clients:

| Module | Client File | Behavior |
|--------|-------------|----------|
| **Control Plane** | `ConfigService.java` | Built-in `@Service`, exposes CRUD API externally, PG persistence |
| **Agent** | `xihe_agent/config_client.py` | Fetches admin+system cache at startup, provides `get(key, default)` interface |
| **Runtime** | `src/config_client.rs` | Fetches and periodically refreshes at startup, provides `get(key)` interface |

## 3. Runtime, debugging, testing and delivery

The former sections 3-8 moved to focused volumes; this page stays the setup and index.

| Former section | New home |
|---|---|
| §3 Runtime Modes | [DEV-043](DEV-043-runtime-modes.md) |
| §4 Full-stack debugging | [DEV-044](DEV-044-fullstack-debugging.md) |
| §5 Test entry points | [DEV-045](DEV-045-test-entry-points.md) |
| §6 Rust build cache, §7 version bump, §8 commit/worktree/data | [DEV-046](DEV-046-build-version-and-worktree.md) |

A reference to DEV-002 §5 therefore lands here and resolves to DEV-045; prefer the direct link in new text.
