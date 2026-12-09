# XH control-plane MoonBit research slice

MoonBit implementation for task-1765/task-1767/task-1768. It is not wired into
Java, Agent, Runtime, UI, installer or workspace gates yet, but it is **retained
as an implementation track for a post-MVP CP version** (user ruling
2026-12-09: keep the whole package; the Go and MoonBit versions are to be
implemented after MVP). Compatibility and cost are recorded in
`docs/research/moonbit-cp-compatibility-cost.md`.

## Toolchain

- `moon 0.1.20261126` (`ccd306a`, 2026-11-26)
- `moonc v1.0.0-rc1+3c0520448`
- `moonrun 0.1.20261126`
- `moonbitlang/async@0.22.11`

The public installer serves the toolchain from its `latest` channel. The
bootstrap script installs that channel and then fails unless the exact pinned
version above is reported, so a future drift cannot silently change the test
baseline.

Toolchain discovery order is `XH_MOONBIT_HOME`, package `.toolchain/`,
`MOON_HOME`, `$HOME/.moon`, then `PATH`. A Codex process with stale environment
variables can therefore use an existing user install without editing the
persistent PATH.

```powershell
$env:XH_MOONBIT_HOME = "$HOME\.moon"
./scripts/build.ps1
```

Current MoonBit uses `moon.mod` and `moon.pkg`. The task wording
`moon.mod.json`/`moon.pkg.json` is treated as the manifest pair; the toolchain
does not consume JSON manifests.

## What is real

- Native HTTP server from `moonbitlang/async/http`.
- `GET /api/v1/health` is public.
- `GET /api/v1/status` and `GET /api/v1/version` require a static local bearer
  token from `XH_MOON_CP_RESEARCH_TOKEN`.
- Bearer auth schemes are ASCII case-insensitive per RFC 6750; the token value
  itself remains case-sensitive.
- `version.commit` comes from `XH_MOON_CP_COMMIT`; a missing value is reported
  as JSON `null`, not invented.
- `X-Request-Id` values that are non-blank and at most 128 characters are
  propagated unchanged. Missing, blank or oversized values are replaced with a
  UUID v4, matching the Java `RequestIdFilter` boundary.
- Errors use the OpenAPI `ProblemDetails` envelope and carry `X-Request-Id`;
  `ProblemDetails.requestId` and the response header are the same value.
- The service can stop after a bounded request count for smoke tests, which
  closes the listener before process exit.
- JWT/HS256 verification consumes the shared
  `spec/fixtures/auth-policy/jwt-vectors.json` fixture: 26 cases including
  signature, algorithm, exp/nbf boundaries, token version and session version.
  The two fixture-declared security gaps are reported as `KNOWN_GAP`, not as
  ordinary parity passes.

## Deliberately absent

- No JWT-authenticated HTTP routes, workspace, policy, database, RAG, Agent,
  Runtime, SSE or business handlers.
- The main package has no database dependency and never reads a DSN. A separate
  research-only probe under `probes/pg-probe` compiled the pure-MoonBit
  `moonbit-community/postgres@0.1.4` client and passed a real PG17.10 +
  pgvector 0.8.5 probe. Results and limits are in
  `docs/research/moonbit-cp-db-boundary.md`.
- The bearer token comparison is plain equality, not constant-time.
- One request is served per connection; keep-alive reuse is not implemented.
- OS signal handling is not exposed by the current slice. Bounded request count
  is the tested graceful-shutdown path.
- `status` is always `degraded` with `research: true`; it is not a health claim
  for production CP.

## Build and test

```powershell
./scripts/bootstrap-toolchain.ps1
./scripts/build.ps1
./scripts/smoke.ps1
./scripts/jwt-conformance.ps1
./scripts/event-conformance.ps1
./scripts/go-http-compat.ps1 -SkipBuild
./scripts/pg-probe.ps1
```

The smoke script starts a real listener, checks HTTP status and JSON shape,
checks the unauthorized envelope, checks missing build metadata, and verifies
port-conflict failure. Results are written to
`conformance/results/http-basic.json`.

