# control-plane-go contract research slice

A Go implementation of the control plane, used to validate the OpenAPI 3.1 to Go server path.
It is not wired into the Java control plane, Agent, Runtime, UI, installer or workspace gates.
The package is retained as an implementation track for a later CP version.

The only PostgreSQL code lives in explicitly isolated research probes that create and drop their
own disposable database.

## 1. What is real

- `oapi-codegen` v2.9.0 reads `spec/protocol/http/openapi.yaml` and emits the models plus 526 chi
  routes into `internal/openapi/api.gen.go`.
- Five `system` operations have handlers: `health`, `serviceStatus`, `deploymentVersion`,
  `ingestLogs`, `ingestTelemetry`.
- `version` reads this binary's version and VCS commit from Go build metadata.
- Every other generated operation keeps the generated `501` placeholder.
- HTTP errors use the OpenAPI `ProblemDetails` envelope and carry `X-Request-ID`.

## 2. What is deliberately absent

- No JWT, session, workspace or policy evaluation. `Authorization: Bearer` is a static local
  research gate read from `XH_GO_CP_RESEARCH_TOKEN`.
- No database-backed production RAG, Agent, Runtime, MCP, SSE or business handlers.
- No claim that `GET /api/v1/status` represents a healthy production CP: the response is
  `degraded` and marks `research: true`.
- `logs` and `telemetry` answer `501 UNSUPPORTED` instead of silently dropping data.

## 3. Generate

The generator version is a Go tool dependency in `go.mod`.

```powershell
./scripts/generate.ps1
./scripts/generate.ps1 -Check
```

`-Check` verifies the recorded hashes in `config/spec.sha256` and `config/generated.sha256`
without rewriting the generated file.

The OpenAPI naming collision is resolved by `config/session-isolation.overlay.yaml` without editing
the canonical spec:

- `components.schemas.SessionIsolation` becomes the Go type `SessionIsolationView`.
- The inline `Session.isolation` enum keeps the generated name `SessionIsolation`.

## 4. Run and verify

```powershell
$env:XH_GO_CP_RESEARCH_TOKEN = '<local-test-token>'
go run ./cmd/xh-go-cp
```

The default bind address is `127.0.0.1:18080`. Override it with `XH_GO_CP_ADDR`; optional identity
inputs are `XH_GO_CP_STACK_ID` and `XH_GO_CP_RELEASE_CHANNEL`. The static research token represents
one configured principal, `XH_GO_CP_RESEARCH_PRINCIPAL_ID`.

```powershell
go test ./...
go vet ./...
```

## 5. Windows service research entry

On Windows the same binary auto-detects SCM startup with `windows/svc.IsWindowsService()`; the
console path is unchanged. SCM registration and installer integration are not performed by the
repository.

- `XH_GO_CP_RESEARCH_TOKEN` is required.
- `XH_GO_CP_LOG_PATH` is recommended in service mode; logs are JSON and also go to stderr in
  console mode.
- `XH_GO_CP_TRIGGER_DSN` is optional. When set, the process must connect before serving, and a
  connection failure rejects startup.
- RAG is not wired into this binary and is not a startup dependency.
- The SCM handler reports `StartPending` and `Running`, handles `Interrogate`, `Stop` and
  `Shutdown`, and bounds HTTP shutdown to 10 seconds.

The handler is covered by a Windows-only lifecycle unit test. Real service registration,
installed-service start and stop, and SCM exit-code observation remain `UNVERIFIED`.

## 6. Minimal packaging baseline

Measured on Windows with Go 1.27.3, console path, no trigger DSN:

- `go build -trimpath -ldflags "-s -w"`: 13,781,504 bytes (13.14 MiB); 978 ms with a warm cache.
- Default `go build ./cmd/xh-go-cp`: 19,810,816 bytes (18.89 MiB).
- Process start to first successful `/api/v1/health`: 510, 526 and 621 ms over three runs
  (median 526 ms).
