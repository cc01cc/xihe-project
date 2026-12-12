# XH control-plane MoonBit research slice

A MoonBit implementation of the control plane, used to test whether this stack can carry the CP
HTTP and contract surfaces. It is not wired into Java, Agent, Runtime, UI, installer or workspace
gates.

The package is retained as an implementation track for a later CP version. Compatibility and cost
findings live in `docs/research/moonbit-cp-compatibility-cost.md`.

## 1. Toolchain

- `moon 0.1.20261126`
- `moonc v1.0.0-rc1+3c0520448`
- `moonrun 0.1.20261126`
- `moonbitlang/async@0.22.11`, plus `gmlewis/sha256@0.18.3` and `gmlewis/base64@0.16.15`

The public installer serves the toolchain from its `latest` channel. The bootstrap script installs
that channel and then fails unless the exact pinned version above is reported, so upstream drift
cannot silently change the test baseline.

Toolchain discovery order is `XH_MOONBIT_HOME`, the package `.toolchain/`, `MOON_HOME`,
`$HOME/.moon`, then `PATH`. A process with stale environment variables can therefore use an
existing user install without editing the persistent PATH.

```powershell
$env:XH_MOONBIT_HOME = "$HOME\.moon"
./scripts/build.ps1
```

The manifests are `moon.mod` and `moon.pkg`; the toolchain does not read JSON manifests.

## 2. What is real

- A native HTTP server from `moonbitlang/async/http`.
- `GET /api/v1/health` is public.
- `GET /api/v1/status` and `GET /api/v1/version` require a static local bearer token from
  `XH_MOON_CP_RESEARCH_TOKEN`.
- Bearer schemes are ASCII case-insensitive per RFC 6750; the token value itself stays case-sensitive.
- `version.commit` comes from `XH_MOON_CP_COMMIT`; a missing value is reported as JSON `null`, never
  invented.
- `X-Request-Id` values that are non-blank and at most 128 characters are propagated unchanged.
  Missing, blank or oversized values are replaced with a UUID v4, matching the Java
  `RequestIdFilter` boundary.
- Errors use the OpenAPI `ProblemDetails` envelope and carry `X-Request-Id`;
  `ProblemDetails.requestId` and the response header hold the same value.
- The service can stop after a bounded request count for smoke tests, closing the listener before
  process exit.
- JWT/HS256 verification consumes the shared `spec/fixtures/auth-policy/jwt-vectors.json` fixture:
  26 cases covering signature, algorithm, exp/nbf boundaries, token version and session version.
  The two fixture-declared security gaps are reported as `KNOWN_GAP`, not as parity passes.

## 3. Deliberately absent

- No JWT-authenticated routes, workspace, policy, database, RAG, Agent, Runtime, SSE or business
  handlers.
- The main package has no database dependency and never reads a DSN. A research-only probe under
  `probes/pg-probe` compiles the pure-MoonBit `moonbit-community/postgres@0.1.4` client and passes
  against a real PG 17.10 plus pgvector 0.8.5 instance. Limits are recorded in
  `docs/research/moonbit-cp-db-boundary.md`.
- The bearer token comparison is plain equality, not constant-time. Do not reuse this slice as
  production authentication.
- One request is served per connection; keep-alive reuse is not implemented.
- OS signal handling is not exposed. Bounded request count is the tested graceful-shutdown path.
- `status` is always `degraded` with `research: true`; it is not a health claim for production CP.

## 4. Build, test and run

```powershell
./scripts/bootstrap-toolchain.ps1
./scripts/build.ps1
./scripts/smoke.ps1
./scripts/jwt-conformance.ps1
./scripts/event-conformance.ps1
./scripts/go-http-compat.ps1 -SkipBuild
./scripts/pg-probe.ps1
```

```powershell
$env:XH_MOON_CP_RESEARCH_TOKEN = '<local-test-token>'
$env:XH_MOON_CP_COMMIT = (git -C ..\.. rev-parse HEAD)
./scripts/run.ps1
```

