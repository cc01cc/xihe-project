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


test('PLAN-0643 T4.5/V48: scheduled-task create posts the session_wakeup cron body', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand([
    'scheduled-task', 'create', 'ws-1',
    '--kind', 'cron', '--cron-expr', '0 9 * * *',
    '--target', 'session_wakeup', '--session', 'session-9', '--prompt', 'morning brief', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'scheduled-task');
  assert.equal(result.data.task.id, 'task-1');

  const post = cp.hits('POST', '/api/v1/workspaces/ws-1/scheduled-tasks')[0];
  assert.equal(post.workspaceHeader, 'ws-1');
  assert.deepEqual(post.body, {
    triggerKind: 'cron', cronExpr: '0 9 * * *',
    targetKind: 'session_wakeup', targetSessionId: 'session-9', prompt: 'morning brief',
  });
});


test('PLAN-0643 T4.5/V48: scheduled-task create job_dispatch reads the payload file', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());
  const payloadFile = path.join(tmpdir(), `xh-payload-${Date.now()}-${Math.floor(Math.random() * 1e6)}.json`);
  fs.writeFileSync(payloadFile, JSON.stringify({ jobId: 'job-7', action: 'export' }));
  t.after(() => fs.rmSync(payloadFile, { force: true }));

  const result = await runCommand([
    'scheduled-task', 'create', 'ws-1',
    '--kind', 'delay_once', '--at', '2026-11-07T09:00:00Z', '--timezone', 'UTC',
    '--target', 'job_dispatch', '--payload-file', payloadFile, '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));

  const post = cp.hits('POST', '/api/v1/workspaces/ws-1/scheduled-tasks')[0];
  assert.deepEqual(post.body, {
    triggerKind: 'delay_once', at: '2026-11-07T09:00:00Z', timezone: 'UTC',
    targetKind: 'job_dispatch', payload: { jobId: 'job-7', action: 'export' },
  });
});


test('PLAN-0643 T4.5/V48: scheduled-task rerun/remove/postpone/delete hit the expected method+path', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());
  const base = '/api/v1/workspaces/ws-1/scheduled-tasks/task-1';

  const rerun = await runCommand(['scheduled-task', 'rerun', 'ws-1', 'task-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(rerun.exitCode, 0, JSON.stringify(rerun.error));
  assert.equal(rerun.data.kind, 'scheduled-task', 'rerun answers with the rescheduled task');

  const postpone = await runCommand([
    'scheduled-task', 'postpone', 'ws-1', 'task-1', '--at', '2026-11-08T00:00:00Z', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(postpone.exitCode, 0, JSON.stringify(postpone.error));

  const removed = await runCommand(['scheduled-task', 'remove', 'ws-1', 'task-1', '--yes', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(removed.exitCode, 0, JSON.stringify(removed.error));

  const deleted = await runCommand(['scheduled-task', 'delete', 'ws-1', 'task-1', '--yes', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(deleted.exitCode, 0, JSON.stringify(deleted.error));

  assert.equal(cp.hits('POST', `${base}/rerun`).length, 1);
  const postponeHit = cp.hits('POST', `${base}/postpone`)[0];
  assert.deepEqual(postponeHit.body, { at: '2026-11-08T00:00:00Z' });
  assert.equal(cp.hits('POST', `${base}/remove`).length, 1);
  assert.equal(cp.hits('DELETE', base).length, 1);
});


test('PLAN-0643 T4.5/V48: scheduled-task remove without --yes asks nothing and sends nothing', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const denied = await runCommand(['scheduled-task', 'remove', 'ws-1', 'task-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(denied.exitCode, 1);
  assert.equal(denied.error.code, 'CONFIRMATION_REQUIRED');
  assert.equal(cp.hits('POST', '/api/v1/workspaces/ws-1/scheduled-tasks/task-1/remove').length, 0);
});
