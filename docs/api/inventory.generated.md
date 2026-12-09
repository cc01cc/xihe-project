# Xihe API inventory（生成版）

> **生成文件，请勿手改。** 由 `packages/xhkit/src/gates/gen-api-docs.mts` 从 `spec/protocol/http/openapi.yaml` 生成。
> 重新生成：`mise run gen:api-docs` ｜ 校验是否落后：`mise run check:api-docs`（不一致 exit 1）。
> 人工叙述版（含路由变更对照、调用方，以及 yaml 只能部分表达的错误语义 —— 按路由的 409/429 触发条件与不变式）仍在 [inventory.md](./inventory.md)，本文件**不替代**它。

- 契约：`spec/protocol/http/openapi.yaml`（OpenAPI 3.1.0）
- 规模：**530** operations ／ **3** 个分组 ／ **20** 个 tag；面分布 公开 427 · 服务间 103
- security 列：`bearerAuth` = 声明了 bearer 方案；`public` = 显式 `security: []`；`—` = 未声明（全局 security 为空，实际语义也按公开处理）。未声明共 12 个操作。
- 分组口径：两级 —— 顶层 `x-tagGroups`（public 17 tags / internal 3 tags）÷ `operation.tags[0]`（520 / 530 个操作带 tag）。

## public（393 operations · 公开 · 17 tags）

### auth（19）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/auth/bootstrap-status` | `authBootstrapStatus` | `public` | Check whether the instance still needs bootstrap | 公开 |
| `POST /api/v1/auth/login` | `login` | `public` | Log in and obtain an access token | 公开 |
| `GET /api/v1/auth/me` | `currentUser` | `bearerAuth` | Get the current authenticated user | 公开 |
| `POST /api/v1/auth/refresh` | `refresh` | `public` | Refresh an expired access token | 公开 |
| `POST /api/v1/auth/register` | `register` | `public` | Register a new user account | 公开 |
| `GET /api/v1/auth/seed-status` | `authSeedStatus` | `public` | Read first-run content seed progress | 公开 |
| `POST /api/v1/bootstrap/first-run-account` | `discloseFirstRunAccount` | `public` | Disclose the first-run administrator credential exactly once | 公开 |
| `POST /api/v1/bootstrap/first-run-account/acknowledge` | `acknowledgeFirstRunAccount` | `public` | End the first-run disclosure window without changing the credential | 公开 |
| `POST /api/v1/bootstrap/first-run-account/rewrite` | `rewriteFirstRunAccount` | `public` | Rewrite the first-run administrator username and password in place | 公开 |
| `GET /api/v1/bootstrap/first-run-account/status` | `firstRunAccountStatus` | `public` | Probe whether the first-run account is still pending acknowledgement | 公开 |
| `POST /api/v1/bootstrap/first-run-provider/bind-agents` | `bindFirstRunProviderAgents` | `bearerAuth` | Bind seeded first-run Agent subjects to the verified provider | 公开 |
| `GET /api/v1/instance/owner` | `getInstanceOwner` | `bearerAuth` | Read the instance owner pointer (PLAN-0580) | 公开 |
| `PUT /api/v1/instance/owner` | `transferInstanceOwner` | `bearerAuth` | Transfer instance ownership (PLAN-0580) | 公开 |
| `GET /api/v1/me/permissions` | `myPermissions` | `bearerAuth` | Effective capabilities of the caller (PLAN-0610 W3-2b) | 公开 |
| `GET /api/v1/me/usage` | `getMyUsage` | `bearerAuth` | Read the caller's authoritative multiuser usage (MULTIUSER-001) | 公开 |
| `GET /api/v1/oauth/callback` | `oauthCallback` | `public` | OAuth redirect callback | 公开 |
| `POST /api/v1/oauth/revoke` | `revokeOAuthSession` | `bearerAuth` | Revoke an OAuth session | 公开 |
| `POST /api/v1/oauth/sessions` | `startOAuthSession` | `bearerAuth` | Start an OAuth session for a provider | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/members/{userId}/effective-permissions` | `workspaceMemberEffectivePermissions` | `bearerAuth` | Effective capabilities of one workspace member (task-52) | 公开 |

### admin（36）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/audit/entries` | `listAuditEntries` | `bearerAuth` | List audit entries | 公开 |
| `GET /api/v1/audit/entries/principals` | `listAuditPrincipals` | `bearerAuth` | List per-Agent-principal audit aggregates | 公开 |
| `GET /api/v1/audit/entries/principals/{principalId}` | `getAuditPrincipalSummary` | `bearerAuth` | Get one Agent principal's audit aggregate | 公开 |
| `GET /api/v1/audit/entries/{type}/{id}` | `getAuditEntryDetail` | `bearerAuth` | Get one audit entry by type and id | 公开 |
| `GET /api/v1/audit/instance` | `listAuditInstance` | `bearerAuth` | List instance-level audit records | 公开 |
| `GET /api/v1/bindings` | `listRoleBindings` | `bearerAuth` | Read the binding set of one scope (PLAN-0610 W3-2a) | 公开 |
| `PUT /api/v1/bindings` | `replaceRoleBindings` | `bearerAuth` | Replace the binding set of one scope (PLAN-0610 W3-2a) | 公开 |
| `GET /api/v1/instance/identity` | `getInstanceIdentity` | `bearerAuth` | Read the deployment instance identity (PLAN-0767 M1) | 公开 |
| `GET /api/v1/instance/manifest` | `readInstanceManifest` | `bearerAuth` | Read the launcher-owned instance manifest | 公开 |
| `PATCH /api/v1/instance/manifest` | `patchInstanceManifest` | `bearerAuth` | Apply one typed, audited instance-manifest patch | 公开 |
| `GET /api/v1/instance/user-usage` | `getInstanceUserUsage` | `bearerAuth` | Read the instance multiuser usage overview (MULTIUSER-001) | 公开 |
| `GET /api/v1/org-units` | `listOrgUnits` | `bearerAuth` | List org-unit nodes (tree top, lazy-loaded children, or name search) | 公开 |
| `POST /api/v1/org-units` | `createOrgUnit` | `bearerAuth` | Create an org unit (a root when parentId is null) | 公开 |
| `PATCH /api/v1/org-units/{unitId}` | `renameOrgUnit` | `bearerAuth` | Rename an org unit | 公开 |
| `DELETE /api/v1/org-units/{unitId}` | `deleteOrgUnit` | `bearerAuth` | Delete an empty org unit (refused when it has children or members) | 公开 |
| `GET /api/v1/org-units/{unitId}/member-candidates` | `listOrgUnitMemberCandidates` | `bearerAuth` | List subjects that may be added to an org unit (unassigned only) | 公开 |
| `GET /api/v1/org-units/{unitId}/members` | `listOrgUnitMembers` | `bearerAuth` | List the humans and agent principals attached to one org unit | 公开 |
| `PUT /api/v1/org-units/{unitId}/members/{memberId}` | `moveOrgUnitMember` | `bearerAuth` | Add or move one human/agent into an org unit (G1: affected workspaces + audit + confirmation) | 公开 |
| `DELETE /api/v1/org-units/{unitId}/members/{memberId}` | `removeOrgUnitMember` | `bearerAuth` | Deactivate one human/agent and remove it from its org unit | 公开 |
| `PUT /api/v1/org-units/{unitId}/parent` | `moveOrgUnit` | `bearerAuth` | Move an org unit under a new parent (rejects rings with 422) | 公开 |
| `PUT /api/v1/org-units/{unitId}/preset-bindings` | `replaceOrgUnitRoleBindings` | `bearerAuth` | Replace an org unit's role bindings as one set | 公开 |
| `GET /api/v1/presets` | `listRoles` | `bearerAuth` | List access-role definitions (PLAN-0610 W3-2a; PLAN-0667 gap-1 read path) | 公开 |
| `POST /api/v1/presets` | `createRole` | `bearerAuth` | Create a custom access role (PLAN-0610 W3-2a) | 公开 |
| `GET /api/v1/presets/catalog` | `getRoleCatalog` | `bearerAuth` | Access-role atom catalog (PLAN-0610 W3-2a; labels PLAN-0651 D51-37) | 公开 |
| `GET /api/v1/presets/governance/compare` | `comparePresetGovernance` | `bearerAuth` | Compare a subject's bound templates with its assigned rows (task-948 R39) | 公开 |
| `POST /api/v1/presets/governance/realign` | `realignPresetGovernance` | `bearerAuth` | Replay a subject's bound templates into their import groups (task-948 R39) | 公开 |
| `PATCH /api/v1/presets/{presetId}` | `updateRole` | `bearerAuth` | Update an access role (PLAN-0610 W3-2a) | 公开 |
| `DELETE /api/v1/presets/{presetId}` | `deleteRole` | `bearerAuth` | Delete a custom access role (PLAN-0610 W3-2a) | 公开 |
| `GET /api/v1/principal-grants/{username}` | `readPrincipalGrants` | `bearerAuth` | '[RETIRED — 410 tombstone] 管理员直授写面 (PLAN-0585) 的只读入口' | 公开 |
| `PATCH /api/v1/principal-grants/{username}` | `patchPrincipalGrants` | `bearerAuth` | '[RETIRED — 410 tombstone] 管理员直授写面 (PLAN-0585) 的写入入口' | 公开 |
| `GET /api/v1/users` | `listUsers` | `bearerAuth` | Admin user list (PLAN-0581) | 公开 |
| `POST /api/v1/users` | `createUser` | `bearerAuth` | Admin account creation (PLAN-0581) | 公开 |
| `GET /api/v1/users/{userId}` | `getUser` | `bearerAuth` | Admin user detail (PLAN-0581) | 公开 |
| `DELETE /api/v1/users/{userId}` | `softDeleteUser` | `bearerAuth` | Soft-delete an account (PLAN-0581) | 公开 |
| `POST /api/v1/users/{userId}/password-reset` | `resetUserPassword` | `bearerAuth` | Admin password reset (PLAN-0581) | 公开 |
| `PATCH /api/v1/users/{userId}/status` | `changeUserStatus` | `bearerAuth` | Enable or disable an account (PLAN-0581) | 公开 |

