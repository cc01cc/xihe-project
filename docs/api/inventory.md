# Xihe API Inventory

`spec/protocol/http/src/openapi.yaml` is the canonical HTTP contract.
`docs/api/inventory.generated.md` is a frozen pre-retirement snapshot of the generated route list
(its generator was retired with `packages/xhkit`); treat this narrative page as the live list.

This page groups the current public and service surfaces with auth, caller and key contracts.
Aliases that are not registered in OpenAPI or the controllers are not listed.

## Workspace context

- Workspace-scoped user requests carry `X-Workspace-Id: <uuid>`.
- The header wins over the access-token workspace claim, then the caller's default workspace.
- No resolved workspace context returns `409 WORKSPACE_CONTEXT_REQUIRED`; `401` is only for credentials.
- Invalid header returns `400 INVALID_WORKSPACE_ID`.
- Non-member or deleted workspace returns `403 WORKSPACE_FORBIDDEN`.
- VIEWER writes return `403 WORKSPACE_READ_ONLY`; ownership-only lifecycle writes return `403 WORKSPACE_FORBIDDEN`.
- Roles are OWNER (read/write/manage), EDITOR (read/write), VIEWER (read-only).
- Old `ADMIN`/`MEMBER` rows project as EDITOR.
- `/api/v1/auth/**`, `/api/v1/health`, `/actuator/**` and `/internal/v1/**` do not resolve a tenant from this header.
- Errors use `application/problem+json` with `type`, `title`, `status`, `code`, `detail` and `requestId`.

## Auth

| Route | Auth | Caller | Note |
| --- | --- | --- | --- |
| `POST /api/v1/auth/register` | public / policy | UI, tests | Closed policy returns `403 REGISTRATION_CLOSED` |
| `POST /api/v1/auth/login` | public | UI | Rate limit returns `429 AUTH_RATE_LIMITED` |
| `POST /api/v1/auth/refresh` | public | UI | Optional `X-Workspace-Id` is echoed only |
| `GET /api/v1/auth/me` | user Bearer | UI | Current user identity |
| `GET /api/v1/me/permissions` | user Bearer | UI, CLI | Instance atoms plus workspace effective sets |
| `GET /api/v1/members/{userId}/subject-summary` | user Bearer + owner/editor | UI | Subject summary for member surfaces |
| `GET /api/v1/auth/bootstrap-status` | public | UI | First-run onboarding probe |
| `GET /api/v1/auth/seed-status` | public | UI | First-run seed progress |
| `POST /api/v1/bootstrap/first-run-account` | public local gate | UI | One-time admin credential disclosure |
| `GET /api/v1/bootstrap/first-run-account/status` | public local gate | UI | Pending acknowledgement probe |
| `POST /api/v1/bootstrap/first-run-account/acknowledge` | public local gate | UI | Close the disclosure window |
| `POST /api/v1/bootstrap/first-run-account/rewrite` | public local gate | UI | Rewrite username and password |
| `POST /api/v1/bootstrap/first-run-provider/bind-agents` | user Bearer + owner | UI | Body carries only `providerId` |
| `POST /api/v1/oauth/sessions` | user Bearer | UI | Start an OAuth device session |
| `GET /api/v1/oauth/callback` | public | OAuth provider | Callback exchange |
| `POST /api/v1/oauth/revoke` | user Bearer | UI | Revoke an OAuth session |

### Auth details

- First-run account disclosure is POST-only; GET answers `405`.
- Local gate requires a loopback TCP peer, loopback `Host`, same-origin loopback `Origin` when present, and one account.
- `XIHE_ENV=prod` closes the gate with `403 FIRST_RUN_ACCOUNT_NOT_AVAILABLE`.
- The generated secret is read from the launcher credential file and disclosed once per boot; the second disclosure returns `410 FIRST_RUN_ACCOUNT_ALREADY_DISCLOSED`.
- Operator-provided secrets return `state=operator-provided` with `secret:null`; they are never echoed.
- Rewrite accepts `username?` and `password` only; `email` returns `400`.
- A second rewrite returns `409 FIRST_RUN_ACCOUNT_ALREADY_REWRITTEN`.
- Logs never contain a password or secret value.
- Registration policy is `XIHE_AUTH_REGISTRATION_POLICY=open|closed`; an invalid value fails startup.
- `closed` returns `403 REGISTRATION_CLOSED` after IP rate limiting and before account creation.
- Access-token revocation checks `users.token_version` against claim `tv`.
- Refresh-token revocation checks `users.session_version` against claim `sv`.
- Disable, soft delete and admin password reset bump both counters.
- Enable does not bump; old credentials stay invalid.
- Role change bumps only `token_version`; refresh remains usable and re-signs the new role.
- Login lockout does not bump either counter.

## Workspace

