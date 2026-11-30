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


test('job output passes stream/offset/limit defaults and prints raw text', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const stdout = sink();
  const result = await runCommand(['job', 'output', 'ws-1', 'job-1'], { env: cp.env, promptSecret: noPrompt, stdout, stderr: sink() });
  assert.equal(result.exitCode, 0);
  const query = cp.state.queries[0].params;
  assert.equal(query.get('stream'), 'stdout');
  assert.equal(query.get('offset'), '0');
  assert.equal(query.get('limit'), '65536');
  assert.equal(result.data.text, 'line-1\nline-2\n');
  assert.equal(result.data.nextOffset, 5);
  const human = captureStdout(() => printResult(result));
  assert.equal(human, 'line-1\nline-2\n');
  const call = cp.state.headers.find((item) => item.pathname?.startsWith('/api/v1/workspaces/ws-1/jobs/'));
  assert.equal(call.workspaceId, 'ws-1');
});


test('job output forwards explicit pagination and rejects invalid arguments before requests', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const custom = await runCommand(['job', 'output', 'ws-1', 'job-1', '--stream', 'stderr', '--offset', '10', '--limit', '100', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
  });
  assert.equal(custom.exitCode, 0);
  assert.equal(cp.state.queries[0].params.get('stream'), 'stderr');
  assert.equal(cp.state.queries[0].params.get('offset'), '10');
  assert.equal(cp.state.queries[0].params.get('limit'), '100');
  assert.equal(custom.data.truncated, false);

  const badStream = await runCommand(['job', 'output', 'ws-1', 'job-1', '--stream', 'both'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(badStream.error.code, 'INVALID_ARGUMENT');
  const badOffset = await runCommand(['job', 'output', 'ws-1', 'job-1', '--offset', '-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(badOffset.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.queries.length, 1);
});


test('job output maps 409 JOB_OUTPUT_LOST with requestId without arbitrary detail', async (t) => {
  const cp = await startReadonlyMock({
    jobOutputResponse: {
      status: 409,
      body: { code: 'JOB_OUTPUT_LOST', requestId: 'req-lost-1', detail: TEST_KEY },
    },
  });
  t.after(cp.close);
  const result = await runCommand(['job', 'output', 'ws-1', 'job-1', '--json'], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'JOB_OUTPUT_LOST');
  assert.equal(result.error.details.requestId, 'req-lost-1');
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('job list and scheduled-task/audit argument validation fail without requests', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const noWs = await runCommand(['job', 'list'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(noWs.error.code, 'INVALID_ARGUMENT');
  const extraPos = await runCommand(['audit', 'list', 'ws-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(extraPos.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.headers.filter((call) => call.pathname !== '/api/v1/auth/login').length, 0);
});

// ─────────────────────────────────────────────────────────────────────────────
// PLAN-0574 M3: key writes (job cancel / checkpoint revert preview)
// ─────────────────────────────────────────────────────────────────────────────

test('job cancel passes through success and idempotent changed semantics', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const first = await runCommand(['job', 'cancel', 'ws-1', 'job-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(first.exitCode, 0);
  assert.equal(first.data.kind, 'job-cancel');
  assert.equal(first.data.changed, true);
  assert.equal(first.data.status, 'cancelled');
  const cancelCall = cp.state.headers.find((call) => call.pathname?.endsWith('/jobs/job-1/cancel'));
  assert.equal(cancelCall.method, 'POST');
  assert.equal(cancelCall.workspaceId, 'ws-1');
  assert.equal(cancelCall.body, null);
  const human = captureStdout(() => printResult(first));
  assert.equal(human, 'cancel: job-1 status=cancelled changed=true\n');
  const printedCancel = JSON.parse(captureStdout(() => printResult({ exitCode: 0, json: true, data: first.data })));
  assert.equal(printedCancel.ok, true);
  assert.equal(printedCancel.data.kind, 'job-cancel');
  assert.equal(printedCancel.data.changed, true);

  cp.state.headers = [];
  const idempotent = await startReadonlyMock({
    cancelResponse: { status: 200, body: { jobId: 'job-1', status: 'cancelled', changed: false } },
  });
  t.after(idempotent.close);
  const second = await runCommand(['job', 'cancel', 'ws-1', 'job-1', '--json'], { env: idempotent.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(second.exitCode, 0);
  assert.equal(second.data.changed, false);
});


test('job cancel maps 404 transparently and reports a lost 502 outcome without replay', async (t) => {
  const missing = await startReadonlyMock({
    cancelResponse: { status: 404, body: { code: 'JOB_ARCHIVE_NOT_FOUND', requestId: 'req-c-404', detail: TEST_KEY } },
  });
  t.after(missing.close);
  const notFound = await runCommand(['job', 'cancel', 'ws-1', 'job-1', '--json'], { env: missing.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(notFound.exitCode, 1);
  assert.equal(notFound.error.code, 'JOB_ARCHIVE_NOT_FOUND');
  assert.equal(notFound.error.details.requestId, 'req-c-404');
  assert.equal(JSON.stringify(notFound).includes(TEST_KEY), false);
  const printedNotFound = JSON.parse(captureStdout(() => printResult(notFound)));
  assert.equal(printedNotFound.ok, false);
  assert.equal(printedNotFound.error.code, 'JOB_ARCHIVE_NOT_FOUND');
  assert.equal(printedNotFound.error.details.requestId, 'req-c-404');

  const unconfirmed = await startReadonlyMock({
    cancelResponse: { status: 502, body: { code: 'JOB_CANCEL_UNCONFIRMED', requestId: 'req-c-502' } },
  });
  t.after(unconfirmed.close);
  const lost = await runCommand(['job', 'cancel', 'ws-1', 'job-1', '--json'], { env: unconfirmed.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(lost.exitCode, 1);
  assert.equal(lost.error.code, 'OPERATION_OUTCOME_UNKNOWN');
  assert.equal(lost.error.details.status, 502);
  assert.equal(unconfirmed.state.headers.filter((call) => call.pathname?.endsWith('/cancel')).length, 1);
});

test('job cancel and checkpoint preview reject contract-breaking 2xx responses explicitly', async (t) => {
  const emptyCancel = await startReadonlyMock({
    cancelResponse: { status: 200, body: {} },
  });
  t.after(emptyCancel.close);
  const empty = await runCommand(['job', 'cancel', 'ws-1', 'job-1', '--json'], { env: emptyCancel.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(empty.exitCode, 1);
  assert.equal(empty.error.code, 'CP_RESPONSE_INVALID');

  const noContent = await startReadonlyMock({
    cancelResponse: { status: 204, body: null },
  });
  t.after(noContent.close);
  const absent = await runCommand(['job', 'cancel', 'ws-1', 'job-1', '--json'], { env: noContent.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(absent.exitCode, 1);
  assert.equal(absent.error.code, 'CP_RESPONSE_INVALID');

  const partialPreview = await startReadonlyMock({
    previewResponse: { status: 200, body: { sliceRef: 'slice-1' } },
  });
  t.after(partialPreview.close);
  const broken = await runCommand(['checkpoint', 'preview-revert', 'ws-1', 'slice-1', '--json'], { env: partialPreview.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(broken.exitCode, 1);
  assert.equal(broken.error.code, 'CP_RESPONSE_INVALID');

  const preview204 = await startReadonlyMock({
    previewResponse: { status: 204, body: null },
  });
  t.after(preview204.close);
  const absentPreview = await runCommand(['checkpoint', 'preview-revert', 'ws-1', 'slice-1', '--json'], { env: preview204.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(absentPreview.exitCode, 1);
  assert.equal(absentPreview.error.code, 'CP_RESPONSE_INVALID');
});
