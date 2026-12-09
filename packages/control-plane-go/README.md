# control-plane-go contract research slice

This package (`A03-xihe/packages/control-plane-go`) is the task-1760 Go CP slice
for validating the OpenAPI 3.1 to Go server path. It is **retained as an
implementation track for a post-MVP CP version** (user ruling 2026-12-09: keep
the whole package; the Go and MoonBit versions are to be implemented after MVP).
It is not wired into the Java, Agent, Runtime, UI, installer, or workspace gates
yet. The only PostgreSQL code is an explicitly isolated research probe that
creates and drops its own disposable database.

## What is real

- `oapi-codegen` v2.9.0 reads `spec/protocol/http/openapi.yaml`.
- The generator emits all models and 449 chi routes into `internal/openapi/api.gen.go`.
- The five `system` operations have handlers: `health`, `serviceStatus`,
  `deploymentVersion`, `ingestLogs`, and `ingestTelemetry`.
- `version` reads this binary's version and VCS commit from Go build metadata.
- Every other generated operation keeps the generated 501 placeholder.
- HTTP errors use the OpenAPI `ProblemDetails` envelope and carry `X-Request-ID`.

## What is deliberately absent

- No JWT, session, workspace, or policy evaluation. `Authorization: Bearer` is a
  static local research gate read from `XH_GO_CP_RESEARCH_TOKEN`.
- No database-backed production RAG, Agent, Runtime, MCP, SSE, or business
  handlers. The RAG probe below is research-only and never targets a stack DB.
- No claim that `GET /api/v1/status` represents a healthy production CP. The
  response is `degraded` and marks `research: true`.
- `logs` and `telemetry` answer `501 UNSUPPORTED`; they are not silently dropped.

## Generate

The generator version is a Go tool dependency in `go.mod`.

```powershell
./scripts/generate.ps1
./scripts/generate.ps1 -Check
```

The OpenAPI naming collision is resolved by `config/session-isolation.overlay.yaml`
without editing the canonical spec:

- `components.schemas.SessionIsolation` becomes the Go type `SessionIsolationView`.
- The inline `Session.isolation` enum keeps the generated name `SessionIsolation`.

## Run and verify

```powershell
$env:XH_GO_CP_RESEARCH_TOKEN = '<local-test-token>'
go run ./cmd/xh-go-cp
```

Default bind address is `127.0.0.1:18080`. Override with `XH_GO_CP_ADDR`; optional
identity inputs are `XH_GO_CP_STACK_ID` and `XH_GO_CP_RELEASE_CHANNEL`.

```powershell
go test ./...
go vet ./...
```

## Windows service research entry

On Windows, the same binary auto-detects SCM startup with
`windows/svc.IsWindowsService()`; the console path remains unchanged. SCM
registration and installer integration are deliberately not performed by the
repository.

- `XH_GO_CP_RESEARCH_TOKEN` is required.
- `XH_GO_CP_LOG_PATH` is recommended for service mode; logs are JSON and are
  also written to stderr in console mode.
- `XH_GO_CP_TRIGGER_DSN` is optional. When set, the process must connect before
  serving and a connection failure rejects startup.
- RAG is not wired into this binary; it is not a startup dependency.
- The SCM handler reports `StartPending`/`Running` and handles
  `Interrogate`/`Stop`/`Shutdown`; stop waits for HTTP shutdown with a 10-second
  bound.

The Windows service handler is covered by a Windows-only lifecycle unit test.
Actual service registration, installed-service start/stop, and SCM exit-code
observation remain `UNVERIFIED`.

## Minimal packaging baseline

Observed on 2026-12-04 with Go 1.27.3 on Windows, using the console path and no
trigger DSN. The 2026-12-04 rerun after the RAG probe fix measured a 978 ms
trimmed build; the earlier cold-build figure is kept as history:

