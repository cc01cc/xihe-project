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


test('PLAN-0643 T4.6/V49: events tail drains a closing stream line-by-line and exits 0', async (t) => {
  const cp = await startEventsSseMock({
    frames: [
      { event: 'token', data: { text: 'hello' } },
      { event: 'run.completed', data: { runId: 'run-1' } },
    ],
    closeAfter: true,
  });
  t.after(() => cp.close());
  const output = collectStdoutStream();

  const result = await runCommand(['events', 'tail', 'session-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(), stdout: output.stream,
  });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'events-tail');
  assert.equal(result.data.events, 2, 'both SSE frames are delivered before the close');

  const lines = output.text().split('\n').filter(Boolean);
  assert.equal(lines.length, 2, 'each event is exactly one JSON line');
  assert.deepEqual(JSON.parse(lines[0]), { event: 'token', data: { text: 'hello' } });
  assert.deepEqual(JSON.parse(lines[1]), { event: 'run.completed', data: { runId: 'run-1' } });
});


test('PLAN-0643 T4.6/V49: events tail --follow exits 0 on Ctrl-C (injected signal)', async (t) => {
  const cp = await startEventsSseMock({
    frames: [{ event: 'token', data: { text: 'first' } }],
    closeAfter: false,
  });
  t.after(() => cp.close());
  const output = collectStdoutStream();
  const tailController = new AbortController();

  const pending = runCommand(['events', 'tail', 'session-1', '--follow', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(), stdout: output.stream,
    tailSignal: tailController.signal,
  });
  const gotFirst = await waitFor(() => output.text().includes('"event":"token"'));
  assert.equal(gotFirst, true, 'the first frame must arrive before the interrupt');
  tailController.abort();

  const result = await pending;
  assert.equal(result.exitCode, 0, 'SIGINT during follow is a clean exit 0');
  assert.equal(result.data.kind, 'events-tail');
  assert.equal(result.data.follow, true);
});


test('PLAN-0643 T4.6/V49: events tail passes --since as Last-Event-ID and 403 fails closed', async (t) => {
  const ok = await startEventsSseMock({
    frames: [{ event: 'token', data: { text: 'resumed' } }],
    closeAfter: true,
  });
  t.after(() => ok.close());
  const output = collectStdoutStream();
  const resumed = await runCommand(['events', 'tail', 'session-1', '--since', 'evt-41', '--json'], {
    env: ok.env, promptSecret: noPrompt, stderr: sink(), stdout: output.stream,
  });
  assert.equal(resumed.exitCode, 0, JSON.stringify(resumed.error));
  assert.equal(ok.state.lastSinceHeader, 'evt-41');
  assert.equal(ok.state.lastQuerySessionId, 'session-1');

  const denied = await startEventsSseMock({ status: 403 });
  t.after(() => denied.close());
  const failure = await runCommand(['events', 'tail', 'session-1', '--json'], {
    env: denied.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(failure.exitCode, 1);
  assert.equal(failure.error.code, 'SESSION_ACCESS_DENIED', 'the CP problem code passes through');
});


test('PLAN-0643 T4.6: events tail usage errors stay exit 2', async (t) => {
  const cp = await startEventsSseMock({ frames: [], closeAfter: true });
  t.after(() => cp.close());

  const missing = await runCommand(['events', 'tail', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(missing.exitCode, 2);
  assert.equal(missing.error.code, 'INVALID_ARGUMENT');

  const badTimeout = await runCommand(['events', 'tail', 'session-1', '--timeout', 'soon', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(badTimeout.exitCode, 2);
  assert.equal(badTimeout.error.code, 'INVALID_ARGUMENT');
});
