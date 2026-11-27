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


test('task-95 ② drive: receipt 契约只白名单减「未知门」，落盘目录与门批次隔离', async () => {
  // ① 正向：drive receipt 结构合法（说明共享校验器 + 白名单这条缝只差成员资格一项）。
  const ok = baseDriveReceipt({ verdict: 'pass', code: 'OK', events: 3 });
  assert.deepEqual(validateDriveReceipt(ok), { ok: true, problems: [] });

  // ② 反过来钉住耦合：共享校验器对同一条 receipt 只报一条 problem，且它就是「未知门」那一类。
  //    哪天 task-93 改了这句文案，这条断言会红 —— 那正是必须有人重看白名单的时刻。
  const shared = validateReceipt(ok);
  assert.equal(shared.ok, false);
  assert.equal(shared.problems.length, 1, shared.problems.join('; '));
  assert.match(shared.problems[0], /^未知门 /);

  // ③ 负例（Lead 裁定② 条件 1）：塞一个**别的**未注册 gate ⇒ 必须仍然报错，
  //    白名单不许退化成「凡未知门都放行」的后门。
  const otherGate = validateDriveReceipt({ ...ok, gate: 'drive-other' });
  assert.equal(otherGate.ok, false);
  assert.ok(otherGate.problems.some((problem) => problem.startsWith('未知门 ')), otherGate.problems.join('; '));
  assert.ok(otherGate.problems.some((problem) => problem.startsWith('gate 必须是 "drive-chat"')), otherGate.problems.join('; '));

  // ④ 结构问题一个都不许被白名单吞掉。
  // task-34: 「会话从未存在」的失败 receipt（principal 发现失败/CP 拒绝 create）必须能保留可读原因：
  // sessionId='' + created:false + runId:null 合法；但已建会话或有 run 时空 sessionId 仍拒收（不放宽假绿缝）。
  const preSession = validateDriveReceipt({ ...ok, verdict: 'error', code: 'E_UNPARSABLE', reason: '无法确定 agentPrincipalId：列表为空', drive: { sessionId: '', created: false, runId: null, reason: 'PRINCIPAL_DISCOVERY_EMPTY' } });
  assert.equal(preSession.ok, true, preSession.problems.join('; '));
  const createdButEmpty = validateDriveReceipt({ ...ok, drive: { sessionId: '', created: true, runId: null } });
  assert.ok(createdButEmpty.problems.includes('drive.sessionId 为空'), '已建会话却空 id 必须仍拒收');
  const runButEmpty = validateDriveReceipt({ ...ok, drive: { sessionId: '', created: false, runId: 'r-1' } });
  assert.ok(runButEmpty.problems.includes('drive.sessionId 为空'), '已有 run 却空 id 必须仍拒收');
  const noDrive = validateDriveReceipt({ ...ok, drive: undefined });
  assert.equal(noDrive.ok, false);
  assert.ok(noDrive.problems.includes('drive 缺失：receipt 必须说清「哪个会话、哪个 run、多少个事件」'));
  const badCommand = validateDriveReceipt({ ...ok, command: '  ' });
  assert.equal(badCommand.ok, false);
  assert.ok(badCommand.problems.some((problem) => problem.includes('command 为空')), badCommand.problems.join('; '));

  // ⑤ 假绿判据（裁定③ 硬要求）：pass + 0 事件 ⇒ 假绿；fail/error 不算假绿。
  assert.equal(isDriveFakeGreen(baseDriveReceipt({ verdict: 'pass', code: 'OK', events: 0 })), true);
  assert.equal(isDriveFakeGreen(baseDriveReceipt({ verdict: 'pass', code: 'OK', events: 2 })), false);
  assert.equal(isDriveFakeGreen(baseDriveReceipt({ verdict: 'fail', code: 'E_GATE_FAILED', events: 0 })), false);

  // ⑥ 词表复用：不在 VERDICTS 里的状态词直接拒绝（不许自造第五态）。
  assert.throws(() => buildDriveReceipt({
    verdict: 'green', code: 'OK', command: 'x', durationMs: 1, executed: { events: 1 }, drive: { sessionId: 's', runId: null },
  }), /verdict 必须是/);

  // ⑦ 落盘目录分离（裁定③ 条件 2）：默认目录必须是 .tmp/xh/receipts/drive，且不在 gate 目录下。
  const root = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-receipt-'));
  try {
    const dir = driveReceiptDir(root);
    assert.equal(dir, path.join(root, '.tmp', 'xh', 'receipts', 'drive'));
    assert.equal(/[\\/]receipts[\\/]gate([\\/]|$)/.test(dir), false, 'drive receipt 不能落进 gate 批次目录');
    const written = writeDriveReceipt({ receipt: ok, root, now: () => Date.parse('2026-11-16T12:00:00.000Z') });
    assert.equal(path.dirname(written), dir);
    assert.deepEqual(JSON.parse(fs.readFileSync(written, 'utf8')), ok);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});


test('task-95 ② drive: 轮询 run 的四态（终态/超时/审批/HTTP 错误）互不混淆', async () => {
  const makeClient = (statuses) => {
    let index = 0;
    return {
      async call() {
        const body = statuses[Math.min(index, statuses.length - 1)];
        index += 1;
        return body === null
          ? { status: 500, body: null, code: 'INTERNAL_ERROR' }
          : { status: 200, body, code: null };
      },
    };
  };
  const noSleep = async () => {};
  let clock = 0;
  const now = () => { clock += 10; return clock; };

  const terminal = await pollRunToTerminal({
    client: makeClient([{ status: 'running' }, { status: 'succeeded', terminalOutcome: 'success' }]),
    runId: 'r-1', waitMs: 5_000, sleep: noSleep, now,
  });
  assert.equal(terminal.outcome, 'TERMINAL');
  assert.equal(terminal.status, 'succeeded');
  assert.equal(terminal.polls, 2);

  clock = 0;
  const awaiting = await pollRunToTerminal({
    client: makeClient([{ status: 'awaiting_approval' }]), runId: 'r-1', waitMs: 5_000, sleep: noSleep, now,
  });
  assert.equal(awaiting.outcome, 'AWAITING_APPROVAL');

  clock = 0;
  const httpError = await pollRunToTerminal({
    client: makeClient([null]), runId: 'r-1', waitMs: 5_000, sleep: noSleep, now,
  });
  assert.equal(httpError.outcome, 'HTTP_ERROR');

  // 超时必须自己成一个 outcome（= 无法判定 ⇒ error），不能落成「终态」，更不许 pass。
  clock = 0;
  const timedOut = await pollRunToTerminal({
    client: makeClient([{ status: 'running' }]), runId: 'r-1', waitMs: 200, sleep: noSleep, now,
  });
  assert.equal(timedOut.outcome, 'TIMEOUT');
  assert.equal(timedOut.status, 'running');
});


test('task-95 ② drive: 假 CP 上跑通一条消息到终态；四种失败一律不判 pass', async () => {
  const encoder = new TextEncoder();
  const sseStream = (frames) => new ReadableStream({
    start(controller) {
      controller.enqueue(encoder.encode('event: connected\ndata: {"type":"connected"}\n\n'));
      for (const name of frames) controller.enqueue(encoder.encode(`event: ${name}\ndata: {"type":"${name}"}\n\n`));
      // 故意不 close：真 CP 的流也活到客户端 abort（drive 的 stop() 负责关）。
    },
  });

  const startCp = ({ events = ['agent_delta', 'agent_done'], sseStatus = 200, runStatus = 'succeeded' } = {}) => {
    // task-34: fake CP 镜像 PLAN-0689 B3 —— SessionCreateRequest.required=[agentPrincipalId]，
    // 缺字段/空串 ⇒ 400 INVALID_REQUEST "agentPrincipalId is required"（SessionService.java:248 同款）。
    const state = { sessions: 0, deleted: 0, chats: 0, polls: 0, lastSessionBody: null, principalListCalls: 0 };
    const fetchImpl = async (url, init = {}) => {
      const target = new URL(url);
      const method = init.method ?? 'GET';
      const respond = (status, payload) => new Response(JSON.stringify(payload), {
        status, headers: { 'Content-Type': 'application/json' },
      });
      if (target.pathname === '/api/v1/provider-connections') {
        return respond(200, {
          connections: [{
            id: 'c-1', status: 'READY', enabled: true, connectionKey: 'c-1',
            apiTypeId: 'openai-chat-completions', apiTypeVersion: 1, manualModels: ['gpt-5'],
          }],
        });
      }
      if (target.pathname === '/api/v1/config/api-request-templates') {
        return respond(200, {
          templates: [{ id: 't-1', status: 'published', version: 1, apiTypeId: 'openai-chat-completions', apiTypeVersion: 1 }],
        });
      }
      if (target.pathname === '/api/v1/models') return respond(200, { models: [{ id: 'gpt-5' }] });
      if (target.pathname === '/api/v1/workspaces/ws-1/agents' && method === 'GET') {
        // WorkspaceAgentView：bound=true 才是「本工作区可用」；owned 未绑行 bound:false（不能建会话）。
        return respond(200, { agents: [
          { principalId: 'p-owned', name: 'owned-unbound', bound: false, disabled: false },
          { principalId: 'p-bound', name: 'bound-usable', bound: true, disabled: false },
        ] });
      }
      if (target.pathname === '/api/v1/agent-principals' && method === 'GET') {
        state.principalListCalls += 1;
        return respond(200, { principals: [{ principalId: 'p-list', name: 'list-row', ownership: 'USER', disabledAt: null }] });
      }
      if (target.pathname === '/api/v1/sessions' && method === 'POST') {
        state.sessions += 1;
        const createBody = init.body ? JSON.parse(init.body) : {};
        state.lastSessionBody = createBody;
        if (typeof createBody.agentPrincipalId !== 'string' || createBody.agentPrincipalId.trim() === '') {
          return respond(400, { code: 'INVALID_REQUEST', detail: 'agentPrincipalId is required' });
        }
        return respond(201, { id: 's-9' });
      }
      if (target.pathname === '/api/v1/sessions/s-9/branches') return respond(200, { items: [{ branchId: 'b-9' }] });
      if (target.pathname === '/api/v1/sessions/s-9' && method === 'DELETE') {
        state.deleted += 1;
        return new Response(null, { status: 204 });
      }
      if (target.pathname === '/api/v1/events') {
        if (sseStatus !== 200) return respond(sseStatus, { code: 'SSE_DENIED' });
        return new Response(sseStream(events), { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
      }
      if (target.pathname === '/api/v1/chat' && method === 'POST') {
        state.chats += 1;
        return respond(202, { runId: 'r-9' });
      }
      if (target.pathname === '/api/v1/chat/runs/r-9') {
        state.polls += 1;
        return respond(200, {
          status: runStatus,
          terminalOutcome: runStatus === 'succeeded' ? 'success' : 'error',
          errorCode: runStatus === 'failed' ? 'AGENT_STREAM_FAILED' : null,
        });
      }
      return respond(404, { code: 'NOT_FOUND' });
    };
    return { fetchImpl, state };
  };

  // sleepImpl 注入「让出宏任务」的 sleep：既不写死真实 500 ms 轮询间隔，也不空转。
  const runDrive = async ({ cp, path: outPath }) => runCommand(
    ['drive', '--workspace', 'ws-1', '--content', 'ping', '--timeout', '5', '--out', outPath, '--json'],
    {
      env: { XIHE_TOKEN: 'drive-token' },
      fetchImpl: cp.fetchImpl,
      promptSecret: noPrompt,
      sleepImpl: () => new Promise((resolve) => setTimeout(resolve, 0)),
    },
  );

  const tmp = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-run-'));
  try {
    // ① 正常路径：pass，receipt 里有会话 id / 事件数 / 终态 / 耗时 / 无错。
    const okCp = startCp();
    const okRun = await runDrive({ cp: okCp, path: path.join(tmp, 'ok.json') });
    assert.equal(okRun.exitCode, 0, JSON.stringify(okRun.error ?? okRun.data));
    const okReceipt = okRun.data;
    assert.equal(okReceipt.gate, DRIVE_GATE);
    assert.equal(okReceipt.verdict, 'pass');
    assert.equal(okReceipt.code, 'OK');
    assert.equal(okReceipt.drive.sessionId, 's-9');
    assert.equal(okReceipt.drive.runId, 'r-9');
    assert.equal(okReceipt.drive.terminalStatus, 'succeeded');
    assert.equal(okReceipt.drive.events, 2, 'connected 合成事件不计入事件数');
    assert.deepEqual(okReceipt.drive.eventNames, ['agent_delta', 'agent_done']);
    assert.equal(okReceipt.executed.events, 2);
    assert.equal(typeof okReceipt.durationMs, 'number');
    assert.equal(okReceipt.drive.sessionDeleted, true, '默认删掉本次建的会话');
    assert.equal(okCp.state.deleted, 1);
    // task-34: 建会话 body 必须带 agentPrincipalId（PLAN-0689 B3），且来源是只读发现而非伪造。
    assert.equal(okCp.state.lastSessionBody.agentPrincipalId, 'p-bound', 'body 必须携带已绑定 principal');
    assert.equal(okReceipt.drive.agentPrincipalId, 'p-bound');
    assert.equal(okReceipt.drive.principalSource, 'discovered:workspace-agents');
    assert.equal(okCp.state.principalListCalls, 0, 'workspace-agents 面可读时不该再打 agent-principals');
    assert.equal(validateDriveReceipt(okReceipt).ok, true);
    // 落盘与输出同一份（落盘的是纯 receipt；receiptPath 只在 CLI 输出里，指向 --out）。
    const { receiptPath, ...persisted } = okReceipt;
    assert.equal(receiptPath, path.join(tmp, 'ok.json'));
    assert.deepEqual(JSON.parse(fs.readFileSync(path.join(tmp, 'ok.json'), 'utf8')), persisted);

    // ② 0 事件但 run 报成功 ⇒ 假绿，必须 error（不许 pass）。
    const quietRun = await runDrive({ cp: startCp({ events: [] }), path: path.join(tmp, 'quiet.json') });
    assert.equal(quietRun.exitCode, 1);
    assert.equal(quietRun.data.verdict, 'error');
    assert.equal(quietRun.data.code, 'E_FAKE_GREEN');
    assert.equal(quietRun.data.drive.reason, 'NO_EVENTS');

    // ③ SSE 订阅不上 ⇒ 没有 run 可等，error（CP 无订阅必 409 SSE_SUBSCRIPTION_REQUIRED）。
    const noSse = startCp({ sseStatus: 409 });
    const noSseRun = await runDrive({ cp: noSse, path: path.join(tmp, 'nosse.json') });
    assert.equal(noSseRun.exitCode, 1);
    assert.equal(noSseRun.data.verdict, 'error');
    assert.equal(noSseRun.data.code, 'E_UNPARSABLE');
    assert.match(noSseRun.data.drive.reason, /^SSE_/);
    assert.equal(noSse.state.chats, 0, '连不上订阅就不该发消息');

    // ④ 终态失败 ⇒ fail（跑通了但判据不满足），与 error 分开。
    const failedRun = await runDrive({ cp: startCp({ runStatus: 'failed' }), path: path.join(tmp, 'failed.json') });
    assert.equal(failedRun.exitCode, 1);
    assert.equal(failedRun.data.verdict, 'fail');
    assert.equal(failedRun.data.code, 'E_GATE_FAILED');
    assert.equal(failedRun.data.drive.terminalStatus, 'failed');
    assert.equal(failedRun.data.drive.errorCode, 'AGENT_STREAM_FAILED');

    // ⑤ 复用既有会话 + --keep-session：不建会话、不删会话，但仍要出 receipt。
    const reuseCp = startCp();
    const reuseRun = await runCommand(
      ['drive', '--workspace', 'ws-1', '--content', 'ping', '--session', 's-9', '--keep-session',
        '--timeout', '5', '--out', path.join(tmp, 'reuse.json'), '--json'],
      {
        env: { XIHE_TOKEN: 'drive-token' },
        fetchImpl: reuseCp.fetchImpl,
        promptSecret: noPrompt,
        sleepImpl: () => new Promise((resolve) => setTimeout(resolve, 0)),
      },
    );
    assert.equal(reuseRun.exitCode, 0, JSON.stringify(reuseRun.error ?? reuseRun.data));
    assert.equal(reuseRun.data.drive.created, false, '给了 --session 就不该建会话');
    assert.equal(reuseRun.data.drive.sessionDeleted, false, '--keep-session 不许删会话');
    assert.equal(reuseCp.state.sessions, 0);
    assert.equal(reuseCp.state.deleted, 0);
    // task-34: 复用会话不建会话 ⇒ 不解析 principal（receipt 两字段保持 null，不冒充来源）。
    assert.equal(reuseRun.data.drive.agentPrincipalId, null);
    assert.equal(reuseRun.data.drive.principalSource, null);
    assert.equal(reuseCp.state.principalListCalls, 0);

    // ⑦ task-32：真 CP 契约形态的 /models（connectionId-keyed object）也必须能建会话跑通。
    //    旧 Array.isArray 门在这具 body 下 models 恒空 ⇒ VERIFY_MODEL_MISSING；此腿用真实链路
    //    同款 body（非友好输入），修复前必红、修复后转绿（变异双向见证据 README §7）。
    const objectModelsCp = startCp();
    const origFetch = objectModelsCp.fetchImpl;
    objectModelsCp.fetchImpl = async (url, init) => {
      if (new URL(url).pathname === '/api/v1/models') {
        return new Response(JSON.stringify({
          providers: {}, configRevision: 'rev-1',
          models: { 'c-1': ['catalog-model-1'], 'c-other': ['foreign-model'] },
        }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      return origFetch(url, init);
    };
    const objectRun = await runDrive({ cp: objectModelsCp, path: path.join(tmp, 'object-models.json') });
    assert.equal(objectRun.exitCode, 0, JSON.stringify(objectRun.error ?? objectRun.data));
    assert.equal(objectRun.data.verdict, 'pass');
    assert.equal(objectRun.data.drive.sessionId, 's-9');
    assert.equal(objectModelsCp.state.sessions, 1, 'object catalog 必须真的建出会话');

    // ⑥ 用法：缺 --content / 缺 workspace 都是 exit 2（用法错不是业务失败）。
    const noContent = await runCommand(['drive', '--workspace', 'ws-1', '--json'], { env: { XIHE_TOKEN: 't' }, promptSecret: noPrompt });
    assert.equal(noContent.exitCode, 2);
    assert.equal(noContent.error.code, 'INVALID_ARGUMENT');
    const noWorkspace = await runCommand(['drive', '--content', 'ping', '--json'], { env: { XIHE_TOKEN: 't' }, promptSecret: noPrompt });
    assert.equal(noWorkspace.exitCode, 2);
    assert.equal(noWorkspace.error.code, 'INVALID_ARGUMENT');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});


test('task-34 drive: explicit --principal goes into the session body and receipt records source=explicit', async () => {
  const cp = principalDriveFakeCp();
  const tmp = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-principal-'));
  try {
    const run = await runPrincipalDrive(cp, tmp, ['--principal', P_UUID_A]);
    assert.equal(run.exitCode, 0, JSON.stringify(run.error ?? run.data));
    assert.equal(run.data.verdict, 'pass');
    // 请求体钉死：agentPrincipalId = 显式值，且既有 binding 字段一个不丢（spread 不是替换）。
    assert.equal(cp.state.sessionBodies.length, 1);
    const body = cp.state.sessionBodies[0];
    assert.equal(body.agentPrincipalId, P_UUID_A);
    assert.equal(body.providerConnectionId, 'c-1');
    assert.equal(body.modelName, 'gpt-5');
    assert.equal(body.contextTemplateId, 't-1');
    assert.equal(body.contextTemplateLayer, 'user');
    assert.equal(body.contextTemplateVersion, 1);
    // receipt 来源 = explicit；可复现命令行带 --principal。
    assert.equal(run.data.drive.agentPrincipalId, P_UUID_A);
    assert.equal(run.data.drive.principalSource, 'explicit');
    assert.ok(run.data.command.includes(`--principal ${P_UUID_A}`), run.data.command);
    // 显式给了就不做发现（两个 GET 面都不该被打）。
    assert.equal(cp.state.calls.some((c) => c.pathname === '/api/v1/workspaces/ws-1/agents'), false);
    assert.equal(cp.state.calls.some((c) => c.pathname === '/api/v1/agent-principals'), false);
    assert.equal(validateDriveReceipt(run.data).ok, true);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});


test('task-34 drive: discovery prefers the bound workspace-agents face; fallback face stays untouched', async () => {
  const cp = principalDriveFakeCp();
  const tmp = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-principal-'));
  try {
    const run = await runPrincipalDrive(cp, tmp);
    assert.equal(run.exitCode, 0, JSON.stringify(run.error ?? run.data));
    // bound:false 的 owned 行必须跳过，取 bound:true 行。
    assert.equal(cp.state.sessionBodies[0].agentPrincipalId, P_UUID_B);
    assert.equal(run.data.drive.agentPrincipalId, P_UUID_B);
    assert.equal(run.data.drive.principalSource, 'discovered:workspace-agents');
    assert.equal(cp.state.calls.some((c) => c.pathname === '/api/v1/agent-principals'), false, '首选面可用就不许打回落面');
    // 发现是只读的：全程无 POST /agent-principals、无 PUT 绑定（禁伪造/禁自动建）。
    assert.equal(cp.state.calls.some((c) => c.method !== 'GET' && c.pathname.includes('agent')), false);
    // 发现来源不冒充显式参数：命令行不带 --principal。
    assert.equal(run.data.command.includes('--principal'), false);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});


test('task-34 drive: workspace face unreadable ⇒ falls back to GET /agent-principals?workspaceId (source recorded)', async () => {
  const cp = principalDriveFakeCp({ wsAgents: { status: 403, body: { code: 'WORKSPACE_FORBIDDEN', detail: 'not a member' } } });
  const tmp = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-principal-'));
  try {
    const run = await runPrincipalDrive(cp, tmp);
    assert.equal(run.exitCode, 0, JSON.stringify(run.error ?? run.data));
    assert.equal(cp.state.sessionBodies[0].agentPrincipalId, P_UUID_A);
    assert.equal(run.data.drive.principalSource, 'discovered:agent-principals');
    const listCall = cp.state.calls.find((c) => c.pathname === '/api/v1/agent-principals');
    assert.equal(listCall.search, '?workspaceId=ws-1', '回落面必须带 workspaceId query（reach 语义）');
    assert.equal(listCall.headers['X-Workspace-Id'], 'ws-1');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});


test('task-34 drive: fallback skips disabled rows; all-disabled or empty lists fail closed with readable reasons', async () => {
  const tmp = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-principal-'));
  try {
    // ① 首行 disabledAt 非空 ⇒ 跳过，取第二行。
    const skipCp = principalDriveFakeCp({
      wsAgents: { status: 404, body: { code: 'NOT_FOUND' } },
      principals: { status: 200, body: { principals: [
        { principalId: P_UUID_A, disabledAt: '2026-11-16T00:00:00Z' },
        { principalId: P_UUID_B, disabledAt: null },
      ] } },
    });
    const skipRun = await runPrincipalDrive(skipCp, tmp);
    assert.equal(skipRun.exitCode, 0, JSON.stringify(skipRun.error ?? skipRun.data));
    assert.equal(skipCp.state.sessionBodies[0].agentPrincipalId, P_UUID_B);

    // ② 回落面全停用 ⇒ error，不建会话（禁拿停用 principal 硬闯）。
    const emptyCp = principalDriveFakeCp({
      wsAgents: { status: 404, body: { code: 'NOT_FOUND' } },
      principals: { status: 200, body: { principals: [{ principalId: P_UUID_A, disabledAt: '2026-11-16T00:00:00Z' }] } },
    });
    const emptyRun = await runPrincipalDrive(emptyCp, tmp);
    assert.equal(emptyRun.exitCode, 1);
    assert.equal(emptyRun.data.verdict, 'error');
    assert.equal(emptyRun.data.drive.reason, 'PRINCIPAL_DISCOVERY_EMPTY');
    assert.match(emptyRun.data.reason, /--principal/);
    assert.equal(emptyCp.state.sessionBodies.length, 0, '发现失败绝不建会话');
    assert.equal(emptyCp.state.chats, 0);

    // ③ workspace 面可读但只有 owned 未绑行 ⇒ PRINCIPAL_NONE_BOUND（不能拿 bound:false 建会话）。
    const noneCp = principalDriveFakeCp({
      wsAgents: { status: 200, body: { agents: [{ principalId: 'p-owned', bound: false, disabled: false }] } },
    });
    const noneRun = await runPrincipalDrive(noneCp, tmp);
    assert.equal(noneRun.exitCode, 1);
    assert.equal(noneRun.data.drive.reason, 'PRINCIPAL_NONE_BOUND');
    assert.match(noneRun.data.reason, /绑定/);
    assert.equal(noneCp.state.sessionBodies.length, 0);

    // ④ 两个面都不可读 ⇒ PRINCIPAL_DISCOVERY_FAILED，两面状态都写进原因（fail-closed，不伪造）。
    const deadCp = principalDriveFakeCp({
      wsAgents: { status: 500, body: { code: 'INTERNAL_ERROR' } },
      principals: { status: 403, body: { code: 'FORBIDDEN', detail: 'membership required' } },
    });
    const deadRun = await runPrincipalDrive(deadCp, tmp);
    assert.equal(deadRun.exitCode, 1);
    assert.equal(deadRun.data.drive.reason, 'PRINCIPAL_DISCOVERY_FAILED');
    assert.match(deadRun.data.reason, /HTTP 500/);
    assert.match(deadRun.data.reason, /HTTP 403 FORBIDDEN/);
    assert.match(deadRun.data.reason, /membership required/);
    assert.equal(deadCp.state.sessionBodies.length, 0);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});


test('task-34 drive: CP binding rejections (403/409/404) surface readable reasons with the principal identity', async () => {
  const tmp = fs.mkdtempSync(path.join(tmpdir(), 'xihe-drive-principal-'));
  try {
    const cases = [
      { status: 403, body: { code: 'FORBIDDEN', detail: 'Agent principal holds no role binding for this Workspace' }, hint: /绑定|PUT \/api\/v1\/workspaces/ },
      { status: 409, body: { code: 'AGENT_PRINCIPAL_DISABLED', detail: 'Agent principal is disabled' }, hint: /停用/ },
      { status: 404, body: { code: 'AGENT_PRINCIPAL_NOT_FOUND', detail: 'Agent principal not found' }, hint: /agent list/ },
    ];
    for (const reject of cases) {
      const cp = principalDriveFakeCp({ createReject: reject });
      const run = await runPrincipalDrive(cp, tmp, ['--principal', P_UUID_A]);
      assert.equal(run.exitCode, 1);
      assert.equal(run.data.verdict, 'error');
      assert.equal(run.data.drive.reason, 'SESSION_CREATE_FAILED');
      // 可读原因三要素：CP code + detail 原文 + 处置指引；并点名是哪个 principal、什么来源。
      assert.ok(run.data.reason.includes(reject.body.code), run.data.reason);
      assert.ok(run.data.reason.includes(reject.body.detail), run.data.reason);
      assert.match(run.data.reason, reject.hint);
      assert.ok(run.data.reason.includes(`principal=${P_UUID_A}`), run.data.reason);
      assert.ok(run.data.reason.includes('source=explicit'), run.data.reason);
      // 被拒后不许发消息、不许删别人的会话。
      assert.equal(cp.state.chats, 0);
      assert.equal(cp.state.deleted, 0);
      assert.equal(run.data.drive.created, false);
    }
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});


test('task-34 drive: --principal shape is validated as usage (exit 2); missing flag value is refused', async () => {
  const notUuid = await runCommand(
    ['drive', '--workspace', 'ws-1', '--content', 'ping', '--principal', 'not-a-uuid', '--json'],
    { env: { XIHE_TOKEN: 't' }, promptSecret: noPrompt },
  );
  assert.equal(notUuid.exitCode, 2);
  assert.equal(notUuid.error.code, 'INVALID_ARGUMENT');
  assert.match(notUuid.error.message, /--principal/);
  const noValue = await runCommand(
    ['drive', '--workspace', 'ws-1', '--content', 'ping', '--principal', '--json'],
    { env: { XIHE_TOKEN: 't' }, promptSecret: noPrompt },
  );
  assert.equal(noValue.exitCode, 2);
  assert.equal(noValue.error.code, 'INVALID_ARGUMENT');
});


test('task-34 drive: help usage advertises --principal (static drift gate)', async () => {
  const result = await runCommand(['help'], { env: {}, promptSecret: noPrompt });
  assert.equal(result.exitCode, 0);
  assert.match(result.data.help, /drive --workspace <wsId> \(--content <text> \| --content-file <path>\) \[--principal <agentPrincipalId>\]/);
});