### workspace（76）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/announcements` | `listAnnouncements` | `bearerAuth` | List the visible announcement feed | 公开 |
| `POST /api/v1/announcements` | `publishInstanceAnnouncement` | `bearerAuth` | Publish an instance-visible announcement | 公开 |
| `GET /api/v1/announcements/subscriptions` | `listAnnouncementSubscriptions` | `bearerAuth` | Read the caller's announcement subscriptions | 公开 |
| `PUT /api/v1/announcements/subscriptions/{channel}` | `updateAnnouncementSubscription` | `bearerAuth` | Set one channel subscription for the caller | 公开 |
| `GET /api/v1/announcements/{announcementId}` | `getAnnouncement` | `bearerAuth` | Read one visible announcement | 公开 |
| `POST /api/v1/announcements/{announcementId}/read` | `markAnnouncementRead` | `bearerAuth` | Mark one visible announcement read | 公开 |
| `GET /api/v1/members/{userId}/subject-summary` | `readMemberSubjectSummary` | `bearerAuth` | Read one human member's workspace-scoped subject summary | 公开 |
| `GET /api/v1/sessions/{sessionId}/workspace-tasks` | `` | — | List tasks whose active execution links include this session | 公开 |
| `POST /api/v1/webhooks/{endpointId}` | `receiveWebhook` | `public` | Receive an authenticated external webhook fact | 公开 |
| `GET /api/v1/workspace-imports/{importId}` | `getWorkspaceImport` | `bearerAuth` | Get one workspace import by id | 公开 |
| `POST /api/v1/workspace-imports/{importId}/cancel` | `cancelWorkspaceImport` | `bearerAuth` | Cancel a running workspace import | 公开 |
| `GET /api/v1/workspaces` | `listWorkspaces` | `bearerAuth` | List workspaces visible to the caller | 公开 |
| `POST /api/v1/workspaces` | `createWorkspace` | `bearerAuth` | Create a new workspace | 公开 |
| `POST /api/v1/workspaces/capabilities/preflight` | `preflightWorkspaceCapability` | `bearerAuth` | Preflight the execution backend capability before creating a Workspace | 公开 |
| `GET /api/v1/workspaces/current` | `getCurrentWorkspace` | `bearerAuth` | Get the caller's current workspace | 公开 |
| `GET /api/v1/workspaces/import-source-roots` | `listWorkspaceImportSourceRoots` | `bearerAuth` | List host roots for the workspace import wizard | 公开 |
| `GET /api/v1/workspaces/import-sources` | `listWorkspaceImportSources` | `bearerAuth` | List available workspace import sources | 公开 |
| `POST /api/v1/workspaces/import-sources` | `createWorkspaceImportSourceDirectory` | `bearerAuth` | Create one directory below an import source parent | 公开 |
| `GET /api/v1/workspaces/mxc-install` | `getMxcInstallSnapshot` | `bearerAuth` | MXC install state for the execution-mode selector | 公开 |
| `POST /api/v1/workspaces/mxc-install` | `installManagedMxc` | `bearerAuth` | Download and install the pinned MXC release under the Xihe-owned directory | 公开 |
| `PUT /api/v1/workspaces/mxc-install/override` | `setMxcInstanceOverride` | `bearerAuth` | Point the instance at an already installed MXC executable | 公开 |
| `DELETE /api/v1/workspaces/mxc-install/override` | `clearMxcInstanceOverride` | `bearerAuth` | Remove the instance MXC override | 公开 |
| `GET /api/v1/workspaces/{workspaceId}` | `getWorkspace` | `bearerAuth` | Get one workspace by id | 公开 |
| `PATCH /api/v1/workspaces/{workspaceId}` | `updateWorkspace` | `bearerAuth` | Update workspace settings | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}` | `deleteWorkspace` | `bearerAuth` | Delete a workspace | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/announcements` | `publishWorkspaceAnnouncement` | `bearerAuth` | Publish a private or workspace announcement | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/automation/subscriptions` | `listAutomationSubscriptions` | `bearerAuth` | List caller-visible automation subscriptions | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/automation/subscriptions` | `createAutomationSubscription` | `bearerAuth` | Create an automation subscription | 公开 |
| `PATCH /api/v1/workspaces/{workspaceId}/automation/subscriptions/{id}` | `updateAutomationSubscription` | `bearerAuth` | Update an automation subscription with optimistic concurrency | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/automation/subscriptions/{id}` | `disableAutomationSubscription` | `bearerAuth` | Disable an automation subscription | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/automation/webhook-endpoints` | `createWebhookEndpoint` | `bearerAuth` | Create a webhook endpoint for a webhook.received subscription | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/automation/webhook-endpoints/{id}` | `disableWebhookEndpoint` | `bearerAuth` | Disable a webhook endpoint | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/checkpoints` | `listWorkspaceCheckpoints` | `bearerAuth` | List the workspace checkpoint slices | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/checkpoints/blob` | `getWorkspaceCheckpointBlob` | `bearerAuth` | Read one plain-text file from a slice | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/cleanup` | `cleanupWorkspaceCheckpoints` | `bearerAuth` | Physically clear all workspace checkpoint history | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/gc` | `runWorkspaceCheckpointGc` | `bearerAuth` | Run the Runtime retention sweep for one workspace | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/checkpoints/retention` | `getWorkspaceCheckpointRetention` | `bearerAuth` | Checkpoint retention constants and current slice/ref counts | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/revert` | `executeWorkspaceCheckpointRevert` | `bearerAuth` | Restore a workspace to a slice | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/checkpoints/revert/preview` | `previewWorkspaceCheckpointRevert` | `bearerAuth` | Preview restoring a workspace to a slice | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/decisions` | `listDecisions` | `bearerAuth` | List decisions visible in one workspace | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/decisions` | `proposeDecision` | `bearerAuth` | Propose a decision record | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/decisions/by-ref` | `listDecisionsByRef` | `bearerAuth` | Reverse-lookup visible decisions by reference | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/decisions/export` | `exportDecisions` | `bearerAuth` | Export visible decision records deterministically | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/decisions/{decisionId}` | `getDecision` | `bearerAuth` | Read one visible decision | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/decisions/{decisionId}/effective` | `markDecisionEffective` | `bearerAuth` | Mark a proposed decision effective | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/decisions/{decisionId}/voided` | `voidDecision` | `bearerAuth` | Void an effective decision | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/environment` | `getWorkspaceEnvironment` | `bearerAuth` | Get environment variables of one workspace | 公开 |
| `PATCH /api/v1/workspaces/{workspaceId}/execution-mode` | `updateWorkspaceExecutionMode` | `bearerAuth` | Update the execution mode of one workspace | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/git-status` | `getWorkspaceGitStatus` | `bearerAuth` | User-repository git status (dual-diff "待提交" side) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/imports` | `listWorkspaceImports` | `bearerAuth` | List imports of one workspace | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/imports` | `createWorkspaceImport` | `bearerAuth` | Start a new workspace import | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/materialize` | `materializeWorkspace` | `bearerAuth` | Materialize one workspace | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/member-candidates` | `listWorkspaceMemberCandidates` | `bearerAuth` | List not-yet-member accounts for the add-member live search (task-1562) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/members` | `listWorkspaceMembers` | `bearerAuth` | List workspace members (PLAN-0565) | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/members` | `addWorkspaceMember` | `bearerAuth` | Add an existing account as a workspace member (PLAN-0565) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}/permission-default` | `getWorkspaceMemberPermissionDefault` | `bearerAuth` | Read permission default | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}/permission-default` | `updateWorkspaceMemberPermissionDefault` | `bearerAuth` | Set permission default | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/members/{principalKind}/{principalId}/permission-default` | `clearWorkspaceMemberPermissionDefault` | `bearerAuth` | Clear permission default | 公开 |
| `PATCH /api/v1/workspaces/{workspaceId}/members/{userId}` | `updateWorkspaceMemberRole` | `bearerAuth` | Change one member's role (PLAN-0565) | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/members/{userId}` | `removeWorkspaceMember` | `bearerAuth` | Remove one member (PLAN-0565) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/nested-repos` | `listWorkspaceNestedRepos` | `bearerAuth` | Nested git repositories discovered in a workspace (PLAN-0641 T2.3, TTL-cached) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/refs/decision-context` | `readDecisionContext` | `bearerAuth` | Read effective decisions relevant to one workspace project line | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/refs/resolve` | `resolveWorkspaceRefs` | `bearerAuth` | Resolve task, calendar, announcement, and decision references | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/roots` | `addWorkspaceRoot` | `bearerAuth` | Add a root to a multi-root workspace (PLAN-0639 D39-3) | 公开 |
| `PATCH /api/v1/workspaces/{workspaceId}/roots/{rootId}` | `updateWorkspaceRoot` | `bearerAuth` | Update root alias or position (PLAN-0639 D39-3) | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/roots/{rootId}` | `deleteWorkspaceRoot` | `bearerAuth` | Soft-delete a root (PLAN-0639 D39-3) | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/runtime/release` | `releaseWorkspaceRuntime` | `bearerAuth` | Release workspace execution resources (any accessible member) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/tasks` | `` | — | List workspace-level collaboration tasks | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/tasks` | `` | — | Create a workspace-level collaboration task | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/tasks/{taskId}` | `` | — | Read one workspace task with execution links | 公开 |
| `PATCH /api/v1/workspaces/{workspaceId}/tasks/{taskId}` | `` | — | Update, start, or complete a workspace task | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/tasks/{taskId}` | `` | — | Soft-delete a workspace task | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/tasks/{taskId}/executions` | `` | — | Attach a session/run/agent execution link to a task | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/tasks/{taskId}/executions/{linkId}` | `` | — | Retire one execution link without deleting the task | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/tools` | `listWorkspaceTools` | `bearerAuth` | List tool descriptors with workspace defaults and narrower bounds | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/tools/{toolId}` | `putWorkspaceTool` | `bearerAuth` | Write a workspace default and/or narrower bounds for one tool | 公开 |

