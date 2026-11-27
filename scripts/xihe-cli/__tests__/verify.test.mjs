import * as support from './support.mjs';

const {
  CREDENTIAL_ACCESS_KEY,
  CREDENTIAL_AGENT,
  CREDENTIAL_AGENT_TWO,
  CREDENTIAL_ID,
  CREDENTIAL_REVEAL_PASSWORD,
  CREDENTIAL_REVEAL_VALUE,
  CREDENTIAL_SECRET_KEY,
  CREDENTIAL_SENTINEL,
  CREDENTIAL_TOKEN,
  CREDENTIAL_WORKSPACE,
  DRIVE_GATE,
  EventEmitter,
  HELP_GROUPS,
  P_UUID_A,
  P_UUID_B,
  PassThrough,
  READ_ONLY_COMMANDS,
  Readable,
  TEST_KEY,
  TEST_PASSWORD,
  UUID_RE,
  V_UUID_A,
  V_UUID_B,
  acquireLoginLock,
  applySetToEnv,
  applyUrlSyncToEnv,
  assert,
  baseDriveReceipt,
  buildDriveReceipt,
  captureOutput,
  captureStdout,
  clearToken,
  collectStdoutStream,
  createReceipt,
  createServer,
  createView,
  credentialBody,
  driveReceiptDir,
  findDeadPid,
  fs,
  isDriveFakeGreen,
  json,
  login,
  loginLockPath,
  noPrompt,
  parseStackSetArgs,
  path,
  pathToFileURL,
  pollRunToTerminal,
  principalDriveFakeCp,
  printResult,
  printedText,
  promptSecret,
  readResponseText,
  readStore,
  readTokenFile,
  requestBody,
  resolveSessionBinding,
  runCommand,
  runImportHelper,
  runPrincipalDrive,
  runReadOnly,
  runVerifyWith,
  seedStaleToken,
  sessionBindingFakeCp,
  sink,
  spawn,
  spawnCliStatus,
  spawnSync,
  startApiEscapeMock,
  startAuthMock,
  startAuthRefreshMock,
  startChatSessionMock,
  startConfigCpMock,
  startCounterMock,
  startCpMock,
  startCredentialMock,
  startEventsSseMock,
  startExportMock,
  startLoginCounterMock,
  startM63Mock,
  startReadOnlyMock,
  startReadonlyMock,
  startSkillCpMock,
  startVerifyCpMock,
  tempTokenFile,
  test,
  tmpdir,
  validateDriveReceipt,
  validateReceipt,
  waitFor,
  writeDriveReceipt,
  writeTempEntriesFile,
} = support;


