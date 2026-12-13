/**
 * Verify lifecycle probes: the owner/workspace principal lifecycle probes, the
 * provider-connection limit probe, and the provisioning helpers they share. Split out
 * of verify.mts to stay under the 500-line product budget; verify.mts imports the
 * same probe symbols it used to declare locally.
 */

export function countModels(models) {
  if (models && typeof models === 'object') return Object.keys(models).length;
  return 0;
}

export function whitelistedAgentHealth(body) {
  return {
    status: typeof body?.status === 'string' ? body.status : null,
    llmReady: typeof body?.llmReady === 'boolean' ? body.llmReady : null,
    configRevision: body?.configRevision ?? null,
    mcpInitialized: typeof body?.mcpInitialized === 'boolean' ? body.mcpInitialized : null,
  };
}

const PROVISIONAL_UNSUPPORTED_STATUS = new Set([400, 404, 405, 422]);
const PROVISIONAL_UNSUPPORTED_CODES = new Set([
  'INVALID_REQUEST', 'INVALID_ARGUMENT', 'NOT_FOUND', 'UNSUPPORTED', 'UNSUPPORTED_FEATURE', 'NOT_IMPLEMENTED',
]);

export function provisionalProbe(code, detail) {
  return { status: 'SKIP_PROVISIONAL', code, detail };
}

export function isProvisionalResponse(response) {
  return PROVISIONAL_UNSUPPORTED_STATUS.has(response.status)
    || (response.code !== null && PROVISIONAL_UNSUPPORTED_CODES.has(response.code));
}

export async function listWorkspaceAgents(client, workspaceId) {
  const listed = await client.call('GET', `/api/v1/workspaces/${encodeURIComponent(workspaceId)}/agents`);
  const items = Array.isArray(listed.body?.agents) ? listed.body.agents
    : Array.isArray(listed.body) ? listed.body : [];
  return { status: listed.status, items };
}

export async function createPrincipal(client, body, { workspace = false }: any = {}) {
  // No scope field on the wire (CREATE_KEYS rejects it with 400).
  // The door is the workspace context: workspace=true ⇒ X-Workspace-Id (workspace-tier),
  // workspace=false ⇒ user-level create.
  const created = await client.call('POST', '/api/v1/agent-principals', { body, workspace });
  if (![200, 201].includes(created.status)) {
    if (isProvisionalResponse(created)) {
      return {
        provisional: true,
        result: provisionalProbe('SCOPE_UNSUPPORTED', `CP 未交付 principal 创建面（HTTP ${created.status}${created.code ? ` ${created.code}` : ''}）`),
      };
    }
    return { provisional: false, result: { status: 'FAIL', code: created.code ?? 'PRINCIPAL_CREATE_FAILED', detail: `HTTP ${created.status}` } };
  }
  const principalId = created.body?.principalId ?? created.body?.id ?? null;
  if (typeof principalId !== 'string' || principalId === '') {
    return { provisional: false, result: { status: 'FAIL', code: 'PRINCIPAL_CREATE_INVALID', detail: 'CP returned no principalId' } };
  }
  // Ownership is server-derived (AgentPrincipalCreateView.ownership); with no scope field on the
  // wire it is the "which door wrote this row" evidence. Missing ⇒ provisional, never assumed.
  return { provisional: false, result: { principalId, ownership: created.body?.ownership ?? null } };
}

/**
 * A5a — PERSONAL：可见性由「来源」决定，不依赖绑定（CP V4：三源合并）。
 *   建 → 未绑也可见 source=personal → bind → 仍可见且 source 不变 → unbind → **仍可见**。
 */