### agent（48）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/agent-principals` | `listAgentPrincipals` | `bearerAuth` | List Agent principals visible to the caller | 公开 |
| `POST /api/v1/agent-principals` | `createAgentPrincipal` | `bearerAuth` | Create an Agent principal from a readable template snapshot | 公开 |
| `GET /api/v1/agent-principals/{principalId}` | `getAgentPrincipal` | `bearerAuth` | Read one Agent principal visible to the caller | 公开 |
| `PATCH /api/v1/agent-principals/{principalId}` | `updateAgentPrincipalDocuments` | `bearerAuth` | Replace an Agent principal's hook subscriptions and/or memory policy | 公开 |
| `POST /api/v1/agent-principals/{principalId}/clone` | `cloneAgentPrincipal` | `bearerAuth` | Clone an Agent principal or derive a template from it | 公开 |
| `POST /api/v1/agent-principals/{principalId}/disable` | `disableAgentPrincipal` | `bearerAuth` | Disable an Agent principal (bodies are never hard-deleted) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/enable` | `enableAgentPrincipal` | `bearerAuth` | Re-enable a disabled Agent principal | 公开 |
| `GET /api/v1/agent-principals/{principalId}/governance` | `getAgentPrincipalGovernance` | `bearerAuth` | Read Agent governance and privacy-safe participation summaries | 公开 |
| `GET /api/v1/agent-principals/{principalId}/memories` | `listAgentMemories` | `bearerAuth` | List one agent's memory (subject-level, V107) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/memories` | `createAgentMemory` | `bearerAuth` | Write one agent memory assertion (subject-level, V107) | 公开 |
| `GET /api/v1/agent-principals/{principalId}/memories/export` | `exportAgentMemoriesOwn` | `bearerAuth` | Export every live memory the authenticated subject owns | 公开 |
| `DELETE /api/v1/agent-principals/{principalId}/memories/own/{memoryId}` | `deleteAgentMemoryOwn` | `bearerAuth` | Soft-delete one memory owned by the authenticated subject | 公开 |
| `GET /api/v1/agent-principals/{principalId}/memories/{memoryId}` | `readAgentMemoryOwner` | `bearerAuth` | Read one agent memory assertion under the owner-disclosure gate | 公开 |
| `PATCH /api/v1/agent-principals/{principalId}/memories/{memoryId}` | `updateAgentMemory` | `bearerAuth` | Edit one agent memory assertion (subject-level, V107) | 公开 |
| `DELETE /api/v1/agent-principals/{principalId}/memories/{memoryId}` | `deleteAgentMemory` | `bearerAuth` | Archive (soft-delete) one agent memory assertion (subject-level, V107) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/owner` | `transferAgentPrincipalOwner` | `bearerAuth` | Transfer the Agent Owner of one principal | 公开 |
| `GET /api/v1/agent-principals/{principalId}/persona/revisions` | `listAgentPrincipalPersonaRevisions` | `bearerAuth` | List readable persona revisions (newest first) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/persona/revisions/{revision}/restore` | `restoreAgentPrincipalPersonaRevision` | `bearerAuth` | Restore a persona revision as current | 公开 |
| `GET /api/v1/agent-principals/{principalId}/presets` | `listAgentPrincipalRoles` | `bearerAuth` | List one agent principal's role bindings (PLAN-0667) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/presets` | `bindAgentPrincipalRole` | `bearerAuth` | Bind one role to an agent principal (PLAN-0667) | 公开 |
| `DELETE /api/v1/agent-principals/{principalId}/presets/{bindingId}` | `unbindAgentPrincipalRole` | `bearerAuth` | Remove one role binding from an agent principal (PLAN-0667) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/save-as-template` | `saveAgentPrincipalAsTemplate` | `bearerAuth` | Save an Agent principal as a template (configuration only) | 公开 |
| `GET /api/v1/agent-principals/{principalId}/sessions` | `listAgentPrincipalSessions` | `bearerAuth` | List every Session this Agent principal participates in (any participant role, honest counts) | 公开 |
| `GET /api/v1/agent-principals/{principalId}/skills` | `listAgentPrincipalSkills` | `bearerAuth` | List one agent principal's skill bindings (PLAN-0667) | 公开 |
| `POST /api/v1/agent-principals/{principalId}/skills` | `bindAgentPrincipalSkill` | `bearerAuth` | Bind one skill to an agent principal (PLAN-0667) | 公开 |
| `DELETE /api/v1/agent-principals/{principalId}/skills/{bindingId}` | `unbindAgentPrincipalSkill` | `bearerAuth` | Remove one skill binding from an agent principal (PLAN-0667) | 公开 |
| `GET /api/v1/agent-principals/{principalId}/user-data-consents` | `listAgentUserDataConsents` | `bearerAuth` | List the caller's own per-resource data consents for one Agent | 公开 |
| `PUT /api/v1/agent-principals/{principalId}/user-data-consents` | `grantAgentUserDataConsent` | `bearerAuth` | Grant or renew one per-resource consent | 公开 |
| `DELETE /api/v1/agent-principals/{principalId}/user-data-consents/{consentId}` | `revokeAgentUserDataConsent` | `bearerAuth` | Revoke one of the caller's own per-resource consents | 公开 |
| `GET /api/v1/agent-templates` | `listAgentTemplates` | `bearerAuth` | Read one caller-readable Agent template config layer | 公开 |
| `POST /api/v1/agent-templates` | `createAgentTemplate` | `bearerAuth` | Create one Agent template row | 公开 |
| `GET /api/v1/agent-templates/{templateId}` | `getAgentTemplate` | `bearerAuth` | Read one Agent template row | 公开 |
| `PATCH /api/v1/agent-templates/{templateId}` | `updateAgentTemplate` | `bearerAuth` | Publish one new Agent template version from field-wise changes | 公开 |
| `POST /api/v1/agent-templates/{templateId}/archive` | `archiveAgentTemplate` | `bearerAuth` | Archive one Agent template | 公开 |
| `POST /api/v1/agent-templates/{templateId}/bump-version` | `bumpAgentTemplateVersion` | `bearerAuth` | Create the next registered version of one Agent template | 公开 |
| `GET /api/v1/agent-templates/{templateId}/references` | `listAgentTemplateReferences` | `bearerAuth` | List principals whose template_id names one Agent template | 公开 |
| `POST /api/v1/agent-templates/{templateId}/sync` | `applyAgentTemplateSync` | `bearerAuth` | Confirm and apply a previewed Agent template sync | 公开 |
| `GET /api/v1/agent-templates/{templateId}/sync-diff` | `previewAgentTemplateSync` | `bearerAuth` | Preview the field-level diff before syncing one template to an Agent | 公开 |
| `GET /api/v1/agent-templates/{templateId}/versions` | `listAgentTemplateVersions` | `bearerAuth` | List every registered version of one Agent template | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/agents` | `listWorkspaceAgents` | `bearerAuth` | List the Agent principals a Workspace can use | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}` | `setWorkspaceAgentCap` | `bearerAuth` | Add or update one Workspace Agent binding cap | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/agents/{principalId}` | `unbindWorkspaceAgent` | `bearerAuth` | Remove one Workspace Agent binding | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/agents/{principalId}/default` | `setWorkspaceAgentDefault` | `bearerAuth` | Make one bound Workspace Agent the default for new sessions | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/agents/{principalId}/default` | `clearWorkspaceAgentDefault` | `bearerAuth` | Clear the Workspace default Agent | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/agents/{principalId}/effective-cap` | `getWorkspaceAgentEffectiveCap` | `bearerAuth` | Read the live effective cap of one Workspace Agent | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/agents/{principalId}/spawn-sessions` | `listWorkspaceAgentSpawnSessions` | `bearerAuth` | List sessions delegated to this Workspace Agent | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/guards/applications` | `listGuardSurfaceApplications` | `bearerAuth` | List applied guard-surface narrowings for a workspace | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/guards/applications/{id}/revert` | `revertGuardSurfaceApplication` | `bearerAuth` | Mark one applied guard-surface narrowing reverted | 公开 |

