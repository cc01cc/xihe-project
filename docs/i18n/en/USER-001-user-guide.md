---
title: USER-001 - User Guide
category: guide
lang: en
sidebar_group: "User Guide"
status: active
created: 2026-05-28
updated: 2026-12-11
---

# User Guide — xihe Agent Platform

## 1. Quick Start

### 1.1. System Requirements

- Docker Desktop (or Docker Engine)
- Node.js 22+ (UI frontend)
- `mise` installation recommended

### 1.2. Installation

```bash
mise install
mise run setup
# .env.dev and friends are committed — do not copy or overwrite them.
# Put personal keys in the gitignored .env.local.
```

### 1.3. Startup

```bash
# One-click startup (recommended)
mise run dev
```

`mise run dev` will:
1. Start PostgreSQL in Docker and CP / Agent / Runtime as native processes
2. Wait for CP health check to pass
3. Start UI on host (Vite dev server)

Open browser at `http://localhost:12630`.

### 1.4. Registration and Login

First-time use requires account registration:
1. Open `http://localhost:12630`
2. Click "Register"
3. Fill in email, password (≥8 characters), name; optionally a **username** (must start with a lowercase letter, lowercase letters/digits only, ≤32 characters) — leave it blank and a unique default is derived from the email
4. After login, automatically redirects to chat interface

The login field accepts either value: enter the registered email or the username (PLAN-0565).

### 1.5. Testing

```bash
mise run validate       # All unit tests
mise run validate:full  # validate + test:runtime + test:integration (no E2E)
```

## 2. Feature Usage

### 2.1. Chat

1. Click "+" in the sidebar to create a new session (navigating to `/chat/:sessionId` automatically opens a session-scoped persistent SSE: `GET /api/v1/events?sessionId=`).
2. Enter a message in the input box, press Enter or click Send. A session can generate up to 2 replies concurrently by default (`CHAT_IN_PROGRESS` only when that limit is reached); if you see “a chat run is already active”, wait for one of the replies to finish.
3. Agent replies via SSE streaming: `token` increments are appended to the assistant bubble incrementally (separate `text`/`reasoning` parts), tool calls appear as collapsible cards.
4. After the first reply finishes, the SSE stays open — you can send the next message **without refreshing** and still get incremental `token`s. `done` ends the turn only, not the session SSE.
5. If the connection drops due to network jitter, the UI automatically reconnects with 250ms→5s backoff and shows “recovering”; after reconnect it reloads the canonical content.

**TO/CC and default recipients**

- When TO is omitted (the recipient chips were not touched), CP applies the Session default TO set; in a fresh
  install that is `Lead`, so sending directly creates an Agent Run.
- An explicitly cleared TO (`toParticipantIds: []`) stores the message only and returns
  `status=message_only`, `runId=null`; it never deletes or rewrites the Session default TO.
- Every AGENT TO target gets its own Run. CC and HUMAN TO targets are notified only and do not produce an Agent reply.
- A successful Agent send writes this turn's effective TO as the next default; a message-only send does not update it.
- The workspace template is under Settings → Agent config → Default participants. It affects only sessions created
  afterwards, not existing sessions.

When sending fails, the input remains in the composer. A failure before a run is created is not added to history and leaves no empty assistant bubble; deterministic failures can be retried. If the provider may already have executed when the connection drops, the run is marked `ambiguous`; the system does not retry automatically, and a confirmed retry uses a new run.

**Consecutive & streaming verification (PLAN-230)**: Real long replies should produce multiple `token` events with several visible growths before `done`; a single-shot appearance means the single-token fallback (provider without streaming). Inspect `Network → events` for `token`/`done` counts.

### 2.2. Multimodal

| Feature | Operation | Description |
|---------|-----------|-------------|
| **Image Upload** | Drag and drop / click to select | Auto Canvas compression ≤1920px |
| **Screenshot** | Click screenshot button | Screen Capture API |
| **Voice Input** | Click microphone button | Browser Web Speech API |
| **Voice Output** | AI reply read-aloud | Browser TTS |
| **PDF** | Drag and drop upload | pdfjs-dist preview + text extraction |