test('verify runs the full tier-A chain plus run terminal and cleans up its session', async (t) => {
  const cp = await startVerifyCpMock();
  t.after(cp.close);
  const stdout = sink();
  const stderr = sink();
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    stdout,
    stderr,
  });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.result, 'PASS');
  assert.equal(result.data.a.status, 'PASS');
  assert.equal(result.data.b.status, 'PASS');
  assert.equal(result.data.run.status, 'SUCCEEDED');
  assert.equal(result.data.cleanup.session.status, 'deleted');
  // task-38（Q1=b）：verify 只复用只读发现的 principal，不再 create+bind ⇒ cleanup=reused（无残留）。
  assert.equal(result.data.cleanup.principal.status, 'reused');
  assert.equal(result.data.cleanup.principal.modified, false);
  assert.equal(result.data.agentPrincipalId, 'principal-existing');
  assert.equal(result.data.principalSource, 'discovered:workspace-agents');
  assert.equal(JSON.stringify(result).includes('agent log must not be printed'), false);
  assert.equal(stderr.text().includes('agent log must not be printed'), false);

  const methods = cp.state.calls.map((call) => `${call.method} ${call.pathname}`);
  // task-38: A4 只读发现（GET workspace-agents）必须先于建会话；全程不为 tier-A 建/绑 principal。
  assert.ok(methods.indexOf('GET /api/v1/workspaces/ws-1/agents') < methods.indexOf('POST /api/v1/sessions'));
  assert.equal(methods.includes('PUT /api/v1/workspaces/ws-1/agents/principal-existing'), false, '发现的 principal 不被 rebind');
  assert.ok(methods.indexOf('POST /api/v1/chat') < methods.indexOf('GET /api/v1/chat/runs/run-1'));
  assert.equal(methods.at(-1), 'DELETE /api/v1/sessions/session-1');

  for (const path of ['/api/v1/sessions', '/api/v1/chat', '/api/v1/chat/runs/run-1']) {
    const call = cp.state.calls.find((item) => item.pathname === path);
    assert.equal(call.headers['x-workspace-id'], 'ws-1');
  }
  // task-38: A5a/A5b 探针仍各建自己的行（user-door / workspace-door），body 不带 scope（D-174）。
  const probeCreates = cp.state.calls.filter((item) => item.method === 'POST' && item.pathname === '/api/v1/agent-principals');
  assert.ok(probeCreates.length >= 1, 'A5 probes create their own principals');
  for (const probeCreate of probeCreates) {
    assert.equal(Object.hasOwn(probeCreate.body ?? {}, 'scope'), false, 'probe create body must not carry scope');
  }

  // PLAN-0601: the Session must carry the explicit template + connection binding, otherwise CP
  // rejects chat with 409 API_TYPE_REBIND_REQUIRED.
  const sessionCall = cp.state.calls.find(
    (item) => item.method === 'POST' && item.pathname === '/api/v1/sessions',
  );
  // task-38（PLAN-0689 B3）：建会话 body 必须带 agentPrincipalId（发现的已绑定行）。
  assert.equal(sessionCall.body.agentPrincipalId, 'principal-existing');
  assert.equal(sessionCall.body.providerConnectionId, 'conn-1');
  assert.equal(sessionCall.body.modelProvider, 'custom-openai-compatible');
  assert.equal(sessionCall.body.modelName, 'fake-openai');
  assert.equal(sessionCall.body.contextTemplateLayer, 'user');
  assert.equal(sessionCall.body.contextTemplateId, 'tpl-user');
  assert.equal(sessionCall.body.contextTemplateVersion, 2);
  assert.ok(
    methods.indexOf('GET /api/v1/config/api-request-templates') <
      methods.indexOf('POST /api/v1/sessions'),
  );
});


test('verify stops with an actionable error when no published api-request-template exists', async (t) => {
  const cp = await startVerifyCpMock({ templatesByLayer: {} });
  t.after(cp.close);
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'VERIFY_TEMPLATE_MISSING');
  assert.match(result.error.message, /No published api-request-template/);
  assert.match(result.error.message, /Publish one first/);
  assert.match(result.error.message, /API_TYPE_REBIND_REQUIRED/);
  assert.equal(cp.state.calls.some((call) => call.pathname === '/api/v1/sessions'), false);
  assert.equal(cp.state.calls.some((call) => call.pathname === '/api/v1/chat'), false);
});


test('verify stops with an actionable error when no READY chat connection exists', async (t) => {
  const cp = await startVerifyCpMock({ connections: [] });
  t.after(cp.close);
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'VERIFY_CONNECTION_MISSING');
  assert.match(result.error.message, /No READY chat provider connection/);
  assert.match(result.error.message, /provider verify/);
  assert.equal(cp.state.calls.some((call) => call.pathname === '/api/v1/sessions'), false);
});


test('verify requires explicit stack/email/workspace before any request', async () => {
  let fetchCalls = 0;
  const result = await runCommand(['verify', '--stack', 'stack-1'], {
    env: {},
    fetchImpl: async () => { fetchCalls += 1; throw new Error('unexpected request'); },
  });
  assert.equal(result.error.code, 'VERIFY_TARGET_REQUIRED');
  assert.equal(result.exitCode, 2);
  assert.deepEqual(result.error.details.missing, ['--email', '--workspace']);
  assert.equal(fetchCalls, 0);
});


test('verify timeout cancels the run before deleting the session and exits 5', async (t) => {
  const cp = await startVerifyCpMock({ runResponses: [{ status: 'running' }] });
  t.after(cp.close);
  let tick = 0;
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes', '--wait-seconds', '1',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    nowImpl: () => { tick += 600; return tick; },
    sleepImpl: async () => {},
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 5);
  assert.equal(result.data.result, 'TIMEOUT');
  assert.equal(result.data.run.status, 'TIMEOUT');
  assert.equal(result.data.cleanup.runCancel.status, 'cancelled');
  const methods = cp.state.calls.map((call) => `${call.method} ${call.pathname}`);
  assert.ok(methods.indexOf('POST /api/v1/chat/runs/run-1/cancel') < methods.indexOf('DELETE /api/v1/sessions/session-1'));
});


