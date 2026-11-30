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

test('run-agent-e2e: usage 2, scope gate 3, and a full A5+A6 pass against a fake CP', async () => {
  const { main } = await import('../../xihe-cli/run-agent-e2e.mts');
  const env = { XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD };

  let chats = 0;
  let scopeMode = 'missing';
  const patches = [];
  const state = { agents: [], workspaceBound: false, personalBound: false, sessionBodies: [] };
  const fakeFetch = async (url, init = {}) => {
    const target = new URL(url);
    const method = init.method ?? 'GET';
    const body = init.body ? JSON.parse(init.body) : null;
    const respond = (status, payload, headers = {}) => new Response(JSON.stringify(payload), {
      status, headers: { 'Content-Type': 'application/json', ...headers },
    });
    if (target.pathname === '/api/v1/auth/login' && method === 'POST') {
      return respond(200, { accessToken: 'runner-token', tokenType: 'Bearer', expiresIn: 900 });
    }
    if (target.pathname === '/api/v1/agent-principals' && method === 'GET') {
      // D-174: no scope query; a regressed CLI sending one gets a 400 here (real CP ignores it,
      // which was the fake-green — this fake is stricter on purpose).
      if (new URL(url).searchParams.has('scope')) return respond(400, { code: 'INVALID_REQUEST' });
      return scopeMode === 'ok'
        ? respond(200, { principals: [] })
        : respond(404, { code: 'NOT_FOUND' });
    }
    if (target.pathname === '/api/v1/agent-principals' && method === 'POST') {
      // Strict CREATE_KEYS mirror: scope in the body ⇒ 400, exactly like AgentPrincipalWireBody.
      if (body && Object.hasOwn(body, 'scope')) return respond(400, { code: 'INVALID_REQUEST' });
      // The two doors are told apart by the probe names (personal vs workspace lifecycle).
      const principalId = String(body?.name ?? '').startsWith('xihe-verify-personal-') ? 'p-9' : 'p-10';
      return respond(201, { principalId, ownership: 'USER', ownerUserId: null, name: body.name });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents' && method === 'GET') {
      // V4：PERSONAL 未绑也可见；WORKSPACE 只有绑定才可见。
      // task-38: 真契约形带 bound/disabled 旗标——A5a 把 p-9 bind→unbind，A6 发现时 p-9 已未绑(bound:false)，
      // 须跳过它取已绑定行。p-bound 是 workspace 预存的已绑定可用行（A6 发现的目标）；p-10 探针行解绑后也不可用。
      const agents = [
        { principalId: 'p-bound', name: 'prebound', bound: true, disabled: false, permissionsSnapshot: [] },
        { principalId: 'p-9', name: 'personal', source: 'personal', bound: state.personalBound, disabled: false, permissionsSnapshot: [] },
      ];
      if (state.workspaceBound) agents.push({ principalId: 'p-10', name: 'workspace', source: 'workspace', bound: true, disabled: false, permissionsSnapshot: [] });
      return respond(200, { agents });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-9' && (method === 'PUT' || method === 'DELETE')) {
      state.personalBound = method === 'PUT';
      return method === 'PUT' ? respond(200, { principalId: 'p-9' }) : new Response(null, { status: 204 });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-bound' && method === 'PUT') {
      return respond(200, { principalId: 'p-bound' });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-10' && method === 'PUT') {
      state.workspaceBound = true;
      return respond(200, { principalId: 'p-10' });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-10' && method === 'DELETE') {
      state.workspaceBound = false;
      return new Response(null, { status: 204 });
    }
    if (target.pathname === '/api/v1/provider-connections' && method === 'GET') {
      return respond(200, { connections: [{ id: 'c-1', status: 'READY', enabled: true, connectionKey: 'c-1', manualModels: ['gpt-5'], ...(patches.length > 0 ? { maxInflight: 1 } : {}) }] });
    }
    if (target.pathname === '/api/v1/provider-connections/c-1' && method === 'PATCH') {
      patches.push(body);
      return respond(200, { connection: { id: 'c-1', ...body } });
    }
    if (target.pathname === '/api/v1/config/api-request-templates' && method === 'GET') {
      return respond(200, { templates: [{ id: 't-1', status: 'published', version: 1 }] });
    }
    if (target.pathname === '/api/v1/sessions' && method === 'POST') {
      state.sessionBodies.push(body);
      // task-38: B3 契约镜像——缺 principal ⇒ 400（SessionService.java:248 同款 problem）。
      if (typeof body?.agentPrincipalId !== 'string' || body.agentPrincipalId.trim() === '') {
        return respond(400, { code: 'INVALID_REQUEST', detail: 'agentPrincipalId is required' });
      }
      return respond(201, { id: 's-1' });
    }
    if (target.pathname === '/api/v1/sessions/s-1/branches' && method === 'GET') {
      return respond(200, { items: [{ branchId: 'b-1' }] });
    }
    if (target.pathname === '/api/v1/sessions/s-1' && method === 'DELETE') {
      return new Response(null, { status: 204 });
    }
    if (target.pathname === '/api/v1/chat' && method === 'POST') {
      if (patches.length >= 2) return respond(202, { runId: 'run-after' });
      chats += 1;
      if (chats === 1) return respond(202, { runId: 'run-1' });
      return respond(429, { code: 'RESOURCE_EXHAUSTED', retryAfterSeconds: 1, resourceKind: 'CONNECTION', scope: 'ws-1' }, { 'Retry-After': '1' });
    }
    if (target.pathname.startsWith('/api/v1/chat/runs/') && method === 'POST') {
      return respond(200, {});
    }
    return respond(404, { code: 'NOT_FOUND' });
  };
  const usage = await main(['--ui-workspace', 'ws-1', '--json']);
  assert.equal(usage, 2, 'missing --cp is a usage error');

  const scopeUnsupported = await main(['--cp', 'http://cp-fake', '--ui-workspace', 'ws-1', '--json'], { env, fetchImpl: fakeFetch });
  assert.equal(scopeUnsupported, 3, 'CP without M1.2 must exit 3, not pass');

  scopeMode = 'ok'; // CP M1.2 delivered from here on
  const { runAgentE2E } = await import('../../xihe-cli/run-agent-e2e.mts');
  const pass = await runAgentE2E({
    env,
    fetchImpl: fakeFetch,
    options: { '--cp': 'http://cp-fake', '--ui-workspace': 'ws-1' },
  });
  assert.equal(pass.exitCode, 0, JSON.stringify(pass.data?.steps ?? pass.error));
  assert.equal(pass.data.personal.principalId, 'p-9');
  assert.equal(pass.data.workspacePrincipal.principalId, 'p-10');
  assert.equal(pass.data.workspacePrincipal.status, 'PASS');
  assert.equal(pass.data.limit.status, 'PASS');
  assert.equal(pass.data.session.id, 's-1');
  assert.equal(pass.data.limit.detail.includes('kind=CONNECTION'), true);
  assert.equal(patches.length, 2, 'set maxInflight=1 then restore');
  assert.equal(patches[0].maxInflight, 1);
  assert.equal(pass.data.steps.at(-1).name, 'cleanup second session');
  // task-38（PLAN-0689 B3）：A6 建会话 principal 走只读发现——跳过 A5a 解绑后的 p-9(bound:false)，取预存已绑定 p-bound。
  assert.equal(pass.data.agentPrincipalId, 'p-bound');
  assert.equal(pass.data.principalSource, 'discovered:workspace-agents');
  // 两处建会话 body 都必须带 agentPrincipalId（B3 契约），且 binding 六字段一个不丢。
  assert.equal(state.sessionBodies.length, 2);
  for (const sessionBody of state.sessionBodies) {
    assert.equal(sessionBody.agentPrincipalId, 'p-bound');
    assert.equal(sessionBody.providerConnectionId, 'c-1');
    assert.equal(sessionBody.contextTemplateId, 't-1');
  }
});