The default address is `127.0.0.1:18081`. `XH_MOON_CP_MAX_REQUESTS=0` means unbounded; a positive
value stops after that many HTTP requests.

`moon test --target native` covers the JWT fixture, the atom structure guard and non-canonical atom
semantics, a strict reader for the Go HTTP manifest, and the event-automation contract. The
canonical atom case and BCrypt remain unsupported.

## 5. Conformance results

Result files live in `conformance/results/`. They separate `PASS`, `SKIP` and `FAIL`:

- `PASS`: the request was sent and every declared expectation matched.
- `SKIP`: the request was sent and the declared current behavior matched, but the case is a known
  research gap rather than parity. The reason is stored in `skipReason`; a SKIP that stops matching
  becomes `FAIL`.
- `FAIL`: the request or expectation did not match; the runner exits non-zero.

| Runner | Registered result |
|---|---|
| HTTP smoke | 17 fixture requests and 3 negative scenarios pass; no `SKIP` left |
| JWT fixture | 26 cases: 24 `PASS` plus 2 `KNOWN_GAP` |
| Go HTTP compatibility | 12 cases: 8 exact matches, 4 registered differences, 0 `FAIL` |
| Event automation contract | 9 cases: 7 `PASS` plus 2 `SKIP` |
| Atom fixtures | 21 non-canonical cases; canonical case explicitly skipped; BCrypt not covered |

Runner details:

- The smoke script starts a real listener, checks HTTP status and JSON shape, the unauthorized
  envelope, missing build metadata and port-conflict failure, then writes
  `conformance/results/http-basic.json`.
- The JWT runner loads the shared fixture through an absolute path, evaluates every case and writes
  `conformance/results/jwt-fixtures.json`; any deviating verdict exits non-zero.
- The Go HTTP compatibility runner reads `packages/control-plane-go/conformance/fixtures/http-basic.json`
  directly, runs it against the MoonBit listener and writes `conformance/results/go-http-compat.json`.
  A `KNOWN_DIFF` must match one of the recorded implementation boundaries; any other mismatch is
  `FAIL`.
- The event-catalog structure test reads the shared `spec/events/asyncapi.json` and
  `spec/events/fixtures/manifest.json`: 8 channels, 8 operations, 8 event types, 6 valid and 4
  invalid fixtures, 3 dedupe cases, and the advice versus automation action split. Every channel
  must also declare its delivery mode and active/reserved status: 7 active, 1 reserved. It does not
  validate JSON Schema instances, evaluate subscription filtering, persist deliveries or execute
  actions.
- The event-automation runner reads the same manifest, evaluates the three `dedupeCases` against a
  pure in-memory outbox model and checks retry, dead-letter and cancel transitions. It writes
  `conformance/results/event-automation.json`. The two `SKIP` cases are the PostgreSQL runtime
  outbox and the concurrent worker loop: this slice has no DB and no listener, so there is nothing
  to clean up and no production schema write to claim.
- The atom fixture tests read `spec/fixtures/auth-policy/atom-decisions.json` without copying
  constants. `atom_eval.mbt` covers all 21 non-canonical cases: level intersection, structured
  `*`/`**` globs, `fs:` prefixes, credential resources, scope/capability, grant-write and unknown
  actions. The canonical case (normalized JSON plus SHA-256) is explicitly skipped rather than
  counted as a pass.

The JWT, event, HTTP smoke and Go HTTP compatibility runners accept `-ResultPath`; the HTTP runners
also accept `-TempRoot`. These optional parameters let a conformance pass write a new raw result
bundle without replacing the checked-in result files.

## 6. Known differences from the Go lane

The Go-client compatibility probe reports 8 exact matches and 4 explicit differences: service
identity, configured `stackId`, request-id character validation, and generated-route `501` behavior.

Java remains canonical for request IDs, so a non-blank value containing spaces is preserved by
MoonBit while Go rejects it.