### session（42）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `POST /api/v1/conversation-threads` | `createConversationThread` | `bearerAuth` | Create a conversation thread | 公开 |
| `GET /api/v1/conversation-threads/{threadId}` | `readConversationThread` | `bearerAuth` | Read one conversation thread | 公开 |
| `POST /api/v1/conversation-threads/{threadId}/sessions` | `attachConversationThreadSession` | `bearerAuth` | Attach a session to a conversation thread | 公开 |
| `GET /api/v1/sessions` | `listSessions` | `bearerAuth` | List chat sessions | 公开 |
| `POST /api/v1/sessions` | `createSession` | `bearerAuth` | Create a new chat session | 公开 |
| `POST /api/v1/sessions/{childSessionId}/steers` | `steerChildSession` | `bearerAuth` | Lead mid-run command interjection into a child Session's follow-up queue (task-188 MVP⑤ S3) | 公开 |
| `GET /api/v1/sessions/{sessionId}` | `getSession` | `bearerAuth` | Get one session by id | 公开 |
| `PATCH /api/v1/sessions/{sessionId}` | `updateSession` | `bearerAuth` | Update session metadata | 公开 |
| `DELETE /api/v1/sessions/{sessionId}` | `deleteSession` | `bearerAuth` | Delete one session | 公开 |
| `PATCH /api/v1/sessions/{sessionId}/api-request-template` | `updateSessionApiRequestTemplate` | `bearerAuth` | Set the API request template override of one session | 公开 |
| `POST /api/v1/sessions/{sessionId}/bind-defaults` | `bindSessionDefaults` | `bearerAuth` | Rebind a bare Session to the default provider binding | 公开 |
| `GET /api/v1/sessions/{sessionId}/branches` | `listSessionBranches` | `bearerAuth` | List branches of one session | 公开 |
| `POST /api/v1/sessions/{sessionId}/branches` | `createSessionBranch` | `bearerAuth` | Create a new session branch | 公开 |
| `GET /api/v1/sessions/{sessionId}/commands` | `listSessionCommands` | `bearerAuth` | List commands recorded in one session | 公开 |
| `POST /api/v1/sessions/{sessionId}/compact` | `compactSessionContext` | `bearerAuth` | Compact the context of one session | 公开 |
| `GET /api/v1/sessions/{sessionId}/config` | `getSessionConfig` | `bearerAuth` | Read a session's frozen configuration snapshot (task-1541 / DEV-017 §3) | 公开 |
| `PATCH /api/v1/sessions/{sessionId}/config` | `patchSessionConfig` | `bearerAuth` | Change a session's frozen configuration (task-1541 / DEV-017 §3) | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/config/{key}` | `resetSessionConfigKey` | `bearerAuth` | Restore one config key to its inherited value (task-1877) | 公开 |
| `POST /api/v1/sessions/{sessionId}/delegation-spawn` | `delegateSpawn` | `bearerAuth` | Human delegation — create a budgeted child Session owned by an agent principal (PLAN-0655) | 公开 |
| `GET /api/v1/sessions/{sessionId}/delegation-usage` | `getSessionDelegationUsage` | `bearerAuth` | Read-only delegation budget view for the Session's delegation root (PLAN-0655); the SAME evaluation… | 公开 |
| `GET /api/v1/sessions/{sessionId}/derived-state` | `getSessionDerivedState` | `bearerAuth` | Get derived state of one session | 公开 |
| `GET /api/v1/sessions/{sessionId}/export` | `exportSessionMarkdown` | `bearerAuth` | Export one session as Markdown | 公开 |
| `GET /api/v1/sessions/{sessionId}/follow-ups` | `getFollowUpQueue` | `bearerAuth` | Get the follow-up queue of one session | 公开 |
| `POST /api/v1/sessions/{sessionId}/follow-ups` | `enqueueFollowUp` | `bearerAuth` | Enqueue a follow-up item | 公开 |
| `POST /api/v1/sessions/{sessionId}/follow-ups/continue` | `continueFollowUpQueue` | `bearerAuth` | Continue processing the follow-up queue | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/follow-ups/{itemId}` | `withdrawFollowUp` | `bearerAuth` | Withdraw one follow-up item | 公开 |
| `POST /api/v1/sessions/{sessionId}/fork` | `forkSession` | `bearerAuth` | Create an independent child Session from a terminal branch anchor | 公开 |
| `GET /api/v1/sessions/{sessionId}/isolation` | `getSessionIsolation` | `bearerAuth` | Read a session's MXC isolation mode (task-1723 / D-1982) | 公开 |
| `PATCH /api/v1/sessions/{sessionId}/isolation` | `patchSessionIsolation` | `bearerAuth` | Switch a session's MXC isolation mode (task-1723 / D-1982) | 公开 |
| `GET /api/v1/sessions/{sessionId}/messages` | `listMessages` | `bearerAuth` | List messages of one session | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/messages/{messageId}` | `deleteMessage` | `bearerAuth` | Delete one message | 公开 |
| `GET /api/v1/sessions/{sessionId}/participants` | `listSessionParticipants` | `bearerAuth` | List the session participants (PLAN-0623 M0 contract; wired in M1) | 公开 |
| `POST /api/v1/sessions/{sessionId}/participants` | `addSessionParticipant` | `bearerAuth` | Add a member or guard participant | 公开 |
| `PATCH /api/v1/sessions/{sessionId}/participants/{participantId}` | `updateSessionParticipant` | `bearerAuth` | Change a participant's wake/respond policy or disable it | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/participants/{participantId}` | `removeSessionParticipant` | `bearerAuth` | Remove a member or guard participant | 公开 |
| `PATCH /api/v1/sessions/{sessionId}/participants/{participantId}/cursor` | `advanceParticipantCursor` | `bearerAuth` | Advance the caller's own read cursor for this session | 公开 |
| `GET /api/v1/sessions/{sessionId}/team-tasks` | `getSessionTeamTasks` | `bearerAuth` | Read-only team-task board projection of the tree that owns this session (task-188 MVP⑤ S2) | 公开 |
| `GET /api/v1/sessions/{sessionId}/team-tasks/{taskId}` | `getSessionTeamTask` | `bearerAuth` | One board card (same wire shape as a board row; the UI consumes the list row's expansion instead) | 公开 |
| `GET /api/v1/sessions/{sessionId}/temporary-grants` | `listSessionTemporaryGrants` | `bearerAuth` | Session-scoped temporary capability tokens (task-124 / DSD-1509 ②); live rows only | 公开 |
| `POST /api/v1/sessions/{sessionId}/temporary-grants` | `issueSessionTemporaryGrant` | `bearerAuth` | Issue a session-scoped temporary capability token | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/temporary-grants/{grantId}` | `revokeSessionTemporaryGrant` | `bearerAuth` | Revoke one temporary capability token of this session | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/sessions` | `createWorkspaceSession` | `bearerAuth` | Create a session under an explicit workspace (PLAN-0608) | 公开 |

### chat（20）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/approvals/pending` | `listPendingApprovals` | `bearerAuth` | Cross-session live actionable approval/retry indicator (counts only) | 公开 |
| `POST /api/v1/chat` | `chat` | `bearerAuth` | Enqueue a chat turn (requires active SSE) | 公开 |
| `POST /api/v1/chat/approvals/{requestId}/decision` | `decideChatApproval` | `bearerAuth` | Submit a user decision for a pending Chat approval | 公开 |
| `GET /api/v1/chat/runs/{runId}` | `getChatRunStatus` | `bearerAuth` | Get a ChatRun status and its pending approvals | 公开 |
| `GET /api/v1/chat/runs/{runId}/attempts` | `getChatRunAttempts` | `bearerAuth` | List a ChatRun's durable provider HTTP transport attempts | 公开 |
| `POST /api/v1/chat/runs/{runId}/cancel` | `cancelChatRun` | `bearerAuth` | Cancel a ChatRun (PLAN-275 M1 T1.3) | 公开 |
| `GET /api/v1/chat/runs/{runId}/context-fingerprint` | `getChatRunContextFingerprint` | `bearerAuth` | Read a run's context fingerprint, optionally diffed against another run | 公开 |
| `GET /api/v1/chat/runs/{runId}/guidance` | `getChatRunGuidance` | `bearerAuth` | Snapshot the run's Guidance records ordered by sequence | 公开 |
| `POST /api/v1/chat/runs/{runId}/guidance` | `submitChatRunGuidance` | `bearerAuth` | Submit in-run Guidance (same-Run steering) for an active ChatRun | 公开 |
| `GET /api/v1/chat/runs/{runId}/provider-request-fingerprint` | `getChatRunProviderRequestFingerprint` | `bearerAuth` | Read a run's provider-request fingerprint, optionally diffed against another run | 公开 |
| `GET /api/v1/chat/runs/{runId}/trace` | `getChatRunTrace` | `bearerAuth` | Read a bounded, privacy-safe timeline of durable ChatRun facts | 公开 |
| `POST /api/v1/chat/runs/{sourceRunId}/continue` | `continueChatRun` | `bearerAuth` | Continue an eligible ChatRun from its latest safe graph checkpoint | 公开 |
| `GET /api/v1/chat/sessions/{sessionId}/dispatch-queue` | `getSessionDispatchQueue` | `bearerAuth` | Read the Session's deferred-resume queue positions | 公开 |
| `GET /api/v1/chat/sessions/{sessionId}/monitor` | `getSessionMonitor` | `bearerAuth` | Read-only Session monitor aggregate (activity, history window, readiness) | 公开 |
| `GET /api/v1/chat/sessions/{sessionId}/runs` | `listSessionChatRuns` | `bearerAuth` | List a Session's ChatRuns with status and spawn waiting link | 公开 |
| `GET /api/v1/user-notifications/security-access` | `listSecurityAccessNotifications` | `bearerAuth` | Read the caller's security-access notices | 公开 |
| `PUT /api/v1/user-notifications/security-access/{notificationId}/read` | `markSecurityAccessNotificationRead` | `bearerAuth` | Mark one security-access notice as read | 公开 |
| `GET /api/v1/user-questions` | `listUserQuestions` | `bearerAuth` | The caller's own inbound questions (the asker's inbox) | 公开 |
| `GET /api/v1/user-questions/{id}` | `getUserQuestion` | `bearerAuth` | One question — addressee, or a session-visible reader (read-only) | 公开 |
| `POST /api/v1/user-questions/{id}/answer` | `answerUserQuestion` | `bearerAuth` | Answer a pending question (addressee only) | 公开 |