| Route | Auth | Caller | Note |
| --- | --- | --- | --- |
| `GET /api/v1/workspaces/current` | user Bearer | UI | Current workspace view |
| `GET /api/v1/workspaces` | user Bearer | UI | Active memberships |
| `POST /api/v1/workspaces` | user Bearer | UI, CLI | Create workspace; `Idempotency-Key` |
| `GET /api/v1/workspaces/{workspaceId}` | user Bearer + member | UI | Workspace detail |
| `PATCH /api/v1/workspaces/{workspaceId}` | user Bearer + owner | UI | Owner-only update |
| `DELETE /api/v1/workspaces/{workspaceId}` | user Bearer + owner | UI | Soft delete |
| `GET /api/v1/workspaces/{workspaceId}/members` | user Bearer + member | UI | Member list |
| `POST /api/v1/workspaces/{workspaceId}/members` | user Bearer + owner | UI | Add by username |
| `PATCH /api/v1/workspaces/{workspaceId}/members/{userId}` | user Bearer + owner | UI | Change role |
| `DELETE /api/v1/workspaces/{workspaceId}/members/{userId}` | user Bearer + owner | UI | Remove member |
| `GET /api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}/permission-default` | user Bearer + member | UI | Permission default |
| `PUT /api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}/permission-default` | user Bearer + owner | UI | Replace permission default |
| `DELETE /api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}/permission-default` | user Bearer + owner | UI | Clear permission default |
| `GET /api/v1/workspaces/{workspaceId}/member-candidates` | user Bearer + owner | UI | Add-member search |
| `POST /api/v1/workspaces/{workspaceId}/roots` | user Bearer + owner | UI | Declare root |
| `PATCH /api/v1/workspaces/{workspaceId}/roots/{rootId}` | user Bearer + owner | UI | Alias or position |
| `DELETE /api/v1/workspaces/{workspaceId}/roots/{rootId}` | user Bearer + owner | UI | Soft delete root |
| `GET /api/v1/workspaces/{workspaceId}/nested-repos` | user Bearer + member | UI | Nested repository discovery |
| `GET /api/v1/workspaces/{workspaceId}/agents` | user Bearer + member | UI | Agent bindings |
| `PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}` | user Bearer + `MANAGE_WORKSPACE_AGENTS` | UI | Bind agent capability |
| `PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}/default` | user Bearer + `MANAGE_WORKSPACE_AGENTS` | UI | Set default agent |
| `DELETE /api/v1/workspaces/{workspaceId}/agents/{principalId}/default` | user Bearer + `MANAGE_WORKSPACE_AGENTS` | UI | Clear default agent |
| `GET /api/v1/workspaces/{workspaceId}/agents/{principalId}/effective-cap` | user Bearer + member | UI | Effective cap |
| `GET /api/v1/workspaces/{workspaceId}/agents/{principalId}/spawn-sessions` | user Bearer + member | UI | Delegated child sessions |
| `GET /api/v1/agent-principals` | user Bearer | UI, CLI | Principal list |
| `POST /api/v1/agent-principals` | user Bearer + create gate | UI, CLI | Create principal |
| `GET /api/v1/agent-principals/{principalId}` | user Bearer | UI | Principal view |
| `PATCH /api/v1/agent-principals/{principalId}` | user Bearer + owner-or-N1 | UI, CLI | Hooks, context policy, model |
| `POST /api/v1/agent-principals/{principalId}/disable` | user Bearer + owner-or-N1 | UI, CLI | Soft disable |
| `POST /api/v1/agent-principals/{principalId}/enable` | user Bearer + owner-or-N1 | UI, CLI | Re-enable |
| `GET /api/v1/agent-principals/{principalId}/memories` | user Bearer + member | UI, tools | Memory read |
| `POST /api/v1/agent-principals/{principalId}/memories` | user Bearer + `MEMORY_WRITE` | UI, tools | Memory write |
| `PATCH /api/v1/agent-principals/{principalId}/memories/{memoryId}` | user Bearer + `MEMORY_WRITE` | UI, tools | Memory update |
| `DELETE /api/v1/agent-principals/{principalId}/memories/{memoryId}` | user Bearer + `MEMORY_WRITE` | UI, tools | Memory archive |
| `GET /api/v1/agent-principals/{principalId}/memories/export` | user Bearer | UI | Export own memory |
| `GET /api/v1/agent-principals/{principalId}/presets` | user Bearer + manager | UI | Role bindings |
| `POST /api/v1/agent-principals/{principalId}/presets` | user Bearer + manager | UI | Bind role |
| `DELETE /api/v1/agent-principals/{principalId}/presets/{bindingId}` | user Bearer + manager | UI | Unbind role |
| `GET /api/v1/agent-principals/{principalId}/skills` | user Bearer + manager | UI | Skill bindings |
| `POST /api/v1/agent-principals/{principalId}/skills` | user Bearer + manager | UI | Bind skill |
| `DELETE /api/v1/agent-principals/{principalId}/skills/{bindingId}` | user Bearer + manager | UI | Unbind skill |
| `GET /api/v1/agent-templates` | user Bearer + layer ACL | UI | Layer read |
| `POST /api/v1/agent-templates` | user Bearer + layer ACL | UI | Create template |
| `GET /api/v1/agent-templates/{templateId}` | user Bearer + layer ACL | UI | Template detail |
| `PATCH /api/v1/agent-templates/{templateId}` | user Bearer + layer ACL | UI | Update template |
| `GET /api/v1/presets/catalog` | user Bearer | UI | Access-role catalog |
| `GET /api/v1/presets` | user Bearer | UI | Role list |
| `POST /api/v1/presets` | `MANAGE_ROLES` | UI | Create role |
| `PATCH /api/v1/presets/{presetId}` | `MANAGE_ROLES` | UI | Update role |
| `DELETE /api/v1/presets/{presetId}` | `MANAGE_ROLES` | UI | Delete role |
| `GET /api/v1/bindings` | `MANAGE_ROLES` | UI | Read bindings |
| `PUT /api/v1/bindings` | `MANAGE_ROLES` | UI | Replace bindings |
| `GET /api/v1/principal-grants/{username}` | user Bearer | none | `410 PRINCIPAL_GRANTS_RETIRED` |
| `PATCH /api/v1/principal-grants/{username}` | user Bearer | none | `410 PRINCIPAL_GRANTS_RETIRED` |
| `GET /api/v1/users` | `cap:instance:admin` | UI | User list |
| `POST /api/v1/users` | `cap:instance:admin` | UI | Create user |
| `GET /api/v1/users/{userId}` | `cap:instance:admin` | UI | User detail |
| `DELETE /api/v1/users/{userId}` | `cap:instance:admin` | UI | Soft delete |
| `PATCH /api/v1/users/{userId}/status` | `cap:instance:admin` | UI | Enable or disable |
| `POST /api/v1/users/{userId}/password-reset` | `cap:instance:admin` | UI | Temporary password |
| `GET /api/v1/instance/owner` | user Bearer | UI | Owner view |
| `PUT /api/v1/instance/owner` | current owner + password | UI | Transfer ownership |
| `GET /api/v1/instance/identity` | `READ_INSTANCE_CONTENT` | UI | Instance identity |
| `GET /api/v1/instance/manifest` | `cap:instance:admin` | UI, launcher | Instance manifest |
| `PATCH /api/v1/instance/manifest` | `cap:instance:admin` | UI, launcher | Update manifest |
| `GET /api/v1/instance/user-usage` | `cap:instance:admin` | UI | Per-user usage |
| `GET /api/v1/me/usage` | user Bearer | UI | Own usage |
| `GET /api/v1/instance/tools` | `cap:instance:admin` | UI | Instance tool registry |
| `PUT /api/v1/instance/tools/{toolId}` | `cap:instance:admin` | UI | Classify instance tool |
| `PATCH /api/v1/workspaces/{workspaceId}/execution-mode` | user Bearer + `MANAGE_WORKSPACE_RUNTIME` | UI | Reject active jobs |
| `GET /api/v1/workspaces/{workspaceId}/environment` | user Bearer + member | UI | Runtime environment |
| `POST /api/v1/workspaces/capabilities/preflight` | user Bearer | UI | Backend preflight |
| `POST /api/v1/workspaces/{workspaceId}/materialize` | user Bearer + `MANAGE_WORKSPACE_RUNTIME` | UI | Materialize workspace |
| `POST /api/v1/workspaces/{workspaceId}/runtime/release` | user Bearer + member | UI | Release runtime |
| `GET /api/v1/workspaces/{workspaceId}/jobs` | user Bearer + member | UI | Durable job list |
| `POST /api/v1/workspaces/{workspaceId}/jobs` | user Bearer + member | UI, Agent | Start job; `Idempotency-Key` |
| `GET /api/v1/workspaces/{workspaceId}/jobs/{jobId}/output` | user Bearer + member | UI | Job output cursor |
| `POST /api/v1/workspaces/{workspaceId}/jobs/{jobId}/cancel` | user Bearer + member | UI | Cancel job |
| `GET /api/v1/workspaces/{workspaceId}/imports` | user Bearer + member | UI | Import list |
| `POST /api/v1/workspaces/{workspaceId}/imports` | user Bearer + member | UI, Runtime | Start import |
| `GET /api/v1/workspace-imports/{importId}` | user Bearer + member | UI | Import status |
| `POST /api/v1/workspace-imports/{importId}/cancel` | user Bearer + member | UI | Cancel import |
| `GET /api/v1/workspaces/import-sources` | user Bearer + Runtime token | UI | Source browser |
| `POST /api/v1/workspaces/import-sources` | `WRITE_INSTANCE_CONTENT` | UI | Create source directory |
| `GET /api/v1/workspaces/{workspaceId}/scheduled-tasks` | user Bearer + member | UI | Task list |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks` | user Bearer + grant | UI, Agent | Create task |
| `GET /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}` | user Bearer + member | UI | Task detail |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}/rerun` | creator or grant | UI | Rerun missed task |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}/remove` | creator or grant | UI | Remove missed task |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}/postpone` | creator or grant | UI | Postpone task |
| `DELETE /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}` | creator or grant | UI | Cancel task |
| `GET /api/v1/scheduled-tasks` | user Bearer | UI | Cross-workspace automation |
| `POST /api/v1/workspaces/{workspaceId}/files/upload` | user Bearer + member | UI | Workspace upload |
| `GET /api/v1/files/{fileId}` | user Bearer | UI | CP-hosted file download |
| `GET /api/v1/rag/stats` | user Bearer | UI | RAG stats |
| `POST /api/v1/rag/ingest` | user Bearer | UI | RAG ingest |
| `POST /api/v1/rag/search` | user Bearer | UI | RAG search |
| `DELETE /api/v1/rag/documents/{docId}` | user Bearer | UI | Delete RAG document |
| `GET /api/v1/workspaces/{workspaceId}/checkpoints` | user Bearer + member | UI | Checkpoint list |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/revert/preview` | user Bearer + member | UI | Revert preview |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/revert` | user Bearer + member | UI | Revert slice |
| `GET /api/v1/workspaces/{workspaceId}/checkpoints/blob` | user Bearer + member | UI | Slice file read |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/cleanup` | user Bearer + member | UI | Cleanup checkpoints |
| `GET /api/v1/workspaces/{workspaceId}/checkpoints/retention` | user Bearer + member | UI | Retention state |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/gc` | user Bearer + member | UI | Runtime GC |
| `GET /api/v1/workspaces/{workspaceId}/git-status` | user Bearer + member | UI | Dual-diff user side |
| `POST /api/v1/skills/import` | user Bearer + ACL | UI | Import skills |
| `GET /api/v1/skills` | user Bearer + ACL | UI | Skill list |
| `GET /api/v1/skills/{skillId}` | user Bearer + ACL | UI | Skill detail |
| `DELETE /api/v1/skills/{skillId}` | user Bearer + ACL | UI | Delete skill |
| `GET /api/v1/skills/{skillId}/bindings` | user Bearer + ACL | UI | Skill bindings |
| `POST /api/v1/skill-bindings` | user Bearer + ACL | UI | Create binding |
| `DELETE /api/v1/skill-bindings/{bindingId}` | user Bearer + ACL | UI | Delete binding |
| `POST /api/v1/mcp` | user Bearer + MCP gate | Agent, UI | CP MCP proxy |
| `GET /api/v1/workspaces/{workspaceId}/mcp/servers` | user Bearer + member | UI | Runtime stdio sessions |
| `GET /api/v1/workspaces/{workspaceId}/mcp-settings` | `cap:workspace:admin` | UI | Disabled server list |
| `PUT /api/v1/workspaces/{workspaceId}/mcp-settings` | `cap:workspace:admin` | UI | Replace disabled list |
| `GET /api/v1/workspaces/{workspaceId}/mcp-effective` | user Bearer + member | UI | Effective server list |
| `GET /api/v1/instance/mcp` | `cap:instance:admin` | UI | Instance MCP registry |
| `POST /api/v1/instance/mcp` | `cap:instance:admin` | UI | Create registry entry |
| `PATCH /api/v1/instance/mcp/{name}` | `cap:instance:admin` | UI | Update registry entry |
| `DELETE /api/v1/instance/mcp/{name}` | `cap:instance:admin` | UI | Delete registry entry |
| `POST /api/v1/instance/mcp/{name}/probe` | `cap:instance:admin` | UI | Probe endpoint |
| `POST /api/v1/harness/imports` | `WRITE_WORKSPACE_CONTENT` | UI | Harness import |
| `GET /api/v1/harness/history` | user Bearer + grant | UI | History browse |
| `GET /api/v1/harness/history/sessions/{sessionId}` | user Bearer + grant | UI | History detail |
| `GET /api/v1/harness/history/search` | user Bearer + grant | UI, Agent | Metadata-only search |
| `GET /api/v1/harness/history/detections` | user Bearer + grant | UI | Detection list |
| `POST /api/v1/harness/sessions/{sourceSessionId}/replay` | `WRITE_WORKSPACE_CONTENT` | UI | Replay raw snapshot |
| `GET /api/v1/status` | public | UI | Instance status |
| `GET /api/v1/health` | public | probes | Health |
| `GET /api/v1/version` | user Bearer | UI | Version snapshot |
| `POST /api/v1/logs` | user Bearer | UI | Log sink |
| `POST /api/v1/telemetry/logs` | user Bearer | UI | Telemetry batch |