test('verify prefers stack-derived ports when the env bag omits inherited port keys', async (t) => {
  const cp = await startVerifyCpMock();
  t.after(cp.close);
  const result = await runCommand([
    'verify', '--stack', 'stack-2', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    // Real `stack-run env-json --stack 2` under an inherited XIHE_CP_PORT emits the
    // derived `ports` object but drops the port keys from the fill-gap `env` bag.
    spawnSyncImpl: () => ({
      status: 0,
      stdout: JSON.stringify({ ports: { cp: cp.cpPort, agent: cp.agentPort }, env: {} }),
      stderr: '',
    }),
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.cpBase, `http://127.0.0.1:${cp.cpPort}`);
  assert.equal(result.data.agentPort, cp.agentPort);
  assert.ok(cp.state.calls.length > 0, 'verify must reach the stack-derived CP, not a default port');
});


test('verify maps a chat precondition failure to exit 4 and still deletes the session', async (t) => {
  const cp = await startVerifyCpMock({
    chatResponse: { status: 409, body: { code: 'SSE_SUBSCRIPTION_REQUIRED' } },
  });
  t.after(cp.close);
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 4);
  assert.equal(result.data.b.status, 'NOT_AVAILABLE');
  assert.equal(result.data.cleanup.session.status, 'deleted');
  assert.equal(cp.state.calls.some((call) => call.pathname.startsWith('/api/v1/chat/runs/')), false);
});


test('verify reuses a pre-existing principal without rebinding it', async (t) => {
  const cp = await startVerifyCpMock({ existingPrincipal: 'principal-existing' });
  t.after(cp.close);
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 0);
  // task-38（Q1=b）：只读发现复用预存行 ⇒ cleanup=reused，来源记 discovered:workspace-agents。
  assert.equal(result.data.cleanup.principal.status, 'reused');
  assert.equal(result.data.agentPrincipalId, 'principal-existing');
  assert.equal(result.data.principalSource, 'discovered:workspace-agents');
  // task-25 B: the mock now echoes ownership and models door-based visibility, so the A5
  // probes run to a real verdict instead of stopping at the retired scope-echo check.
  assert.equal(result.data.personal.status, 'PASS');
  const principalCreates = cp.state.calls.filter((call) => call.method === 'POST' && call.pathname === '/api/v1/agent-principals');
  assert.ok(principalCreates.length >= 1, 'A5 probe creates its own PERSONAL principal');
  // The reuse invariant is about the PRE-EXISTING tier-A principal: it is never rebound.
  // (The A5 lifecycle probes bind/unbind their own probe rows — that is their job.)
  assert.equal(
    cp.state.calls.some((call) => call.method === 'PUT' && call.pathname.endsWith('/agents/principal-existing')),
    false,
    'reuses the pre-existing principal without rebinding',
  );
  // task-38: 发现是只读的——首选面可用就不打回落面，且不为 tier-A 建 principal。
  assert.equal(cp.state.calls.some((call) => call.method === 'GET' && call.pathname === '/api/v1/agent-principals'), false);
  const sessionCall = cp.state.calls.find((call) => call.method === 'POST' && call.pathname === '/api/v1/sessions');
  assert.equal(sessionCall.body.agentPrincipalId, 'principal-existing');
});