- `go build -trimpath -ldflags "-s -w" -o ... ./cmd/xh-go-cp`: 978 ms rerun
  (2,307 ms first uncached build, 680 ms cached), 13,781,504 bytes (13.14 MiB).
- Default `go build ./cmd/xh-go-cp`: 19,810,816 bytes (18.89 MiB).
- Time from process start to first successful `/api/v1/health`: 510, 526, and
  621 ms across three runs (median 526 ms).
- Stable working set after 1 second: 15.18–15.23 MiB; private memory:
  50.18–51.32 MiB. The immediate post-health working set was higher
  (56.33 MiB in the first run).
- Idle CPU over 1-second samples: 0.0 ms (0.00% of one core) in all three runs.

These are a research-process baseline, not a production capacity claim. No
current Java CP jar was available in this workspace, so a same-method Java
comparison remains `UNVERIFIED`.

The conformance skeleton reads `conformance/fixtures/http-basic.json` and runs the
same HTTP/auth cases through `httptest` and the real generated router.
The loader rejects duplicate JSON keys, trailing values, unknown fields,
duplicate case names, non-slash paths, unknown HTTP methods and out-of-range
statuses before any request runs.

```powershell
go test ./internal/conformance ./internal/httpapi -count=1
go run ./cmd/xh-go-cp-http-conformance `
  -manifest conformance/fixtures/http-basic.json `
  -out conformance/results/http-basic.json
```

Current HTTP result: 12/12 PASS. The fixture covers public health, missing/invalid
Bearer tokens, case-insensitive Bearer scheme, 405, invalid request-id
replacement, research-only status, explicit 501 and unknown-route 404.

## RAG data-plane probe

`internal/ragprobe` is the GO-CP-003 research probe. It never writes a stack
database or the production migration directory. With no DSN it returns one
explicit `SKIP`; with a DSN it creates a uniquely named disposable database,
applies a probe-local copy of the V235 `document_chunks` shape, creates
`NOSUPERUSER NOBYPASSRLS` app/audit roles plus a non-login table owner role, and
drops the database and roles afterward.
If PostgreSQL is reachable but the `vector` extension is absent, it also returns
an explicit `rag.environment` `SKIP` instead of turning environment absence into
a probe failure. The admin DSN only needs a role that can create the disposable
database, its probe roles and the `vector` extension; the probe creates the
extension inside the disposable database.

```powershell
$env:XH_GO_CP_RAG_TEST_DSN = 'postgres://<admin-user>@127.0.0.1:<isolated-port>/<admin-database>?sslmode=disable'
go test ./internal/ragprobe -run TestRagDataPlaneProbe -v
go run ./cmd/xh-go-cp-rag-probe -out conformance/results/rag-data-plane.json
```

Any disposable `pgvector/pgvector:pg17` container is enough; the probe never
touches a stack database:

```powershell
docker run -d --rm --name xh-rag-probe -e POSTGRES_PASSWORD=<random> -p 127.0.0.1:55439:5432 pgvector/pgvector:pg17
# wait for pg_isready, point the DSN at /postgres, then docker stop xh-rag-probe
```

The `pgvector/pgvector:pg17` image reports `vector` in
`pg_available_extensions`; this is not the same as the extension being installed
in the admin database. The probe's `CREATE EXTENSION` runs in the disposable
database, so an admin connection to `/postgres` is valid when the role has the
required create privileges.

The probe checks 19 cases: isolated database creation, V235-shaped
`vector(768)` schema with partition and HNSW cosine indexes, fail-closed and
forced RLS metadata, non-owner/non-superuser/non-BYPASSRLS app role, a
migrator-owned table, workspace-A ingest, same-id vector upsert, embedding
profile partition isolation, cosine search, cross-workspace read/delete
rejection, profile-scoped stats, hash-only run/workspace/profile-bound lease
rows, durable `rag.ingest/search/stats/delete` audit rows, and absence of chunk
text in audit details. It does not verify Java CP parity, the Java provider lease
service or provider dispatch, HTTP `/api/v1/rag/*`, Flyway, or production
migration ownership; those remain `UNSUPPORTED` or `UNVERIFIED` in this research
lane.