### Workspace details

- `POST /api/v1/workspaces` creates an active Workspace for the caller.
- `name` and `storageMode` are required; `Idempotency-Key` is required.
- `direct_attach` requires `hostPath` or `roots[]`, and `executionMode` accepts `windows-mxc` or `windows-host`.
- `managed_import` returns `409 BACKEND_DISABLED`; create the workspace as `direct_attach`.
- `hostPath` is returned only to callers holding `action:MANAGE_WORKSPACE_RUNTIME`; others receive `null`.
- `ownerId` derives from the earliest `WS_OWNER` binding, not from a column.
- Workspace delete requires ownership or workspace administration; content-delete atoms do not authorize it.
- Delete is soft (`deleted_at`); Workspace storage is retained and Runtime notification is after commit.
- Roots: `POST {path, alias?, access?}` returns `201`; `PATCH {alias?, position?}`; `DELETE` soft-deletes.
- A root delete returns `409 ROOT_IN_USE` while a non-terminal run exists.
- Nested roots are allowed; partial overlap returns `400 INVALID_ROOT_OVERLAP`.
- Root projections expose workspace-relative `path`; `rootId` remains the key.
- Job start requires `Idempotency-Key`: `202` new, `200` same-key replay.
- Job errors: `400 IDEMPOTENCY_KEY_REQUIRED`, `409 JOB_IDEMPOTENCY_CONFLICT`, `404 WORKSPACE_NOT_FOUND`.
- Job output uses a byte cursor and returns `409 JOB_OUTPUT_LOST|JOB_OUTPUT_EXPIRED` or `502 RUNTIME_UNAVAILABLE`.
- Job cancel is idempotent for terminal jobs and returns `502 JOB_CANCEL_UNCONFIRMED` when termination is unconfirmed.
- File download supports one `bytes` range; multiple ranges return `400 INVALID_RANGE`, unsatisfiable ranges `416 RANGE_NOT_SATISFIABLE`.
- File download sets ETag from SHA-256, preserves MIME and Content-Disposition, and sends `nosniff` plus sandbox CSP.
- Harness import code `HARNESS_IMPORT_BUSY` returns `503` when the executor is saturated.
- Harness replay returns `409 HARNESS_RAW_MISSING` or `409 HARNESS_REPLAY_MISMATCH`.