test('verify reports an unknown session-create outcome instead of guessing an ID', async (t) => {
  const cp = await startVerifyCpMock({ dropSessionResponse: true });
  t.after(cp.close);
  const result = await runCommand([
    'verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--yes',
  ], {
    env: cp.env,
    spawnSyncImpl: cp.spawnSyncImpl,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.data.a.status, 'FAIL');
  assert.equal(result.data.cleanup.session.status, 'unknown');
  assert.equal(result.data.cleanup.session.reason, 'CREATE_OUTCOME_UNKNOWN');
  assert.equal(cp.state.calls.some((call) => call.method === 'DELETE'), false);
});


test('verify probes: PERSONAL lifecycle and limit 429 are provisional until CP delivers the contract', async () => {
  const { runPersonalLifecycleProbe, runResourceLimitProbe, runWorkspaceLifecycleProbe } = await import('../../xihe-cli/verify.mts');
  const calls = [];
  const createCalls = [];
  const fakeClient = (handler) => ({ call: async (method, pathname, options = {}) => {
    calls.push(`${method} ${pathname}`);
    if (method === 'POST' && pathname === '/api/v1/agent-principals') createCalls.push(options);
    return handler(method, pathname, options);
  } });

  const unsupported = await runPersonalLifecycleProbe({
    client: fakeClient(() => ({ status: 400, body: { code: 'INVALID_REQUEST' }, code: 'INVALID_REQUEST' })),
    workspaceId: 'ws-1',
  });
  assert.equal(unsupported.status, 'SKIP_PROVISIONAL');
  assert.equal(unsupported.code, 'SCOPE_UNSUPPORTED');

  const bindings = new Set();
  const lifecycle = await runPersonalLifecycleProbe({
    client: fakeClient((method, pathname) => {
      if (method === 'POST' && pathname === '/api/v1/agent-principals') {
        // D-174: no scope on the wire; the create echo carries server-derived ownership.
        return { status: 201, body: { principalId: 'p-1', ownership: 'USER' }, code: null };
      }
      if (method === 'PUT' && pathname.includes('/agents/p-1')) { bindings.add('p-1'); return { status: 200, body: {}, code: null }; }
      if (method === 'DELETE' && pathname.includes('/agents/p-1')) { bindings.delete('p-1'); return { status: 204, body: null, code: null }; }
      if (method === 'GET' && pathname.endsWith('/agents')) {
        // V4：PERSONAL 未绑定也可见（来源决定可见性）
        return { status: 200, body: { agents: [{ principalId: 'p-1', source: 'personal' }] }, code: null };
      }
      return { status: 404, body: { code: 'NOT_FOUND' }, code: 'NOT_FOUND' };
    }),
    workspaceId: 'ws-1',
  });
  assert.equal(lifecycle.status, 'PASS', JSON.stringify(lifecycle));
  assert.equal(lifecycle.principalId, 'p-1');

  // A5b WORKSPACE：绑定决定可见性（未绑不可见 → bind 后 source=workspace → unbind 后不可见）
  const boundWorkspace = new Set();
  const workspaceLifecycle = await runWorkspaceLifecycleProbe({
    client: fakeClient((method, pathname) => {
      if (method === 'POST' && pathname === '/api/v1/agent-principals') {
        return { status: 201, body: { principalId: 'p-2', ownership: 'USER' }, code: null };
      }
      if (method === 'PUT' && pathname.includes('/agents/p-2')) { boundWorkspace.add('p-2'); return { status: 200, body: {}, code: null }; }
      if (method === 'DELETE' && pathname.includes('/agents/p-2')) { boundWorkspace.delete('p-2'); return { status: 204, body: null, code: null }; }
      if (method === 'GET' && pathname.endsWith('/agents')) {
        return { status: 200, body: { agents: [...boundWorkspace].map((principalId) => ({ principalId, source: 'workspace' })) }, code: null };
      }
      return { status: 404, body: { code: 'NOT_FOUND' }, code: 'NOT_FOUND' };
    }),
    workspaceId: 'ws-1',
  });
  assert.equal(workspaceLifecycle.status, 'PASS', JSON.stringify(workspaceLifecycle));
  assert.equal(workspaceLifecycle.principalId, 'p-2');

  // task-25 B（D-174）：create body 一律不含 scope；门由 workspace 上下文决定 ——
  // PERSONAL 探活不带工作区上下文（user-level door），WORKSPACE 探活必须带（workspace-tier door）。
  assert.ok(createCalls.length >= 2, 'both probes created a principal');
  for (const call of createCalls) {
    assert.equal(Object.hasOwn(call.body ?? {}, 'scope'), false, 'create body must not carry the retired scope field');
  }
  const personalCreate = createCalls.find((call) => String(call.body?.name ?? '').startsWith('xihe-verify-personal-'));
  const workspaceCreate = createCalls.find((call) => String(call.body?.name ?? '').startsWith('xihe-verify-workspace-'));
  assert.equal(personalCreate.workspace, false, 'PERSONAL probe uses the user-level door (no X-Workspace-Id)');
  assert.equal(workspaceCreate.workspace, true, 'WORKSPACE probe uses the workspace-tier door (X-Workspace-Id)');

  const workspaceUnboundVisible = await runWorkspaceLifecycleProbe({
    client: fakeClient((method, _pathname) => {
      if (method === 'POST') return { status: 201, body: { principalId: 'p-2', ownership: 'USER' }, code: null };
      if (method === 'GET') return { status: 200, body: { agents: [{ principalId: 'p-2', source: 'workspace' }] }, code: null };
      return { status: 404, body: {}, code: 'NOT_FOUND' };
    }),
    workspaceId: 'ws-1',
  });
  assert.equal(workspaceUnboundVisible.status, 'FAIL');
  assert.equal(workspaceUnboundVisible.code, 'WORKSPACE_VISIBLE_UNBOUND');
  const wrongSource = await runPersonalLifecycleProbe({
    client: fakeClient((method, _pathname) => {
      if (method === 'POST') return { status: 201, body: { principalId: 'p-1', ownership: 'USER' }, code: null };
      if (method === 'PUT') return { status: 200, body: {}, code: null };
      if (method === 'GET') return { status: 200, body: { agents: [{ principalId: 'p-1', source: 'workspace' }] }, code: null };
      return { status: 404, body: {}, code: 'NOT_FOUND' };
    }),
    workspaceId: 'ws-1',
  });
  assert.equal(wrongSource.status, 'FAIL');
  assert.equal(wrongSource.code, 'PERSONAL_SOURCE_MISMATCH');

  const notPersisted = await runResourceLimitProbe({
    client: fakeClient((method) => {
      if (method === 'GET') return { status: 200, body: { connections: [{ id: 'c-1' }] }, code: null };
      if (method === 'PATCH') return { status: 200, body: { connection: { id: 'c-1' } }, code: null };
      return { status: 404, body: { code: 'NOT_FOUND' }, code: 'NOT_FOUND' };
    }),
    connectionId: 'c-1', sessionId: 's-1', branchId: 'b-1',
  });
  assert.equal(notPersisted.status, 'SKIP_PROVISIONAL');
  assert.equal(notPersisted.code, 'LIMIT_NOT_PERSISTED');
  assert.match(notPersisted.detail, /UNLIMITED/);
  const limitUnsupported = await runResourceLimitProbe({
    client: fakeClient((method, _pathname) => {
      if (method === 'GET') return { status: 200, body: { connections: [{ id: 'c-1' }] }, code: null };
      return { status: 404, body: { code: 'NOT_FOUND' }, code: 'NOT_FOUND' };
    }),
    connectionId: 'c-1', sessionId: 's-1', branchId: 'b-1',
  });
  assert.equal(limitUnsupported.status, 'SKIP_PROVISIONAL');
  assert.equal(limitUnsupported.code, 'LIMIT_UNSUPPORTED');

  let chatCount = 0;
  let patchCount = 0;
  const trapCalls = [];
  const limited = await runResourceLimitProbe({
    client: fakeClient((method, pathname, options) => {
      if (method === 'GET') return { status: 200, body: { connections: [{ id: 'c-1', maxInflight: patchCount >= 1 ? 1 : undefined }] }, code: null };
      if (method === 'PATCH') {
        patchCount += 1;
        trapCalls.push(options.body);
        return { status: 200, body: { connection: { id: 'c-1', ...options.body } }, code: null };
      }
      if (method === 'POST' && pathname === '/api/v1/chat') {
        if (patchCount >= 2) return { status: 202, body: { runId: 'run-after' }, code: null };
        chatCount += 1;
        if (chatCount === 1) return { status: 202, body: { runId: 'run-1' }, code: null };
        return {
          status: 429,
          body: { code: 'RESOURCE_EXHAUSTED', retryAfterSeconds: 1, resourceKind: 'CONNECTION', scope: 'ws-1' },
          code: 'RESOURCE_EXHAUSTED',
          retryAfter: '1',
        };
      }
      if (method === 'POST' && pathname.includes('/cancel')) return { status: 200, body: {}, code: null };
      return { status: 404, body: {}, code: 'NOT_FOUND' };
    }),
    connectionId: 'c-1', sessionId: 's-1', branchId: 'b-1',
  });
  assert.equal(limited.status, 'PASS', JSON.stringify(limited));
  assert.equal(trapCalls.length, 2, 'the probe restores maxInflight');

  // A6 must reject a bare 429: code + retryAfterSeconds + resourceKind + scope + header.
  const bad429 = await runResourceLimitProbe({
    client: fakeClient((method, pathname, options) => {
      if (method === 'GET') return { status: 200, body: { connections: [{ id: 'c-1', maxInflight: 1 }] }, code: null };
      if (method === 'PATCH') return { status: 200, body: { connection: { id: 'c-1', ...options.body } }, code: null };
      if (method === 'POST' && pathname === '/api/v1/chat') {
        return { status: 429, body: { code: 'RESOURCE_EXHAUSTED' }, code: 'RESOURCE_EXHAUSTED', retryAfter: '1' };
      }
      if (method === 'POST' && pathname.includes('/cancel')) return { status: 200, body: {}, code: null };
      return { status: 404, body: {}, code: 'NOT_FOUND' };
    }),
    connectionId: 'c-1', sessionId: 's-1', branchId: 'b-1',
  });
  assert.equal(bad429.status, 'FAIL');
  assert.equal(bad429.code, 'LIMIT_NOT_ENFORCED');
  assert.match(bad429.detail, /resourceKind=none/);
});


test('task-38 verify: explicit --principal goes into the session body; source=explicit; discovery faces untouched', async (t) => {
  const cp = await startVerifyCpMock();
  t.after(cp.close);
  const result = await runVerifyWith(cp, ['--principal', V_UUID_A]);
  assert.equal(result.exitCode, 0, JSON.stringify(result.error ?? result.data?.a));
  assert.equal(result.data.agentPrincipalId, V_UUID_A);
  assert.equal(result.data.principalSource, 'explicit');
  assert.equal(result.data.cleanup.principal.status, 'reused');
  const sessionCall = cp.state.calls.find((c) => c.method === 'POST' && c.pathname === '/api/v1/sessions');
  assert.equal(sessionCall.body.agentPrincipalId, V_UUID_A);
  // binding 六字段一个不丢（spread 非替换）。
  assert.equal(sessionCall.body.providerConnectionId, 'conn-1');
  assert.equal(sessionCall.body.contextTemplateId, 'tpl-user');
  // 显式给了就不做 A4 发现：建会话前不许打两个发现面（A5 探针其后合法 GET workspace-agents）。
  const sessionIdx = cp.state.calls.findIndex((c) => c.method === 'POST' && c.pathname === '/api/v1/sessions');
  assert.equal(cp.state.calls.slice(0, sessionIdx).some((c) => c.pathname === '/api/v1/workspaces/ws-1/agents'), false);
  assert.equal(cp.state.calls.slice(0, sessionIdx).some((c) => c.pathname === '/api/v1/agent-principals'), false);
  assert.equal(result.data.principalSource, 'explicit');
});


test('task-38 verify: XIHE_VERIFY_AGENT_PRINCIPAL_ID env is an explicit source (UUID validated)', async (t) => {
  const cp = await startVerifyCpMock();
  t.after(cp.close);
  const result = await runVerifyWith(cp, [], { XIHE_VERIFY_AGENT_PRINCIPAL_ID: V_UUID_B });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error ?? result.data?.a));
  assert.equal(result.data.agentPrincipalId, V_UUID_B);
  assert.equal(result.data.principalSource, 'explicit');
  const sessionCall = cp.state.calls.find((c) => c.method === 'POST' && c.pathname === '/api/v1/sessions');
  assert.equal(sessionCall.body.agentPrincipalId, V_UUID_B);
});


