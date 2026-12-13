/**
 * Terminal renderers for the resource-shaped command results (config, chat, session,
 * agent, workspace, job, checkpoint, scheduled-task, catalog, provider, credential).
 * Split out of index.mts to keep the entry under the 500-line product budget; each
 * branch returns true once it printed, so printResult can fall through to its fallback.
 */

/** Render a resource result; true when it printed. */
export function printResultResources(result, out) {
  if (result.data?.kind === 'config-get') {
    // Merged/layered entries; env-overridden keys carry an [env] marker.
    const data = result.data;
    const pairs = Object.entries(data.entries ?? {});
    out.write(`domain: ${data.domain}  layer: ${data.layer}  keys: ${pairs.length}\n`);
    if (data.workspaceId !== undefined) out.write(`workspace: ${data.workspaceId}\n`);
    const envKeys = new Set(Object.keys(data.envOverridden ?? {}));
    for (const [key, value] of pairs) {
      out.write(`${key} = ${String(value)}${envKeys.has(key) ? '  [env]' : ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'config-set') {
    out.write(`set: ${result.data.domain}.${result.data.key} (${result.data.layer})`
      + `  ${result.data.changed ? 'changed' : 'unchanged'}  verified=${result.data.verified}\n`);
    return true;
  }
  if (result.data?.kind === 'config-unset') {
    out.write(`removed: ${result.data.domain}.${result.data.key} (${result.data.layer})\n`);
    return true;
  }
  if (result.data?.kind === 'config-meta') {
    // Per-key source/locked/writable are the fields that matter.
    out.write(`meta: ${result.data.domain}  layer: ${result.data.layer}  keys: ${result.data.keys.length}\n`);
    for (const item of result.data.keys) {
      out.write(`${item.key}  source=${item.source ?? '?'}  locked=${item.locked ?? '?'}  writable=${item.writable ?? '?'}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'config-put') {
    out.write(`written: ${result.data.domain} (${result.data.layer})  keys: ${result.data.keys}`
      + `${result.data.workspaceId !== undefined ? `  workspace: ${result.data.workspaceId}` : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'config-locks-list') {
    out.write(`locks: ${result.data.keys.length}  revision: ${result.data.revision}`
      + `${result.data.domain ? `  domain: ${result.data.domain}` : ''}\n`);
    for (const item of result.data.keys) {
      out.write(`${item.key}  locked=${item.locked ?? '?'}  mode=${item.mode ?? '-'}  by=${item.updatedBy ?? '-'}  reason=${item.reason ?? '-'}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'config-locks-set') {
    out.write(`locked: ${result.data.domain}.${result.data.key}  locked=${result.data.locked ?? '?'}  revision=${result.data.revision ?? '-'}\n`);
    return true;
  }
  if (result.data?.kind === 'config-locks-delete') {
    out.write(`lock removed: ${result.data.domain}.${result.data.key}${result.data.clearValue ? ' (pinned value cleared)' : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'chat-run') {
    // status is the field operators watch; approvals are counted.
    out.write(`run: ${result.data.runId ?? ''}  status: ${result.data.status ?? ''}`
      + `${result.data.terminalOutcome ? `  outcome: ${result.data.terminalOutcome}` : ''}`
      + `  pendingApprovals: ${Array.isArray(result.data.pendingApprovals) ? result.data.pendingApprovals.length : '?'}\n`);
    return true;
  }
  if (result.data?.kind === 'chat-cancelled') {
    out.write(`cancel: ${result.data.runId ?? ''}  status: ${result.data.status ?? '?'}\n`);
    return true;
  }
  if (result.data?.kind === 'chat-approvals') {
    out.write(`pending approvals: ${result.data.items.length} session(s)\n`);
    for (const item of result.data.items) {
      out.write(`${item.sessionId ?? ''}  count=${item.count ?? '?'}  oldest=${item.oldestRequestedAt ?? ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'chat-approval-decision') {
    out.write(`decision: ${result.data.requestId ?? ''}  ${result.data.decision ?? ''}  state: ${result.data.state ?? result.data.status ?? 'accepted'}\n`);
    return true;
  }
  if (result.data?.kind === 'session-list') {
    out.write(`sessions: ${result.data.sessions.length}\n`);
    for (const item of result.data.sessions) {
      out.write(`${item.id ?? ''}  ${item.title ?? ''}  ${item.kind ?? ''}${item.archived ? ' (archived)' : ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'session') {
    const item = result.data.session ?? {};
    out.write(`${item.id ?? ''}  ${item.title ?? ''}  workspace=${item.workspaceId ?? ''}${item.archived ? ' (archived)' : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'session-export') {
    const text = result.data.markdown ?? '';
    out.write(text.endsWith('\n') || text === '' ? text : `${text}\n`);
    return true;
  }
  if (result.data?.kind === 'session-participants') {
    const items = result.data.participants ?? [];
    out.write(`participants: ${items.length}\n`);
    for (const item of items) {
      out.write(`${item.role ?? ''}  ${item.principalKind ?? ''}  ${item.principalId ?? ''}`
        + `  order=${item.orderIndex ?? '?'}  wake=${item.wakePolicy ?? '?'}  respond=${item.respondPolicy ?? '?'}`
        + `${item.disabledAt ? '  disabled' : ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'session-participant') {
    if (result.data.action === 'remove') {
      out.write(`removed: ${result.data.participantId}\n`);
    } else {
      const view = result.data.participant ?? {};
      const id = view.participantId ?? result.data.participantId ?? '';
      out.write(`${result.data.action === 'add' ? 'added' : 'updated'}: ${id}`
        + `  role=${view.role ?? '?'}  wake=${view.wakePolicy ?? '?'}  respond=${view.respondPolicy ?? '?'}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'chat-sent') {
    out.write(`run: ${result.data.runId ?? ''}  status: ${result.data.status ?? ''}`
      + `${result.data.asParticipantId ? `  as=${result.data.asParticipantId}` : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'agent-created') {
    const id = result.data.principalId ?? result.data.principal?.principalId ?? '';
    out.write(`${result.data.created ? 'created' : 'existing'}: ${id}${result.data.idempotent ? ' (idempotent)' : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'agent-list') {
    out.write(`agents: ${result.data.items.length}\n`);
    for (const item of result.data.items) {
      out.write(`${item.principalId ?? item.id ?? ''}  ${item.name ?? ''}  ${item.scope ?? item.source ?? ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'agent-binding') {
    const verb = result.data.action === 'bind'
      ? (result.data.alreadyBound ? 'already bound' : 'bound')
      : (result.data.alreadyUnbound ? 'already unbound' : 'unbound');
    out.write(`${verb}: ${result.data.principalId} -> ${result.data.workspaceId}\n`);
    return true;
  }
  if (result.data?.kind === 'agent-disabled') {
    out.write(`${result.data.alreadyDisabled ? 'already disabled' : 'disabled'}: ${result.data.principalId}\n`);
    return true;
  }
  if (result.data?.kind === 'provider-limits') {
    const limits = result.data.limits ?? {};
    out.write(`connection: ${result.data.connectionId}\n`);
    for (const key of ['maxInflight', 'maxQueue', 'windowTokenBudget', 'windowSeconds']) {
      if (limits[key] !== undefined) out.write(`${key}: ${limits[key]}\n`);
    }
    if (Array.isArray(limits.modelLimits)) {
      for (const item of limits.modelLimits) {
        out.write(`model ${item.provider}:${item.model}  maxInflight=${item.maxInflight ?? '-'} maxQueue=${item.maxQueue ?? '-'}\n`);
      }
    }
    return true;
  }
  const endpointLabel = (view) => view?.status === 'ok' ? 'ok' : `failed(${view?.code ?? `HTTP ${view?.httpStatus ?? '?'}`})`;
  if (result.data?.kind === 'status') {
    const e = result.data.endpoints;
    out.write(`STATUS: ${result.data.overall} | status=${endpointLabel(e.status)} health=${endpointLabel(e.health)} version=${endpointLabel(e.version)}\n`);
    return true;
  }
  if (result.data?.kind === 'workspace-list') {
    out.write(`workspaces: ${result.data.items.length}\n`);
    for (const item of result.data.items) {
      out.write(`${item.id}  ${item.name ?? ''}  ${item.workspaceRole ?? ''}${item.canWrite === false ? ' (readonly)' : ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'workspace') {
    const item = result.data.workspace ?? {};
    out.write(`${item.id ?? ''}  ${item.name ?? ''}  ${item.workspaceRole ?? ''}\n`);
    const env = result.data.environment;
    if (env?.retrieved === false) {
      out.write(`environment: failed(${env.code ?? `HTTP ${env.httpStatus ?? '?'}`})\n`);
    } else {
      out.write(`environment: status=${env?.status ?? '?'} executionMode=${env?.executionMode ?? '?'} backend=${env?.storageBackend ?? '?'}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'job-list') {
    out.write(`jobs: ${result.data.items.length}\n`);
    for (const item of result.data.items) {
      out.write(`${item.jobId}  ${item.status ?? ''}  ${item.startedAt ?? ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'job-output') {
    const text = result.data.text ?? '';
    out.write(text.endsWith('\n') || text === '' ? text : `${text}\n`);
    return true;
  }
  if (result.data?.kind === 'checkpoint-list') {
    out.write(`checkpoints: ${result.data.items.length}\n`);
    for (const item of result.data.items) {
      out.write(`${item.sliceRef ?? item.id ?? ''}  ${item.state ?? ''}  ${item.capturedAt ?? ''}\n`);
    }
    const retention = result.data.retention;
    if (retention?.retrieved === false) {
      out.write(`retention: failed(${retention.code ?? `HTTP ${retention.httpStatus ?? '?'}`})\n`);
    } else {
      out.write(`retention: maxRuns=${retention?.maxRuns ?? '?'} ttlDays=${retention?.ttlDays ?? '?'} currentRuns=${retention?.currentRuns ?? '?'}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'job-cancel') {
    out.write(`cancel: ${result.data.jobId} status=${result.data.status ?? '?'} changed=${result.data.changed}\n`);
    return true;
  }
  if (result.data?.kind === 'checkpoint-preview') {
    out.write(`preview: ${result.data.sliceRef} entries=${result.data.entries.length}`
      + ` truncated=${result.data.truncated} opaqueNestedRepos=${result.data.opaqueNestedRepos ?? '?'}\n`);
    return true;
  }
  if (result.data?.kind === 'scheduled-task-list') {
    out.write(`scheduled tasks: ${result.data.items.length} (page ${result.data.page}, size ${result.data.size})\n`);
    for (const item of result.data.items) {
      out.write(`${item.id}  ${item.status ?? ''}  ${item.triggerKind ?? ''}${item.cronExpr ? ` ${item.cronExpr}` : ''}  next=${item.nextFireAt ?? ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'audit-list') {
    out.write(`audit entries: ${result.data.entries.length} (page ${result.data.page}/${result.data.totalPages ?? '?'}, total ${result.data.totalElements ?? '?'})\n`);
    for (const item of result.data.entries) {
      out.write(`${item.createdAt ?? ''}  ${item.type ?? ''}  ${item.status ?? ''}  ${item.id ?? ''}\n`);
    }
    return true;
  }
  // Human faces for the catalog and session families. JSON output bypasses these branches.
  if (result.data?.kind === 'provider-catalog') {
    const providers: any = result.data.providers ?? {};
    out.write(`provider catalog: ${Object.keys(providers).length} definition(s)\n`);
    for (const [key, value] of Object.entries(providers) as [string, any][]) {
      out.write(`${key}  ${value?.displayName ?? ''}  ${value?.apiTypeId ?? ''}@v${value?.apiTypeVersion ?? '?'}  ${value?.operation ?? ''}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'models') {
    const providers: any = result.data.providers ?? {};
    out.write(`models: ${Object.keys(providers).length} connection(s), configRevision=${result.data.configRevision ?? '?'}\n`);
    for (const [key, value] of Object.entries(providers) as [string, any][]) {
      out.write(`${key}  ${value?.providerId ?? ''}  ${value?.status ?? ''}  models=${(value?.models ?? []).length}\n`);
    }
    for (const [provider, list] of Object.entries(result.data.models ?? {}) as [string, any][]) {
      out.write(`${provider}: ${list.join(', ')}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'api-input-types') {
    out.write(`api input types: ${result.data.types.length}\n`);
    for (const item of result.data.types) {
      out.write(`${item.apiTypeId}@v${item.version}  ${item.operation}  ${item.method} ${item.path}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'me-permissions') {
    out.write(`me permissions: userId=${result.data.userId ?? '?'}\n`);
    out.write(`capabilities: ${(result.data.instanceCapabilities ?? []).join(', ') || '(none)'}\n`);
    out.write(`instance permissions: ${(result.data.instancePermissions ?? []).length}\n`);
    const workspaces = result.data.workspaces ?? [];
    out.write(`workspaces: ${workspaces.length}\n`);
    for (const workspace of workspaces) {
      out.write(`${workspace.workspaceId ?? workspace.id ?? ''}  role=${workspace.role ?? '?'}  atoms=${(workspace.permissions ?? []).length}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'workspace-created') {
    out.write(`created: ${result.data.workspace?.id ?? '?'}  storageMode=${result.data.workspace?.storageMode ?? '?'}\n`);
    return true;
  }
  if (result.data?.kind === 'workspace-deleted') {
    out.write(`deleted: ${result.data.workspaceId}\n`);
    return true;
  }
  if (result.data?.kind === 'workspace-members') {
    out.write(`members: ${result.data.items.length}\n`);
    for (const item of result.data.items) {
      out.write(`${item.userId}  ${item.username ?? ''}  role=${item.role ?? '?'}\n`);
    }
    return true;
  }
  if (result.data?.kind === 'workspace-member') {
    const verb = result.data.action === 'add' ? 'added' : result.data.action === 'role' ? 'role updated' : 'removed';
    out.write(`${verb}: ${result.data.member?.userId ?? result.data.userId ?? '?'}`
      + `${result.data.member?.role ? ` role=${result.data.member.role}` : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'workspace-root') {
    const verb = { add: 'added', rename: 'renamed', reposition: 'repositioned', remove: 'removed' }[result.data.action] ?? result.data.action;
    out.write(`root ${verb}: ${result.data.root?.id ?? result.data.rootId ?? '?'}`
      + `${result.data.root?.position !== undefined ? ` position=${result.data.root.position}` : ''}\n`);
    return true;
  }
  if (result.data?.kind === 'scheduled-task') {
    const task = result.data.task ?? {};
    out.write(`task: ${task.id ?? '?'}  status=${task.status ?? '?'}  ${task.triggerKind ?? ''}`
      + `${task.cronExpr ? ` ${task.cronExpr}` : ''}  next=${task.nextFireAt ?? ''}\n`);
    return true;
  }
  if (result.data?.kind === 'scheduled-task-disposition') {
    out.write(`task: ${result.data.taskId}  status=${result.data.status ?? '?'}  changed=${result.data.changed ?? '?'}\n`);
    return true;
  }
  if (result.data?.kind === 'events-tail') {
    out.write(`events tail: ${result.data.events} event(s)${result.data.follow ? ' (follow)' : ''}\n`);
    return true;
  }
  if (Array.isArray(result.data?.checks)) {
    for (const check of result.data.checks) {
      const detail = check.version ? ` (${check.version})` : '';
      process.stdout.write(`${check.name}: ${check.status}${detail}\n`);
    }
    process.stdout.write(`Preflight: ${result.data.ok ? 'ready' : 'needs attention'}\n`);
    return true;
  }
  if (Array.isArray(result.data?.skills)) {
    for (const skill of result.data.skills) {
      const scope = skill.definitionScope?.type === 'workspace'
        ? `workspace:${skill.definitionScope.workspaceId}`
        : 'instance';
      process.stdout.write(`${skill.skillId}  ${skill.name}  ${scope}  v${skill.version}`
        + `${skill.oversize ? '  OVERSIZE' : ''}${skill.trusted ? '  trusted' : ''}\n`);
    }
    if (result.data.skills.length === 0) process.stdout.write('No visible skills.\n');
    return true;
  }
  if (Array.isArray(result.data?.bindings)) {
    for (const binding of result.data.bindings) {
      const scope = binding.scopeType === 'workspace' ? `workspace:${binding.scopeId}` : 'instance';
      process.stdout.write(`${binding.bindingId}  ${binding.subjectType}:${binding.subjectId}  ${scope}\n`);
    }
    if (result.data.bindings.length === 0) process.stdout.write('No bindings.\n');
    return true;
  }
  if (result.data?.summary && Array.isArray(result.data?.results)) {
    const { summary } = result.data;
    process.stdout.write(`created=${summary.created} updated=${summary.updated} unchanged=${summary.unchanged} rejected=${summary.rejected} oversize=${summary.oversize}\n`);
    for (const rejected of result.data.rejected) {
      process.stderr.write(`[${rejected.code}] ${rejected.sourcePath ?? '<unknown>'}: ${rejected.detail ?? ''}\n`);
    }
    return true;
  }
  if (result.data?.skill) {
    const skill = result.data.skill;
    process.stdout.write(`${skill.skillId}  ${skill.name}  v${skill.version}  ${skill.bodyTokensEst} tok${skill.oversize ? '  OVERSIZE' : ''}\n`);
    return true;
  }
  if (result.data?.binding) {
    process.stdout.write(`bound ${result.data.binding.bindingId}\n`);
    return true;
  }
  if (typeof result.data?.removed === 'string') {
    process.stdout.write(`removed ${result.data.removed}\n`);
    return true;
  }
  if (Array.isArray(result.data?.connections)) {
    for (const connection of result.data.connections) {
      process.stdout.write(`${connection.id}  ${connection.scope}  ${connection.providerId}  ${connection.status}  key=${connection.hasKey ? 'yes' : 'no'}\n`);
    }
    if (result.data.connections.length === 0) process.stdout.write('No visible provider connections.\n');
    return true;
  }
  if (result.data?.status?.pendingByVersion !== undefined) {
    const status = result.data.status;
    process.stdout.write(`Rotation target ${status.currentVersion}; ring ${(status.ringVersions ?? []).join(', ') || 'n/a'}\n`);
    for (const [version, count] of Object.entries(status.countsByVersion ?? {})) {
      process.stdout.write(`  version ${version}: ${count} row(s)\n`);
    }
    if (result.data.dryRun) {
      process.stdout.write(`Dry run: ${status.pendingTotal} row(s) pending migration.\n`);
      return true;
    }
    process.stdout.write(`Migrated ${result.data.totals.migrated} row(s) in ${result.data.rounds} batch(es); `
      + `conflicts=${result.data.totals.conflicts} failures=${result.data.totals.failures}.\n`);
    if (status.pendingTotal === 0) {
      process.stdout.write('Retire check: all rows are on the current key version; the old key can be removed from the ring.\n');
    } else {
      process.stdout.write(`Retire check: ${status.pendingTotal} row(s) still pending.\n`);
    }
    return true;
  }
  const connection = result.data?.connection;
  if (connection) {
    process.stdout.write(`${result.data.action ?? 'verified'}: ${connection.id} ${connection.scope}/${connection.providerId} status=${connection.status}\n`);
    for (const warning of result.data.warnings ?? []) process.stdout.write(`Warning: ${warning}\n`);
    return true;
  }

  return false;
}
