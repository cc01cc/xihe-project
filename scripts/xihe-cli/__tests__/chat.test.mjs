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

test('session participants + chat send: contract shapes, code passthrough, and --as body', async () => {
  const state = { lastChatBody: null, lastAddBody: null, lastPatchBody: null };
  const view = (patch = {}) => ({
    participantId: 'part-1', principalKind: 'AGENT', principalId: 'p-1', role: 'MEMBER',
    orderIndex: 20, wakePolicy: 'MENTION', respondPolicy: 'WHEN_MENTIONED', source: 'workspace',
    disabledAt: null, readCursor: null, ...patch,
  });
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    if (url.pathname === '/api/v1/auth/login') { json(response, 200, { accessToken: 'p-token' }); return; }
    const listMatch = url.pathname.match(/^\/api\/v1\/sessions\/([^/]+)\/participants$/);
    if (listMatch && request.method === 'GET') {
      json(response, 200, { participants: [view({ role: 'PRIMARY', orderIndex: 10 }), view()] });
      return;
    }
    if (listMatch && request.method === 'POST') {
      const body = await requestBody(request);
      state.lastAddBody = body;
      if (body.principalId === 'p-dup') { json(response, 409, { code: 'PARTICIPANT_ALREADY_EXISTS', detail: 'exists' }); return; }
      if (body.role === 'PRIMARY') { json(response, 409, { code: 'PARTICIPANT_PRIMARY_EXISTS', detail: 'primary' }); return; }
      json(response, 201, view({ principalId: body.principalId, principalKind: body.principalKind, wakePolicy: body.wakePolicy ?? 'MENTION' }));
      return;
    }
    const oneMatch = url.pathname.match(/^\/api\/v1\/sessions\/([^/]+)\/participants\/([^/]+)$/);
    if (oneMatch && request.method === 'PATCH') {
      state.lastPatchBody = await requestBody(request);
      json(response, 200, view({ participantId: oneMatch[2], ...state.lastPatchBody }));
      return;
    }
    if (oneMatch && request.method === 'DELETE') {
      if (oneMatch[2] === 'part-primary') { json(response, 409, { code: 'PARTICIPANT_PRIMARY_IMMUTABLE', detail: 'immutable' }); return; }
      response.writeHead(204); response.end(); return;
    }
    if (url.pathname === '/api/v1/chat' && request.method === 'POST') {
      state.lastChatBody = await requestBody(request);
      if (state.lastChatBody.asParticipantId === 'part-forbidden') {
        json(response, 403, { code: 'PARTICIPANT_CAP_DENIED', detail: 'not your participant' }); return;
      }
      json(response, 202, { runId: 'run-1', status: 'accepted', sessionId: state.lastChatBody.sessionId });
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  const env = { XIHE_CP_PORT: String(port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD };
  const noPrompt = async () => { throw new Error('must not prompt'); };
  const run = (argv) => runCommand(argv, { env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  try {
    const list = await run(['session', 'participants', 'list', '--session', 's-1', '--json']);
    assert.equal(list.exitCode, 0, JSON.stringify(list.error));
    assert.equal(list.data.kind, 'session-participants');
    assert.equal(list.data.participants.length, 2);
    assert.equal(list.data.participants[0].role, 'PRIMARY');

    const add = await run(['session', 'participants', 'add', '--session', 's-1', '--principal', 'p-1',
      '--kind', 'agent', '--role', 'member', '--wake', 'all_messages', '--respond', 'always', '--json']);
    assert.equal(add.exitCode, 0, JSON.stringify(add.error));
    assert.equal(add.data.kind, 'session-participant');
    assert.deepEqual(state.lastAddBody, {
      principalKind: 'AGENT', principalId: 'p-1', role: 'MEMBER', wakePolicy: 'ALL_MESSAGES', respondPolicy: 'ALWAYS',
    });

    const duplicate = await run(['session', 'participants', 'add', '--session', 's-1', '--principal', 'p-dup', '--kind', 'AGENT', '--json']);
    assert.equal(duplicate.exitCode, 1);
    assert.equal(duplicate.error.code, 'PARTICIPANT_ALREADY_EXISTS');

    const primaryRemove = await run(['session', 'participants', 'remove', '--session', 's-1', '--participant', 'part-primary', '--json']);
    assert.equal(primaryRemove.exitCode, 1);
    assert.equal(primaryRemove.error.code, 'PARTICIPANT_PRIMARY_IMMUTABLE');

    const removed = await run(['session', 'participants', 'remove', '--session', 's-1', '--participant', 'part-1', '--json']);
    assert.equal(removed.exitCode, 0);
    assert.equal(removed.data.action, 'remove');

    const policy = await run(['session', 'participants', 'policy', '--session', 's-1', '--participant', 'part-1',
      '--wake', 'MENTION', '--respond', 'MUTED', '--json']);
    assert.equal(policy.exitCode, 0);
    // 0624 M5: 切回普通 wake 时显式清 wake_config（null = 显式清除）。
    assert.deepEqual(state.lastPatchBody, { wakePolicy: 'MENTION', respondPolicy: 'MUTED', wakeConfig: null });

    const emptyPolicy = await run(['session', 'participants', 'policy', '--session', 's-1', '--participant', 'part-1', '--json']);
    assert.equal(emptyPolicy.exitCode, 2);
    assert.equal(emptyPolicy.error.code, 'INVALID_ARGUMENT');

    const badKind = await run(['session', 'participants', 'add', '--session', 's-1', '--principal', 'p-1', '--kind', 'ROBOT', '--json']);
    assert.equal(badKind.exitCode, 2);
    assert.equal(badKind.error.code, 'INVALID_ARGUMENT');

    const missingSession = await run(['session', 'participants', 'list', '--json']);
    assert.equal(missingSession.exitCode, 2);

    const sent = await run(['chat', 'send', '--session', 's-1', '--branch', 'b-1', '--content', 'hello', '--as', 'part-1', '--json']);
    assert.equal(sent.exitCode, 0, JSON.stringify(sent.error));
    assert.equal(sent.data.kind, 'chat-sent');
    assert.equal(sent.data.runId, 'run-1');
    assert.equal(state.lastChatBody.asParticipantId, 'part-1');

    const forbidden = await run(['chat', 'send', '--session', 's-1', '--branch', 'b-1', '--content', 'hi', '--as', 'part-forbidden', '--json']);
    assert.equal(forbidden.exitCode, 1);
    assert.equal(forbidden.error.code, 'PARTICIPANT_CAP_DENIED');

    // PLAN-0624 M5: wake=SCHEDULE + wake_config（V94）
    const schedule = await run(['session', 'participants', 'policy', '--session', 's-1', '--participant', 'part-1',
      '--wake', 'SCHEDULE', '--interval', '30', '--jitter', '5', '--max-concurrent', '2', '--json']);
    assert.equal(schedule.exitCode, 0, JSON.stringify(schedule.error));
    assert.deepEqual(state.lastPatchBody, {
      wakePolicy: 'SCHEDULE',
      wakeConfig: { intervalSeconds: 30, jitterSeconds: 5, maxConcurrent: 2 },
    });

    const scheduleMin = await run(['session', 'participants', 'policy', '--session', 's-1', '--participant', 'part-1',
      '--wake', 'schedule', '--interval', '60', '--json']);
    assert.equal(scheduleMin.exitCode, 0);
    assert.deepEqual(state.lastPatchBody, { wakePolicy: 'SCHEDULE', wakeConfig: { intervalSeconds: 60 } });

    const scheduleNoInterval = await run(['session', 'participants', 'policy', '--session', 's-1',
      '--participant', 'part-1', '--wake', 'SCHEDULE', '--json']);
    assert.equal(scheduleNoInterval.exitCode, 2);
    assert.equal(scheduleNoInterval.error.code, 'INVALID_ARGUMENT');

    const backToMention = await run(['session', 'participants', 'policy', '--session', 's-1',
      '--participant', 'part-1', '--wake', 'MENTION', '--json']);
    assert.equal(backToMention.exitCode, 0);
    assert.deepEqual(state.lastPatchBody, { wakePolicy: 'MENTION', wakeConfig: null });

    const intervalWithoutSchedule = await run(['session', 'participants', 'policy', '--session', 's-1',
      '--participant', 'part-1', '--respond', 'ALWAYS', '--interval', '10', '--json']);
    assert.equal(intervalWithoutSchedule.exitCode, 2);

    const badInterval = await run(['session', 'participants', 'policy', '--session', 's-1',
      '--participant', 'part-1', '--wake', 'SCHEDULE', '--interval', '0', '--json']);
    assert.equal(badInterval.exitCode, 2);
    const noContent = await run(['chat', 'send', '--session', 's-1', '--branch', 'b-1', '--content', ' ', '--json']);
    assert.equal(noContent.exitCode, 2);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});


test('PLAN-0643 T3.1/V44: chat run reports the CP run status (--json carries status)', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const result = await runCommand(['chat', 'run', 'run-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'chat-run');
  assert.equal(result.data.runId, 'run-1');
  assert.equal(result.data.status, 'running');
});


test('PLAN-0643 T3.1: --attempts/--trace attach the side reads', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const result = await runCommand(['chat', 'run', 'run-1', '--attempts', '--trace', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.deepEqual(result.data.attempts, [{ attempt: 1, httpStatus: 200 }]);
  assert.deepEqual(result.data.trace, { steps: ['cp', 'agent'] });
});


test('PLAN-0643 T3.2/V44: chat cancel is idempotent (a second call still succeeds)', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const first = await runCommand(['chat', 'cancel', 'run-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  const second = await runCommand(['chat', 'cancel', 'run-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(first.exitCode, 0, JSON.stringify(first.error));
  assert.equal(first.data.status, 'cancel_accepted');
  assert.equal(second.exitCode, 0, JSON.stringify(second.error));
  assert.equal(second.data.status, 'cancel_accepted');
  assert.deepEqual(cp.state.lastCancelBody, undefined, 'no reason flag means no request body');
});


test('PLAN-0643 T3.3/V44: chat approvals outputs the pending array', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const result = await runCommand(['chat', 'approvals', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'chat-approvals');
  assert.equal(result.data.items.length, 1);
  assert.equal(result.data.items[0].count, 2);
});


test('PLAN-0643 T3.3: chat approve/reject POST the decision body', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const approved = await runCommand(['chat', 'approve', 'req-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(approved.exitCode, 0, JSON.stringify(approved.error));
  assert.deepEqual(cp.state.lastDecisionBody, { decision: 'once' });

  const rejected = await runCommand(['chat', 'reject', 'req-1', '--feedback', 'no thanks', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(rejected.exitCode, 0, JSON.stringify(rejected.error));
  assert.deepEqual(cp.state.lastDecisionBody, { decision: 'reject', feedback: 'no thanks' });
});


test('PLAN-0643 V45: chat send carries an Idempotency-Key; an explicit key is reused', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const base = ['chat', 'send', '--session', 'session-1', '--branch', 'branch-1', '--content', 'hello'];
  const generated = await Promise.all([
    runCommand([...base, '--json'], { env: cp.env, promptSecret: noPrompt, stderr: sink() }),
    runCommand([...base, '--json'], { env: cp.env, promptSecret: noPrompt, stderr: sink() }),
  ]);
  const explicit = await Promise.all([
    runCommand([...base, '--idempotency-key', 'fixed-key-1', '--json'], { env: cp.env, promptSecret: noPrompt, stderr: sink() }),
    runCommand([...base, '--idempotency-key', 'fixed-key-1', '--json'], { env: cp.env, promptSecret: noPrompt, stderr: sink() }),
  ]);

  assert.equal(generated.every((r) => r.exitCode === 0), true, JSON.stringify(generated.map((r) => r.error)));
  assert.equal(explicit.every((r) => r.exitCode === 0), true, JSON.stringify(explicit.map((r) => r.error)));
  const keys = cp.state.chatIdempotencyKeys;
  assert.equal(keys.length, 4);
  assert.match(keys[0], UUID_RE, 'a missing flag must still generate a UUID key');
  assert.match(keys[1], UUID_RE);
  assert.notEqual(keys[0], keys[1], 'each invocation without a flag generates a fresh key');
  assert.equal(keys[2], 'fixed-key-1');
  assert.equal(keys[3], 'fixed-key-1');
});


test('PLAN-0643 V46/V10: session list/get/export hit their endpoints; --workspace injects the header', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const list = await runCommand(['session', 'list', '--workspace', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(list.exitCode, 0, JSON.stringify(list.error));
  assert.equal(cp.state.lastWorkspaceHeader, 'ws-1', 'V10: the list request carries x-workspace-id');
  assert.equal(list.data.sessions[0].id, 'session-1');

  const got = await runCommand(['session', 'get', 'session-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(got.exitCode, 0, JSON.stringify(got.error));
  assert.equal(got.data.session.title, 'Demo');

  const exported = await runCommand(['session', 'export', 'session-1', '--branch', 'branch-9', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(exported.exitCode, 0, JSON.stringify(exported.error));
  assert.equal(cp.state.lastExportQuery, 'branch-9', 'export hits /export?branchId=...');
  assert.match(exported.data.markdown, /^# Session export/, 'export output is Markdown');
});


test('PLAN-0643 V46: session export prints the Markdown document (human output)', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  // The real-process shape cannot run inside the DSH sandbox (child HTTP data
  // plane is swallowed), so the human face is asserted through printResult —
  // the same function main() invokes.
  const result = await runCommand(['session', 'export', 'session-1', '--branch', 'branch-1'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  const human = captureStdout(() => printResult(result));
  assert.match(human, /^# Session export\n/, 'the human output is the Markdown document');
  assert.ok(human.endsWith('hello from the fake CP export surface.\n'), 'a missing trailing newline is restored');
});


test('PLAN-0643 V12: conflicting --workspace and XIHE_WORKSPACE_ID exit 2; agreeing values pass', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const conflict = await runCommand(['--workspace', 'ws-b', 'session', 'list', '--json'], {
    env: { ...cp.env, XIHE_WORKSPACE_ID: 'ws-a' }, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(conflict.exitCode, 2, JSON.stringify(conflict.error));
  assert.equal(conflict.error.code, 'INVALID_ARGUMENT');
  assert.match(conflict.error.message, /provide only one of them/);

  const trailing = await runCommand(['session', 'list', '--workspace', 'ws-9'], {
    env: { ...cp.env, XIHE_WORKSPACE_ID: 'ws-a' }, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(trailing.exitCode, 2, JSON.stringify(trailing.error));
  assert.match(trailing.error.message, /provide only one of them/, 'trailing flag form hits the same guard');

  const agreeing = await runCommand(['--workspace', 'ws-a', 'session', 'list', '--json'], {
    env: { ...cp.env, XIHE_WORKSPACE_ID: 'ws-a' }, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(agreeing.exitCode, 0, JSON.stringify(agreeing.error));
});


test('PLAN-0643 T3.5/V12b: XIHE_WORKSPACE_ID alone injects the header via the fetch wrapper', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const result = await runCommand(['session', 'list', '--json'], {
    env: { ...cp.env, XIHE_WORKSPACE_ID: 'ws-env' }, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(cp.state.lastWorkspaceHeader, 'ws-env', 'the env value reaches the sessions read');
});


test('PLAN-0643 M6-2: unknown chat/session subcommands are usage errors', async (t) => {
  const cp = await startChatSessionMock();
  t.after(() => cp.close());

  const chatBogus = await runCommand(['chat', 'bogus'], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(chatBogus.exitCode, 2, JSON.stringify(chatBogus.error));
  assert.equal(chatBogus.error.code, 'INVALID_ARGUMENT');

  const sessionBogus = await runCommand(['session', 'bogus'], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(sessionBogus.exitCode, 2, JSON.stringify(sessionBogus.error));

  const missingRunId = await runCommand(['chat', 'run'], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(missingRunId.exitCode, 2, JSON.stringify(missingRunId.error));

  const missingBranch = await runCommand(['session', 'export', 'session-1'], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(missingBranch.exitCode, 2, JSON.stringify(missingBranch.error));
});
