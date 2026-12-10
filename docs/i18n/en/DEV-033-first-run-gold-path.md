---
title: DEV-033 - First Run (Gold Path)
category: dev-guide
sidebar_order: 33
lang: en
sidebar_group: "Developer Guide"
status: active
created: 2026-11-01
updated: 2026-12-11
doc_type: runbook
---

# DEV-033: First Run (Gold Path)

This page covers one path only: an empty database to the first message and the first Lead reply.
The user performs two actions: confirm the administrator credential and enter the DeepSeek key.
The rewrite response from the first step carries a signed-in session; the second step lands directly in the
default workspace's welcome session after `READY`.

Success means the steps in §3 are complete and every criterion in §4 is visible in the product.

## 1. Target State

| Step | User action | System action |
|---|---|---|
| 1 | Open the first-run page and confirm or change the administrator credential | The seeded administrator becomes instance owner and `SUPER_ADMIN`; the same rewrite returns a signed-in session and records the first-run marker |
| 2 | Paste and submit the DeepSeek key | Update the existing `deepseek/default` connection, verify to `READY`, discover models, write the default profile |
| 3 | Nothing else to click | After `READY`, open the default workspace's welcome session (`?newChat=1`) with `Lead` as the default Agent |
| 4 | Send a message | An omitted TO uses the Session default TO (`Lead` in a fresh instance) and creates an Agent Run; only an explicit empty TO is message-only |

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
3. Enter the one-time password in the new-password field (or replace it with your own) and submit.
   CP rewrites the account and returns access/refresh tokens in the same transaction; the UI moves to step 2.
4. No manual `/login` round trip is needed, and no workspace has to be created first.

The `seed-admin=false` path is described in §5.

### 3.2 Step 2: Enter the DeepSeek key

1. A successful login continues into `/onboarding?providerSetup=1`.
2. Paste the DeepSeek key and submit.
3. The page updates the existing instance connection `deepseek/default`, verifies it to `READY`, discovers models, and selects `deepseek-flash`.
4. It writes the instance-layer `model-config.profile` and shows "Setup complete. The default model is deepseek-flash".
5. After `READY`, it opens the default workspace's welcome session automatically. Resources, recommended MCP and
   the managed Runtime live only in the optional guide drawer.

## 4. What Success Looks Like

| # | What you should see | How to confirm |
|---|---|---|
| C1 | The first-run page shows the administrator account and one-time password | `GET /api/v1/bootstrap/first-run-account/status` returns `pending=true`; the password is visible and copyable |
| C2 | Confirming leaves the user signed in, without a manual login | The rewrite response carries `accessToken` / `refreshToken` / `user`; the URL never passes through `/login` |
| C3 | The DeepSeek connection is usable | `deepseek/default` is `READY`; the instance `model-config.profile` points at `deepseek-flash` |
| C4 | The default Agent is Lead | `GET /api/v1/workspaces/{id}/agents` returns 3 Agents and `Lead` has `isDefault=true` |
| C5 | Exactly one default workspace exists | `GET /api/v1/workspaces` returns `Default workspace`, and the welcome session opens directly |
| C6 | Omitting TO uses the default recipient | `POST /api/v1/chat` without `toParticipantIds` uses the Session default TO (`Lead`) and returns a `runId` |
| C7 | Explicitly clearing TO is message-only | `toParticipantIds: []` returns 202 with `status=message_only`, `runId=null`; no assistant reply |

## 5. Known Boundaries

- With `XIHE_SEED_ADMIN=false` there is no seeded administrator to disclose. `/onboarding` shows the account form, and the first account becomes instance owner and `SUPER_ADMIN` in the same transaction.
- A first run without a workspace is no longer the design. The default workspace is part of the seed and is created only after Runtime is ready.
- An omitted TO is not "no recipient": the system applies the Session default TO. To store without dispatch, clear TO explicitly.
- An explicit empty TO stores the message without an Agent Run. This is normal and is not message loss.
- An older CP that omits the sign-in payload shows an explicit sign-in failure; it never bounces silently to `/login`.
- While a seed group is incomplete the UI shows progress or a retry entry; it does not return a fake workspace id.
- The complete packaged-installer first run is still judged by real E2E readings. This page records the current contract and operator path.

## 6. Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| The UI shows no first-run page | The marker was acknowledged, or this path has no seeded administrator | Check `pending` via `GET /api/v1/bootstrap/first-run-account/status`; with `seed-admin=false`, use the account form |
| The password is lost | The one-time secret was already disclosed or the account was rewritten | Run `mise run reset-admin`; read `.local/dev/admin-password` or `admin-credentials.json` |
| Confirmation leaves the user on the first-run page | The CP is old and omitted the sign-in payload, or the rewrite failed | Read the page error and response; the current CP rewrite returns `accessToken` / `refreshToken` |
| DeepSeek verification fails | Wrong key, unreachable network, or wrong base URL | Read the error code; the connection stays `UNVERIFIED`; correct it in instance settings and retry |
| `READY` does not open the welcome session | The default workspace could not be resolved | Check `/workspaces/current` and the seed status; success opens `?newChat=1` directly |
| A new session still asks for an Agent | `defaultAgentPrincipalId` is absent or points at an invalid principal | Check the `defaultAgentSet` seed group, or set the default on the Agents page |
| A message with omitted TO still gets no reply | The Session default TO is empty, or the target Agent is unusable | Set the default TO in Session participants; clear TO explicitly for message-only |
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