## Chat

| Route | Auth | Caller | Note |
| --- | --- | --- | --- |
| `GET /api/v1/sessions` | user Bearer + member | UI | Session list |
| `POST /api/v1/sessions` | user Bearer | UI | Create session |
| `POST /api/v1/workspaces/{workspaceId}/sessions` | user Bearer + member | UI | Workspace-addressed create |
| `GET /api/v1/sessions/{sessionId}` | user Bearer + reader | UI | Session detail |
| `PATCH /api/v1/sessions/{sessionId}` | user Bearer + owner | UI | Update session |
| `DELETE /api/v1/sessions/{sessionId}` | user Bearer + owner | UI | Soft delete |
| `POST /api/v1/sessions/{sessionId}/fork` | user Bearer + owner | UI | Fork; `Idempotency-Key` |
| `GET /api/v1/sessions/{sessionId}/branches` | user Bearer + owner | UI | Branch list |
| `POST /api/v1/sessions/{sessionId}/branches` | user Bearer + owner | UI | Create branch |
| `POST /api/v1/sessions/{sessionId}/bind-defaults` | user Bearer + owner | UI | Rebind bare session |
| `GET /api/v1/sessions/{sessionId}/messages` | user Bearer + reader | UI | Branch messages |
| `DELETE /api/v1/sessions/{sessionId}/messages/{messageId}` | user Bearer + owner | UI | Delete message |
| `GET /api/v1/sessions/{sessionId}/participants` | user Bearer + reader | UI | Participant list |
| `POST /api/v1/sessions/{sessionId}/participants` | user Bearer + owner | UI | Add participant |
| `PATCH /api/v1/sessions/{sessionId}/participants/{participantId}` | user Bearer + owner | UI | Update participant |
| `DELETE /api/v1/sessions/{sessionId}/participants/{participantId}` | user Bearer + owner | UI | Soft disable |
| `PATCH /api/v1/sessions/{sessionId}/participants/{participantId}/cursor` | self only | UI | Advance read cursor |
| `GET /api/v1/sessions/{sessionId}/grant` | user Bearer + reader | UI | Session grant view |
| `PUT /api/v1/sessions/{sessionId}/grant` | owner or `MANAGE_SESSION_CONFIG` | UI | Replace session grant |
| `GET /api/v1/sessions/{sessionId}/config` | user Bearer + reader | UI | Session config |
| `PATCH /api/v1/sessions/{sessionId}/config` | owner or `MANAGE_SESSION_CONFIG` | UI | Update config |
| `DELETE /api/v1/sessions/{sessionId}/config/{key}` | owner or `MANAGE_SESSION_CONFIG` | UI | Clear config key |
| `GET /api/v1/sessions/{sessionId}/isolation` | user Bearer + reader | UI | Isolation policy |
| `PATCH /api/v1/sessions/{sessionId}/isolation` | user Bearer + owner | UI | Update isolation |
| `GET /api/v1/sessions/{sessionId}/temporary-grants` | user Bearer + reader | UI | Temporary grants |
| `POST /api/v1/sessions/{sessionId}/temporary-grants` | creator + configure | UI | Grant temporary atoms |
| `DELETE /api/v1/sessions/{sessionId}/temporary-grants/{grantId}` | reader | UI | Revoke grant |
| `GET /api/v1/sessions/{sessionId}/follow-ups` | user Bearer + owner | UI | Follow-up queue |
| `POST /api/v1/sessions/{sessionId}/follow-ups` | user Bearer + owner | UI | Enqueue follow-up |
| `DELETE /api/v1/sessions/{sessionId}/follow-ups/{itemId}` | user Bearer + owner | UI | Withdraw queued item |
| `POST /api/v1/sessions/{sessionId}/follow-ups/continue` | user Bearer + owner | UI | Resume queue |
| `POST /api/v1/sessions/{childSessionId}/steers` | root session owner | UI | Steer child |
| `GET /api/v1/sessions/{sessionId}/derived-state` | user Bearer + reader | UI | Derived state |
| `POST /api/v1/sessions/{sessionId}/compact` | user Bearer + owner | UI | Manual compaction |
| `GET /api/v1/sessions/{sessionId}/commands` | user Bearer + reader | UI | Command registry |
| `GET /api/v1/sessions/{sessionId}/export` | user Bearer + owner | UI | Markdown export |
| `GET /api/v1/sessions/{sessionId}/scheduled-tasks` | user Bearer + reader | UI | Session automation |
| `GET /api/v1/sessions/{sessionId}/team-tasks` | root session owner | UI | Team board |
| `GET /api/v1/sessions/{sessionId}/team-tasks/{taskId}` | root session owner | UI | Team task detail |
| `GET /api/v1/sessions/{sessionId}/workspace-tasks` | user Bearer + reader | UI | Workspace task view |
| `POST /api/v1/sessions/{sessionId}/delegation-spawn` | user Bearer + owner | UI | Budgeted child session |
| `GET /api/v1/sessions/{sessionId}/delegation-usage` | user Bearer + owner | UI | Delegation budget |
| `POST /api/v1/conversation-threads` | user Bearer | UI | Create thread |
| `GET /api/v1/conversation-threads/{threadId}` | user Bearer | UI | Thread detail |
| `POST /api/v1/conversation-threads/{threadId}/sessions` | user Bearer | UI | Attach session |
| `POST /api/v1/chat` | user Bearer + SSE gate | UI | Submit chat run |
| `POST /api/v1/chat/runs/{sourceRunId}/continue` | user Bearer + owner | UI | Continue ambiguous run |
| `GET /api/v1/chat/runs/{runId}` | user Bearer + owner | UI | Run view |
| `POST /api/v1/chat/runs/{runId}/cancel` | user Bearer + owner | UI, CLI | Cancel run |
| `GET /api/v1/chat/runs/{runId}/guidance` | user Bearer + owner | UI | Guidance list |
| `POST /api/v1/chat/runs/{runId}/guidance` | user Bearer + owner | UI | Add guidance |
| `GET /api/v1/chat/runs/{runId}/attempts` | user Bearer + owner | UI | Provider attempts |
| `GET /api/v1/chat/runs/{runId}/trace` | user Bearer + owner | UI | Run trace |
| `GET /api/v1/chat/runs/{runId}/context-fingerprint` | user Bearer + owner | UI | Context fingerprint |
| `GET /api/v1/chat/runs/{runId}/provider-request-fingerprint` | user Bearer + owner | UI | Provider fingerprint |
| `GET /api/v1/chat/sessions/{sessionId}/runs` | user Bearer + reader | UI | Session run list |
| `GET /api/v1/chat/sessions/{sessionId}/dispatch-queue` | user Bearer + reader | UI | Queue position |
| `GET /api/v1/chat/sessions/{sessionId}/monitor` | user Bearer + owner | UI | Monitor aggregate |
| `POST /api/v1/chat/approvals/{requestId}/decision` | user Bearer + owner | UI | Approval decision |
| `GET /api/v1/approvals/pending` | user Bearer | UI | Pending approvals |
| `GET /api/v1/policy/mode` | user Bearer + reader | UI | Explicit approval mode |
| `POST /api/v1/policy/mode` | user Bearer + owner | UI | Set approval mode |
| `GET /api/v1/policy/tool-faces` | user Bearer | UI | Tool faces |
| `POST /api/v1/policy/tool-faces` | user Bearer + admin | UI | Classify tool |
| `GET /api/v1/policy/domains` | user Bearer | UI | Policy domains |
| `POST /api/v1/authorization/explain` | user Bearer + member | UI | Explain decision |
| `GET /api/v1/events` | user Bearer + member | UI | Session SSE |
| `GET /api/v1/user-events` | user Bearer | UI | User channel SSE |
| `GET /api/v1/workspaces/{workspaceId}/events` | user Bearer + member | UI | Workspace SSE |
| `GET /api/v1/user-questions` | user Bearer | UI | Addressee questions |
| `GET /api/v1/user-questions/{id}` | user Bearer | UI | Question detail |
| `POST /api/v1/user-questions/{id}/answer` | addressee | UI | Answer question |
| `POST /api/v1/sessions/{sessionId}/attachments` | user Bearer + reader | UI | Upload session attachments |
| `GET /api/v1/sessions/{sessionId}/attachments/{fileId}` | user Bearer + reader | UI | Attachment download |
| `GET /api/v1/context/{sessionId}/sources` | user Bearer + reader | UI | Context sources |
| `GET /api/v1/audit/entries` | user Bearer | UI | Audit list |
| `GET /api/v1/audit/entries/{type}/{id}` | user Bearer | UI | Audit detail |
| `GET /api/v1/audit/instance` | `cap:instance:admin` | UI | Instance audit |
| `GET /api/v1/audit/entries/principals` | user Bearer | UI | Principal audit |
| `GET /api/v1/audit/entries/principals/{principalId}` | user Bearer | UI | Principal audit detail |

