---
title: DEV-004 - Logging System Design
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 4
created: 2026-06-03
status: active
updated: 2026-10-15
---

# DEV-004: Logging System Design

## 1. Architecture Overview

xihe uses a **layered unified** logging system:

```
XIHE_LOG_LEVEL (global default)
  ├── XIHE_LOG_LEVEL_UI       → Vite logLevel + browser logger (3-way parallel)
  ├── XIHE_LOG_LEVEL_CP        → Logback (logback-spring.xml)
  ├── XIHE_LOG_LEVEL_AGENT     → loguru (Python)
  └── XIHE_LOG_LEVEL_RUNTIME   → tracing EnvFilter
        └── XIHE_RUNTIME_LOG_FILTER (higher priority, full EnvFilter syntax)
```

Each module outputs independent JSONL log files, with log format unified as JSON Lines (one JSON record per line).

### 1.1 File Log Overview

| Module | Framework | File | Rotation | Retention | Format |
|--------|-----------|------|----------|-----------|--------|
| Control Plane | Logback + LogstashEncoder | `{XIHE_LOG_DIR}/cp.log` | Daily rotation `%d{yyyy-MM-dd}.%i.gz` | 7d / 1GB / 100MB | JSONL |
| Agent | loguru | `{XIHE_LOG_DIR}/agent.log` | 100MB | 7 backups | JSONL |
| Runtime | tracing + tracing-appender | `{XIHE_LOG_DIR}/runtime.log` | Daily rotation | 30d (logrotate) | JSONL |
| UI (IndexedDB) | Dexie | Browser IndexedDB | 10k entry limit with auto-cleanup | — | JSON |
| UI (telemetry) | CP TelemetryController | `{XIHE_LOG_DIR}/telemetry.log` | Daily rotation `%d{yyyy-MM-dd}.%i.gz` | 7d / 500MB / 100MB | JSONL |

### 1.2 Log Levels

| Level | Meaning | Usage |
|-------|---------|-------|
| `trace` | Fine-grained debugging | Runtime internal details |
| `debug` | Debug information | Expected failures (user cancellation, JSON parse fallback) |
| `info` | Normal information | Startup, connections, critical business events |
| `warn` | Warning | Recoverable exceptions, authentication failures, config degradation |
| `error` | Error | Unrecoverable exceptions, catch blocks |

## 2. Configuration

### 2.1. Environment Variables

| Variable | Scope | Default | Example |
|----------|-------|---------|---------|
| `XIHE_LOG_DIR` | Log file directory | `logs` | `logs` |
| `XIHE_LOG_LEVEL` | All modules fallback | `info` | `debug` |
| `XIHE_LOG_LEVEL_UI` | UI Vite logLevel + browser log | `info` | `info` |
| `XIHE_LOG_LEVEL_CP` | CP Logback package level | `INFO` | `DEBUG` |
| `XIHE_LOG_LEVEL_AGENT` | Agent loguru level | `info` | `debug` |
| `XIHE_LOG_LEVEL_RUNTIME` | Runtime tracing filter | `info` | `debug` |
| `XIHE_RUNTIME_LOG_FILTER` | Runtime full EnvFilter syntax | — | `xihe_runtime=debug,rmcp=trace` |

Hierarchical fallback chain: `XIHE_LOG_LEVEL_<MODULE>` → `XIHE_LOG_LEVEL` → module default.

### 2.2. ConfigService Dynamic Levels

CP and Agent support dynamic log level adjustment through ConfigService:

- **CP**: `LoggingConfigInitializer` reads `levelCp`/`logLevel` from ConfigService `logging` domain at startup, calls `LoggingSystem.setLogLevel()`
- **Agent**: Fetches `logging.levelAgent` at startup; polls every 30s in the background (`_poll_log_level`), switching in real-time via `logger.remove()` + `logger.add()`

ConfigService `logging` domain fields: see `config-schemas/logging.json`.

## 3. Module Implementations

### 3.1. Agent (Python) — loguru

Uses loguru instead of Python stdlib logging:

```python
from loguru import logger

# Recoverable exception
except Exception as e:
    logger.warning("Context: {}", str(e))

# Unrecoverable exception (with stacktrace)
except Exception as e:
    logger.error("Failed: {}", str(e))
```

Log initialization (`main.py`):

```python
logger.remove(0)
logger.add(sys.stderr, level=AGENT_LOG_LEVEL.upper())
logger.add("agent.log", rotation="100 MB", retention=7, level=AGENT_LOG_LEVEL.upper(), serialize=True)
```

Third-party library stdlib logs are routed to loguru via `InterceptHandler`. LiteLLM library loggers are pinned at WARNING after import: its `token_counter` DEBUG record formats the full `messages`/`text` payload, which may contain ask_user question/answer bodies; the loguru boundary additionally redacts `token_counter` payloads and `content` values as a fallback.

### 3.2. Control Plane Reference Implementation (Java) — Logback + JSONL

Uses SLF4J + Logback (`logback-spring.xml`), LogstashEncoder outputs JSONL:

```java
private static final Logger logger = LoggerFactory.getLogger(XXX.class);

// Recoverable exception
catch (Exception e) {
    logger.warn("Failed to X: {}", e.getMessage());
}

// Unrecoverable exception (with stacktrace)
catch (Exception e) {
    logger.error("Failed to X: {}", e.getMessage(), e);
}
```

Log configuration details: `src/main/resources/logback-spring.xml` (RollingFileAppender + LogstashEncoder).

### 3.3. Runtime (Rust) — tracing + JSONL

Uses `tracing` + `tracing-subscriber` + `tracing-appender`:

```rust
// Recoverable exception
tracing::warn!("Failed to X: {}", e);

// Unrecoverable exception
tracing::error!("Failed to X: {e:?}");
```

File output is JSONL (`fmt().json()`), no ANSI color codes (`.with_ansi(false)`).

Sub-binaries (`xihe-container-runtime`) use the same `XIHE_*` environment variable system, not depending on `RUST_LOG`; `xihe-mcp-bridge` was retired (no in-container HTTP bridge and no published ports, see DEV-016 §5).

Workspace execution events (`info` level, always through `RedactingWriter`; the three backends docker / windows-mxc / windows-host share one dispatch, but the two `timeout`-target records below come from the docker collect path):

| Event | Structured fields |
|-------|-------------------|
| `tool exec wait` (`target: "timeout"`) | `operation`, `workspace_id`, effective timeout signature; correlation keys `toolCallId` / `runId` / `requestId` / `invocationId` / `jobId` (propagated from request headers) |
| `tool exec abort` (`target: "timeout"`, `warn`) | same as above plus `reason` (`cancel` / `timeout`) |
| Execution-mode switch termination | `workspace_id`, `previous_mode`, `current_mode`, `jobs`, `inflight` (executions left over from the previous mode must be terminated) |
| job cleanup | `workspace_id`, `cleaned` (number of expired jobs reclaimed by the periodic sweep) |

### 3.4. UI (TypeScript/Vue) — Output Channels

Browser-side `logger` (`lib/logger.ts`) output channels (the telemetry batch targets the local CP sink of the same instance; the central TLM relay is off by default, see §4):

```typescript
import { logger } from '../lib/logger'

// All catch blocks use logger
catch (e) {
    logger.warn(`Operation failed: ${e}`)
}
```

| Output Channel | Target | Description |
|----------------|--------|-------------|
| Console | `console.log/debug/warn/error` | Development debugging |
| IndexedDB | Dexie (`XiheLogDB.logs`) | Local persistence, 10k entry limit, auto-cleanup |
| Telemetry batch | POST `/api/v1/telemetry/logs` | 5s interval, ≤50 entries/batch, UTF-8 64KiB cap; the batch is posted to the same-instance CP local sink (JSONL); a single in-flight batch, failures drop the central copy (best-effort) |

Supports `logger.exportLogs()` / `logger.download()` for exporting and downloading logs.