- Stable working set after one second: 15.18–15.23 MiB; private memory 50.18–51.32 MiB.
- Idle CPU over one-second samples: 0.0 ms (0.00% of one core) in all three runs.

These are research-process baselines, not a production capacity claim. No Java CP jar was measured
in the same run, so a same-method Java comparison is `UNVERIFIED`.

## 7. HTTP conformance

`conformance/fixtures/http-basic.json` drives the same HTTP and auth cases through `httptest` and
the real generated router.

The loader rejects duplicate JSON keys, trailing values, unknown fields, duplicate case names,
non-slash paths, unknown HTTP methods and out-of-range statuses before any request runs.

```powershell
go test ./internal/conformance ./internal/httpapi -count=1
go run ./cmd/xh-go-cp-http-conformance `
  -manifest conformance/fixtures/http-basic.json `
  -out conformance/results/http-basic.json
```

Registered result: 12 of 12 `PASS`. The fixture covers public health, missing and invalid Bearer
tokens, case-insensitive Bearer scheme, 405, invalid request-id replacement, research-only status,
explicit 501 and unknown-route 404.

## 8. RAG data-plane probe

`internal/ragprobe` never writes a stack database or the production migration directory.
With no DSN it returns one explicit `SKIP`.

With a DSN it creates a uniquely named disposable database, applies a probe-local copy of the
`document_chunks` shape, creates `NOSUPERUSER NOBYPASSRLS` app and audit roles plus a non-login
table owner role, and drops the database and roles afterwards.

If PostgreSQL is reachable but the `vector` extension is absent, the probe returns an explicit
`rag.environment` `SKIP` instead of turning an environment gap into a probe failure.

```powershell
$env:XH_GO_CP_RAG_TEST_DSN = 'postgres://<admin-user>@127.0.0.1:<isolated-port>/<admin-database>?sslmode=disable'
go test ./internal/ragprobe -run TestRagDataPlaneProbe -v
go run ./cmd/xh-go-cp-rag-probe -out conformance/results/rag-data-plane.json
```

Any disposable `pgvector/pgvector:pg17` container is enough:

```powershell
docker run -d --rm --name xh-rag-probe -e POSTGRES_PASSWORD=<random> \
  -p 127.0.0.1:55439:5432 pgvector/pgvector:pg17
# wait for pg_isready, point the DSN at /postgres, then docker stop xh-rag-probe
```

The admin DSN only needs a role that can create the disposable database, its probe roles and the
`vector` extension; the probe creates the extension inside the disposable database.

The probe checks 19 cases:

- schema and roles: isolated database creation, `vector(768)` schema with partition and HNSW
  cosine indexes, fail-closed RLS metadata, non-owner and non-BYPASSRLS app role, migrator-owned table;
- data operations: workspace-A ingest, same-id vector upsert, embedding-profile partition
  isolation, cosine search, cross-workspace read and delete rejection, profile-scoped stats;
- audit and leases: hash-only lease rows, durable `rag.ingest/search/stats/delete` audit rows, and
  absence of chunk text in audit details.

Registered result: 19 `PASS`, 0 `SKIP`, 0 `FAIL` against PostgreSQL 17.10 and pgvector 0.8.5.
The probe does not verify Java CP parity, the Java provider lease service or provider dispatch,
HTTP `/api/v1/rag/*`, Flyway, or production migration ownership; those stay `UNSUPPORTED` or
`UNVERIFIED`.

## 9. Auth policy conformance

`internal/authconformance` consumes the shared, frozen `spec/fixtures/auth-policy/` contract.
It copies no Java test constants and does not connect to PostgreSQL.

```powershell
go test ./internal/authconformance
go run ./cmd/xh-go-cp-auth-conformance -out conformance/results/auth-policy.json
```

The runner:

- rejects duplicate JSON keys, unknown vector fields, duplicate case ids and version drift before
  evaluating anything;
- verifies the raw SHA-256 of every fixture file and the canonical atom SHA-256;
- evaluates all JWT, BCrypt and atom cases with pinned `github.com/golang-jwt/jwt/v5` and
  `golang.org/x/crypto/bcrypt`;