test('task-38 verify: discovery prefers the bound workspace-agents face; skips owned-unbound and disabled rows', async (t) => {
  const cp = await startVerifyCpMock({
    existingPrincipal: null,
    wsAgentsFace: { status: 200, body: { agents: [
      { principalId: 'p-owned', name: 'owned-unbound', bound: false, disabled: false },
      { principalId: 'p-disabled', name: 'bound-disabled', bound: true, disabled: true },
      { principalId: V_UUID_B, name: 'bound-usable', bound: true, disabled: false },
    ] } },
  });
  t.after(cp.close);
  const result = await runVerifyWith(cp);
  assert.equal(result.exitCode, 0, JSON.stringify(result.error ?? result.data?.a));
  assert.equal(result.data.agentPrincipalId, V_UUID_B);
  assert.equal(result.data.principalSource, 'discovered:workspace-agents');
  const sessionCall = cp.state.calls.find((c) => c.method === 'POST' && c.pathname === '/api/v1/sessions');
  assert.equal(sessionCall.body.agentPrincipalId, V_UUID_B);
  // 首选面可用就不打回落面；发现全程只 GET（禁伪造/自动建）。A5 探针其后合法 GET workspace-agents。
  const sessionIdx = cp.state.calls.findIndex((c) => c.method === 'POST' && c.pathname === '/api/v1/sessions');
  assert.equal(cp.state.calls.some((c) => c.method === 'GET' && c.pathname === '/api/v1/agent-principals'), false);
  // 首个 workspace-agents GET（=A4 发现）必须发生在建会话之前。
  const firstFaceIdx = cp.state.calls.findIndex((c) => c.method === 'GET' && c.pathname === '/api/v1/workspaces/ws-1/agents');
  assert.ok(firstFaceIdx >= 0 && firstFaceIdx < sessionIdx);
  assert.equal(cp.state.calls.some((c) => c.method === 'POST' && c.pathname === '/api/v1/agent-principals' && String(c.body?.name ?? '') === 'xihe-verify'), false);
});