## 4. Telemetry

CP `TelemetryController` receives frontend telemetry logs:

| Endpoint | Auth | Rate Limit | Description |
|----------|------|------------|-------------|
| `POST /api/v1/telemetry/logs` | JWT (`@PreAuthorize`) | None | Logged-in user telemetry |

> The former `POST /api/v1/telemetry/anonymous` endpoint has been removed: it was blocked by the `/api/v1/**` role gate, never reachable anonymously, and had no consumers. Telemetry uses the JWT endpoint only.

Writes to `{XIHE_LOG_DIR}/telemetry.log` (daily rotation, 7d / 500MB / 100MB, JSONL; redacted via `RedactingLogstashEncoder`).

**Central TLM relay**: when the instance-domain `logging.centralTelemetryEnabled` is `"true"` (ADMIN-writable, default false) and both `XIHE_TLM_URL` / `XIHE_TLM_INGEST_TOKEN` are configured, CP relays entries that carry an explicit `eventId`/`eventType` to the shared TLM service per the frozen A11/TLM contract (server-to-server Bearer); only allowlisted metadata (`level`/`errorCode`/`serviceVersion`/`releaseChannel`/`osFamily`/`browserFamily`/`lang`/`screenBucket`/`anonSessionId`, plus the server-side instance-level `deploymentId`; `appVersion` is retired) is relayed while `message`/`data` stay in the local sink. The relay is best-effort: 5s timeout, bounded queue (256), central copies dropped on overflow, and failures never block the local sink or business requests; a missing URL/token fails closed for the central copy only. `200 {"status":"ok"}` acknowledges the local sink only.

## 5. Audit Logging

CP's `AuditLogger` records all MCP tool calls and policy decisions:

- Fields: `sessionId | toolName | action | detail | timestamp`
- Console output controlled by `XIHE_CP_AUDIT_LOG_TO_CONSOLE`
- **Persistence**: written to `{XIHE_LOG_DIR}/audit.log` via the logback `AUDIT` logger (daily rotation, 30d / 1GB / 100MB, JSONL, redacted encoder); replayable after restarts
- In-memory `recentRecords` keeps only the latest 1000 entries as a query view
- auth audit: `login_failed` goes to the AUDIT JSONL stream; `login_locked`/`login_unlocked` also persist to `audit_logs`. Fields are masked email, IP, reason, and requestId only — never a password, hash, or token.

### 5.1 Policy Denial Stream (proposal B)

The CP permission face logs action-atom denial decisions as a **single WARN line stream**, separate from AUDIT/`audit_logs`: `RequesterAuthority.logActionAtomDenied` emits `event=action_atom_denied` under the `[POLICY]` prefix — one line per denied atom, **never written to audit_logs**.

| Field | Value | Constraint |
|-------|-------|------------|
| `event` | `action_atom_denied` | fixed |
| `atom` | `PermissionAtomCatalog` enum name | catalog values only; a non-catalog decision logs `-` |
| `subject` | subject uuid | `-` when absent or not a uuid |
| `workspaceId` | workspace uuid | `-` when absent (instance-scope denial sites are always `-`) |
| `source` | `role` / `spawn` / `template` / `credential_binding` / `agent_default`, joined by `,` when multiple; `none` when no source carries the atom | only `GrantSources.EVALUATION_SOURCES` values |