- reports `PASS`, `KNOWN_GAP` or `FAIL` per case and never treats a known gap as a pass;
- writes a deterministic result JSON with no token, password, hash or key material.

Registered result: 60 fixture cases (26 JWT, 12 BCrypt, 22 atom decisions) plus one BCrypt
long-password probe. The two JWT known gaps (`iss`/`aud` not validated, missing `exp` accepted) are
`KNOWN_GAP`; the BCrypt 73-byte match probe reproduces the manifest's truncation asymmetry.

## 10. Event automation semantics

`internal/eventconformance/automation.go` is a pure in-memory reference model for the event
automation contract. It has no database, worker, clock or goroutine. It freezes:

- `(subscriptionId, dedupeKey)` identity and one side effect per delivery;
- the same delivery id on claim and replay;
- retry after 2s, 4s, 8s and so on, capped at 300s;
- dead-letter on the eighth failure, with no automatic revival;
- cancellation of pending deliveries without reopening terminal states.

`automation_test.go` also runs the shared `dedupeCases` manifest through this model.
The six outbox tests plus the 25-case catalog, schema and semantics suite do not establish
producer or consumer runtime parity.

The catalog suite also checks each channel's origin, visibility, advice/automation split,
occurrence and source identity, and task CAS flags against the frozen AsyncAPI metadata.

`origins`, `subjectTypes` and typed `refs` exist in the shared subscription schema but are not yet
exposed by the OpenAPI automation-filter face.

## 11. Capability status check

`conformance/capabilities.json` is the cross-language inventory. It keeps the implemented research
slice, known gaps and unverified production behavior separate for Go and MoonBit; it does not
produce one aggregate "conformant" claim.

```powershell
./scripts/conformance-status.ps1
```

Pass `-RunId <id>` to inspect a fresh, non-overwriting result bundle created under each package's
`conformance/results/raw/<id>/` directory.

The checker compares stable case ids and statuses with the checked-in result files; volatile
timestamps, ports, request ids and database-generated ids are not compared. Database probes without
an isolated DSN stay explicitly unverified for that run.

Non-database bundles can be produced from the Go package root:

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

The Go RAG and trigger probes and the MoonBit PostgreSQL probe need isolated database
configuration. The status checker reports their stored evidence as not verified for that run until
those probes are rerun; it does not replace them with a no-DSN `SKIP`.

## 12. Trigger outbox database probe

`internal/triggerdb` mirrors the `trigger_events`, `trigger_subscriptions`, `trigger_deliveries` and
`human_notifications` shape in a uniquely named disposable database. It never writes a stack
database or the production migration directory.

```powershell
$env:XH_GO_CP_TRIGGER_TEST_DSN = 'postgres://postgres@127.0.0.1:<isolated-port>/postgres?sslmode=disable'
go test ./internal/triggerdb -run TestTriggerOutboxProbe -v
go run ./cmd/xh-go-cp-trigger-probe -out conformance/results/trigger-outbox.json
```

Without a DSN the probe returns one explicit `SKIP`. With a DSN it checks 17 cases:

- transaction shape: isolated database and roles, event and subscription commit in one transaction,
  rollback leaving no event row, immutable event facts;
- dedupe and settlement: `event_key` dedupe, `(subscription_id, event_id)` delivery dedupe, a
  delivery reaching `attempts=8` and CAS-settled to `dead_letter`, cancelled deliveries staying out
  of the claimable set;
- notifications, roles and claims: one durable `notify_human` notification bound to its delivery,
  worker read access, table ownership, `NOSUPERUSER NOBYPASSRLS` roles, exclusive worker claims,
  expired-lease reclaim, stale-owner settlement rejection.

The probe does not execute Java action classes, HTTP subscription CRUD, a real worker loop,
lease-expiry races, webhook ingress or file-event production, and it does not prove Java/Go runtime
parity; those remain `UNVERIFIED`.

## 13. Trigger runtime slice