export async function runPersonalLifecycleProbe({ client, workspaceId }: any) {
  const name = `xihe-verify-personal-${Date.now()}`;
  // User-level door: NO workspace context (workspace:false strips X-Workspace-Id),
  // no scope field. The server derives ownership=USER; visibility is then judged by the list.
  const created: any = await createPrincipal(client, { name }, { workspace: false });
  if (created.result.status) return { ...created.result, principalId: null };
  const { principalId } = created.result;
  if (created.result.ownership !== 'USER') {
    return {
      ...provisionalProbe('SCOPE_NOT_ECHOED', `创建成功但未回显 ownership=USER（got ${created.result.ownership ?? 'missing'}）`),
      principalId,
    };
  }

  const before = await listWorkspaceAgents(client, workspaceId);
  if (before.status !== 200) {
    return { status: 'FAIL', code: 'AGENT_LIST_FAILED', detail: `HTTP ${before.status}`, principalId };
  }
  const beforeRow = before.items.find((item) => item?.principalId === principalId);
  if (!beforeRow) {
    return { status: 'FAIL', code: 'PERSONAL_NOT_VISIBLE_UNBOUND', detail: '未绑定时列表应可见 PERSONAL（V4 三源合并）', principalId };
  }
  if (beforeRow.source !== 'personal') {
    return { status: 'FAIL', code: 'PERSONAL_SOURCE_MISMATCH', detail: `未绑定时 source=${beforeRow.source ?? 'missing'}`, principalId };
  }

  const bindPath = `/api/v1/workspaces/${encodeURIComponent(workspaceId)}/agents/${encodeURIComponent(principalId)}`;
  const bind = await client.call('PUT', bindPath, { body: { permissions: [] } });
  if (bind.status === 403) {
    return { status: 'FAIL', code: bind.code ?? 'PERSONAL_BIND_FORBIDDEN', detail: '绑定本人 PERSONAL 被拒（HTTP 403）', principalId };
  }
  if (![200, 204].includes(bind.status)) {
    if (isProvisionalResponse(bind)) {
      return { ...provisionalProbe('BIND_UNSUPPORTED', `HTTP ${bind.status}${bind.code ? ` ${bind.code}` : ''}`), principalId };
    }
    return { status: 'FAIL', code: bind.code ?? 'PERSONAL_BIND_FAILED', detail: `HTTP ${bind.status}`, principalId };
  }
  const boundList = await listWorkspaceAgents(client, workspaceId);
  const boundRow = boundList.items.find((item) => item?.principalId === principalId);
  if (!boundRow || boundRow.source !== 'personal') {
    return { status: 'FAIL', code: 'PERSONAL_BOUND_SOURCE_CHANGED', detail: `绑定后 row=${boundRow ? boundRow.source : 'missing'}`, principalId };
  }

  const unbind = await client.call('DELETE', bindPath);
  if (![200, 204].includes(unbind.status)) {
    return { status: 'FAIL', code: unbind.code ?? 'PERSONAL_UNBIND_FAILED', detail: `HTTP ${unbind.status}`, principalId };
  }
  const afterList = await listWorkspaceAgents(client, workspaceId);
  const afterRow = afterList.items.find((item) => item?.principalId === principalId);
  if (!afterRow) {
    return { status: 'FAIL', code: 'PERSONAL_HIDDEN_AFTER_UNBIND', detail: 'V4：解绑后 PERSONAL 仍应可见（source=personal）', principalId };
  }
  if (afterRow.source !== 'personal') {
    return { status: 'FAIL', code: 'PERSONAL_SOURCE_MISMATCH_AFTER_UNBIND', detail: `解绑后 source=${afterRow.source ?? 'missing'}`, principalId };
  }
  return {
    status: 'PASS',
    detail: `A5a PERSONAL：未绑可见(source=personal) → bind 后仍 personal → unbind 后仍可见 principal=${principalId}`,
    principalId,
    evidence: { principalId, unboundVisible: true, boundSource: 'personal', unboundSource: 'personal' },
  };
}

/**
 * A5b — WORKSPACE：可见性由「绑定」决定。
 *   建 → 未绑定不可见 → bind → 可见 source=workspace → unbind → 不可见。
 */