### 2.3. MCP Tools

Agent can invoke Runtime tools through MCP reverse proxy:

| Tool | Description | Example |
|------|-------------|---------|
| `read_file` | Read file | "Read /tmp/test.txt" |
| `write_file` | Write file | "Write /tmp/output.txt with content hello" |
| `list_directory` | List directory | "List /tmp directory contents" |
| `glob` | File matching | "Find all .py files" |
| `grep` | Text search | "Search for files containing TODO" |
| `execute_command` | Execute command | "Run ls -la" |

### 2.4. Agent Approval

When Agent needs to perform high-risk operations, an approval window pops up:
- **Approve**: Allow Agent to continue
- **Reject**: Block the operation

### 2.5. Settings

Click the settings icon at the bottom of the sidebar:
- **Model**: LLM Provider (OpenAI / DeepSeek / Xiaomi MiMo / Anthropic presets + custom), Model, API Key, Base URL
  - Selecting a preset Provider auto-fills the API Base URL (the model is chosen from the connection catalog)
  - Selecting "Custom" allows manual input of any Provider information
- **Theme**: dark / light / system
- **MCP**: MCP Server management
- **Workspace**: Workspace management
- **Knowledge Base**: Document upload, chunking, Embedding

**Workspace settings (PLAN-0560)**: every workspace has its own settings page (toolbar gear or `/workspace/:workspaceId/settings`) with General / Config / Members / MCP sections — General lets an OWNER rename or delete the workspace; Config manages this workspace's connections, approval policy, job policy, etc. (overriding user and instance defaults); MCP manages this workspace's MCP servers. The global settings page keeps only the instance and personal layers and links to the workspace settings page.

**Workspace members (PLAN-0565)**: the Members tab in the workspace settings — the OWNER adds existing accounts by username (role "Editor" or "Viewer"), changes member roles and removes members; "Editor" (EDITOR) can see the member list but cannot change it; "Viewer" (VIEWER) does not see the tab at all. The unique owner cannot be removed or downgraded (server-enforced). An unregistered username shows "This user does not exist yet. Ask them to register first." Every add / role change / removal is recorded in the audit log.

### 2.6. Workspace execution backends

- **Managed workspace (`managed_import`)**: new workspaces use the Docker execution backend by default and cannot switch to MXC or host execution. When Docker is unavailable, file read/list/stat calls fail explicitly (503); there is no silent fallback.
- **Direct-attach workspace (`direct_attach`)**: choose “use an existing host directory”, then pick that directory and either MXC or host execution. An existing managed workspace cannot be converted to direct-attach or switched to MXC/host; create a new direct-attach workspace and mount the target directory.
- **MXC (`windows-mxc`)**: constrained sandbox with `experimental` maturity; the target machine must provide `wxc-exec.exe`. When unavailable, both creation and switching fail explicitly with no automatic fallback.
- **Host execution (`windows-host`)**: no sandbox, path guard only; it does not protect writes outside the workspace. The risk acknowledgement is mandatory, and approvals/authorization still apply.
- **Switching**: direct-attach workspaces switch only between MXC and host execution. Docker never participates, and storage is not decoupled from execution.

## 3. Configuration

### 3.1. LLM Providers

System has 5 built-in preset Providers, also supports custom OpenAI-compatible Providers:

| Value | Description | Required |
|-------|-------------|----------|
| `mock` | Mock mode, returns fixed responses | None |
| `deepseek` | DeepSeek V3/R1 series | `XIHE_DEEPSEEK_API_KEY` |
| `openai` | OpenAI GPT series | `XIHE_OPENAI_API_KEY` |
| `xiaomi` | Xiaomi MiMo series | `XIHE_XIAOMI_API_KEY` |
| `anthropic` | Anthropic Claude series | `XIHE_ANTHROPIC_API_KEY` |
| `ollama` | Local Ollama | Ollama service running |
| `custom` | Any OpenAI-compatible API | API Key (if applicable) |