### Chat details

- `POST /api/v1/chat` requires `sessionId`, explicit `branchId` and `content`.
- It requires an active Session SSE subscription and an active Workspace-bound Agent principal.
- The session run cap defaults to 2; a full cap returns `409 CHAT_IN_PROGRESS`.
- A same-key, same-hash replay returns `200`; a different request hash returns `409 IDEMPOTENCY_KEY_CONFLICT`.
- Missing SSE is `409 SSE_SUBSCRIPTION_REQUIRED`.
- A new submission returns `202` with `origin=user_submission` and `runId`.
- `cc` accepts participant UUIDs; invalid UUIDs return `400 INVALID_REQUEST`.
- `cc` is notify-only and is not part of the idempotency hash.
- `POST /api/v1/sessions/{sessionId}/fork` requires `Idempotency-Key` plus `sourceBranchId` and `anchorMessageId`.
- Fork returns `201` for a new child and `200` for same-key replay, both with `Location`.
- Fork conflicts: `409 IDEMPOTENCY_KEY_CONFLICT`, `409 IDEMPOTENCY_REQUEST_IN_PROGRESS`, `409 FORK_REQUEST_IN_PROGRESS`.
- Fork cleanup failure returns `503 FORK_CLEANUP_PENDING` without a child id.
- Session delete during a copy returns `409 FORK_REQUEST_IN_PROGRESS`; a recorded delete intent returns `409 SESSION_DELETING`.
- Guidance accepts content up to 8000 chars and is owner-only on replay.
- Guidance is accepted only on active runs; otherwise `409 GUIDANCE_RUN_NOT_ACTIVE`.
- Run list and dispatch queue are readable by the Session owner or an enabled invited HUMAN participant.
- Policy mode GET returns the session mode (`manual|auto`); POST sets the explicit override with `{sessionId, mode}`.
- A `tier` field does not participate; a POST reads only `sessionId` and `mode`.
- Session grant PUT is a full replacement of `mcpServers`, `toolNames`, `skillIds` and `credentialIds`.
- Grant PUT requires `If-Match` or body `revision`; stale revision returns `409 SESSION_GRANT_STALE`.
- Grant bounds errors: `TOOL_GRANT_OUT_OF_BOUNDS`, `SKILL_GRANT_OUT_OF_BOUNDS`, `CREDENTIAL_GRANT_OUT_OF_BOUNDS`.
- Temporary grants accept 1-20 atoms, reject capability atoms, and use TTL 60-28800 seconds.
- Live temporary grants are the explicit exception to intersection authorization for the leaf Session.
- User questions are addressee-only for list and answer.
- Question detail is readable by the addressee or a Session reader; others get `404 QUESTION_NOT_FOUND`.
- Answer conflict codes are `QUESTION_ALREADY_SETTLED`, `QUESTION_EXPIRED` and `502 AGENT_QUESTION_DELIVERY_FAILED`.
- A failed answer delivery keeps the row `pending`.
- `GET /api/v1/user-events` is a user-level SSE stream, not the question list.
- Session SSE `done` ends one run, not the stream; heartbeat is transport-only.
- Session SSE supports multiple connections per session; the default cap is 8 and excess returns `409 SSE_CONNECTION_LIMIT`.
- `derived_state_changed` is a refresh hint; `GET /api/v1/sessions/{sessionId}/derived-state` is the read model.
- User channel has no replay; `user_question` carries the current `pending|answered|expired` state.
- Approval decisions use `POST /api/v1/chat/approvals/{requestId}/decision` with `decision` set to `once`, `session`, `saved`, `reject` or `reject_always`.
- A boolean `approved` body returns `400 INVALID_REQUEST`.
- Run trace, context fingerprint and provider fingerprint are read-only, owner-scoped and content-free.
- Audit list is owner-scoped; unknown `type` returns `400 INVALID_REQUEST`.

## Provider