test('task-38 verify: workspace face unreadable ⇒ falls back to GET /agent-principals?workspaceId (source recorded)', async (t) => {
  const cp = await startVerifyCpMock({
    existingPrincipal: null,
    wsAgentsFace: { status: 403, body: { code: 'WORKSPACE_FORBIDDEN', detail: 'not a member' } },
    principalsFace: { status: 200, body: { principals: [{ principalId: V_UUID_A, name: 'list-row', ownership: 'USER', disabledAt: null }] } },
  });
  t.after(cp.close);
  const result = await runVerifyWith(cp);
  assert.equal(result.exitCode, 0, JSON.stringify(result.error ?? result.data?.a));
  assert.equal(result.data.agentPrincipalId, V_UUID_A);
  assert.equal(result.data.principalSource, 'discovered:agent-principals');
  const listCall = cp.state.calls.find((c) => c.method === 'GET' && c.pathname === '/api/v1/agent-principals');
  assert.equal(listCall.search, '?workspaceId=ws-1', '回落面必须带 workspaceId query（reach 语义）');
  assert.equal(listCall.headers['x-workspace-id'], 'ws-1');
});


test('task-38 verify: discovery fail-closed (none-bound / empty / both-faces-dead) ⇒ no session, no chat, no create', async (t) => {
  // ① workspace 面只有 owned 未绑行 ⇒ PRINCIPAL_NONE_BOUND。
  const noneCp = await startVerifyCpMock({
    existingPrincipal: null,
    wsAgentsFace: { status: 200, body: { agents: [{ principalId: 'p-owned', bound: false, disabled: false }] } },
  });
  t.after(noneCp.close);
  const noneRun = await runVerifyWith(noneCp);
  assert.equal(noneRun.exitCode, 1);
  assert.equal(noneRun.data.a.code, 'PRINCIPAL_NONE_BOUND');
  assert.match(noneRun.data.a.message, /绑定|--principal/);
  assert.equal(noneCp.state.calls.some((c) => c.pathname === '/api/v1/sessions'), false);
  assert.equal(noneCp.state.calls.some((c) => c.pathname === '/api/v1/chat'), false);

  // ② 回落面全停用 ⇒ PRINCIPAL_DISCOVERY_EMPTY。
  const emptyCp = await startVerifyCpMock({
    existingPrincipal: null,
    wsAgentsFace: { status: 404, body: { code: 'NOT_FOUND' } },
    principalsFace: { status: 200, body: { principals: [{ principalId: V_UUID_A, disabledAt: '2026-11-16T00:00:00Z' }] } },
  });
  t.after(emptyCp.close);
  const emptyRun = await runVerifyWith(emptyCp);
  assert.equal(emptyRun.exitCode, 1);
  assert.equal(emptyRun.data.a.code, 'PRINCIPAL_DISCOVERY_EMPTY');
  assert.equal(emptyCp.state.calls.some((c) => c.pathname === '/api/v1/sessions'), false);

  // ③ 两面都不可读 ⇒ PRINCIPAL_DISCOVERY_FAILED，两面状态都写进原因。
  const deadCp = await startVerifyCpMock({
    existingPrincipal: null,
    wsAgentsFace: { status: 500, body: { code: 'INTERNAL_ERROR' } },
    principalsFace: { status: 403, body: { code: 'FORBIDDEN', detail: 'membership required' } },
  });
  t.after(deadCp.close);
  const deadRun = await runVerifyWith(deadCp);
  assert.equal(deadRun.exitCode, 1);
  assert.equal(deadRun.data.a.code, 'PRINCIPAL_DISCOVERY_FAILED');
  assert.match(deadRun.data.a.message, /HTTP 500/);
  assert.match(deadRun.data.a.message, /HTTP 403 FORBIDDEN/);
  assert.equal(deadCp.state.calls.some((c) => c.pathname === '/api/v1/sessions'), false);
  // fail-closed 绝不 create+bind principal（Q1=b：去掉自给自足兜底）。
  assert.equal(deadCp.state.calls.some((c) => c.method === 'POST' && c.pathname === '/api/v1/agent-principals'), false);
});