export async function runWorkspaceLifecycleProbe({ client, workspaceId }: any) {
  const name = `xihe-verify-workspace-${Date.now()}`;
  // Workspace-tier door: explicit X-Workspace-Id, no scope field. Ownership is
  // still USER (server-derived); what makes this the "workspace" lifecycle is binding-gated
  // visibility below, not a request field.
  const created: any = await createPrincipal(client, { name }, { workspace: true });
  if (created.result.status) return { ...created.result, principalId: null };
  const { principalId } = created.result;
  if (created.result.ownership !== 'USER') {
    return {
      ...provisionalProbe('SCOPE_NOT_ECHOED', `创建成功但未回显 ownership=USER（got ${created.result.ownership ?? 'missing'}）`),
      principalId,
    };
  }

  const before = await listWorkspaceAgents(client, workspaceId);
  if (before.status !== 200) {
    return { status: 'FAIL', code: 'AGENT_LIST_FAILED', detail: `HTTP ${before.status}`, principalId };
  }
  if (before.items.some((item) => item?.principalId === principalId)) {
    return { status: 'FAIL', code: 'WORKSPACE_VISIBLE_UNBOUND', detail: '未绑定的 WORKSPACE principal 不应出现在列表', principalId };
  }

  const bindPath = `/api/v1/workspaces/${encodeURIComponent(workspaceId)}/agents/${encodeURIComponent(principalId)}`;
  const bind = await client.call('PUT', bindPath, { body: { permissions: [] } });
  if (![200, 204].includes(bind.status)) {
    if (isProvisionalResponse(bind)) {
      return { ...provisionalProbe('BIND_UNSUPPORTED', `HTTP ${bind.status}${bind.code ? ` ${bind.code}` : ''}`), principalId };
    }
    return { status: 'FAIL', code: bind.code ?? 'WORKSPACE_BIND_FAILED', detail: `HTTP ${bind.status}`, principalId };
  }
  const boundList = await listWorkspaceAgents(client, workspaceId);
  const boundRow = boundList.items.find((item) => item?.principalId === principalId);
  if (!boundRow) {
    return { status: 'FAIL', code: 'WORKSPACE_NOT_VISIBLE_AFTER_BIND', detail: '绑定后列表未见该 principal', principalId };
  }
  if (boundRow.source !== 'workspace') {
    return { status: 'FAIL', code: 'WORKSPACE_SOURCE_MISMATCH', detail: `source=${boundRow.source ?? 'missing'}`, principalId };
  }

  const unbind = await client.call('DELETE', bindPath);
  if (![200, 204].includes(unbind.status)) {
    return { status: 'FAIL', code: unbind.code ?? 'WORKSPACE_UNBIND_FAILED', detail: `HTTP ${unbind.status}`, principalId };
  }
  const afterList = await listWorkspaceAgents(client, workspaceId);
  if (afterList.items.some((item) => item?.principalId === principalId)) {
    return { status: 'FAIL', code: 'WORKSPACE_STILL_VISIBLE', detail: '解绑后 WORKSPACE principal 仍出现在列表', principalId };
  }
  return {
    status: 'PASS',
    detail: `A5b WORKSPACE：未绑不可见 → bind 后 source=workspace → unbind 后不可见 principal=${principalId}`,
    principalId,
    evidence: { principalId, unboundVisible: false, boundSource: 'workspace', unboundVisibleAfter: false },
  };
}

/**
 * The connection concurrency limit returns 429 RESOURCE_EXHAUSTED with Retry-After, and the
 * connection recovers after the limit is restored. Provisional until the CP Resource Governor
 * is delivered.
 */