### event（3）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/events` | `chatEvents` | `bearerAuth` | Subscribe to session-scoped persistent SSE | 公开 |
| `GET /api/v1/user-events` | `userEvents` | `bearerAuth` | Subscribe to the user-level persistent SSE channel | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/events` | `workspaceEvents` | `bearerAuth` | Subscribe to workspace-scoped file and lifecycle SSE | 公开 |

### config（43）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/api-input-types` | `listApiInputTypes` | `bearerAuth` | List built-in immutable API Type definitions | 公开 |
| `POST /api/v1/api-input-types/{apiTypeId}/versions/{version}/validate` | `validateApiRequestTemplate` | `bearerAuth` | Validate an API request template | 公开 |
| `POST /api/v1/api-request-templates/{layer}` | `createApiRequestTemplate` | `bearerAuth` | Create one custom API request-template family at revision 1 | 公开 |
| `PUT /api/v1/api-request-templates/{layer}/connections/{connectionId}/binding` | `setApiRequestTemplateBinding` | `bearerAuth` | Set or clear one connection default or one per-model request-template binding | 公开 |
| `POST /api/v1/api-request-templates/{layer}/{templateId}/revisions` | `appendApiRequestTemplateRevision` | `bearerAuth` | Append the next immutable revision of one API request-template family | 公开 |
| `POST /api/v1/authorization/explain` | `explainAuthorization` | `bearerAuth` | Explain a would-be authorization decision | 公开 |
| `GET /api/v1/config-locks` | `listConfigLocks` | `bearerAuth` | Read the admin config-lock catalog (PLAN-0556) | 公开 |
| `PUT /api/v1/config-locks/{domain}/{key}` | `lockConfigKey` | `bearerAuth` | Lock one config key and pin its instance value (PLAN-0556) | 公开 |
| `DELETE /api/v1/config-locks/{domain}/{key}` | `unlockConfigKey` | `bearerAuth` | Unlock one config key (PLAN-0556) | 公开 |
| `GET /api/v1/config/bundle/export` | `exportConfigBundle` | `bearerAuth` | Export the instance config as a zip bundle | 公开 |
| `POST /api/v1/config/bundle/import` | `importConfigBundle` | `bearerAuth` | Import a zip bundle of the instance config | 公开 |
| `GET /api/v1/config/embedding/effective` | `getEmbeddingEffectiveProfile` | `bearerAuth` | Read-only effective embedding profile for the settings surface | 公开 |
| `POST /api/v1/config/embedding/test` | `testEmbeddingProfile` | `bearerAuth` | Probe the resolved embedding profile through CP | 公开 |
| `GET /api/v1/config/export` | `exportConfig` | `bearerAuth` | Export the config bundle | 公开 |
| `POST /api/v1/config/import` | `importConfig` | `bearerAuth` | Import an instance config bundle | 公开 |
| `PUT /api/v1/config/instance/{domain}` | `putInstanceConfig` | `bearerAuth` | Write instance-layer config of one domain | 公开 |
| `DELETE /api/v1/config/instance/{domain}/{key}` | `deleteInstanceConfig` | `bearerAuth` | Clear one instance-layer default (PLAN-0554) | 公开 |
| `GET /api/v1/config/model-config` | `listApiRequestTemplates` | `bearerAuth` | List API request templates of the caller's scope | 公开 |
| `PUT /api/v1/config/user/{domain}` | `putUserConfig` | `bearerAuth` | Write user-layer config of one domain | 公开 |
| `PUT /api/v1/config/workspace-default/{domain}` | `putWorkspaceDefaultConfig` | `bearerAuth` | Write the shared workspace-default layer of one domain | 公开 |
| `DELETE /api/v1/config/workspace-default/{domain}/{key}` | `deleteWorkspaceDefaultConfig` | `bearerAuth` | Clear one workspace-default-layer row so the chain inherits again | 公开 |
| `GET /api/v1/config/{domain}` | `getConfig` | `bearerAuth` | Get config of one domain (merged effective, or one explicit layer) | 公开 |
| `GET /api/v1/config/{domain}/meta` | `getConfigMeta` | `bearerAuth` | Read per-key config provenance for one layer (PLAN-0554) | 公开 |
| `PUT /api/v1/config/{layer}/model-config` | `saveApiRequestTemplates` | `bearerAuth` | Save API request templates for one layer | 公开 |
| `POST /api/v1/context-templates/{layer}` | `createContextTemplate` | `bearerAuth` | Create one custom context-template family at revision 1 | 公开 |
| `PUT /api/v1/context-templates/{layer}/bindings` | `setContextTemplateBindings` | `bearerAuth` | Set or clear context-template defaults for one layer | 公开 |
| `POST /api/v1/context-templates/{layer}/{templateId}/revisions` | `appendContextTemplateRevision` | `bearerAuth` | Append the next immutable revision of one context-template family | 公开 |
| `GET /api/v1/context/{sessionId}/sources` | `getContextSources` | `bearerAuth` | Get context sources of one session | 公开 |
| `GET /api/v1/instance/tools` | `listInstanceTools` | `bearerAuth` | List tool descriptors with instance defaults and hard bounds | 公开 |
| `PUT /api/v1/instance/tools/{toolId}` | `putInstanceTool` | `bearerAuth` | Write instance defaults and hard bounds for one tool | 公开 |
| `GET /api/v1/models` | `listModels` | `bearerAuth` | List verified provider models for Chat | 公开 |
| `GET /api/v1/policy/domains` | `listPolicyDomains` | `bearerAuth` | List action-class domains with their effective layer | 公开 |
| `GET /api/v1/policy/mode` | `getPolicyMode` | `bearerAuth` | Get the explicit session approval mode | 公开 |
| `POST /api/v1/policy/mode` | `setPolicyMode` | `bearerAuth` | Set the explicit session approval mode | 公开 |
| `GET /api/v1/policy/tool-faces` | `listPolicyToolFaces` | `bearerAuth` | List built-in and persisted tool classifications | 公开 |
| `POST /api/v1/policy/tool-faces` | `upsertPolicyToolFace` | `bearerAuth` | Classify a tool face | 公开 |
| `GET /api/v1/provider-catalog` | `listProviderCatalog` | `bearerAuth` | List connectable provider definitions | 公开 |
| `GET /api/v1/sessions/{sessionId}/tools` | `listSessionTools` | `bearerAuth` | List tool descriptors with session actual values | 公开 |
| `PUT /api/v1/sessions/{sessionId}/tools/{toolId}` | `putSessionTool` | `bearerAuth` | Set session actual values for one tool | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/config/{domain}` | `getWorkspaceConfig` | `bearerAuth` | Read this workspace's config layer or its merged effective view | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/config/{domain}` | `putWorkspaceConfig` | `bearerAuth` | Write one workspace-layer config domain | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/config/{domain}/meta` | `getWorkspaceConfigMeta` | `bearerAuth` | Read per-key provenance for this workspace's config layer | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/config/{domain}/{key}` | `deleteWorkspaceConfig` | `bearerAuth` | Clear one workspace-layer row so the chain inherits again | 公开 |

### provider（7）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/provider-connections` | `listProviderConnections` | `bearerAuth` | List provider connections visible to the current user | 公开 |
| `POST /api/v1/provider-connections` | `createProviderConnection` | `bearerAuth` | Create and persist an encrypted provider connection | 公开 |
| `PATCH /api/v1/provider-connections/{connectionId}` | `updateProviderConnection` | `bearerAuth` | Update provider connection metadata or replace credential | 公开 |
| `DELETE /api/v1/provider-connections/{connectionId}` | `deleteProviderConnection` | `bearerAuth` | Disable and remove a provider connection | 公开 |
| `GET /api/v1/provider-connections/{connectionId}/api-type-change-impact` | `getProviderApiTypeChangeImpact` | `bearerAuth` | Preview the impact of changing a provider connection's API type | 公开 |
| `GET /api/v1/provider-connections/{connectionId}/delete-impact` | `getProviderDeleteImpact` | `bearerAuth` | Preview the config references a connection delete would cascade away | 公开 |
| `POST /api/v1/provider-connections/{connectionId}/verify` | `verifyProviderConnection` | `bearerAuth` | Verify a persisted provider connection | 公开 |

### credential（15）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/credentials` | `listCredentials` | `bearerAuth` | List credential metadata for one owner | 公开 |
| `POST /api/v1/credentials` | `createCredential` | `bearerAuth` | Register a credential (requires credential_manage@credential:*) | 公开 |
| `POST /api/v1/credentials/precheck` | `precheckCredentialAtoms` | `bearerAuth` | Read-only pre-check of candidate atoms against the caller's grants | 公开 |
| `DELETE /api/v1/credentials/{id}` | `deleteCredential` | `bearerAuth` | Soft-delete a credential and return the reference report | 公开 |
| `POST /api/v1/credentials/{id}/bindings` | `bindCredentialToAgents` | `bearerAuth` | Bind the credential to Agent principals (all-or-nothing) | 公开 |
| `DELETE /api/v1/credentials/{id}/bindings` | `unbindCredentialFromAgents` | `bearerAuth` | Unbind the credential from Agent principals (all-or-nothing) | 公开 |
| `GET /api/v1/credentials/{id}/events` | `getCredentialEvents` | `bearerAuth` | Owner-visible credential audit trail (never a value) | 公开 |
| `GET /api/v1/credentials/{id}/references` | `getCredentialReferences` | `bearerAuth` | Reference report for one credential | 公开 |
| `POST /api/v1/credentials/{id}/replace` | `replaceCredentialSecret` | `bearerAuth` | 'Replace the secret value in place (credential_manage@credential:<id>)' | 公开 |
| `POST /api/v1/credentials/{id}/reveal` | `revealCredential` | `bearerAuth` | 'Reveal the plaintext — no-store delivery (repeatable reads) (credential_reveal@credential:<id> + s… | 公开 |
| `GET /api/v1/instance/credentials` | `listInstanceCredentials` | `bearerAuth` | List instance-owned credential metadata (instance admin) | 公开 |
| `POST /api/v1/instance/credentials` | `createInstanceCredential` | `bearerAuth` | Register an instance-owned credential (instance admin + credential_manage) | 公开 |
| `GET /api/v1/instance/credentials/{id}` | `getInstanceCredential` | `bearerAuth` | Read one instance-owned credential's metadata (instance admin) | 公开 |
| `DELETE /api/v1/instance/credentials/{id}` | `deleteInstanceCredential` | `bearerAuth` | Soft-delete an instance-owned credential and return the reference report | 公开 |
| `POST /api/v1/instance/credentials/{id}/reveal` | `revealInstanceCredential` | `bearerAuth` | 'Reveal an instance credential — no-store delivery (repeatable reads) (instance admin + credential_… | 公开 |