The 2026-12-04 rerun against the bundled stack PostgreSQL `17.10` and pgvector
`0.8.5` is `19 PASS / 0 SKIP / 0 FAIL` after fixing the probe's chunk insert
placeholder/expression mismatch.

## Auth policy conformance

`internal/authconformance` consumes the shared, frozen
`spec/fixtures/auth-policy/` contract. It does not copy Java test constants and
does not connect to PostgreSQL.

```powershell
go test ./internal/authconformance
go run ./cmd/xh-go-cp-auth-conformance -out conformance/results/auth-policy.json
```

The runner:

- rejects duplicate JSON keys, unknown vector fields, duplicate case ids and
  version drift before evaluating anything;
- verifies the raw SHA-256 of every fixture file and the canonical atom SHA-256;
- evaluates all JWT, BCrypt and atom cases with the pinned
  `github.com/golang-jwt/jwt/v5` and `golang.org/x/crypto/bcrypt` modules;
- reports `PASS`, `KNOWN_GAP` or `FAIL` per case and never treats a known gap as
  a pass;
- writes a deterministic result JSON with no token, password, hash or key
  material.

Current result: 60 fixture cases (26 JWT, 12 BCrypt, 22 atom decisions) plus one
BCrypt long-password probe. The two JWT known gaps (`iss`/`aud` not validated and
missing `exp` accepted) are recorded as `KNOWN_GAP`; the BCrypt 73-byte match
probe reproduces the manifest's truncation asymmetry.

## Event automation semantics

`internal/eventconformance/automation.go` is a pure in-memory reference model for
`spec/events` §9. It has no database, worker, clock or goroutine. It freezes:

- `(subscriptionId, dedupeKey)` identity and one side effect per delivery;
- the same delivery id on claim/replay;
- retry after 2s, 4s, 8s ... capped at 300s;
- dead-letter on the eighth failure, with no automatic revival;
- cancellation of pending deliveries without reopening terminal states.

`automation_test.go` also runs the shared `dedupeCases` manifest through this
model. The six outbox tests plus the existing 25-case catalog/schema/semantics
suite do not establish producer/consumer runtime parity.

The 2026-12-04 catalog rerun also checks each channel's origin, visibility,
advice/automation split, occurrence/source identity, and task CAS flags against
the frozen AsyncAPI metadata. Subscription filter shape remains research-only;
`origins`, `subjectTypes`, and typed `refs` are present in the shared
subscription schema but are not yet exposed by the OpenAPI automation-filter
face.

## Capability status check

The cross-language inventory is `conformance/capabilities.json`. It keeps the
implemented research slice, known gaps, and unverified production behavior
separate for Go and MoonBit. It does not produce one aggregate "conformant"
claim.

```powershell
./scripts/conformance-status.ps1
```

Pass `-RunId <id>` to inspect a fresh, non-overwriting result bundle created
under each package's `conformance/results/raw/<id>/` directory. The checker
compares stable case IDs and statuses with the checked-in result files; volatile
timestamps, ports, request IDs, and database-generated IDs are not compared.
Database probes without an isolated DSN remain explicitly unverified for that
run.

Create a fresh non-database result bundle from the Go package root:

