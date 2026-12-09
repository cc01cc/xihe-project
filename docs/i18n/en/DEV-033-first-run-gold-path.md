---
title: DEV-033 - First Run (Gold Path)
category: dev-guide
sidebar_order: 33
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-11-01
updated: 2026-12-01
doc_type: runbook
---

# DEV-033: First Run (Gold Path)

This page covers one path only: an empty database to the first message and the first Lead reply.
The user performs two steps: confirm the administrator credential and enter the DeepSeek key.
The first-run seed supplies everything else.

Success means the steps in §3 are complete and every criterion in §4 is visible in the product.

## 1. Target State

| Step | User action | System action |
|---|---|---|
| 1 | Open the first-run page and copy or change the administrator credential | The seeded administrator becomes instance owner and `SUPER_ADMIN`; a first-run acknowledgement marker is recorded |
| 2 | Paste and submit the DeepSeek key | Update the existing `deepseek/default` connection, verify to `READY`, discover models, write the default profile |
| 3 | Click "New session" | Use the default workspace, the `Lead` default Agent, and `deepseek-flash` as the default model |
| 4 | Send a message | A message without To/CC is stored only; To `Lead` creates an Agent Run |

Changing the administrator password is optional. Changing it is not required to finish first run.

The completed first run must contain:

| Object | Reading |
|---|---|
| Default workspace | Exactly 1, named `Default workspace`, `storage_mode=direct_attach` |
| Instance connections | 2 rows, `deepseek` and `opencode-go`, both `connection_key=default`, initially `UNVERIFIED` |
| Agents | 3 principals, `Lead` / `WorkerA` / `WorkerB`, all with `deepseek/deepseek-flash` |
| Default Agent | `agent-config.defaultAgentPrincipalId` points at `Lead` |
| Default Skills | 3 starter Skills bound to `Lead` |

The default workspace is backfilled after Runtime is ready.
Its default directory is `workspaces/default` under the user data root (resolved from `XIHE_DATA_DIR` or `XIHE_WORKSPACE_HOST_ROOT`), never the installation directory.
Seed status is persisted per group, so one failed group cannot make the other groups unrecoverable.

## 2. Start

The packaged launcher serves the UI at `http://127.0.0.1:<port>/`.
Native packaging is still being verified, so the installer output is authoritative for the port and data root.

For the development stack:

```powershell
mise install
mise run setup
mise run dev
mise run reset-admin
```

The development administrator defaults to `admin@xihe.local`.
`mise run reset-admin` writes the password to `.local/dev/admin-password`.
When a data root is resolvable, the same password is also written to `<data-root>/secrets/admin-credentials.json`.
Stop with `mise run dev:stop`; use `mise run dev:stack -- --stack 2` for another stack (see DEV-002).

## 3. Two-Step First Run

### 3.1 Step 1: Confirm the administrator credential

1. Open the UI. When the first-run pending marker exists, the entry route becomes `/onboarding?firstRun=1`.
2. The page shows the account and a one-time password, with a copy action. The password may be changed, but is not forced.
3. Click "Return to sign in" and sign in with that account.
4. The login continues into step 2; no workspace has to be created first.

The `seed-admin=false` path is described in §5.

### 3.2 Step 2: Enter the DeepSeek key

1. A successful login continues into `/onboarding?providerSetup=1`.
2. Paste the DeepSeek key and submit.
3. The page updates the existing instance connection `deepseek/default`, verifies it to `READY`, discovers models, and selects `deepseek-flash`.
4. It writes the instance-layer `model-config.profile` and shows "Setup complete. The default model is deepseek-flash".
5. Click "Enter the workspace".

## 4. What Success Looks Like

| # | What you should see | How to confirm |
|---|---|---|
| C1 | The first-run page shows the administrator account and one-time password | `GET /api/v1/bootstrap/first-run-account/status` returns `pending=true`; the password is visible and copyable |
| C2 | Login lands directly in the default workspace | `GET /api/v1/workspaces` returns exactly 1 row named `Default workspace` |
| C3 | The DeepSeek connection is usable | `deepseek/default` is `READY`; the instance `model-config.profile` points at `deepseek-flash` |
| C4 | The default Agent is Lead | `GET /api/v1/workspaces/{id}/agents` returns 3 Agents and `Lead` has `isDefault=true` |
| C5 | A new session needs no manual Agent choice | "New session" creates directly with `session.agentPrincipalId` equal to `Lead` |
| C6 | No To/CC stores a message only | `POST /api/v1/chat` returns 202 with `status=message_only` and `runId=null`; no assistant reply and no provider guide dialog |
| C7 | To Lead creates an Agent Run | Select `Lead` and send in the same session; the response carries `runId` and an assistant reply follows |

## 5. Known Boundaries

- With `XIHE_SEED_ADMIN=false` there is no seeded administrator to disclose. `/onboarding` shows the account form, and the first account becomes instance owner and `SUPER_ADMIN` in the same transaction.
- A first run without a workspace is no longer the design. The default workspace is part of the seed and is created only after Runtime is ready.
- A message without To/CC is stored without an Agent Run. This is normal and is not message loss.
- While a seed group is incomplete the UI shows progress or a retry entry; it does not return a fake workspace id.
- The complete packaged-installer first run is still judged by real E2E readings. This page records the current contract and operator path.

## 6. Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| The UI shows no first-run page | The marker was acknowledged, or this path has no seeded administrator | Check `pending` via `GET /api/v1/bootstrap/first-run-account/status`; with `seed-admin=false`, use the account form |
| The password is lost | The one-time secret was already disclosed or the account was rewritten | Run `mise run reset-admin`; read `.local/dev/admin-password` or `admin-credentials.json` |
| DeepSeek verification fails | Wrong key, unreachable network, or wrong base URL | Read the error code; the connection stays `UNVERIFIED`; correct it in instance settings and retry |
| Login stops at the picker | The seed is incomplete, or the account can see multiple workspaces | Check seed status; auto-entry applies only when exactly 1 workspace is visible |
| A new session still asks for an Agent | `defaultAgentPrincipalId` is absent or points at an invalid principal | Check the `defaultAgentSet` seed group, or set the default on the Agents page |
| A message without To gets no reply | This is the normal message-only result | Select `Lead` when a reply is required |
| To Lead returns `409 LLM_NOT_CONFIGURED` | DeepSeek is not `READY`, or the default profile is missing | Repeat step 2 or complete the connection and profile in instance settings |
| Sending to an Agent returns `PROVIDER_REQUIRED` | Target Agent lacks a model or connection | Session creation still succeeds; check that Agent and the instance profile |

## 7. Ownership

| Document | Owns |
|---|---|
| This page | Empty database → administrator credential → DeepSeek key → default workspace → new session → first message / Lead reply |
| [USER-001](USER-001-user-guide.md) | Day-to-day usage after an account exists |
| [DEV-002](DEV-002-developer-guide.md) | Full environment setup, run modes, debugging, ports |
| [DEV-020](DEV-020-e2e-test-strategy.md) | E2E lanes and regression parameters |

The real packaged first run is covered by `packages/ui/e2e/real/goldpath-first-install.spec.ts`.
The first-run seed and message-only database contract are covered by `packages/ui/e2e/real/first-install-l2.spec.ts`.
