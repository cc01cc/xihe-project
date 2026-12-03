# control-plane-go contract research slice

This package (`A03-xihe/packages/control-plane-go`) is the task-1760 Go CP
research lane for validating the OpenAPI 3.1 to Go server path. It is not a
second CP, and is not wired into the Java, Agent, Runtime, UI, installer, or
workspace gates. The only PostgreSQL code is an explicitly isolated research
probe that creates and drops its own disposable database.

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
`NOSUPERUSER NOBYPASSRLS` app and audit roles, and drops both database and roles
afterward.

```powershell
$env:XH_GO_CP_RAG_TEST_DSN = 'postgres://postgres@127.0.0.1:<isolated-port>/postgres?sslmode=disable'
go test ./internal/ragprobe -run TestRagDataPlaneProbe -v
go run ./cmd/xh-go-cp-rag-probe -out conformance/results/rag-data-plane.json
```

The probe checks 13 cases: isolated database creation, V235-shaped
`vector(768)` schema with partition and HNSW cosine indexes, fail-closed and
forced RLS metadata, non-superuser/non-BYPASSRLS app role, workspace-A ingest,
cosine search, cross-workspace invisibility, partitioned delete, durable
`rag.ingest`/`rag.search` audit rows, and absence of chunk text in audit details.
It does not verify Java CP parity, Agent embedding leases, HTTP `/api/v1/rag/*`,
or production migration ownership; those remain `UNSUPPORTED` or `UNVERIFIED`
in this research lane.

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
- `Worker.ClaimDue` uses `FOR UPDATE SKIP LOCKED`, leases one pending or expired
  delivery, increments `attempts`, and never double-claims an unexpired lease.
- `Worker.RunOnce` executes only the fixed `notify_human` action in this slice.
  A successful action writes durable `human_notifications` and settles the
  delivery to `succeeded` in the same transaction.
- A failed action records `last_error`, schedules 2s/4s/8s/... retry, and settles
  `attempts=8` to `dead_letter`.
- The closed subscription-filter vocabulary (`sessionIds`, `runStatuses`,
  `jobStatuses`, `pathPrefixes`, `changeTypes`, `actorKinds`, `excludeActor`,
  `refs`) is validated and evaluated before a delivery is created. Unsupported
  filter keys and expressions are rejected; this is not a generic workflow
  engine.
- The worker still executes only the fixed `notify_human` action in this slice;
  all other actions fail explicitly.

```powershell
$env:XH_GO_CP_TRIGGER_TEST_DSN = 'postgres://postgres@127.0.0.1:<isolated-port>/postgres?sslmode=disable'
go test ./internal/triggerruntime -run TestTriggerRuntimeConformance -v
go run ./cmd/xh-go-cp-trigger-runtime -out conformance/results/trigger-runtime.json
```

Without a DSN the command writes one explicit `SKIP`. With a DSN it creates and
drops its own database and roles; it never writes a stack database or migration
directory. Last recorded result before the filter slice: 13/13 PASS. The probe
still does not prove Java worker parity, active-human reauthorization, filter
evaluation, webhook ingress, or file-event production; those remain
`UNVERIFIED`.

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