`internal/triggerruntime` is the executable producer and consumer slice. It reuses the triggerdb
connection and role pattern and adds a real worker loop:

- `Producer.Publish` writes `trigger_events`, subscriptions and matching `trigger_deliveries` in one
  transaction; an `event_key` replay returns the original event and creates no second delivery.
- `Producer.Publish` fans out only `handler_kind = 'automation'`; advice subscriptions do not enter
  the automation outbox, and advice parity is not implemented here.
- `Worker.ClaimBatch` uses `FOR UPDATE SKIP LOCKED`, leases pending or expired deliveries,
  increments `attempts` and never double-claims an unexpired lease.
- `Worker.Run` is the continuous claim loop; `RunBatch` and `RunOnce` expose one bounded poll for
  probes and tests.
- `Worker.ExecuteClaimed` rechecks the lease, subscription state and automation depth before
  dispatch. A cancelled delivery or disabled subscription never invokes the action executor.
- The fixed `ActionExecutor` seam dispatches only `notify_human`. A successful action writes a
  durable `human_notifications` row and settles the delivery to `succeeded` in the same transaction.
- `wake_agent`, `start_agent_run` and `start_workspace_job` fail closed as `action_not_implemented`
  because no Consumer-owned Agent or Job domain port is wired here.
- A transient action failure rolls back action effects, records `last_error`, schedules
  2s/4s/8s/... retries, and settles `attempts=8` to `dead_letter`.
- A permanent action outcome dead-letters immediately; a disappeared target settles as `cancelled`.
- The closed subscription-filter vocabulary (`sessionIds`, `runStatuses`, `jobStatuses`,
  `pathPrefixes`, `changeTypes`, `actorKinds`, `excludeActor`, `refs`) is validated and evaluated
  before a delivery is created. Unsupported filter keys and expressions are rejected; this is not a
  generic workflow engine.

```powershell
$env:XH_GO_CP_TRIGGER_TEST_DSN = 'postgres://postgres@127.0.0.1:<isolated-port>/postgres?sslmode=disable'
go test ./internal/triggerruntime -run TestTriggerRuntimeConformance -v
go run ./cmd/xh-go-cp-trigger-runtime -out conformance/results/trigger-runtime.json
```

Without a DSN the command writes one explicit `SKIP`. With a DSN it creates and drops its own
database and roles.

Registered result: 23 cases, 21 `PASS`, 0 `FAIL`, 2 `UNSUPPORTED`.

Coverage includes transactional fan-out, event and delivery dedupe, the continuous loop, concurrent
exclusive claims, lease expiry, retry and dead-letter, cancellation before dispatch, disabled
subscription, automation-depth guard, and notify_human durability with replay idempotency.

Webhook ingress and file-event production remain `UNSUPPORTED`. `webhook.received` is in the fixed
catalog but has no HTTP ingress, signature/time-window/nonce contract or receipt-plus-event
transaction.

`workspace.file.changed` has no durable source event identity here, so it must not be used as an
automation trigger.

The probe also does not prove Java worker parity, active-human reauthorization or a real
Consumer-owned Agent/Job action port; those remain `UNVERIFIED`.

## 14. Automation subscription HTTP slice

`cmd/xh-go-cp` exposes the generated automation-subscription routes when an isolated trigger
database is supplied:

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

The slice reuses the closed event, filter and action vocabulary, derives `handler_kind` from
`actionKind`, requires `expectedRevision` for PATCH and DELETE, soft-disables on DELETE, and cancels
pending deliveries when disabling. Advice subscriptions are not writable through this face.

Without `XH_GO_CP_TRIGGER_DSN` these four routes answer `501 UNSUPPORTED` instead of fabricating an
in-memory success.

The static research token still represents one configured principal; production JWT validation,
workspace membership checks and `AUTOMATION_SELF_MANAGE` / `AUTOMATION_MANAGE` atom evaluation
remain outside this slice.

HTTP tests use a fake repository and authority to verify self/manage visibility, revision conflicts
and delivery cancellation without a database.
