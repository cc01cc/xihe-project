---
title: DEV-046 - Build Cache, Versioning, and Worktree
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 46
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-046: Build Cache, Versioning, and Worktree

This is the build-and-delivery volume split from [DEV-002](DEV-002-developer-guide.md).
It covers the Rust build cache, independent module versions, commit messages, the
worktree pool and development data.
Run modes are [DEV-043](DEV-043-runtime-modes.md); tests are
[DEV-045](DEV-045-test-entry-points.md).

## 1. Rust build cache

`XH_CARGO_TARGET_ROOT` decides where cargo output lives.
The machine value belongs in the gitignored `mise.local.toml`; no machine path is
committed.
The layout is `<root>/{main,stack-N,e2e}`; a linked worktree adds one
`<root>/<worktree-dir>/` level so two lanes on the same stack id cannot overwrite each
other's executable.

Precedence:

1. `CARGO_TARGET_DIR`
2. `XH_CARGO_TARGET_ROOT`
3. The legacy derivation under the workspace `.tmp`.

With no variable set, behaviour is the legacy behaviour.
A relative or non-existent root fails fast instead of silently building elsewhere.
Exporting the variable in a shell does not beat `mise`'s own environment; change
`mise.local.toml` or re-run the environment script.

`.cargo/config.toml` is generated, not committed.
`scripts/worktree-env.ps1` writes `target-dir` from the resolved root:
`<root>/main` for the primary checkout and `<root>/<worktree-dir>/main` for a linked
worktree.
The generated value must stay byte-identical to the wrapper's value, otherwise bare
`cargo` and the wrapper use two targets.

```powershell
cd packages/runtime
cargo metadata --format-version 1 --no-deps |
  node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>console.log(JSON.parse(s).target_directory))"
```

Every mise cargo task goes through `scripts/cargo-run.mjs`.
The wrapper inherits stdio, passes the exit code through verbatim, and injects the
target only when `XH_CARGO_TARGET_ROOT` is set and `CARGO_TARGET_DIR` is not.
`cargo fetch` stays bare because it writes `CARGO_HOME`, not the target directory.

Use one target per worktree.
Pointing several worktrees at one target serialises builds on the target lock, and on
Windows a running service holds the executable, so the other build fails.

`mise run clean:runtime-sweep` touches only the single target resolved by the current
`cargo metadata`; it never scans other projects.
Its size thresholds and units come from the script's own help/config, not from prose.
`mise run clean` is permanent and does not use the recycle bin; stop services and
builds first.

## 2. Independent module versions

The four core modules version independently.
Each manifest is the only authority; business code must not contain a version literal.
The Go and MoonBit research tracks use their own manifests and do not participate in the
mainline release version.

| Module | Authority | Runtime projection |
|---|---|---|
| UI | `packages/ui/package.json` `version` | Vite `define` → `VITE_XIHE_SERVICE_VERSION` |
| CP | `packages/control-plane/pom.xml` `<version>` | Maven-filtered `pom.properties` → `GET /api/v1/version` and MCP `clientInfo` |
| Agent | `packages/agent/pyproject.toml` `version` | `importlib.metadata.version("xihe-agent")` → health and `/version` |
| Runtime | `packages/runtime/Cargo.toml` `version` | `env!("CARGO_PKG_VERSION")` → `/ready` and `/version` |

### Bump checklist

1. Pick the module and semver: in 0.x, breaking or feature work is minor; fixes and
   internal work are patch.
2. Change only that module's manifest version.
   Do not hand-edit the module entry in `uv.lock`, `Cargo.lock` or `pnpm-lock.yaml`.
3. If needed, refresh locks with the owning tool: `uv lock`, `cargo check` (or
   `cargo update -p xihe-runtime`), or `pnpm install --lockfile-only`.
4. Add an entry under `[Unreleased]` in the root `CHANGELOG.md`.
   On release, move it to the version heading.
5. Check the version parity by hand (the former `check-versions.mts` gate was retired with `packages/xhkit`); there is no current executor, so a version bump has to be verified manually across manifests.
6. Restart the module and confirm Agent health, Runtime `/ready`
   `GET /api/v1/version` and Settings → Monitoring agree.
7. Update affected doc references in the same batch; do not copy a drifting version
   number into a README.

### Deployment identity

`GET /api/v1/version` returns:

- `stackId`: `XIHE_STACK_ID`, default `stack-1`; this is the only module surface
  allowed to read it.
- `releaseChannel`: `XIHE_RELEASE_CHANNEL` (`stable|beta|dev`, default `dev`).
- `startedAt`: CP process start time.
- `commit` and `modules.*.commit`: `XIHE_BUILD_COMMIT`; `null` when not injected.
- `modules.cp/agent/runtime`: module versions; an unreachable Agent or Runtime yields
  `null` for that module while the endpoint still returns 200.
- No `modules.ui`: the UI displays its own `VITE_XIHE_SERVICE_VERSION`.

Limitation: an IDE that does not run Maven resource filtering can leave
`@project.version@` in `pom.properties`.
`BuildVersion` rejects it and returns `null` with a WARN.
Use `mvn spring-boot:run` or a Maven build for a real version.
Commits are never fabricated; without build or deploy injection the UI shows
"not injected".

## 3. Commit messages, worktree and development data

### Commit messages

The first line is `<type>(<scope>): <summary>`; it has no emoji, no trailing period
and does not start with "update", "modify", "adjust", "optimise", "handle", "improve"
or "tidy".
Say what changed.
Put the body after a blank line.

Suggested body sections: `Why:`, `What:`, `Verify:`, `Risk:`.
Describe why and how it was verified; do not repeat the diff.

Before merging a branch, review its own history by hand: the former `check-commit-msg.mts` gate was retired with `packages/xhkit` and has no current executor; the subject/body convention in the root `AGENTS.md` is enforced by review only.

The gate only reads history on `develop`; over-wide or unreferenced commits inside a
branch surface after the merge.
The allowlist accepts only committed facts already on `develop` that cannot be
rewritten; every entry needs a reason and bulk back-filling is forbidden.

### Worktree pool

Isolated A03 work reuses an existing pool slot.
The order between a resident module-branch slot and a task slot is owned by the
`worktree-lifecycle` skill.
A new worktree is allowed only when the whole pool is busy and the user explicitly
authorises it, and it must be registered in the pool table
`.local/xh-d28/worktree-pool.md` in the same batch.
Do not substitute the Kilo or Agent Manager worktree mode; it is a different mechanism.

### Development data

XH is not released, so development data in local or isolated stacks is disposable.
A schema change may drop and rebuild the database; do not add a backfill script, dual
read/write, a grey-release switch or an old/new snapshot compatibility branch.
Row-count comparison is not an acceptance criterion.

The rule applies only to development data.
Release artifacts, backups, `.local/evidence/` and repository history are excluded.
Before dropping a database, state the target stack and database identity so another
lane is never wiped by mistake.