```powershell
$runId = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ')
$goOut = Join-Path (Get-Location) "conformance/results/raw/$runId"
$moonRoot = (Resolve-Path ..\control-plane-moonbit).Path
$moonOut = Join-Path $moonRoot "conformance/results/raw/$runId"
if ((Test-Path $goOut) -or (Test-Path $moonOut)) { throw "Run ID already exists" }
New-Item -ItemType Directory -Force -Path $goOut, $moonOut | Out-Null
go run ./cmd/xh-go-cp-http-conformance -out (Join-Path $goOut 'http-basic.json')
go run ./cmd/xh-go-cp-auth-conformance -out (Join-Path $goOut 'auth-policy.json')
go run ./cmd/xh-go-cp-event-conformance -out (Join-Path $goOut 'event-catalog.json')
Push-Location $moonRoot
try {
  ./scripts/build.ps1
  ./scripts/jwt-conformance.ps1 -ResultPath (Join-Path $moonOut 'jwt-fixtures.json')
  ./scripts/event-conformance.ps1 -ResultPath (Join-Path $moonOut 'event-automation.json')
  ./scripts/smoke.ps1 -SkipBuild -ResultPath (Join-Path $moonOut 'http-basic.json') -TempRoot (Join-Path $moonOut 'tmp/smoke')
  ./scripts/go-http-compat.ps1 -SkipBuild -ResultPath (Join-Path $moonOut 'go-http-compat.json') -TempRoot (Join-Path $moonOut 'tmp/compat')
} finally {
  Pop-Location
}
./scripts/conformance-status.ps1 -RunId $runId
```

Go RAG/trigger and MoonBit PostgreSQL probes require isolated database
configuration. The status checker reports their stored evidence as historical
until those probes are explicitly rerun; it does not replace them with a
no-DSN `SKIP`.

## Trigger outbox database probe

`internal/triggerdb` is the GO-CP-004 database probe. It mirrors the V224/V231
`trigger_events`, `trigger_subscriptions`, `trigger_deliveries` and
`human_notifications` shape in a uniquely named disposable database. It never
writes a stack database or the production migration directory.

```powershell
$env:XH_GO_CP_TRIGGER_TEST_DSN = 'postgres://postgres@127.0.0.1:<isolated-port>/postgres?sslmode=disable'
go test ./internal/triggerdb -run TestTriggerOutboxProbe -v
go run ./cmd/xh-go-cp-trigger-probe -out conformance/results/trigger-outbox.json
```

When no DSN is set the probe returns one explicit `SKIP`. With a DSN it checks
17 cases: isolated database/roles, V224/V231-shaped schema, event and
subscription commit in one transaction, rollback leaves no event row,
`event_key` dedupe, immutable event facts, `(subscription_id, event_id)`
delivery dedupe, a delivery that reaches `attempts=8` and is CAS-settled to
`dead_letter`, cancelled deliveries staying out of the claimable set, an
`attempts=8` row accepted only for terminal settlement, one durable
`notify_human` notification bound to its delivery, worker read access, table
ownership, `NOSUPERUSER NOBYPASSRLS` app/worker roles, exclusive worker claims,
expired-lease reclaim, and stale-owner settlement rejection.

The probe does not execute Java action classes, HTTP subscription CRUD, a real
worker loop, lease-expiry races, webhook ingress, or file-event production. It
also does not prove Java/Go runtime parity; those remain `UNVERIFIED`.

## Trigger runtime slice

`internal/triggerruntime` is the executable producer/consumer slice for GO-CP-004.
It reuses the triggerdb connection and role pattern, but adds a real worker loop:

- `Producer.Publish` writes `trigger_events`, subscriptions and matching
  `trigger_deliveries` in one transaction; `event_key` replay returns the original
  event and creates no second delivery.
- `Producer.Publish` fans out only `handler_kind = 'automation'`; advice
  subscriptions do not enter the automation outbox. Advice parity is not
  implemented in this slice.
- `Worker.ClaimBatch` uses `FOR UPDATE SKIP LOCKED`, leases pending or expired
  deliveries, increments `attempts`, and never double-claims an unexpired lease.
- `Worker.Run` is the continuous claim loop; `RunBatch`/`RunOnce` expose one
  bounded poll for probes and tests.
- `Worker.ExecuteClaimed` rechecks the lease, subscription enabled state and
  automation depth before dispatch. A cancelled delivery or disabled
  subscription never invokes the action executor.
- The fixed `ActionExecutor` seam dispatches only `notify_human` in this slice.
  A successful action writes durable `human_notifications` and settles the
  delivery to `succeeded` in the same transaction.
