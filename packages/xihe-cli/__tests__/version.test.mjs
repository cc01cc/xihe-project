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


test('version reports the four module manifests and the development checkout label', async () => {
  const result = await runCommand(['version'], { env: {}, stdout: sink() });
  assert.equal(result.exitCode, 0);
  assert.equal(result.data.version, 'development checkout');
  assert.deepEqual(result.data.modules.map((module) => module.name), ['ui', 'cp', 'agent', 'runtime']);
  for (const module of result.data.modules) {
    assert.equal(typeof module.version, 'string', `${module.name} version`);
    assert.match(module.version, /^\d+\.\d+\.\d+/);
  }
});


test('version --check reuses the consistency check and passes on this checkout', async () => {
  const result = await runCommand(['version', '--check'], { env: {}, stdout: sink() });
  assert.equal(result.exitCode, 0);
  assert.equal(result.data.check.ok, true);
  assert.equal(result.data.check.failureCount, 0);
});


test('version reports missing and unparsable manifests per module', async (t) => {
  const root = fs.mkdtempSync(path.join(tmpdir(), 'xihe-version-partial-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  fs.mkdirSync(path.join(root, 'packages', 'ui'), { recursive: true });
  fs.writeFileSync(path.join(root, 'packages', 'ui', 'package.json'), '{"version":"9.9.9"}');

  const result = await runCommand(['version'], { env: {}, projectRoot: root, stdout: sink() });
  assert.equal(result.exitCode, 1);
  assert.equal(result.data.ok, false);
  assert.equal(result.data.modules.find((module) => module.name === 'ui').version, '9.9.9');
  assert.equal(result.data.modules.find((module) => module.name === 'agent').error.code, 'MANIFEST_MISSING');

  const check = await runCommand(['version', '--check'], { env: {}, projectRoot: root, stdout: sink() });
  assert.equal(check.exitCode, 1);
  assert.equal(check.data.check.ok, false);
  assert.ok(check.data.check.failures.length > 0);
});