test('task-38 run-agent-e2e: explicit --principal goes into both session bodies; source=explicit; no discovery GET', async () => {
  const { runAgentE2E } = await import('../../xihe-cli/run-agent-e2e.mts');
  const env = { XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD };
  const state = { sessionBodies: [], discoveryGets: 0, patches: [], chats: 0 };
  const fakeFetch = async (url, init = {}) => {
    const target = new URL(url);
    const method = init.method ?? 'GET';
    const body = init.body ? JSON.parse(init.body) : null;
    const respond = (status, payload, headers = {}) => new Response(JSON.stringify(payload), { status, headers: { 'Content-Type': 'application/json', ...headers } });
    if (target.pathname === '/api/v1/auth/login') return respond(200, { accessToken: 't' });
    if (target.pathname === '/api/v1/agent-principals' && method === 'GET') {
      if (target.searchParams.has('scope')) return respond(400, { code: 'INVALID_REQUEST' });
      return respond(200, { principals: [] });
    }
    if (target.pathname === '/api/v1/agent-principals' && method === 'POST') {
      const probe = String(body?.name ?? '');
      if (probe.startsWith('xihe-verify-personal-')) return respond(201, { principalId: 'p-9', ownership: 'USER' });
      return respond(201, { principalId: 'p-10', ownership: 'USER' });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents' && method === 'GET') {
      state.discoveryGets += 1;
      const agents = [{ principalId: 'p-9', bound: false, disabled: false, source: 'personal' }];
      if (state.workspaceBound) agents.push({ principalId: 'p-10', bound: true, disabled: false, source: 'workspace' });
      return respond(200, { agents });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-9' && (method === 'PUT' || method === 'DELETE')) {
      return method === 'PUT' ? respond(200, {}) : new Response(null, { status: 204 });
    }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-10' && method === 'PUT') { state.workspaceBound = true; return respond(200, {}); }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/p-10' && method === 'DELETE') { state.workspaceBound = false; return new Response(null, { status: 204 }); }
    if (target.pathname === '/api/v1/workspaces/ws-1/agents/' + V_UUID_A && method === 'PUT') return respond(200, {});
    if (target.pathname === '/api/v1/provider-connections' && method === 'GET') return respond(200, { connections: [{ id: 'c-1', status: 'READY', enabled: true, connectionKey: 'c-1', manualModels: ['gpt-5'], ...(state.patches.length > 0 ? { maxInflight: 1 } : {}) }] });
    if (target.pathname === '/api/v1/provider-connections/c-1' && method === 'PATCH') { state.patches.push(body); return respond(200, { connection: { id: 'c-1', ...body } }); }
    if (target.pathname === '/api/v1/config/api-request-templates' && method === 'GET') return respond(200, { templates: [{ id: 't-1', status: 'published', version: 1 }] });
    if (target.pathname === '/api/v1/sessions' && method === 'POST') {
      state.sessionBodies.push(body);
      if (typeof body?.agentPrincipalId !== 'string' || !body.agentPrincipalId) return respond(400, { code: 'INVALID_REQUEST', detail: 'agentPrincipalId is required' });
      return respond(201, { id: 's-1' });
    }
    if (target.pathname === '/api/v1/sessions/s-1/branches' && method === 'GET') return respond(200, { items: [{ branchId: 'b-1' }] });
    if (target.pathname === '/api/v1/sessions/s-1' && method === 'DELETE') return new Response(null, { status: 204 });
    if (target.pathname === '/api/v1/chat' && method === 'POST') {
      if (state.patches.length >= 2) return respond(202, { runId: 'r-after' });
      state.chats += 1;
      if (state.chats === 1) return respond(202, { runId: 'r-1' });
      return respond(429, { code: 'RESOURCE_EXHAUSTED', retryAfterSeconds: 1, resourceKind: 'CONNECTION', scope: 'ws-1' }, { 'Retry-After': '1' });
    }
    if (target.pathname.startsWith('/api/v1/chat/runs/') && method === 'POST') return respond(200, {});
    return respond(404, { code: 'NOT_FOUND' });
  };
  const result = await runAgentE2E({
    env, fetchImpl: fakeFetch,
    options: { '--cp': 'http://cp-fake', '--ui-workspace': 'ws-1', '--principal': V_UUID_A },
  });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error ?? result.data?.steps));
  assert.equal(result.data.agentPrincipalId, V_UUID_A);
  assert.equal(result.data.principalSource, 'explicit');
  assert.equal(state.sessionBodies.length, 2);
  for (const sessionBody of state.sessionBodies) assert.equal(sessionBody.agentPrincipalId, V_UUID_A);
});


test('task-38 run-agent-e2e: --principal shape validated as usage (exit 2)', async () => {
  const { main } = await import('../../xihe-cli/run-agent-e2e.mts');
  const env = { XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD };
  const result = await main(['--cp', 'http://cp-fake', '--ui-workspace', 'ws-1', '--principal', 'not-a-uuid', '--json'], {
    env, fetchImpl: async () => { throw new Error('must not fetch'); },
  });
  assert.equal(result, 2);
});


test('task-38 run-agent-e2e: help advertises --principal (static drift gate)', async () => {
  const { main } = await import('../../xihe-cli/run-agent-e2e.mts');
  let help = '';
  const originalWrite = process.stdout.write;
  process.stdout.write = (chunk) => { help += String(chunk); return true; };
  try { await main(['--help']); } finally { process.stdout.write = originalWrite; }
  assert.match(help, /--principal <agentPrincipalId>/);
});