test('task-38 verify: CP session-create rejections (403/409/404) surface readable reasons with principal identity', async (t) => {
  const cases = [
    { status: 403, body: { code: 'FORBIDDEN', detail: 'Agent principal holds no role binding for this Workspace' } },
    { status: 409, body: { code: 'AGENT_PRINCIPAL_DISABLED', detail: 'Agent principal is disabled' } },
    { status: 404, body: { code: 'AGENT_PRINCIPAL_NOT_FOUND', detail: 'Agent principal not found' } },
  ];
  for (const reject of cases) {
    const cp = await startVerifyCpMock({ sessionCreateReject: reject });
    t.after(cp.close);
    const result = await runVerifyWith(cp, ['--principal', V_UUID_A]);
    assert.equal(result.exitCode, 1);
    assert.equal(result.data.a.code, 'SESSION_CREATE_FAILED');
    assert.ok(result.data.a.message.includes(reject.body.code), result.data.a.message);
    assert.ok(result.data.a.message.includes(reject.body.detail), result.data.a.message);
    assert.ok(result.data.a.message.includes(`principal=${V_UUID_A}`), result.data.a.message);
    assert.ok(result.data.a.message.includes('source=explicit'), result.data.a.message);
    // 被拒后不许发消息。
    assert.equal(cp.state.calls.some((c) => c.pathname === '/api/v1/chat'), false);
  }
});