- `wake_agent`, `start_agent_run` and `start_workspace_job` fail closed as
  `action_not_implemented` because no Consumer-owned Agent/Job domain port is
  wired here; the research slice does not fabricate Runs or Jobs.
- A transient action failure rolls back action effects, records `last_error`,
  schedules 2s/4s/8s/... retry, and settles `attempts=8` to `dead_letter`.
- A permanent action outcome dead-letters immediately; a disappeared target is
  settled as `cancelled`.
- The closed subscription-filter vocabulary (`sessionIds`, `runStatuses`,
  `jobStatuses`, `pathPrefixes`, `changeTypes`, `actorKinds`, `excludeActor`,
  `refs`) is validated and evaluated before a delivery is created. Unsupported
  filter keys and expressions are rejected; this is not a generic workflow
  engine.

```powershell
$env:XH_GO_CP_TRIGGER_TEST_DSN = 'postgres://postgres@127.0.0.1:<isolated-port>/postgres?sslmode=disable'
go test ./internal/triggerruntime -run TestTriggerRuntimeConformance -v
go run ./cmd/xh-go-cp-trigger-runtime -out conformance/results/trigger-runtime.json
```

Without a DSN the command writes one explicit `SKIP`. With a DSN it creates and
drops its own database and roles; it never writes a stack database or migration
directory.

Current result: 21 PASS / 0 FAIL / 2 UNSUPPORTED. The cases cover transactional fan-out, event and
delivery dedupe, continuous loop, concurrent exclusive claims, lease expiry,
retry/dead-letter, cancellation before dispatch, disabled subscription,
automation-depth guard, notify_human durability and replay idempotency.

Webhook ingress and file-event production remain `UNSUPPORTED` in this slice.
`webhook.received` is in the fixed catalog, but there is no HTTP ingress,
signature/time-window/nonce contract, or receipt plus event transaction.
`workspace.file.changed` has no durable source event identity here, so it must
not be used as an automation trigger. Both remain research boundaries; they are
not silently accepted.

The probe still does not prove Java worker parity, active-human reauthorization,
or a real Consumer-owned Agent/Job action port. Those remain `UNVERIFIED`.

## Automation subscription HTTP slice

`cmd/xh-go-cp` can expose the generated OpenAPI automation-subscription routes
when an isolated trigger database is supplied:

```powershell
$env:XH_GO_CP_RESEARCH_TOKEN = '<local-test-token>'
$env:XH_GO_CP_TRIGGER_DSN = 'postgres://<role>@127.0.0.1:<port>/<database>?sslmode=disable'
go run ./cmd/xh-go-cp
```

The implemented routes are:

- `GET /api/v1/workspaces/{workspaceId}/automation/subscriptions`
- `POST /api/v1/workspaces/{workspaceId}/automation/subscriptions`
- `PATCH /api/v1/workspaces/{workspaceId}/automation/subscriptions/{id}`
- `DELETE /api/v1/workspaces/{workspaceId}/automation/subscriptions/{id}`

The slice reuses the closed event/filter/action vocabulary, derives
`handler_kind` from `actionKind`, requires `expectedRevision` for PATCH/DELETE,
soft-disables on DELETE, and cancels pending deliveries when disabling. Advice
subscriptions are not writable through this automation face.

Without `XH_GO_CP_TRIGGER_DSN`, these four routes answer `501 UNSUPPORTED`
instead of fabricating an in-memory success. The static research bearer token
still represents one configured user principal
(`XH_GO_CP_RESEARCH_PRINCIPAL_ID`); production JWT validation, workspace
membership checks, and the `AUTOMATION_SELF_MANAGE`/`AUTOMATION_MANAGE` atom
evaluation remain outside this slice. The HTTP tests use a fake repository and
authority to verify self/manage visibility, revision conflicts, and delivery
cancellation without a database.