The JWT runner loads the shared auth-policy fixture through an absolute path,
evaluates all cases, and writes `conformance/results/jwt-fixtures.json`. It
exits non-zero if any expected verdict differs. The summary separates ordinary
`PASS` from manifest-declared `KNOWN_GAP` cases.

The Go HTTP compatibility runner reads
`packages/control-plane-go/conformance/fixtures/http-basic.json` directly,
executes it against the MoonBit listener and writes
`conformance/results/go-http-compat.json`. A `KNOWN_DIFF` must match one of the
recorded implementation boundaries; any other mismatch is `FAIL`.

The event-catalog structure test reads the shared `spec/events/asyncapi.json`
and `spec/events/fixtures/manifest.json`. It checks 8 channels, 8 operations, 8
event types, 6 valid and 4 invalid fixtures, 3 dedupe cases, and the advice
versus automation action split. The 2026-12-04 rerun also requires every channel
to declare a known advice/automation delivery and active/reserved status: 7
active, 1 reserved. It does not validate JSON Schema instances, evaluate
subscription filtering, persist deliveries or execute any action.

The event-automation contract runner also reads the shared manifest, but
evaluates the three `dedupeCases` against a pure in-memory outbox model and
checks retry/dead-letter/cancel transitions. It writes
`conformance/results/event-automation.json` with explicit `PASS`, `SKIP` and
`FAIL` statuses. Current reading: 9 total / 7 PASS / 2 SKIP / 0 FAIL. The two
skips are the PostgreSQL runtime outbox and concurrent worker loop; this slice
has no DB or listener, so there is nothing to clean up and no production schema
write to claim. The result records `worktreeDirty=true` because other lanes had
unrelated WIP when it was generated.

The atom fixture tests read `spec/fixtures/auth-policy/atom-decisions.json`
without copying constants. `atom_eval.mbt` covers all 21 non-canonical cases:
level intersection, structured `*`/`**` globs, `fs:` prefixes, credential
resources, scope/capability, grant-write and unknown actions. The canonical
case (normalized JSON plus SHA-256) is explicitly skipped rather than counted as
a pass. BCrypt vectors are not covered.

Fixture runner command:

```powershell
./scripts/jwt-conformance.ps1
```

The JWT, event, HTTP smoke, and Go HTTP compatibility runners accept
`-ResultPath`; the HTTP runners also accept `-TempRoot`. These optional
parameters let a conformance pass write a new raw result bundle without
replacing the checked-in result files.

The fixture separates `PASS`, `SKIP`, and `FAIL`:

- `PASS`: the request was sent and every declared expectation matched.
- `SKIP`: the request was still sent and the declared current behavior matched,
  but the case is a known research gap rather than parity. The reason is stored
  in `skipReason`; a SKIP that stops matching becomes `FAIL`.
- `FAIL`: the request or expectation did not match; the smoke exits non-zero.

The HTTP/auth fixture covers lowercase and mixed-case bearer schemes, plus
request-ID propagation and replacement. RFC 6750 says the auth scheme is
case-insensitive, and both variants now match the Go research surface. No HTTP
fixture case remains a `SKIP`: 17 fixture requests and 3 negative scenarios pass
against a real listener.

The Go-client compatibility probe reports 8 exact matches and 4 explicit
differences: service identity, configured `stackId`, request-id character
validation, and generated-route `501` behavior. Java remains canonical for
request IDs, so a non-blank value with spaces is preserved by MoonBit while Go
rejects it.

`moon test --target native` currently runs 36 tests. It includes the 26-case
JWT fixture, the 22-case atom structure guard and the 21 non-canonical atom
semantics cases, a strict reader for the 12-case Go HTTP manifest, and the
9-case event-automation contract. The canonical atom case and BCrypt remain
unsupported.

The bearer token is still plain equality, not constant-time comparison. Do not
reuse this slice as production authentication.

## Run

```powershell
$env:XH_MOON_CP_RESEARCH_TOKEN = '<local-test-token>'
$env:XH_MOON_CP_COMMIT = (git -C ..\.. rev-parse HEAD)
./scripts/run.ps1
```

Default address is `127.0.0.1:18081`. `XH_MOON_CP_MAX_REQUESTS=0` means
unbounded; a positive value stops after that many HTTP requests.
