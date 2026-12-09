# Config Layer Matrix

This page is the readable projection of `config_keys`.
The declaration table remains authoritative for every key and every layer.
Task-1862 classifies the declarations and closes the `context-templates` workspace-default gap.

## Inheritance Classes

| Class | Write shape | Inheritance rule |
|---|---|---|
| scalar | one declared scalar | The first defined layer wins. |
| collection | one declared array | The first defined array wins; items do not merge across layers. |
| whole-unit | one complete document | The first defined unit wins; fields never merge across layers. |
| guardrail | instance-only hard boundary | Lower layers may show a desired value, but cannot widen the instance limit. |
| session-only | frozen Session value | A Session may display it; only `session_overridable` keys can store a desired value. |

`context-templates` and the three model request-template keys are whole units.
Template revisions are immutable; an empty write clears the addressed layer so inheritance resumes.
The 12 instance-only agent-config ceilings are guardrails.
Their effective bound is read from the instance declaration and never inherited from a lower layer.

## Layer Order

The database chain is `workspace > workspace-default > user > instance > declared default`.
Environment overlays and administrator locks are above every database layer.
Session writes store desired values and a frozen effective snapshot; a Run copies that snapshot.

## Session Surface

The Session surface is a **runtime subset**, not every declared key.
`approval-policy.mode` and `approval-policy.askActionClasses` are upper-layer approval policy;
the Session's final mode is `sessions.approval_mode` written only by `POST /policy/mode`.
`context-templates.*` is a creation/resolution binding, not Session configuration.
`agent-config.defaultParticipants` and `defaultAgentPrincipalId` are creation-time roster/defaults.
`model-config.templates`, `connectionDefaultTemplates` and `providerModelBindings` are request-template bindings resolved outside the Session snapshot.
`rag.*` is CP retrieval policy and is read through `ConfigService`, not the Session snapshot.
These keys have `session_surface=false` and cannot be written through `/api/v1/sessions/{id}/config`.
Every remaining `session_surface=true` key has a runtime consumer or is an instance-only read-only guardrail.

## Domain Matrix

| Layer | Domains and key exceptions |
|---|---|
| instance | Every declared domain. |
| user | `model-config`, `embedding`, `rag`, `agent-config`, `agent-profile`, `user-preference`, `context-templates`. |
| workspace-default | `agent-config`, `approval-policy`, `job-policy`, `context-templates`, and `model-config.templates`. |
| workspace | `agent-config`, `approval-policy`, `job-policy`, `context-templates`, and the three `model-config` template keys. |

`embedding` and `rag` stay out of every workspace-scoped layer (D-1122 49A).
`logging`, `mcp` and `pricing` remain instance-only.
`model-config.connectionDefaultTemplates` and `providerModelBindings` stay off workspace-default because they need a connection owner.
`context-templates` is served by its dedicated service; the generic config face does not expose its metadata view.

## Write Faces

| Address | Contract |
|---|---|
| `PUT /api/v1/config/workspace-default/{domain}` | Shared default; `MANAGE_WORKSPACE_DEFAULT_CONFIG`. |
| `PUT /api/v1/workspaces/{workspaceId}/config/{domain}` | One workspace; path identity plus `WRITE_WORKSPACE_CONTENT`. |
| `PUT /api/v1/config/user/{domain}` | Authenticated caller. |
| `PUT /api/v1/config/instance/{domain}` | Instance administrator boundary. |

The OpenAPI description for the new `context-templates` workspace-default declaration is a task-2009 integration item.
This repository change deliberately does not edit `openapi.yaml` or generated client types.

## Consistency Gate

`ConfigMatrix.validate` runs while `ConfigKeyRegistry` loads.
It fails startup when nested declarations disagree on layers or Session flags.
It also rejects `session_overridable` without `session_surface`, and rejects an overridable instance-only guardrail.
