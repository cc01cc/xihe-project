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


test('status aggregates all three endpoints and reports healthy', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const result = await runCommand(['status'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(result.exitCode, 0);
  assert.equal(result.data.overall, 'healthy');
  assert.equal(result.data.endpoints.status.status, 'ok');
  assert.equal(result.data.endpoints.health.status, 'ok');
  assert.equal(result.data.endpoints.version.status, 'ok');
  const human = captureStdout(() => printResult(result));
  assert.match(human, /^STATUS: healthy \| status=ok health=ok version=ok\n$/);
});


test('status keeps a failed endpoint visible and reports degraded instead of healthy', async (t) => {
  const cp = await startReadonlyMock({ versionStatus: 503 });
  t.after(cp.close);
  const result = await runCommand(['status'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(result.exitCode, 0);
  assert.equal(result.data.overall, 'degraded');
  assert.equal(result.data.endpoints.version.status, 'failed');
  assert.equal(result.data.endpoints.status.status, 'ok');
  assert.equal(result.data.endpoints.health.status, 'ok');
});


test('workspace list and get use the same source with workspace headers only where scoped', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const list = await runCommand(['workspace', 'list'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(list.exitCode, 0);
  assert.equal(list.data.items.length, 1);
  const listCall = cp.state.headers.find((call) => call.pathname === '/api/v1/workspaces');
  assert.equal(listCall.workspaceId, null);

  const got = await runCommand(['workspace', 'get', 'ws-1', '--json'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(got.exitCode, 0);
  assert.equal(got.data.workspace.id, 'ws-1');
  assert.equal(got.data.environment.retrieved, true);
  assert.equal(got.data.environment.executionMode, 'docker');
  for (const path of ['/api/v1/workspaces/ws-1', '/api/v1/workspaces/ws-1/environment']) {
    const call = cp.state.headers.find((item) => item.pathname === path);
    assert.equal(call.workspaceId, 'ws-1');
  }
});


test('workspace get surfaces an environment failure instead of dropping it', async (t) => {
  const cp = await startReadonlyMock({ environmentStatus: 502 });
  t.after(cp.close);
  const result = await runCommand(['workspace', 'get', 'ws-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(result.exitCode, 1);
  assert.equal(result.data.workspace.id, 'ws-1');
  assert.equal(result.data.environment.retrieved, false);
  assert.equal(result.data.environment.code, 'RUNTIME_UNAVAILABLE');
  assert.equal(result.data.partial, 'environment');
});


test('scheduled-task and audit lists forward page/size/type filters', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const scheduled = await runCommand(['scheduled-task', 'list', 'ws-1', '--page', '2', '--size', '50', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
  });
  assert.equal(scheduled.exitCode, 0);
  assert.equal(scheduled.data.items.length, 1);
  const scheduledQuery = cp.state.queries.find((item) => item.pathname === '/api/v1/workspaces/ws-1/scheduled-tasks').params;
  assert.equal(scheduledQuery.get('page'), '2');
  assert.equal(scheduledQuery.get('size'), '50');

  const audit = await runCommand(['audit', 'list', '--type', 'config.export', '--page', '1', '--size', '10'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(audit.exitCode, 0);
  const auditQuery = cp.state.queries.find((item) => item.pathname === '/api/v1/audit/entries').params;
  assert.equal(auditQuery.get('type'), 'config.export');
  assert.equal(auditQuery.get('page'), '1');
  assert.equal(auditQuery.get('size'), '10');
  assert.equal(audit.data.entries[0].type, 'config.export');
});

test('the --json envelope and human output stay consistent across read-only commands', async (t) => {
  const ro = await startReadonlyMock();
  const ex = await startExportMock();
  t.after(() => Promise.all([ro.close(), ex.close()]));
  const cases = [
    { args: ['status'], env: ro.env, kind: 'status' },
    { args: ['workspace', 'list'], env: ro.env, kind: 'workspace-list' },
    { args: ['workspace', 'get', 'ws-1'], env: ro.env, kind: 'workspace' },
    { args: ['job', 'list', 'ws-1'], env: ro.env, kind: 'job-list' },
    { args: ['job', 'output', 'ws-1', 'job-1'], env: ro.env, kind: 'job-output' },
    { args: ['checkpoint', 'list', 'ws-1'], env: ro.env, kind: 'checkpoint-list' },
    { args: ['scheduled-task', 'list', 'ws-1'], env: ro.env, kind: 'scheduled-task-list' },
    { args: ['audit', 'list'], env: ro.env, kind: 'audit-list' },
    { args: ['config', 'export'], env: ex.env, kind: null, check: (data) => typeof data.content === 'string' },
    { args: ['version'], env: {}, kind: null, check: (data) => data.version === 'development checkout' },
  ];
  for (const { args, env, kind, check } of cases) {
    const result = await runCommand([...args, '--json'], { env, promptSecret: noPrompt, stderr: sink() });
    assert.equal(result.exitCode, 0, args.join(' '));
    const printed = JSON.parse(captureStdout(() => printResult(result)));
    assert.equal(printed.ok, true, args.join(' '));
    assert.equal(typeof printed.data, 'object', args.join(' '));
    if (kind) assert.equal(printed.data.kind, kind, args.join(' '));
    if (check) assert.equal(check(printed.data), true, args.join(' '));
  }

  const human = await runCommand(['status'], { env: ro.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  const humanText = captureStdout(() => printResult(human));
  assert.match(humanText, /^STATUS: /);
  assert.throws(() => JSON.parse(humanText), SyntaxError);

  const failing = await runCommand(['status', '--json'], {
    env: { XIHE_CP_PORT: '1', XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    promptSecret: noPrompt,
    stderr: sink(),
  });
  assert.notEqual(failing.exitCode, 0);
  const failingPrinted = JSON.parse(captureStdout(() => printResult(failing)));
  assert.equal(failingPrinted.ok, false);
  assert.equal(typeof failingPrinted.error.code, 'string');
  assert.equal(typeof failingPrinted.error.message, 'string');
});
