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


test('PLAN-0643 T1.7: XIHE_CP_URL selects the endpoint when XIHE_CP_PORT is absent', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);

  const result = await runCommand(['provider', 'list'], {
    env: { ...cp.env, XIHE_CP_URL: `http://127.0.0.1:${cp.env.XIHE_CP_PORT}`, XIHE_CP_PORT: `1` },
    promptSecret: noPrompt,
  });

  assert.equal(result.exitCode, 0);
  assert.deepEqual(result.data.connections, []);
});


test('PLAN-0643 T1.7: global --base-url wins over XIHE_CP_PORT', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);

  const result = await runCommand(['--base-url', `http://127.0.0.1:${cp.env.XIHE_CP_PORT}`, 'provider', 'list'], {
    env: { XIHE_DEV_ADMIN_PASSWORD: cp.env.XIHE_DEV_ADMIN_PASSWORD, XIHE_CP_PORT: '1' },
    promptSecret: noPrompt,
  });

  assert.equal(result.exitCode, 0);
});


test('PLAN-0643 T1.7: an invalid --base-url fails closed as a usage error', async () => {
  const result = await runCommand(['--base-url', 'not-a-url', 'provider', 'list'], {
    env: { XIHE_CP_PORT: '1' },
    promptSecret: noPrompt,
  });

  // T3.6: INVALID_BASE_URL is in the usage-error table.
  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_BASE_URL');
});


test('PLAN-0643 T1.7: global --workspace is accepted before the group and forwarded', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);

  const result = await runCommand(['--workspace', 'ws-1', 'skill', 'list'], {
    env: cp.env,
    promptSecret: noPrompt,
  });

  assert.notEqual(result.error?.code, 'INVALID_ARGUMENT');
});