test('task-38 verify: --principal shape is validated as usage (exit 2); missing flag value is refused', async () => {
  const notUuid = await runCommand(
    ['verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--principal', 'not-a-uuid', '--yes'],
    { env: { XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD }, promptSecret: noPrompt, spawnSyncImpl: () => ({ status: 0, stdout: JSON.stringify({ env: {} }), stderr: '' }) },
  );
  assert.equal(notUuid.exitCode, 2);
  assert.equal(notUuid.error.code, 'INVALID_ARGUMENT');
  assert.match(notUuid.error.message, /--principal/);
  const noValue = await runCommand(
    ['verify', '--stack', 'stack-1', '--email', 'admin@xihe.local', '--workspace', 'ws-1', '--principal', '--yes'],
    { env: { XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD }, promptSecret: noPrompt },
  );
  assert.equal(noValue.exitCode, 2);
  assert.equal(noValue.error.code, 'INVALID_ARGUMENT');
});


test('task-38 verify: help usage advertises --principal (static drift gate)', async () => {
  const result = await runCommand(['help'], { env: {}, promptSecret: noPrompt });
  assert.equal(result.exitCode, 0);
  assert.match(result.data.help, /verify --stack <n> --email <account> --workspace <wsId> \[--principal <agentPrincipalId>\]/);
});
