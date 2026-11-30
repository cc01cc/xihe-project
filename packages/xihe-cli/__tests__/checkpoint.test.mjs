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


test('checkpoint list merges retention and reports a retention failure as partial', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const ok = await runCommand(['checkpoint', 'list', 'ws-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(ok.exitCode, 0);
  assert.equal(ok.data.items.length, 1);
  assert.equal(ok.data.retention.retrieved, true);
  assert.equal(ok.data.retention.maxRuns, 20);

  const failing = await startReadonlyMock({ retentionStatus: 502 });
  t.after(failing.close);
  const partial = await runCommand(['checkpoint', 'list', 'ws-1', '--json'], { env: failing.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(partial.exitCode, 1);
  assert.equal(partial.data.items.length, 1);
  assert.equal(partial.data.retention.retrieved, false);
  assert.equal(partial.data.retention.code, 'RUNTIME_UNAVAILABLE');
  assert.equal(partial.data.partial, 'retention');
});


test('checkpoint preview-revert sends the strict sliceRef body and previews only', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const result = await runCommand(['checkpoint', 'preview-revert', 'ws-1', 'slice-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(result.exitCode, 0);
  assert.equal(result.data.kind, 'checkpoint-preview');
  assert.equal(result.data.sliceRef, 'slice-1');
  assert.equal(result.data.entries.length, 2);
  assert.equal(result.data.truncated, false);
  const previewCall = cp.state.headers.find((call) => call.pathname === '/api/v1/workspaces/ws-1/checkpoints/revert/preview');
  assert.equal(previewCall.method, 'POST');
  assert.equal(previewCall.workspaceId, 'ws-1');
  assert.deepEqual(previewCall.body, { sliceRef: 'slice-1' });
  const human = captureStdout(() => printResult(result));
  assert.equal(human, 'preview: slice-1 entries=2 truncated=false opaqueNestedRepos=0\n');
  const printedPreview = JSON.parse(captureStdout(() => printResult({ exitCode: 0, json: true, data: result.data })));
  assert.equal(printedPreview.ok, true);
  assert.equal(printedPreview.data.kind, 'checkpoint-preview');
  assert.deepEqual(printedPreview.data.entries, [{ path: 'a.txt' }, { path: 'b.txt' }]);
});


test('checkpoint preview-revert validates arguments locally and maps CP error codes', async (t) => {
  const cp = await startReadonlyMock();
  t.after(cp.close);
  const missing = await runCommand(['checkpoint', 'preview-revert', 'ws-1'], { env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink() });
  assert.equal(missing.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.headers.filter((call) => call.pathname?.includes('/revert/preview')).length, 0);

  const busy = await startReadonlyMock({
    previewResponse: { status: 409, body: { code: 'RUN_ACTIVE', requestId: 'req-p-409' } },
  });
  t.after(busy.close);
  const conflict = await runCommand(['checkpoint', 'preview-revert', 'ws-1', 'slice-1', '--json'], { env: busy.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(conflict.exitCode, 1);
  assert.equal(conflict.error.code, 'RUN_ACTIVE');
  assert.equal(conflict.error.details.requestId, 'req-p-409');
  const printedConflict = JSON.parse(captureStdout(() => printResult(conflict)));
  assert.equal(printedConflict.ok, false);
  assert.equal(printedConflict.error.code, 'RUN_ACTIVE');

  const invalid = await startReadonlyMock({
    previewResponse: { status: 400, body: { code: 'CHECKPOINT_INVALID_REQUEST', requestId: 'req-p-400' } },
  });
  t.after(invalid.close);
  const badRequest = await runCommand(['checkpoint', 'preview-revert', 'ws-1', 'slice-1', '--json'], { env: invalid.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(badRequest.error.code, 'CHECKPOINT_INVALID_REQUEST');
});