### mcp（34）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/instance/mcp` | `listInstanceMcpServers` | `bearerAuth` | Read the instance MCP registry | 公开 |
| `POST /api/v1/instance/mcp` | `createInstanceMcpServer` | `bearerAuth` | Register one instance MCP server (instance admin only) | 公开 |
| `GET /api/v1/instance/mcp/budget-caps` | `listMcpBudgetCaps` | `bearerAuth` | List MCP budget caps for a scope | 公开 |
| `PUT /api/v1/instance/mcp/budget-caps` | `putMcpBudgetCap` | `bearerAuth` | Set an MCP budget cap for a scope | 公开 |
| `GET /api/v1/instance/mcp/budget-caps/snapshot` | `getMcpBudgetSnapshot` | `bearerAuth` | Read configured, effective, used and remaining MCP budget values | 公开 |
| `GET /api/v1/instance/mcp/catalog` | `listInstanceMcpCatalog` | `bearerAuth` | Read the curated MCP catalog (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/catalog/{catalogId}/add` | `addInstanceMcpCatalogEntry` | `bearerAuth` | Add one curated catalog entry to the instance registry (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/install` | `installAndBindInstanceMcpPackage` | `bearerAuth` | Install and bind one MCP package (instance admin only) | 公开 |
| `GET /api/v1/instance/mcp/packages` | `listInstanceMcpPackages` | `bearerAuth` | List installed MCP packages (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/packages` | `installInstanceMcpPackage` | `bearerAuth` | Install one MCP package (instance admin only) | 公开 |
| `DELETE /api/v1/instance/mcp/packages/{packageId}` | `uninstallInstanceMcpPackage` | `bearerAuth` | Uninstall an MCP package (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/packages/{packageId}/bind` | `bindInstanceMcpPackage` | `bearerAuth` | Bind an installed MCP package to the instance registry (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/packages/{packageId}/rollback` | `rollbackInstanceMcpPackage` | `bearerAuth` | Roll an MCP package back to its previous version (instance admin only) | 公开 |
| `GET /api/v1/instance/mcp/runtimes/node` | `getInstanceMcpNodeRuntime` | `bearerAuth` | Read the managed Node runtime status (instance admin only) | 公开 |
| `DELETE /api/v1/instance/mcp/runtimes/node` | `uninstallInstanceMcpNodeRuntime` | `bearerAuth` | Uninstall the managed Node runtime (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/runtimes/node/install` | `installInstanceMcpNodeRuntime` | `bearerAuth` | Install the pinned Node runtime after explicit confirmation (instance admin only) | 公开 |
| `GET /api/v1/instance/mcp/runtimes/node/proxy` | `getNodeDownloadProxy` | `bearerAuth` | Read the effective managed-Node download proxy | 公开 |
| `PUT /api/v1/instance/mcp/runtimes/node/proxy` | `putNodeDownloadProxy` | `bearerAuth` | Replace the instance Node download default and boundary | 公开 |
| `PUT /api/v1/instance/mcp/runtimes/node/proxy/entry` | `putNodeDownloadProxyEntry` | `bearerAuth` | Upsert one Node download proxy entry and select it | 公开 |
| `POST /api/v1/instance/mcp/runtimes/node/proxy/test` | `testNodeDownloadProxy` | `bearerAuth` | Test the saved or candidate Node download proxy | 公开 |
| `PATCH /api/v1/instance/mcp/{name}` | `updateInstanceMcpServer` | `bearerAuth` | Update one instance MCP server (instance admin only) | 公开 |
| `DELETE /api/v1/instance/mcp/{name}` | `deleteInstanceMcpServer` | `bearerAuth` | Remove one instance MCP server from the registry (instance admin only) | 公开 |
| `POST /api/v1/instance/mcp/{name}/probe` | `probeInstanceMcpServer` | `bearerAuth` | Probe one instance MCP server's connectivity (instance admin only) | 公开 |
| `GET /api/v1/mcp` | `mcpStream` | `bearerAuth` | Open the MCP event stream | 公开 |
| `POST /api/v1/mcp` | `mcpPost` | `bearerAuth` | MCP JSON-RPC endpoint (tools/list, tools/call, discovery) | 公开 |
| `DELETE /api/v1/mcp` | `mcpDisconnect` | `bearerAuth` | Disconnect the MCP stream | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/mcp-config` | `getMcpConfig` | `bearerAuth` | Get the MCP config of one workspace | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/mcp-config` | `putMcpConfig` | `bearerAuth` | Replace the MCP config of one workspace | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/mcp-effective` | `getWorkspaceMcpEffective` | `bearerAuth` | Read the effective MCP servers of one workspace (any member) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/mcp-settings` | `getWorkspaceMcpSettings` | `bearerAuth` | Read one workspace's MCP close-list (workspace owner/admin only) | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/mcp-settings` | `putWorkspaceMcpSettings` | `bearerAuth` | Replace one workspace's MCP close-list (workspace owner/admin only) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/mcp/servers` | `getWorkspaceMcpServers` | `bearerAuth` | List resolved MCP servers of one workspace | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/stdio-servers` | `getWorkspaceStdioServers` | `bearerAuth` | Get stdio server definitions of one workspace | 公开 |
| `PUT /api/v1/workspaces/{workspaceId}/stdio-servers` | `putWorkspaceStdioServers` | `bearerAuth` | Replace stdio server definitions of one workspace | 公开 |

### plugin（16）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/plugin-bindings` | `listPluginBindings` | `bearerAuth` | List the plugin bindings of the current workspace (PLAN-0691 T1.2) | 公开 |
| `POST /api/v1/plugin-bindings` | `createPluginBinding` | `bearerAuth` | Bind an installed plugin to the current workspace (PLAN-0691 T1.2) | 公开 |
| `GET /api/v1/plugin-bindings/{bindingId}` | `getPluginBinding` | `bearerAuth` | Read one binding of the current workspace (PLAN-0691 T1.2) | 公开 |
| `PATCH /api/v1/plugin-bindings/{bindingId}` | `updatePluginBinding` | `bearerAuth` | Change a binding''s state or granted atoms (PLAN-0691 T1.2) | 公开 |
| `DELETE /api/v1/plugin-bindings/{bindingId}` | `deletePluginBinding` | `bearerAuth` | Remove a binding from the workspace (PLAN-0691 T1.2) | 公开 |
| `GET /api/v1/plugin-bindings/{bindingId}/authorization` | `getPluginBindingAuthorization` | `bearerAuth` | Explain what a binding currently grants (PLAN-0691 T1.2) | 公开 |
| `GET /api/v1/plugins` | `listPlugins` | `bearerAuth` | List installed plugins (PLAN-0691 T1.1) | 公开 |
| `POST /api/v1/plugins/install` | `installPlugin` | `bearerAuth` | Install a plugin package (PLAN-0691 T1.1) | 公开 |
| `GET /api/v1/plugins/{pluginId}` | `getPlugin` | `bearerAuth` | Get one installed plugin (PLAN-0691 T1.1) | 公开 |
| `DELETE /api/v1/plugins/{pluginId}` | `uninstallPlugin` | `bearerAuth` | Uninstall a plugin (PLAN-0691 T1.1) | 公开 |
| `POST /api/v1/plugins/{pluginId}/disable` | `disablePlugin` | `bearerAuth` | Disable a plugin (PLAN-0691 T1.1) | 公开 |
| `POST /api/v1/plugins/{pluginId}/enable` | `enablePlugin` | `bearerAuth` | Enable a plugin (PLAN-0691 T1.1) | 公开 |
| `POST /api/v1/plugins/{pluginId}/upgrade` | `upgradePlugin` | `bearerAuth` | Upgrade a plugin to a newer version (PLAN-0691 T1.1) | 公开 |
| `GET /api/v1/sessions/{sessionId}/plugins` | `listSessionPlugins` | `bearerAuth` | List the plugin bindings attached to a session (PLAN-0691 T1.2) | 公开 |
| `POST /api/v1/sessions/{sessionId}/plugins` | `attachSessionPlugin` | `bearerAuth` | Attach a binding to a session (PLAN-0691 T1.2) | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/plugins/{bindingId}` | `detachSessionPlugin` | `bearerAuth` | Detach a binding from a session (PLAN-0691 T1.2) | 公开 |

### skill（7）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `POST /api/v1/skill-bindings` | `createSkillBinding` | `bearerAuth` | Bind a skill to a subject at a scope (PLAN-0628 D28-14) | 公开 |
| `DELETE /api/v1/skill-bindings/{bindingId}` | `deleteSkillBinding` | `bearerAuth` | Remove one binding (PLAN-0628) | 公开 |
| `GET /api/v1/skills` | `listSkills` | `bearerAuth` | List the skill definitions the caller may see (PLAN-0628) | 公开 |
| `POST /api/v1/skills/import` | `importSkills` | `bearerAuth` | Import skill definitions (PLAN-0628 D28-17) | 公开 |
| `GET /api/v1/skills/{skillId}` | `getSkill` | `bearerAuth` | Read one skill definition (PLAN-0628) | 公开 |
| `DELETE /api/v1/skills/{skillId}` | `deleteSkill` | `bearerAuth` | Delete a skill definition and its bindings (PLAN-0628) | 公开 |
| `GET /api/v1/skills/{skillId}/bindings` | `listSkillBindings` | `bearerAuth` | List the bindings of one skill (PLAN-0628) | 公开 |

### rag（4）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `DELETE /api/v1/rag/documents/{docId}` | `ragDelete` | `bearerAuth` | Delete one document from the RAG index | 公开 |
| `POST /api/v1/rag/ingest` | `ragIngest` | `bearerAuth` | Ingest documents into the RAG index | 公开 |
| `POST /api/v1/rag/search` | `ragSearch` | `bearerAuth` | Search the RAG index | 公开 |
| `GET /api/v1/rag/stats` | `ragStats` | `bearerAuth` | Get RAG index statistics | 公开 |

### attachment（5）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/files/{fileId}` | `getFile` | `bearerAuth` | Get one CP-hosted file | 公开 |
| `POST /api/v1/sessions/{sessionId}/attachments` | `uploadAttachments` | `bearerAuth` | Upload attachments to one session | 公开 |
| `GET /api/v1/sessions/{sessionId}/attachments/{fileId}` | `getAttachment` | `bearerAuth` | Get one session attachment | 公开 |
| `DELETE /api/v1/sessions/{sessionId}/attachments/{fileId}` | `deleteAttachment` | `bearerAuth` | Delete one session attachment | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/files/upload` | `uploadWorkspaceFile` | `bearerAuth` | Upload a file to a workspace | 公开 |

### job（13）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/scheduled-tasks` | `listAggregatedScheduledTasks` | `bearerAuth` | List scheduled tasks across the caller's Workspaces (task-163) | 公开 |
| `GET /api/v1/sessions/{sessionId}/scheduled-tasks` | `listSessionScheduledTasks` | `bearerAuth` | List scheduled tasks targeting one Session (task-163) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/jobs` | `listWorkspaceJobs` | `bearerAuth` | List jobs of one workspace | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/jobs` | `startWorkspaceJob` | `bearerAuth` | Start a Workspace-scoped durable Job | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/jobs/{jobId}/cancel` | `cancelWorkspaceJob` | `bearerAuth` | Cancel one workspace job | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/jobs/{jobId}/output` | `getWorkspaceJobOutput` | `bearerAuth` | Get the output of one workspace job | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/scheduled-tasks` | `listScheduledTasks` | `bearerAuth` | List workspace scheduled tasks (PLAN-0489 T1.4) | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks` | `createScheduledTask` | `bearerAuth` | Create a scheduled task (human or agent principal, PLAN-0489 T1.4) | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}` | `getScheduledTask` | `bearerAuth` | Read one scheduled task (PLAN-0489 T1.4) | 公开 |
| `DELETE /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}` | `deleteScheduledTask` | `bearerAuth` | Cancel a scheduled task (scheduled only; PLAN-0489 T1.4) | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}/postpone` | `postponeScheduledTask` | `bearerAuth` | Postpone a scheduled task to a future instant (PLAN-0489 T1.4) | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}/remove` | `removeScheduledTask` | `bearerAuth` | Remove a missed/expired scheduled task (idempotent, PLAN-0489 T1.4) | 公开 |
| `POST /api/v1/workspaces/{workspaceId}/scheduled-tasks/{taskId}/rerun` | `rerunScheduledTask` | `bearerAuth` | Rerun a missed/expired scheduled task once (PLAN-0489 T1.4) | 公开 |

### system（5）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/health` | `health` | `public` | Liveness probe | 公开 |
| `POST /api/v1/logs` | `ingestLogs` | `bearerAuth` | Ingest a client-side log bundle | 公开 |
| `GET /api/v1/status` | `serviceStatus` | `bearerAuth` | Service status | 公开 |
| `POST /api/v1/telemetry/logs` | `ingestTelemetry` | `bearerAuth` | Ingest telemetry events | 公开 |
| `GET /api/v1/version` | `deploymentVersion` | `bearerAuth` | Deployment identity and module versions | 公开 |