| Route | Auth | Caller | Note |
| --- | --- | --- | --- |
| `GET /api/v1/config/{domain}` | user Bearer | UI | Effective config view |
| `GET /api/v1/config/{domain}/meta` | user Bearer | UI | Key metadata |
| `PUT /api/v1/config/instance/{domain}` | `cap:instance:admin` | UI | Instance config |
| `DELETE /api/v1/config/instance/{domain}/{key}` | `cap:instance:admin` | UI | Clear instance key |
| `PUT /api/v1/config/user/{domain}` | user Bearer | UI | User config |
| `PUT /api/v1/config/workspace-default/{domain}` | `MANAGE_WORKSPACE_DEFAULT_CONFIG` | UI | Shared default |
| `DELETE /api/v1/config/workspace-default/{domain}/{key}` | `MANAGE_WORKSPACE_DEFAULT_CONFIG` | UI | Clear shared default |
| `GET /api/v1/workspaces/{workspaceId}/config/{domain}` | user Bearer + member | UI | Workspace config |
| `PUT /api/v1/workspaces/{workspaceId}/config/{domain}` | user Bearer + writer | UI | Write workspace config |
| `GET /api/v1/workspaces/{workspaceId}/config/{domain}/meta` | user Bearer + member | UI | Workspace metadata |
| `DELETE /api/v1/workspaces/{workspaceId}/config/{domain}/{key}` | user Bearer + writer | UI | Clear workspace key |
| `GET /api/v1/config-locks` | `cap:instance:admin` | UI | Lock list |
| `PUT /api/v1/config-locks/{domain}/{key}` | `cap:instance:admin` | UI | Lock key |
| `DELETE /api/v1/config-locks/{domain}/{key}` | `cap:instance:admin` | UI | Unlock key |
| `GET /api/v1/config/embedding/effective` | user Bearer | UI | Effective embedding |
| `POST /api/v1/config/embedding/test` | user Bearer | UI | Probe embedding |
| `POST /api/v1/config/import` | `cap:instance:admin` | UI | JSONC import |
| `GET /api/v1/config/export` | `cap:instance:admin` | UI | JSONC export |
| `GET /api/v1/config/bundle/export` | `cap:instance:admin` | UI | Bundle export |
| `POST /api/v1/config/bundle/import` | `WRITE_INSTANCE_CONTENT` | UI | Bundle import |
| `GET /api/v1/provider-catalog` | user Bearer | UI | Provider catalog |
| `GET /api/v1/api-input-types` | user Bearer | UI | API type registry |
| `POST /api/v1/api-input-types/{apiTypeId}/versions/{version}/validate` | user Bearer | UI | Validate body source |
| `POST /api/v1/api-request-templates/{layer}` | user Bearer + layer ACL | UI | Create template revision |
| `POST /api/v1/api-request-templates/{layer}/{templateId}/revisions` | user Bearer + layer ACL | UI | Append revision |
| `PUT /api/v1/api-request-templates/{layer}/connections/{connectionId}/binding` | user Bearer + owner | UI | Bind connection |
| `PATCH /api/v1/sessions/{sessionId}/api-request-template` | user Bearer + owner | UI | Pin session template |
| `GET /api/v1/provider-connections` | user Bearer | UI | Connection list |
| `POST /api/v1/provider-connections` | user Bearer + owner | UI | Create connection |
| `PATCH /api/v1/provider-connections/{connectionId}` | user Bearer + owner | UI | Update connection |
| `DELETE /api/v1/provider-connections/{connectionId}` | user Bearer + owner | UI | Delete connection |
| `POST /api/v1/provider-connections/{connectionId}/verify` | user Bearer + owner | UI | Verify connection |
| `GET /api/v1/provider-connections/{connectionId}/api-type-change-impact` | user Bearer + owner | UI | Type impact |
| `GET /api/v1/provider-connections/{connectionId}/delete-impact` | user Bearer + owner | UI | Delete impact |
| `GET /api/v1/models` | user Bearer | UI | Model selector |
| `GET /api/v1/credentials` | user Bearer | UI | Credential list |
| `POST /api/v1/credentials` | user Bearer + `credential:*` | UI | Create credential |
| `POST /api/v1/credentials/precheck` | user Bearer | UI | Precheck atoms |
| `POST /api/v1/credentials/{id}/replace` | user Bearer + credential id | UI | Replace credential |
| `DELETE /api/v1/credentials/{id}` | user Bearer + credential id | UI | Delete credential |
| `GET /api/v1/credentials/{id}/references` | user Bearer | UI | Reference report |
| `POST /api/v1/credentials/{id}/bindings` | user Bearer | UI | Add bindings |
| `DELETE /api/v1/credentials/{id}/bindings` | user Bearer | UI | Remove bindings |
| `POST /api/v1/credentials/{id}/reveal` | `credential_reveal` + step-up | UI | Reveal secret |
| `GET /api/v1/credentials/{id}/events` | user Bearer | UI | Credential events |
| `GET /api/v1/plugin-bindings` | user Bearer | UI | Plugin bindings |
| `POST /api/v1/plugin-bindings` | user Bearer | UI | Bind plugin |
| `GET /api/v1/plugin-bindings/{bindingId}` | user Bearer | UI | Binding detail |
| `PATCH /api/v1/plugin-bindings/{bindingId}` | user Bearer | UI | Enable or disable |
| `DELETE /api/v1/plugin-bindings/{bindingId}` | user Bearer | UI | Remove binding |
| `GET /api/v1/plugin-bindings/{bindingId}/authorization` | user Bearer | UI | Effective atoms |
| `GET /api/v1/sessions/{sessionId}/plugins` | user Bearer + reader | UI | Session plugins |
| `POST /api/v1/sessions/{sessionId}/plugins` | user Bearer + reader | UI | Attach plugin |
| `DELETE /api/v1/sessions/{sessionId}/plugins/{bindingId}` | user Bearer + reader | UI | Detach plugin |
| `GET /api/v1/plugins` | user Bearer | UI | Plugin list |
| `GET /api/v1/plugins/{pluginId}` | user Bearer | UI | Plugin detail |
| `POST /api/v1/plugins/install` | `cap:instance:admin` | UI | Install plugin |
| `POST /api/v1/plugins/{pluginId}/upgrade` | `cap:instance:admin` | UI | Upgrade plugin |
| `POST /api/v1/plugins/{pluginId}/enable` | `cap:instance:admin` | UI | Enable plugin |
| `POST /api/v1/plugins/{pluginId}/disable` | `cap:instance:admin` | UI | Disable plugin |
| `DELETE /api/v1/plugins/{pluginId}` | `cap:instance:admin` | UI | Uninstall plugin |

### Provider details

- Config layers are `workspace > workspace-default > user > instance > declared default`.
- Environment overlays and administrator locks sit above every database layer.
- `context-templates` is readable per layer but generic config writes return `410 CONTEXT_TEMPLATE_CONFIG_RETIRED`.
- Context components are written through `/api/v1/api-request-templates/{layer}` and revision endpoints.
- Workspace-default accepts only domains declared writable at that layer; other writes return `400 DOMAIN_NOT_WORKSPACE_WRITABLE`.
- `context-templates` is not a writable workspace-default domain.
- API request template revisions are immutable; built-in revisions stay code-owned.
- Published revisions cannot be deleted and return `409 API_REQUEST_TEMPLATE_REVISION_IMMUTABLE`.
- Provider connection labels are 1-40 code points and unique per owner layer, case-insensitive after trimming.
- Label conflicts return `409 CONNECTION_LABEL_EXISTS`.
- `connectionKey` is immutable and returns `409 PROVIDER_CONNECTION_KEY_IMMUTABLE`.
- Deleting a connection referenced by sessions returns `409 CONNECTION_IN_USE`.
- A credential referenced by a connection cannot be deleted; it returns `409 CREDENTIAL_IN_USE`.
- Credential responses never include secret material or suffix values.
- Credential writes set `Cache-Control: no-store`.
- Plugin binding state is `pending|enabled|degraded|suspended|disabled`.
- Third-party plugin bindings require explicit `grantedAtoms`; missing grants return `403 PLUGIN_GRANT_DENIED`.
- Effective plugin atoms are `grantedAtoms ∩ manifest.requestedAtoms`.
- Plugin routes return `404` when `cp.plugin.enabled=false`.

## Internal