Providers can be managed in the model configuration on the settings page. Selecting a preset auto-fills the Base URL; the model is chosen from the connection catalog.

The model selector shows only verified, chat-capable models. ASR/TTS models are excluded from Chat. Provider credentials belong to the Admin configuration layer; regular users receive status without secrets.

### 3.2. Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `XIHE_LLM_PROVIDER` | `deepseek` | LLM provider (deepseek/openai/anthropic/ollama/xiaomi/mock) |
| `XIHE_DEEPSEEK_API_KEY` | — | DeepSeek API Key |
| `XIHE_XIAOMI_API_KEY` | — | Xiaomi MiMo API Key |
| `XIHE_CP_PORT` | `12631` | CP port (host mapping, Docker internal is 8080) |
| `XIHE_AGENT_PORT` | `12632` | Agent port (host mapping, Docker internal is 8000) |
| `XIHE_RUNTIME_PORT` | `12633` | Runtime port (host mapping, Docker internal is 8001) |
| `XIHE_UI_PORT` | `12630` | UI port (overridable by environment variable) |
| `XIHE_CP_DATASOURCE_URL` | `jdbc:postgresql://localhost:12634/xihe_1` | Database connection (host mapping, Docker internal is 5432; database name follows the stack slot as `xihe_<n>`, so stack-1 is `xihe_1`) |
| `XIHE_STACK_ID` | `stack-1` | Stack slot (`stack-1`..`stack-8`); the table above is stack-1, stack-2 shifts the whole block (ui 12640/12641/…), see DEV-002 "Parallel host stacks" |
| `XIHE_CP_JWT_SECRET` | — | JWT signing key |
| `XIHE_LOG_LEVEL` | `info` | Log level |

## 4. Troubleshooting

| Symptom | Cause | Solution |
|---------|-------|----------|
| UI cannot connect to CP | Docker services not started | `docker compose up -d` or `mise run dev` |
| Agent MCP retry | CP not yet ready | Wait for CP startup to complete (~10s) |
| Registration returns 400 | Password less than 8 characters | Use ≥8 character password |
| 401 error | Not logged in or token expired | Re-login; the persistent SSE is closed before expiry and local token is cleared — re-login is required |
| `409 SSE_SUBSCRIPTION_REQUIRED` | Sent without an active `GET /api/v1/events` subscription | Refresh the page or wait for `connected`, then retry; UI's `ensureConnected()` will attempt one reconnect |
| `409 CHAT_IN_PROGRESS` | This session already has the maximum number of replies generating (2 by default) | Wait for one of the `done` events before sending; refreshing does not clear the server-side state |
| Sent but only user bubble, no assistant reply | Previously `SSE_SUBSCRIPTION_REQUIRED`; fixed by PLAN-230 (persistent SSE + generation isolation) | Verify `Network` shows `/events` as `200 text/event-stream` and `POST /api/v1/chat` as `202`; check `logs/cp.log` for `stale_cleanup_ignored` / `replaced` |
| Long reply shows only one content change | Provider without streaming, single `token` fallback | Expected fallback — inspect `Network → events` `token` count; real MiMo should yield ≥2 `token`s |
| SSE disconnect (jitter) | Network issue or heartbeat timeout | Auto-reconnect (backoff 250ms→5s); shows `recovering` and reloads `/messages` after `done` |
| PostgreSQL connection failure | Docker container not running | `docker compose up -d postgres` or `mise run dev` (auto-waits for Postgres) |

## 5. Keyboard Shortcuts

| Shortcut | Function |
|----------|----------|
| `Ctrl+K` | Search sessions |
| `Ctrl+Shift+N` | New session |
| `Ctrl+Shift+,` | Open settings |
| `Ctrl+Shift+Enter` | Regenerate response |