## internal（103 operations · 服务间 · 3 tags）

### service-agent（24）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /internal/v1/agent/approval/pending` | `pendingApprovals` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/approval/respond` | `respondApproval` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/agent/approval/{requestId}` | `approvalStatus` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/chat` | `agentChat` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/checkpoints/lineages` | `createAgentCheckpointLineage` | `bearerAuth` | Create (or return) the CP-owned lineage for one LangGraph thread | 服务间 |
| `GET /internal/v1/agent/checkpoints/lineages/{threadId}` | `getAgentCheckpointLineage` | `bearerAuth` | Read one thread's lineage (owner-scoped) | 服务间 |
| `DELETE /internal/v1/agent/checkpoints/{threadId}` | `deleteAgentCheckpointThread` | `bearerAuth` | Delete one thread's checkpoint state for the given owner | 服务间 |
| `GET /internal/v1/agent/checkpoints/{threadId}/checkpoints` | `listAgentCheckpoints` | `bearerAuth` | List a thread's checkpoints (owner-scoped, newest first) | 服务间 |
| `PUT /internal/v1/agent/checkpoints/{threadId}/checkpoints` | `putAgentCheckpoint` | `bearerAuth` | Store one checkpoint (owner-scoped, idempotent by checkpointId) | 服务间 |
| `GET /internal/v1/agent/checkpoints/{threadId}/checkpoints/{checkpointId}` | `getAgentCheckpoint` | `bearerAuth` | Read one checkpoint (owner-scoped) | 服务间 |
| `POST /internal/v1/agent/checkpoints/{threadId}/writes` | `putAgentCheckpointWrites` | `bearerAuth` | Store pending writes for one checkpoint (owner-scoped) | 服务间 |
| `GET /internal/v1/agent/health` | `agentHealth` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/judge/decide` | `agentJudgeDecide` | `bearerAuth` | One judge completion for one CP-assembled prompt | 服务间 |
| `POST /internal/v1/agent/mcp/reinit` | `reinitializeAgentMcp` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/agent/registry/workers` | `listWorkers` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/registry/workers/{workerId}/disable` | `disableWorker` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/registry/workers/{workerId}/enable` | `enableWorker` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/runs/{runId}/cancel` | `agentCancelRun` | `bearerAuth` | Ask the Agent to cancel one live run | 服务间 |
| `POST /internal/v1/agent/summarize` | `agentSummarize` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/agent/tools` | `agentTools` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/agent/user-question/respond` | `agentUserQuestionRespond` | `bearerAuth` | Deliver the user's answer to the Agent's blocked ask_user wait | 服务间 |
| `POST /internal/v1/agents/spawn` | `spawnAgentSession` | `bearerAuth` | Create an Agent spawn child Session from a durable parent run | 服务间 |
| `GET /internal/v1/harness/runs/{runId}/history/search` | `searchHarnessHistoryForRun` | `bearerAuth` | Run-scoped Agent search over imported harness history | 服务间 |
| `GET /internal/v1/harness/runs/{runId}/history/sessions/{sessionId}` | `readHarnessHistorySessionForRun` | `bearerAuth` | Run-scoped Agent read of one imported harness session | 服务间 |

### service-runtime（38）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `POST /internal/v1/runtime/capabilities/direct-attach/probe` | `probeDirectAttachCapability` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/heartbeat` | `runtimeHeartbeat` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/remote-mcp/{workspaceId}/{serverId}/call` | `runtimeRemoteMcpCall` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces` | `registerRuntimeWorkspace` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/delete` | `deleteRuntimeWorkspace` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/blob` | `runtimeCheckpointBlob` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/capture` | `runtimeCaptureCheckpointSlice` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/cleanup` | `runtimeCheckpointCleanup` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/gc` | `runtimeCheckpointGc` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/revert` | `runtimeCheckpointRevert` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/checkpoints/revert/preview` | `runtimeCheckpointRevertPreview` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/events` | `publishRuntimeWorkspaceEvent` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/execution-spec` | `getWorkspaceExecutionSpec` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/executions/{toolCallId}/cancel` | `cancelRuntimeExecution` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/delete` | `runtimeDeleteFile` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/list` | `runtimeListFiles` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/mkdir` | `runtimeMkdir` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/read` | `runtimeReadFile` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/stat` | `runtimeStat` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/files/write/{path}` | `runtimeWriteFile` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-diff` | `runtimeWorkspaceGitDiff` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-facts` | `workspaceGitFacts` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-log` | `runtimeWorkspaceGitLog` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/git-status` | `runtimeWorkspaceGitStatus` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cancel` | `cancelRuntimeWorkspaceJob` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/capabilities` | `runtimeWorkspaceJobCapabilities` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/cleanup` | `cleanupRuntimeWorkspaceJob` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/output` | `outputRuntimeWorkspaceJob` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/start` | `startRuntimeWorkspaceJob` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/jobs/status` | `statusRuntimeWorkspaceJob` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/materialize` | `triggerRuntimeWorkspaceMaterialize` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/mcp` | `runtimeMcp` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/mcp/servers` | `listMcpSessions` | `bearerAuth` | — | 服务间 |
| `DELETE /internal/v1/runtime/workspaces/{workspaceId}/mcp/servers/{serverId}` | `stopMcpSession` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/mcp/spawn` | `spawnMcpSessionRetired` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/mcp/stdio/{serverId}` | `stdioMcp` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/runtime/workspaces/{workspaceId}/release` | `releaseRuntimeWorkspace` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/runtime/workspaces/{workspaceId}/status` | `getRuntimeWorkspaceStatus` | `bearerAuth` | — | 服务间 |

### service-misc（41）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /internal/v1/attachments/{attachmentId}/content` | `internalAttachmentContent` | `bearerAuth` | Stream one attachment's stored bytes to the Agent (internal, run-bound) | 服务间 |
| `GET /internal/v1/audit/entries/{type}/{id}` | `getInternalAuditEntryDetail` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/chat/runs/{runId}/approval/waiting` | `getChatRunWaitingApproval` | `bearerAuth` | The Agent approval resume claim read mouth — the run's current approval fact envelope | 服务间 |
| `GET /internal/v1/chat/runs/{runId}/guidance/pending` | `getPendingChatRunGuidance` | `bearerAuth` | Pending Guidance for the Agent runner at the tool-batch boundary | 服务间 |
| `POST /internal/v1/chat/runs/{runId}/guidance/{guidanceId}/consume` | `consumeChatRunGuidance` | `bearerAuth` | Acknowledge Guidance as injected into the next planning step | 服务间 |
| `GET /internal/v1/chat/runs/{runId}/inter-session-messages` | `listInterSessionMessages` | `bearerAuth` | Explicitly list directed messages for the calling run's session | 服务间 |
| `POST /internal/v1/chat/runs/{runId}/inter-session-messages` | `sendInterSessionMessage` | `bearerAuth` | Send one directed inter-session message from the calling run | 服务间 |
| `POST /internal/v1/chat/runs/{runId}/inter-session-messages/{messageId}/inject` | `injectInterSessionMessage` | `bearerAuth` | Mark one directed message as explicitly pulled into the calling run | 服务间 |
| `GET /internal/v1/chat/runs/{runId}/participants` | `agentHandoffRunParticipants` | `bearerAuth` | Session roster as the calling run sees it (display names for the hand-off face) | 服务间 |
| `POST /internal/v1/chat/runs/{runId}/to` | `agentHandoffRunTo` | `bearerAuth` | Agent-initiated TO - hand the session to participants of the same session | 服务间 |
| `GET /internal/v1/chat/runs/{runId}/user-questions/waiting` | `getChatRunWaitingQuestion` | `bearerAuth` | The Agent resume claim read mouth — the run's current waiting-question envelope | 服务间 |
| `GET /internal/v1/config/effective/{domain}` | `getEffectiveConfig` | `bearerAuth` | Resolve effective config for a domain (env > lock > workspace > user > instance > defaults); no lay… | 服务间 |
| `POST /internal/v1/context/{sessionId}/agents-md/resolve` | `resolveNestedAgentsMd` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/context/{sessionId}/compact` | `compactContext` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/context/{sessionId}/events` | `readContextEvents` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/context/{sessionId}/events` | `appendContextEvent` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/context/{sessionId}/events/batch` | `appendContextEvents` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/context/{sessionId}/events/latest` | `latestContextSequence` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/context/{sessionId}/refresh-sources` | `refreshContextSources` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/context/{sessionId}/replay` | `replayContext` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/context/{sessionId}/snapshot` | `contextSnapshot` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/context/{sourceSessionId}/fork` | `forkContext` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/credentials/rotation/runs` | `runCredentialRotationBatch` | `bearerAuth` | Re-encrypt one batch of credentials under the current key version | 服务间 |
| `GET /internal/v1/credentials/rotation/status` | `getCredentialRotationStatus` | `bearerAuth` | Credential key-ring rotation status | 服务间 |
| `POST /internal/v1/llm/dispatch` | `dispatchLlmRequest` | `bearerAuth` | Forward a rendered LLM request to its provider (CP passthrough) | 服务间 |
| `POST /internal/v1/llm/embed` | `dispatchLlmEmbedding` | `bearerAuth` | Forward a rendered embedding request to its provider (CP passthrough) | 服务间 |
| `POST /internal/v1/mcp/invocations/{invocationId}/late-termination` | `recordMcpInvocationLateTermination` | `bearerAuth` | — | 服务间 |
| `POST /internal/v1/oauth/token` | `brokerOAuthToken` | `bearerAuth` | — | 服务间 |
| `GET /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}` | `listPluginKv` | `bearerAuth` | List a plugin KV namespace (PLAN-0691 T1.5 API-4) | 服务间 |
| `GET /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}/{key}` | `readPluginKv` | `bearerAuth` | Read one plugin KV key (PLAN-0691 T1.5 API-1) | 服务间 |
| `PUT /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}/{key}` | `writePluginKv` | `bearerAuth` | Write one plugin KV key with CAS (PLAN-0691 T1.5 API-2/API-9) | 服务间 |
| `DELETE /internal/v1/plugin-bindings/{bindingId}/kv/{namespace}/{key}` | `deletePluginKv` | `bearerAuth` | Delete one plugin KV key (PLAN-0691 T1.5 API-3/API-9) | 服务间 |
| `GET /internal/v1/plugin-bindings/{bindingId}/records/{collection}` | `listPluginRecords` | `bearerAuth` | Query one plugin records collection (PLAN-0691 T1.5 API-6/API-12) | 服务间 |
| `POST /internal/v1/plugin-bindings/{bindingId}/records/{collection}` | `createPluginRecord` | `bearerAuth` | Create one plugin record (PLAN-0691 T1.5 API-5) | 服务间 |
| `GET /internal/v1/plugin-bindings/{bindingId}/records/{collection}/{id}` | `readPluginRecord` | `bearerAuth` | Read one plugin record (PLAN-0691 T1.5 API-6) | 服务间 |
| `PUT /internal/v1/plugin-bindings/{bindingId}/records/{collection}/{id}` | `upsertPluginRecord` | `bearerAuth` | Upsert one plugin record (PLAN-0691 T1.5 API-5/API-10) | 服务间 |
| `DELETE /internal/v1/plugin-bindings/{bindingId}/records/{collection}/{id}` | `deletePluginRecord` | `bearerAuth` | Delete one plugin record (PLAN-0691 T1.5 API-7) | 服务间 |
| `POST /internal/v1/provider-leases/redeem` | `redeemProviderCredentialLease` | `bearerAuth` | Redeem a short-lived provider credential lease | 服务间 |
| `GET /internal/v1/queries/tier1/status` | `tier1ChainStatus` | `bearerAuth` | Tier-1 provenance-chain status metadata (grant-free, downward only) | 服务间 |
| `GET /internal/v1/queries/tier2/access` | `tier2ContentAccess` | `bearerAuth` | Tier-2 content access decision through the single grant kernel | 服务间 |
| `GET /internal/v1/workspaces/{workspaceId}/stdio-servers` | `getInternalWorkspaceStdioServers` | `bearerAuth` | — | 服务间 |

## 其它（34 operations · 未归组，按 path 前缀兜底）

### /api/v1（10）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/calendar/calendars` | `listCalendars` | `bearerAuth` | List the calendars the caller may read | 公开 |
| `POST /api/v1/calendar/calendars` | `createCalendar` | `bearerAuth` | Create a human or Agent calendar | 公开 |
| `PATCH /api/v1/calendar/calendars/{calendarId}` | `updateCalendar` | `bearerAuth` | Update a calendar's name, timezone or default visibility | 公开 |
| `GET /api/v1/calendar/calendars/{calendarId}/break-glass` | `breakGlassCalendar` | `bearerAuth` | Read one calendar under an explicit break-glass reason | 公开 |
| `GET /api/v1/calendar/calendars/{calendarId}/events` | `listCalendarEvents` | `bearerAuth` | List occurrences visible in one calendar | 公开 |
| `GET /api/v1/calendar/events` | `` | — | List the caller's schedule or actual calendar occurrences | 公开 |
| `POST /api/v1/calendar/events` | `` | — | Create a human schedule occurrence or record an actual occurrence | 公开 |
| `GET /api/v1/calendar/events/{eventId}` | `readCalendarEvent` | `bearerAuth` | Read one occurrence under the subject-disclosure gate | 公开 |
| `PATCH /api/v1/calendar/events/{eventId}` | `` | — | Accept, decline, reschedule, or cancel an owned schedule occurrence | 公开 |
| `GET /api/v1/workspaces/{workspaceId}/calendar/availability` | `` | — | Read the masked team-busy projection for a workspace | 公开 |

