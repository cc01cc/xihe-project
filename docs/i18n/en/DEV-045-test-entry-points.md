---
title: DEV-045 - Test Entry Points
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 45
status: active
created: 2026-12-11
updated: 2026-12-11
family: DEV-002
doc_type: runbook
---

# DEV-045: Test Entry Points

This is the test-entry volume split from [DEV-002](DEV-002-developer-guide.md).
It lists the commands and their boundaries; test strategy and assertions live in
[DEV-020](DEV-020-e2e-test-strategy.md), [DEV-021](DEV-021-integration-test-strategy.md)
and [DEV-022](DEV-022-unit-test-strategy.md).
Do not copy measured test counts, gate counts or route counts into this page.

## 1. Default entries

```powershell
mise run test
mise run lint
node packages/xhkit/src/cli.mts gate run check:types
mise run validate
```

- `test` is serial: UI → Agent → CP → Runtime lib → CLI; the first failure stops it.
  `test:parallel` is for fast probing, not acceptance.
- `lint` is a keep-going aggregate: every gate runs, then the aggregate prints per-gate
  PASS/FAIL and elapsed time.
- `check:types` runs UI `vue-tsc` plus the E2E spec typecheck.
- `validate` is also keep-going: the gate cluster runs, then the serial test tail.
  Any red segment makes the aggregate non-zero.

The gate list and count come from the executor, never from prose:

```powershell
node packages/xhkit/src/cli.mts gate list
```

## 2. Per-module entries

| Surface | Command | Notes |
|---|---|---|
| UI unit | `cd packages/ui; pnpm test:unit` | Vitest + jsdom |
| UI lint | `cd packages/ui; pnpm run lint` | UI package only |
| UI changed specs | `mise run test:ui:changed` | Report-only incremental entry |
| CP unit | `mise run test:cp` | H2 by default; no frozen Docker lane |
| CP known baseline | `mise run test:cp:baseline` | Failures must be a subset of the known baseline |
| Agent | `mise run test:agent` | Excludes integration |
| Runtime | `mise run test:runtime` | `--lib` only |
| Repo-root scripts | `mise run test:cli` | Explicit list; a new test must be registered |
| Integration | `mise run test:integration` | Tier T2; T3 needs Docker |
| Host E2E | `mise run test:e2e:host` | Boots an isolated stack and its own build target |
| Mock smoke | `pnpm exec playwright test --config e2e/playwright.config.ts --workers=4 <spec…>` | `XIHE_UI_PORT` must be set explicitly |
| Fixture self-test | `mise run test:e2e:fixtures` | No stack; seconds |

Host E2E parameter semantics, retry knobs and evidence rules are owned by DEV-020.
The compose E2E lane is frozen; do not use it for acceptance.

## 3. Gates and executors

The authoritative gate registry is `packages/devkit-core/gates.registry.json`.
A gate is not delivered until it has an executor, an owner and a self-test.
A script with no aggregate or explicit entry point is a true orphan.

| Gate | Criterion | Executor |
|---|---|---|
| `check:config-schema` | Generated artifact matches CP schemas | `mise run lint` |
| `lint:cp` | Every Checkstyle rule at error severity | `mise run lint` |
| `lint:agent` | mypy blocks over `src/` | `mise run lint` |
| `lint:runtime` | Clippy `-D warnings` plus length gates | `mise run lint` |
| `check:length-gates` | All four module length gates exist | `mise run lint` |
| `lint:i18n` | zh/en key sets, placeholders, static references | `mise run lint` |
| `check:form-validation` | Controlled inputs use the shared validator | `mise run lint` and package lint |
| `check:filetree-ia` | Files panel position contract | `mise run lint` and package lint |
| `check:docs-gates` | Docs index, bytes and tables | Monitor polling; not in `validate` |
| `check:dev-i18n-drift` | zh/en DEV id symmetric difference | Report-only |

Rules:

- Do not weaken a gate to make an aggregate green.
- Baselines only shrink; a fixed entry must be deleted from the baseline.
- A structural failure or "nothing scanned" is exit 2, never a pass.
- Emergency bypasses must be explicit, default-off, audited and limited to a hotfix.

## 4. CP build-directory parameter

`-Dxihe.target.dir` must use forward slashes.
Git Bash turns backslashes into escape sequences, and Maven then treats the value as a
relative directory inside the repository.

From PowerShell, quote the whole assignment as one argument:

```powershell
cd packages/control-plane
mvn -o -q "-Dxihe.target.dir=C:/zeotmp/cp-build-a" test-compile
```

From Git Bash or another shell, go through the wrapper:

```powershell
cd packages/control-plane
& ../scripts/cp-mvn.ps1 -TargetDir C:/zeotmp/cp-build-a test-compile
```

The POM's `validate` phase runs an Enforcer guard before Checkstyle, so a bare `mvn`
cannot bypass the rule.
The default `target/` path does not activate the guard.

Regression:

```powershell
node --test ../scripts/__tests__/cp-mvn.test.mjs
```

## 5. CP GraalVM Native Image

The GraalVM native-image build is experimental and Windows x64 only.
It is a separate verification lane, not part of `validate`.
Current instructions and known limitations live in the build script and its README;
do not restate a toolchain version or a measured artifact size here.