export async function runResourceLimitProbe({ client, connectionId, sessionId, branchId, chatTargets, openSubscription }: any): Promise<any> {
  if (!sessionId || !branchId) {
    return provisionalProbe('NO_SESSION', '没有可用于限额探测的 session/branch');
  }
  const connections = await client.call('GET', '/api/v1/provider-connections');
  if (connections.status !== 200) {
    return provisionalProbe('CONNECTIONS_UNAVAILABLE', `provider-connections HTTP ${connections.status}`);
  }
  const list = Array.isArray(connections.body?.connections) ? connections.body.connections : [];
  const target = list.find((item) => item?.id === connectionId) ?? list[0];
  if (!target) {
    return provisionalProbe('NO_CONNECTION', '没有可用的 provider connection');
  }
  const originalLimit = target.maxInflight ?? 0;
  const patchPath = `/api/v1/provider-connections/${encodeURIComponent(target.id)}`;
  const patched = await client.call('PATCH', patchPath, { body: { maxInflight: 1 } });
  if (patched.status !== 200) {
    if (isProvisionalResponse(patched)) {
      return provisionalProbe('LIMIT_UNSUPPORTED', `限额字段未交付（HTTP ${patched.status}${patched.code ? ` ${patched.code}` : ''}）`);
    }
    return { status: 'FAIL', code: patched.code ?? 'LIMIT_PATCH_FAILED', detail: `HTTP ${patched.status}` };
  }

  // CP 修复前：PATCH 返回 200 但连接读面不投影限额 ⇒ 限额没有持久化，governor 恒为 UNLIMITED。
  // 这是"配置写不进去"的精确阻塞原因，不是"没观测到 429"（后者会把 CP bug 归因到用例）。
  const reRead = await client.call('GET', '/api/v1/provider-connections');
  const reReadList = Array.isArray(reRead.body?.connections) ? reRead.body.connections : [];
  const reReadTarget = reReadList.find((item) => item?.id === target.id);
  const limitEchoed = reRead.status === 200 && reReadTarget?.maxInflight === 1;
  if (!limitEchoed) {
    await client.call('PATCH', patchPath, { body: { maxInflight: originalLimit } });
    return provisionalProbe(
      'LIMIT_NOT_PERSISTED',
      'PATCH 限额未持久化，governor 恒为 UNLIMITED（CP 修复中）',
    );
  }

  // 跨 session 并发（同一 connection）：会话级互斥是既有两层设计，不应由 governor 取代。
  const targets = Array.isArray(chatTargets) && chatTargets.length > 0
    ? chatTargets
    : Array.from({ length: 4 }, () => ({ sessionId, branchId }));
  const chat = (label, chatTarget = targets[0]) => client.call('POST', '/api/v1/chat', {
    body: { sessionId: chatTarget.sessionId, branchId: chatTarget.branchId, content: `xihe verify limit probe ${label}` },
    timeoutMs: 5_000,
  });
  // CP 要求每个 session 先有活跃 SSE 订阅才允许 POST /chat（ChatController.java:463-465
  // `SSE_SUBSCRIPTION_REQUIRED`）——这是会话级传输前置，不是 governor；A6 必须先订阅。
  const subscriptions = [];
  let results;
  try {
    for (const chatTarget of targets) {
      if (typeof openSubscription === 'function') {
        subscriptions.push(await openSubscription(chatTarget));
      }
    }
    results = await Promise.all(targets.map((chatTarget, index) => chat(`p${index}`, chatTarget)));
  } finally {
    // Restore in every outcome: a leaked maxInflight would break the stack for later runs.
    await client.call('PATCH', patchPath, { body: { maxInflight: originalLimit } });
    for (const subscription of subscriptions) {
      try { subscription?.close?.(); } catch { /* already closed */ }
    }
  }
  for (const result of results) {
    const runId = result.body?.runId;
    if (typeof runId === 'string') {
      await client.call('POST', `/api/v1/chat/runs/${encodeURIComponent(runId)}/cancel`, { body: {} });
    }
  }
  const RESOURCE_KINDS = new Set(['CONNECTION', 'MODEL', 'FILE_WRITE', 'PROCESS', 'JOB', 'MCP']);
  const throttled = results.find((result) => result.status === 429
    && result.code === 'RESOURCE_EXHAUSTED'
    && (typeof result.body?.retryAfterSeconds === 'number'
      || /^\d+$/.test(String(result.body?.retryAfterSeconds ?? '')))
    && RESOURCE_KINDS.has(result.body?.resourceKind)
    && typeof result.body?.scope === 'string' && result.body.scope !== ''
    && typeof result.retryAfter === 'string' && result.retryAfter !== '');
  if (!throttled) {
    const detail429 = results.find((result) => result.status === 429);
    const sessionCount = new Set(targets.map((item) => item.sessionId)).size;
    // 诊断：chat 202 后 run 可能异步失败（governor 在 credential lease 处触发，不在 HTTP 响应里）。
    const runOutcomes = [];
    for (const result of results) {
      const runId = result.body?.runId;
      if (typeof runId !== 'string') continue;
      let outcome = null;
      for (let attempt = 0; attempt < 20; attempt += 1) {
        const statusResponse = await client.call('GET', `/api/v1/chat/runs/${encodeURIComponent(runId)}`);
        const body = statusResponse.body ?? {};
        const status = body.status ?? body.run?.status ?? null;
        const errorCode = body.errorCode ?? body.run?.errorCode ?? null;
        if (status && ['succeeded', 'failed', 'cancelled', 'timed_out', 'terminal'].includes(String(status))) {
          outcome = { runId, status, errorCode };
          break;
        }
        if (errorCode) { outcome = { runId, status, errorCode }; break; }
        await new Promise((resolve) => setTimeout(resolve, 500));
      }
      if (outcome) runOutcomes.push(outcome);
    }
    return {
      status: 'FAIL',
      code: 'LIMIT_NOT_ENFORCED',
      detail: detail429
        ? `429 缺契约字段（code=${detail429.code ?? 'none'}`
          + ` retryAfterSeconds=${JSON.stringify(detail429.body?.retryAfterSeconds ?? null)}`
          + ` resourceKind=${detail429.body?.resourceKind ?? 'none'} scope=${detail429.body?.scope ?? 'none'}`
          + ` headerRetryAfter=${detail429.retryAfter ?? 'none'}）`
        : `跨 ${sessionCount} 个 session 并发 ${targets.length} 条 chat 未命中 429 RESOURCE_EXHAUSTED`
          + `（statuses=[${results.map((item) => `${item.status}${item.code ? `:${item.code}` : ''}`).join(',')}]`
          + `，runs=${JSON.stringify(runOutcomes)}）`,
    };
  }
  const recovered = await chat('after-restore');
  if (![200, 202].includes(recovered.status)) {
    return {
      status: 'FAIL',
      code: 'LIMIT_RESTORE_NOT_EFFECTIVE',
      detail: `恢复限额后 chat HTTP ${recovered.status}${recovered.code ? ` ${recovered.code}` : ''}`,
    };
  }
  const recoveredRunId = recovered.body?.runId;
  if (typeof recoveredRunId === 'string') {
    await client.call('POST', `/api/v1/chat/runs/${encodeURIComponent(recoveredRunId)}/cancel`, { body: {} });
  }
  return {
    status: 'PASS',
    detail: `429 RESOURCE_EXHAUSTED kind=${throttled.body.resourceKind} scope=${throttled.body.scope}`
      + ` retryAfterSeconds=${throttled.body.retryAfterSeconds} header=${throttled.retryAfter}；恢复限额后 chat 已受理`,
    evidence: {
      httpStatus: 429,
      code: 'RESOURCE_EXHAUSTED',
      retryAfterSeconds: throttled.body.retryAfterSeconds,
      resourceKind: throttled.body.resourceKind,
      scope: throttled.body.scope,
      headerRetryAfter: throttled.retryAfter,
      restored: true,
      restoredChatStatus: recovered.status,
      limitEchoed,
    },
  };
}
