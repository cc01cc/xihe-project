# Go CP contract research slice

This directory is the task-1760 research lane for validating the OpenAPI 3.1 to Go
server path. It is not a second CP, does not connect to PostgreSQL, and is not
wired into the Java, Agent, Runtime, UI, installer, or workspace gates.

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
- No database, RAG, Agent, Runtime, MCP, SSE, or business handlers.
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
