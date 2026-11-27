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


test('PLAN-0643 T4.1/V47: provider catalog and models return structured CP bodies', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const catalog = await runCommand(['provider', 'catalog', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(catalog.exitCode, 0, JSON.stringify(catalog.error));
  assert.equal(catalog.data.kind, 'provider-catalog');
  assert.equal(catalog.data.providers['xiaomi:mimo'].displayName, 'MiMo');

  const models = await runCommand(['models', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(models.exitCode, 0, JSON.stringify(models.error));
  assert.equal(models.data.kind, 'models');
  assert.equal(models.data.configRevision, 'rev-7');
  assert.deepEqual(models.data.providers['conn-1'].models, ['model-a', 'model-b']);
});


test('PLAN-0643 T4.1/V47: api-input-types list and me permissions return structured CP bodies', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const types = await runCommand(['api-input-types', 'list', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(types.exitCode, 0, JSON.stringify(types.error));
  assert.equal(types.data.kind, 'api-input-types');
  assert.equal(types.data.types[0].apiTypeId, 'openai-compat');

  const me = await runCommand(['me', 'permissions', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(me.exitCode, 0, JSON.stringify(me.error));
  assert.equal(me.data.kind, 'me-permissions');
  assert.equal(me.data.userId, 'user-1');
  assert.deepEqual(me.data.instanceCapabilities, ['chat.run', 'workspace.create']);
});


test('PLAN-0643 T4.1: models human face lists connections and model ids', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand(['models'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  const human = captureStdout(() => printResult(result));
  assert.match(human, /^models: 1 connection\(s\), configRevision=rev-7\n/);
  assert.match(human, /conn-1\s+xiaomi\s+ready\s+models=2\n/);
  assert.match(human, /xiaomi: model-a, model-b\n/);
});