### harness（6）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/harness/history` | `browseHarnessHistory` | `bearerAuth` | Browse imported harness sources, sessions and detections | 公开 |
| `GET /api/v1/harness/history/detections` | `listHarnessHistoryDetections` | `bearerAuth` | List recent harness format detections | 公开 |
| `GET /api/v1/harness/history/search` | `searchHarnessHistory` | `bearerAuth` | Search imported harness history without returning event bodies | 公开 |
| `GET /api/v1/harness/history/sessions/{sessionId}` | `readHarnessHistorySession` | `bearerAuth` | Read one imported session, its events and optional DSH projection | 公开 |
| `POST /api/v1/harness/imports` | `runHarnessImport` | `bearerAuth` | Import configured harness history into the current workspace | 公开 |
| `POST /api/v1/harness/sessions/{sourceSessionId}/replay` | `replayHarnessSession` | `bearerAuth` | Replay one imported harness session from its CP raw snapshot | 公开 |

### instance（2）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/browser-tools/allowlist` | `getBrowserToolsAllowlist` | `bearerAuth` | Read the effective browser origin allowlist | 公开 |
| `PUT /api/v1/browser-tools/allowlist` | `putBrowserToolsAllowlist` | `bearerAuth` | Replace the browser origin allowlist | 公开 |

### scratchpad（12）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/scratchpad/notebooks` | `listScratchpadNotebooks` | `bearerAuth` | List the caller's notebooks inside their private container | 公开 |
| `POST /api/v1/scratchpad/notebooks` | `createScratchpadNotebook` | `bearerAuth` | Create one independent notebook | 公开 |
| `GET /api/v1/scratchpad/notebooks/{notebookId}` | `readScratchpadNotebook` | `bearerAuth` | Read one notebook with its full body | 公开 |
| `PATCH /api/v1/scratchpad/notebooks/{notebookId}` | `saveScratchpadNotebook` | `bearerAuth` | Save a full body and/or rename one notebook | 公开 |
| `GET /api/v1/scratchpad/notebooks/{notebookId}/admin-read` | `adminReadScratchpadNotebook` | `bearerAuth` | Break-glass read of one notebook with a reason and a durable notice | 公开 |
| `POST /api/v1/scratchpad/notebooks/{notebookId}/append` | `appendScratchpadNotebook` | `bearerAuth` | Append one block to one notebook | 公开 |
| `POST /api/v1/scratchpad/notebooks/{notebookId}/archive` | `archiveScratchpadNotebook` | `bearerAuth` | Archive one notebook (recoverable soft delete) | 公开 |
| `POST /api/v1/scratchpad/notebooks/{notebookId}/clear` | `clearScratchpadNotebook` | `bearerAuth` | Clear one notebook body without archiving it | 公开 |
| `POST /api/v1/scratchpad/notebooks/{notebookId}/import` | `importScratchpadNotebookFile` | `bearerAuth` | Append a text workspace file to one notebook | 公开 |
| `GET /api/v1/scratchpad/notebooks/{notebookId}/read` | `readScratchpadNotebookRange` | `bearerAuth` | Read a bounded window, or read another user's notebook under disclosure | 公开 |
| `POST /api/v1/scratchpad/notebooks/{notebookId}/replace-range` | `replaceScratchpadNotebookRange` | `bearerAuth` | Replace one inclusive line range of one notebook (Agent surface) | 公开 |
| `POST /api/v1/scratchpad/notebooks/{notebookId}/restore` | `restoreScratchpadNotebook` | `bearerAuth` | Restore one archived notebook and reset its TTL | 公开 |

### user-layouts（4）

| METHOD path | operationId | security | summary | 面 |
| --- | --- | --- | --- | --- |
| `GET /api/v1/user-layouts/global` | `getUserLayoutGlobal` | `bearerAuth` | Read the caller's durable global layout preference | 公开 |
| `PATCH /api/v1/user-layouts/global` | `patchUserLayoutGlobal` | `bearerAuth` | Patch the caller's durable global layout preference with revision CAS | 公开 |
| `GET /api/v1/user-layouts/workspaces/{workspaceId}` | `getUserLayoutWorkspace` | `bearerAuth` | Read the caller's durable layout preference for one workspace | 公开 |
| `PATCH /api/v1/user-layouts/workspaces/{workspaceId}` | `patchUserLayoutWorkspace` | `bearerAuth` | Patch workspace-scoped layout preference with revision CAS | 公开 |