| Route | Auth | Caller | Note |
| --- | --- | --- | --- |
| `POST /internal/v1/oauth/token` | service Bearer | Runtime | Token exchange |
| `GET /internal/v1/config/effective/{domain}` | service Bearer | Agent, Runtime | Effective config |
| `GET /internal/v1/workspaces/{workspaceId}/stdio-servers` | service Bearer | Runtime | Stdio server config |
| `POST /internal/v1/llm/dispatch` | service Bearer | CP | LLM dispatch |
| `POST /internal/v1/llm/embed` | service Bearer | CP | Embedding dispatch |
| `POST /internal/v1/provider-leases/redeem` | service Bearer | Agent | Redeem provider lease |
| `GET /internal/v1/credentials/rotation/status` | service Bearer | CLI | Rotation status |
| `POST /internal/v1/credentials/rotation/runs` | service Bearer | CLI | Rotation run |
| `GET /internal/v1/chat/runs/{runId}/guidance/pending` | service Bearer | Agent | Pending guidance |
| `POST /internal/v1/chat/runs/{runId}/guidance/{guidanceId}/consume` | service Bearer | Agent | Consume guidance |
| `GET /internal/v1/chat/runs/{runId}/user-questions/waiting` | service Bearer | Agent | Waiting questions |
| `GET /internal/v1/chat/runs/{runId}/approval/waiting` | service Bearer | Agent | Waiting approvals |
| `POST /internal/v1/chat/runs/{runId}/to` | service Bearer | Agent | Agent-to-agent TO |
| `GET /internal/v1/chat/runs/{runId}/participants` | service Bearer | Agent | Run participants |
| `GET /internal/v1/chat/runs/{runId}/inter-session-messages` | service Bearer | Agent | Inter-session messages |
| `POST /internal/v1/chat/runs/{runId}/inter-session-messages/{messageId}/inject` | service Bearer | Agent | Inject message |
| `GET /internal/v1/context/{sessionId}/events` | service Bearer | Agent | Context events |
| `GET /internal/v1/context/{sessionId}/snapshot` | service Bearer | Agent | Context snapshot |
| `POST /internal/v1/context/{sessionId}/events/batch` | service Bearer | Agent | Batch append |
| `GET /internal/v1/context/{sessionId}/events/latest` | service Bearer | Agent | Latest sequence |
| `POST /internal/v1/context/{sessionId}/refresh-sources` | service Bearer | Agent | Refresh sources |
| `POST /internal/v1/context/{sessionId}/agents-md/resolve` | service Bearer | Agent | Nested AGENTS.md |
| `POST /internal/v1/context/{sessionId}/replay` | service Bearer | Agent | Replay context events |
| `POST /internal/v1/context/{sessionId}/compact` | service Bearer | Agent | Compact context |
| `POST /internal/v1/context/{sourceSessionId}/fork` | service Bearer | CP | Fork context |
| `GET /internal/v1/attachments/{attachmentId}/content` | service Bearer | Agent | Attachment bytes |
| `POST /internal/v1/agents/spawn` | service Bearer | CP | Spawn child run |
| `GET /internal/v1/queries/tier1/status` | service Bearer | Agent | Provenance status |
| `GET /internal/v1/queries/tier2/access` | service Bearer | Agent | Tier-2 access |
| `POST /internal/v1/mcp/invocations/{invocationId}/late-termination` | service Bearer | Runtime | Late termination |
| `GET /internal/v1/audit/entries/{type}/{id}` | service Bearer | Agent, Runtime | Audit detail |
| `GET /internal/v1/harness/runs/{runId}/history/search` | service Bearer | Agent | Harness search |
| `GET /internal/v1/harness/runs/{runId}/history/sessions/{sessionId}` | service Bearer | Agent | Harness read |
| `POST /internal/v1/runtime/workspaces` | service Bearer | CP | Ensure workspace |
| `POST /internal/v1/runtime/heartbeat` | service Bearer | Runtime | Runtime heartbeat |
| `POST /internal/v1/runtime/workspaces/delete` | service Bearer | CP | Delete workspace |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/read` | service Bearer | CP | Read file |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/list` | service Bearer | CP | List files |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/delete` | service Bearer | CP | Delete file |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/mkdir` | service Bearer | CP | Create directory |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/stat` | service Bearer | CP | Stat path |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/write/{path}` | service Bearer | CP | Write file |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/events` | service Bearer | Runtime | Filesystem events |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/status` | service Bearer | CP | Materialization status |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/materialize` | service Bearer | CP | Materialize |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/release` | service Bearer | CP | Release |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/execution-spec` | service Bearer | Runtime | Execution spec |
| `POST /internal/v1/runtime/capabilities/direct-attach/probe` | service Bearer | CP | Backend probe |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-status` | service Bearer | CP | Git status |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-diff` | service Bearer | CP | Git diff |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-log` | service Bearer | CP | Git log |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-facts` | service Bearer | CP | Git facts |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/start` | service Bearer | CP | Start job |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/status` | service Bearer | CP | Job status |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/output` | service Bearer | CP | Job output |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cancel` | service Bearer | CP | Cancel job |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cleanup` | service Bearer | CP | Cleanup job |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/capabilities` | service Bearer | CP | Job capabilities |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/capture` | service Bearer | CP | Capture slice |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/gc` | service Bearer | CP | Checkpoint GC |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/cleanup` | service Bearer | CP | Checkpoint cleanup |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/revert/preview` | service Bearer | CP | Revert preview |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/revert` | service Bearer | CP | Revert slice |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/blob` | service Bearer | CP | Slice blob |
| `POST /internal/v1/runtime/remote-mcp/{workspaceId}/{serverId}/call` | service Bearer | CP | Remote MCP call |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/mcp/stdio/{serverId}` | service Bearer | CP | Stdio MCP call |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/mcp/servers` | service Bearer | CP | MCP session snapshots |
| `DELETE /internal/v1/runtime/workspaces/{workspaceId}/mcp/servers/{serverId}` | service Bearer | CP | Delete MCP session |
| `POST /internal/v1/agent/chat` | service Bearer | CP | Agent chat request |
| `POST /internal/v1/agent/summarize` | service Bearer | CP | Summary |
| `POST /internal/v1/agent/user-question/respond` | service Bearer | CP | Deliver answer |
| `POST /internal/v1/agent/judge/decide` | service Bearer | CP | Judge decision |
| `POST /internal/v1/agent/runs/{runId}/cancel` | service Bearer | CP | Cancel run |
| `POST /internal/v1/agent/approval/respond` | service Bearer | CP | Approval response |
| `GET /internal/v1/agent/approval/pending` | service Bearer | CP | Pending approvals |
| `GET /internal/v1/agent/approval/{requestId}` | service Bearer | CP | Approval status |
| `POST /internal/v1/agent/mcp/reinit` | service Bearer | CP | Reinitialize MCP |
| `GET /internal/v1/agent/health` | public | probes | Agent health |
| `GET /internal/v1/agent/tools` | service Bearer | CP | Agent tools |
| `GET /internal/v1/agent/registry/workers` | service Bearer | CP | Worker registry |
| `POST /internal/v1/agent/registry/workers/{workerId}/enable` | service Bearer | CP | Enable worker |
| `POST /internal/v1/agent/registry/workers/{workerId}/disable` | service Bearer | CP | Disable worker |
| `POST /internal/v1/agent/checkpoints/lineages` | service Bearer | Agent | Create lineage |
| `GET /internal/v1/agent/checkpoints/lineages/{threadId}` | service Bearer | Agent | Get lineage |
| `PUT /internal/v1/agent/checkpoints/{threadId}/checkpoints` | service Bearer | Agent | Store checkpoint |
| `GET /internal/v1/agent/checkpoints/{threadId}/checkpoints` | service Bearer | Agent | List checkpoints |
| `GET /internal/v1/agent/checkpoints/{threadId}/checkpoints/{checkpointId}` | service Bearer | Agent | Get checkpoint |
| `POST /internal/v1/agent/checkpoints/{threadId}/writes` | service Bearer | Agent | Write pending |
| `DELETE /internal/v1/agent/checkpoints/{threadId}` | service Bearer | Agent | Delete lineage |
| `POST /internal/v1/agent/tool-audit` | service Bearer | Agent | Tool audit |
| `GET /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}` | service Bearer | Plugin host | Plugin KV read |
| `PUT /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}/{key}` | service Bearer | Plugin host | Plugin KV write |
| `POST /internal/v1/plugin-bindings/{bindingId}/records/{collection}` | service Bearer | Plugin host | Plugin record create |
| `GET /internal/v1/plugin-bindings/{bindingId}/records/{collection}/{id}` | service Bearer | Plugin host | Plugin record read |

### Internal details

- Internal routes use `Authorization: Bearer <service token>`; `/internal/v1/agent/health` is public.
- `GET /internal/v1/config/effective/{domain}` checks workspace membership when both `userId` and `workspaceId` are present.
- A failed membership check returns `403 WORKSPACE_FORBIDDEN`; unknown domains return `400 INVALID_DOMAIN`.
- Runtime job start returns `202 {jobId,runtimeJobId,status,bootId}`.
- An unavailable probe or launcher returns `501 JOB_BACKEND_LAUNCH_PENDING` with no host fallback.
- Runtime job status preserves `404 JOB_NOT_FOUND` and reachable Problem Details.
- Runtime job cleanup returns `200 {jobId,outcome,reason,processes}`; unknown handles return `404 JOB_NOT_FOUND`.
- Job capabilities return `canStart/canCancel/canStreamOutput/canIsolateFilesystem/available/unavailableReason`.
- Docker job capabilities return `501 CONTAINER_JOBS_SERVED_BY_DOCKER`.
- Context event reads return the seven-field `ContextEventReadView` with object payloads.
- Context replay uses the same event view; a response mapping failure does not roll back projection.
- AGENTS.md resolve returns `{status, entries, diagnostics}` with status `ready|truncated|failed|unavailable`.
- Unsafe paths return `status=failed` with `nested_agents_md_unsafe_path`.
- Attachment content requires run, workspace and attachment ownership plus a redeemed run lease.
- Attachment errors: `404 CHAT_RUN_NOT_FOUND`, `404 ATTACHMENT_NOT_FOUND`, `403 ATTACHMENT_FORBIDDEN`, `403 ATTACHMENT_LEASE_REQUIRED`, `403 ATTACHMENT_LEASE_EXPIRED`.
- Unsupported image types return `400 LLM_VISION_ATTACHMENT_UNSUPPORTED`; oversized images return `413 LLM_VISION_ATTACHMENT_TOO_LARGE`.
- Attachment size limits are 10 MiB per image and 4 images per message.
- `POST /internal/v1/agent/user-question/respond` returns `accepted` or `already_delivered`.
- A failed answer delivery leaves the durable question `pending`; CP returns `502 AGENT_QUESTION_DELIVERY_FAILED`.
- `POST /internal/v1/agent/judge/decide` returns `{status,verdictText,promptTokens,completionTokens,latencyMs,requestId}`.
- Judge errors include `400 INVALID_REQUEST`, `409 PROVIDER_CREDENTIAL_LEASE_INVALID` and `502 JUDGE_PROVIDER_FAILED`.
- `POST /internal/v1/agents/spawn` accepts only `{parentRunId, toolCallId}` and returns `{sessionId, runId, principalId, workspaceId}`.
- Checkpoint writes are idempotent on the same key/value; different values return `409 CHECKPOINT_WRITE_CONFLICT`.
- Missing checkpoint rows return `404 CHECKPOINT_TARGET_NOT_FOUND`; the Agent may retry that family.
- Checkpoint lineage/owner mismatches collapse to `404 CHECKPOINT_LINEAGE_NOT_FOUND`.

## Cross-cutting contracts

- Public routes use `/api/v1`; service routes use `/internal/v1`.
- Service auth is `Authorization: Bearer <token>` only.
- Xihe JSON is camelCase; MCP JSON-RPC fields follow MCP `2026-07-28`.
- Correlation uses domain IDs: `X-Chat-Run-Id`, `X-Tool-Call-Id`, `X-Mcp-Invocation-Id`, `X-Job-Id`.
- ChatRun responses expose server-set `origin` (`user_submission` or `spawn`); clients cannot choose it.
- Errors use `application/problem+json` with `type`, `title`, `status`, `code`, `detail` and `requestId`.
- Login and registration throttling return `429 AUTH_RATE_LIMITED` with `Retry-After` and `Cache-Control: no-store`.
- User submission idempotency is `(userId, sessionId, Idempotency-Key)` with request-hash comparison.
- Spawn idempotency is the canonical `toolCallId`; the same hash replays, a different hash returns `409 IDEMPOTENCY_KEY_CONFLICT`.
- Terminal ChatRun outcomes are `succeeded`, `failed`, `partial`, `ambiguous` and `cancelled`.
- A provider disconnect with uncertain execution is `ambiguous` and is never retried automatically.
- MCP gateway tools are the Runtime `#[tool_router]` set merged by CP `tools/list`.
- `apply_patch` is an atomic multi-file write and requires approval.
- `ask_user` is Agent-local, not an MCP gateway tool.
- `ask_user` accepts `{question, timeoutSeconds?}`; a question is at most 2000 characters.
- `ask_user` returns `answered`, `no_answer`, `refused` or `error`.
- User questions have one durable fact source (`user_questions`); SSE hints are refresh-only.
- Session SSE persists no replay; `done` ends a run, not the stream.
- Approval reuse honors `reuse_scope` (`once|session|saved`), policy revision and sandbox generation.
- Reuse violations return `400 REUSE_NOT_ALLOWED_FOR_SHAPE`.
- An unclassified tool keeps `409 TOOL_UNCLASSIFIED` before reuse checks.
- Run-scoped ASK returns a JSON-RPC error frame with `error.code -32003` and `error.message APPROVAL_REQUIRED`.
- The approval error data carries `{status, code, approvalRequestId, tool, expiresAt, retryHeader, statusUrl?, policy?}`.
- Browser approval decisions use the public decision route; only CP calls the Agent approval route.
- User routes authenticate with `Authorization: Bearer <token>`; query-string credentials and `X-Api-Token` are not accepted.