Hard constraints: uuids and enum values only — **no usernames/emails/content/resource strings**; one line per denial, WARN level. Coverage: the member face (`WorkspaceMemberService.authorize`), the participant face (`SessionParticipantService.requireManage`), the agent-principal face (`AgentPrincipalService.requireDisableAuthority`), the spawn face (`AgentSpawnAuthorizationService.gate`) and grant escalation (`RequesterAuthority.requireMayGrant`, replacing that site's old `binding_write_denied reason=privilege_escalation` line; the `binding_write_denied` in `requireWorkspaceBindingAuthority` stays unchanged).

## 6. Log Security (Redaction / Correlation IDs / Leak Scan)

### 6.1 Redaction at the Serialization Boundary

Every module redacts at the log serialization boundary rather than relying on call-site discipline:

| Module | Boundary | Implementation |
|--------|----------|----------------|
| CP | Logback encoder | `RedactingLogstashEncoder` / `RedactingPatternLayoutEncoder` (`LogRedactor`) |
| Runtime | tracing writer | `log_redact::RedactingWriter` / `RedactingMakeWriter` wrapping stdout and file layers |
| Agent | loguru patcher | `log_redact.patch_record` (`logger.configure(patcher=...)`) |
| UI | logger emit | `sanitizeData` / `redactDeep` (`lib/logger.ts`) |

Rules: sensitive keys (`token/secret/password/authorization/cookie/accessToken/refreshToken/apiKey/serviceToken/clientSecret/pkce/verifier`, case-insensitive) are replaced with `***redacted***`; Bearer tokens, JWTs (`eyJ...`), and PEM private-key patterns are replaced anywhere in strings.

### 6.2 Correlation ID Propagation

- CP entry `RequestIdFilter` generates or propagates `X-Request-Id` (regenerates a UUID when missing/oversized), binds it to MDC `requestId`, and echoes it in the response header; the shared `RestTemplate` interceptor forwards it downstream.
- Runtime axum `request_id_middleware` reads/generates `X-Request-Id`, injects a `tracing` span (`request_id` field), and echoes the header.
- Agent FastAPI middleware reads/generates `X-Request-Id`, binds it via `logger.contextualize(request_id=...)`, and echoes the header.
- `workspaceId` has a reserved MDC key (`RequestIdFilter.MDC_WORKSPACE`), set by controllers after workspace resolution.

### 6.3 Chat SSE Observability

Chat SSE and streaming logs follow Appendix C canonical fields plus these component fields:

| Field | Where required | Notes |
|-------|----------------|-------|
| `requestId` | CP entry, explicitly propagated via `X-Request-Id` to `execAsync` and Agent | From `RequestIdFilter`; async thread must not rely on `MDC`/`ThreadLocal` inheritance |
| `runId` | Every `POST /api/v1/chat` run | UUID generated by CP, forwarded via `X-Chat-Run-Id` + body `runId`; present on all Agent `chat_stream_*` events |
| `sessionId` | All Chat/SSE events | Component-level appended field |
| `connectionGeneration` | `chat_sse_registered` / `replaced` / `stale_cleanup_ignored` / `client_closed` | Atomic generation from `SseEmitterManager` distinguishing new vs stale emitters |
| `eventIndex` / `tokenChars` | `chat_stream_chunk` / `chat_stream_event_received` | Per-token sequence and length — length only, never content |
| `errorCode` | Failure events | Stable codes such as `SSE_SUBSCRIPTION_REQUIRED` / `CHAT_IN_PROGRESS` / `AGENT_TIMEOUT` |
| `outcome` / `durationMs` | `chat_run_failed` / `chat_run_forwarded` etc. | Duration and result |

**CP stable events**: `chat_sse_registered`, `chat_sse_replaced`, `chat_sse_stale_cleanup_ignored`, `chat_sse_client_closed`, `chat_sse_send_failed`, `chat_run_started`, `chat_run_forwarded`, `chat_run_finished` (with `tokenCount`/`assistantChars`), `chat_run_failed`, `chat_sse_rejected`. `heartbeat` carries only `connectionGeneration` and never enters the message persistence layer.

**Agent stable events**: `chat_stream_started`, `chat_stream_chunk` (`eventIndex` + `tokenChars`), `chat_stream_finished` (`tokenCount` + `assistantChars`), `chat_stream_failed` (`errorCode` + `stacktrace`). `token` logs never include `content`; provider logs record only `provider`/`model`/`status`/`durationMs`/`errorCode`.

**Log safety**: `main.py` sets `litellm.suppress_debug_info=True` and `log_redact` masks `Authorization:`; `application.properties` reserves `spring.security.user.*` to suppress `Using generated security password`; `RequestIdFilter` is not implicitly inherited across `new Thread()`; the UI `logger` explicitly logs IndexedDB/telemetry failure paths without message body.

### 6.4 Leak Scan Gate (removed 2026-12)

`scripts/gates/scan-log-secrets.mts` was deleted: it only scanned **git-tracked** `.log/.jsonl/.txt`
files, and `logs/` is git-ignored in this repo, so every run reported `clean (0 tracked file(s)
scanned)` -- a gate that structurally could not see a single real log line, while `lint:log-secrets`
and this document both presented it as the leak-scanning stage. (The document also advertised a
`--selftest` mode the script never had.) What actually protects logs is the writing side: the
redactors named in §6.3 plus the rule that `logs/` never enters git. If a leak scanner is wanted,
it has to scan the working tree or a deployed log root, and it must fail when the scan set is empty.

Old text kept for the record: it scanned for `Bearer`/JWT/PEM/`Authorization:`/JSON sensitive fields over
git-tracked `.log/.jsonl/.txt` files only; untracked files were skipped with a printed skip count. It previously scanned `logs/` unconditionally and fired on gitignored runtime logs (`logs/cp.out.log:125`), keeping `mise run lint` permanently red — a standing false signal drowning real ones. **Runtime logs are not the secrets surface**: a secret printed into a runtime log is a defect of the printer (redaction discipline, `RedactingWriter` etc.), never something this gate should patch. A hit in a tracked file exits 1; an unreadable file or permission failure itself fails the gate (throws instead of silent `continue`). **git cannot answer ⇒ exit 2** (git unavailable / cwd not a repository): a gate that cannot run must never look green. Reverse control + fixtures: `--selftest`.

### 6.5 ChatRun and Provider Audit

- Chat lifecycle logs carry `requestId`, `runId`, `sessionId`, `outcome`, and the relevant `errorCode`; asynchronous CP workers receive correlation IDs explicitly.
- Provider logs carry provider/model/status/duration/errorCode and token/character counts; **credential values are excluded** (`Authorization`/Cookie/API key/JWT/PEM/passwords). **Prompt and response bodies do not go into the log stream; they are stored as durable audit records** (§6.5b).
- Run Trace read projections keep full bodies out of **logs**; bodies live in the §6.5b durable audit record and projections reference only record ids/summaries.
- ConfigAudit stores only `present`/`missing` plus an irreversible fingerprint for provider secrets. The development Admin raw-read exception must never enter logs, traces, screenshots, or evidence.

### 6.5b Durable recording of provider request/response bodies (user ruling, 2026-11-19)

**Bodies are recorded verbatim — no redaction, no inspection, no rewriting.** The former prohibition on "untrusted request bodies" is **withdrawn**: the request/response payload does not carry tokens (credentials live in the `Authorization` header and the configuration plane), and refusing to record it makes a call's real input/output unrecoverable, which breaks accounting, budget and audit reproducibility.

**Responsibility boundary (user ruling, 2026-11-19)**: **our request/response records are the raw records.** Redaction, inspection and rewriting are the **upstream gateway's** job; this layer must **never tamper with request/response content**. Any sanitization this layer needs is an **additional gateway configuration**, not an edit of the record. **Byte-exactness is the criterion**: store the body byte-identical to what arrived and keep its sha256 — rewriting "for safety" is a defect.

- **Where**: durable audit records (`chat_run_provider_requests` and its extensions) — **not the log stream**; logs stay lightweight (ids, summaries, counts).
- **No rewriting at storage time**: store the body verbatim (including any `Authorization` header), with **no redaction, no scanning, no replacement, no trimmed counts**; integrity is guaranteed by **sha256 + byte length** only. If upstream needs redaction, that is a gateway configuration concern — this layer records what upstream sent.
- **Volume and retention (user ruling, 2026-11-19)**: **bodies are always kept — no retention limit, no automatic cleanup**; **the MVP does not implement watermarks, archival, or expiry deletion**. Retention, watermarks and external archival become **separate configuration after the MVP** (sized from measured volume then; see `provider-call-audit-gaps-20261119.md`). **The record is evidence; reclamation is a later configuration concern.**
- **Switch**: `providerAudit = full-redacted` (**default**) / `metadata` (counts, hashes, latency only) / `off` (rollback position; body columns are `NULL`, never `0` and never an empty string).
- **Relation to "no credentials in logs"**: the **log stream** (which is collected and shipped) still carries no credential plaintext; the **durable audit record keeps bytes verbatim**. The two are not in conflict — **the record is evidence, the log is forwarding.**

## 7. Error Logging Standards

Exception logging conventions are maintained in the workspace skills.

Core principles:
- Every catch must have logging
- Exception logs must include stacktrace (`exc_info=True` / `e` as parameter / `{e:?}`)
- Forbidden: `except: pass` / `catch {}` / `catch (Exception ignored)`

## 8. Logging Rules (LogRecord v1)

### 8.1 Field Contract

Every cross-module structured log line (JSONL) carries at least the required fields; contextual fields are added when relevant:

| Field | Required | Description |
| --- | --- | --- |
| `timestamp` | yes | RFC 3339 UTC (or Unix milliseconds) |
| `level` | yes | trace/debug/info/warn/error |
| `service` | yes | cp / agent / runtime / ui |
| `event` | yes | Stable event name (snake_case, e.g. `channel_connected`) |
| `requestId` | contextual | Request-chain correlation (generated at the CP entry) |
| `runId` | contextual | Chat run correlation |
| `sessionId` / `workspaceId` / `deviceId` | contextual | Tenant/device context |
| `operation` | contextual | Name of the executed operation |
| `outcome` | contextual | ok / failed / cancelled |
| `durationMs` | contextual | Elapsed time |
| `errorCode` | on failure | Stable error code (upper case, e.g. `AGENT_TIMEOUT`) |

### 8.2 When to Use Each Level

| Level | Use |
| --- | --- |
| `trace` | Runtime internals (frame parsing, intermediate exec states) |
| `debug` | Parse fallbacks, connection details, expected cancellations, sampled high-frequency events |
| `info` | Startup/readiness, state changes, successful operations, connections opening/closing |
| `warn` | Retries, degradations, recoverable failures, user rejections, heartbeat timeouts |
| `error` | Failed operations, unhandled exceptions, persistence failures |

### 8.3 Exception Classification

| Exception class | Level | Requirement |
| --- | --- | --- |
| Expected cancellation / client disconnect | info/debug | Stable event plus reason, no stacktrace |
| Expected validation failure (4xx-like) | warn | Stable `errorCode` plus redacted detail |
| Recoverable external-call failure | warn | Attempt/retry context; never the raw body |
| Unexpected exception | error | Must carry a stacktrace |
| Any exception | — | Silent swallowing is forbidden (`catch {}` / `except: pass`) |

### 8.4 Forbidden List (Red Lines)

- Tokens, cookies, passwords, raw `Authorization` headers, API keys (**log stream only**; **durable audit records keep them verbatim**, see §6.5b).
- **(Obsolete, user ruling 2026-11-19)** The former ban on "prompt / message body / raw tool arguments / stdout content" **no longer applies to durable audit records**: request/response bodies, tool arguments and results **may be persisted**, see §6.5b; the **log stream only** still never stores full bodies.
- Host absolute paths, container IPs, full environments.
- Raw provider error bodies: **the log records status plus `errorCode` only**; the **full error body may go to the durable audit record** (§6.5b) and is redacted before it is stored.

## 9. Log Collection Boundary (external collectors)

### 9.1 Architecture

```text
module stdout / local JSONL (LogRecord v1 fields)
   -> external collector (tails files or container stdout)
   -> local disk buffer / batching / compression / retries
   -> HTTPS / OTLP / vendor log service
```

CP is not a log hub: no CP log-aggregation endpoint is added; `/api/v1/logs` and `/api/v1/telemetry/logs` are client-event entry points only. Collection failures must never block business requests; delivery is at-least-once and downstream deduplicates by log ID. (Narrow exception: for UI structured events that already arrive through the client telemetry entry, an explicitly enabled per-instance downstream relay is allowed; no aggregation endpoint and no tailing of its own/Agent/Runtime logs.)

### 9.2 Collection Paths

| Mode | Source | Description |
| --- | --- | --- |
| `mise run dev` | `logs/cp.log`, `logs/agent.log`, `logs/runtime.log.*` | The collector tails files and keeps its offset; after rotation (Runtime rotates daily) it reads the new file |
| Compose | Container stdout/stderr, or a read-only log-directory mount | Prefer container stdout (mount a read-only volume when `XIHE_LOG_DIR=/logs` is already written) |
| Production | Platform collector (DaemonSet/sidecar/host agent) | TLS + service auth + disk buffer; the collector is chosen per deployment (OTLP-compatible recommended) |

### 9.3 Double Redaction

Application-side redaction (the existing RedactingWriter / RedactingLogstashEncoder / log_redact patcher) is the first boundary; the collector should add drop/rewrite rules as a second one. `node scripts/gates/scan-log-secrets.mts` is the final gate and covers channel and LogRecord JSON fields.

## 10. Metrics Surface (Prometheus)

Logs answer "what happened"; metrics answer "how much, right now". Both share one rule: **off and unreachable by default**.

### 10.1 Endpoint and Binding

- Endpoint: `/actuator/prometheus` (Prometheus text format, provided by `micrometer-registry-prometheus`; the version comes from the `spring-boot-dependencies` BOM and is never pinned in `pom.xml`).
- Binding: the management surface is always `management.server.address=127.0.0.1` (hard-bound to loopback, **not overridable by env**). Setting `XIHE_METRICS_PORT` moves the whole management surface (health included) to that loopback port; without it the management surface stays on the business port, because launcher / `e2e-host` / `dev-host-watch` / `wait-for-cp` / `service-supervisor` all probe `/actuator/health` there.
- Business-port guard: `SecurityConfig` registers `/actuator/**` deny **after** the `/actuator/health` permit, so metrics are never anonymously readable on the business port (the answer is 403, not a generic 401).

### 10.2 Defaults and Switches

The shipped default is **off**: `management.prometheus.metrics.export.enabled=${XIHE_METRICS_ENABLED:false}`. While off, Spring's `PrometheusMetricsExportAutoConfiguration` (`@ConditionalOnEnabledMetricsExport("prometheus")`) does not apply at all, so neither the registry nor the scrape endpoint bean is created - no exporter kept warm, no noise in the log.

Turning it on needs both env values: `XIHE_METRICS_ENABLED=true` (build the exporter) and `XIHE_METRICS_PORT=<port>` (move it to loopback). With only the first, the metrics stay on the business port and are still refused by `SecurityConfig` - the switch and the boundary do not substitute for each other.

### 10.3 Privacy Boundary

- Metric labels are **templates and enums only**: the low-cardinality keys on `http.server.requests` are `method` / `status` / `uri` / `outcome` / `exception`, and `uri` must be a mapping template (e.g. `/api/v1/sessions/{sessionId}`). **Never** put a UUID, `sessionId`, `workspaceId` or `userId` in a label: that is both a privacy leak and a cardinality explosion.
- `management.endpoint.health.show-details=never`: no datasource / disk / component detail is published over HTTP.
- Usage, cost and audit facts are authoritative in PostgreSQL tables (`operation_extensions`, `llm_usage`, `audit_logs`, ...); business facts must **not** be duplicated into metrics.

### 10.4 Where the Criteria Live

The label set and endpoint behaviour are asserted by `packages/control-plane/src/test/java/com/cc01cc/p/xihe/cp/config/MetricsEndpointBoundaryTest.java` (real scrape output, whitelist comparison, identity-injection counterproof); `mise run test:cp` runs it. This section describes the contract only - concrete ports and defaults follow the keys in `application.properties`, so no numbers are frozen here.
