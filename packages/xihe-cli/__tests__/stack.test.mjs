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

// ─────────────────────────────────────────────────────────────────────────────
// PLAN-0574 M4: launcher --set bootstrap overrides (stack-run + lib/stack-set)
// ─────────────────────────────────────────────────────────────────────────────

test('stack --set parses allowed keys, normalizes ports, and injects over the derived env', () => {
  const parsed = parseStackSetArgs({
    args: ['--stack', '2', '--set', 'XIHE_CP_PORT=12699', '--stack=2'],
    target: 'cp',
    env: {},
  });
  assert.deepEqual(parsed.values, { XIHE_CP_PORT: '12699' });
  assert.deepEqual(parsed.warnings, []);

  const agentParsed = parseStackSetArgs({
    args: ['--set=XIHE_AGENT_PORT=080'],
    target: 'agent',
    env: {},
  });
  assert.deepEqual(agentParsed.values, { XIHE_AGENT_PORT: '80' });

  const base = { XIHE_CP_PORT: '12631', PATH: 'keep' };
  applySetToEnv(base, { XIHE_CP_PORT: '12699' });
  assert.equal(base.XIHE_CP_PORT, '12699');
  assert.equal(base.PATH, 'keep');
});


test('stack --set rejects unknown keys, duplicates, and invalid values without echoing them', () => {
  const sentinel = 'SHOULD_NOT_ECHO_9f2';
  const expectReject = (args, target, message) => {
    assert.throws(() => parseStackSetArgs({ args, target, env: {} }), (error) => {
      assert.match(error.message, message);
      assert.equal(error.message.includes(sentinel), false);
      return true;
    });
  };

  expectReject(['--set', 'XIHE_DEV_ADMIN_PASSWORD=1'], 'cp', /not on the bootstrap allowlist/);
  expectReject([`--set=XIHE_CP_PORT=${sentinel}`], 'cp', /decimal ASCII integer/);
  expectReject(['--set', 'XIHE_CP_PORT=12699', '--set=XIHE_CP_PORT=12700'], 'cp', /more than once/);
  for (const bad of ['', ' 80', '80 ', '+80', '-1', 'abc', '0', '65536', '123456', '12 34']) {
    expectReject(['--set', `XIHE_CP_PORT=${bad}`], 'cp', /(decimal ASCII integer|out of range|requires a decimal port)/);
  }
  expectReject(['--set'], 'cp', /requires KEY=VALUE/);
  expectReject(['--set', 'NOVALUE'], 'cp', /requires KEY=VALUE/);
});


test('stack --set only injects into targets that consume the key (listening or connection side)', () => {
  // Connection-side consumption is allowed by the design port matrix.
  assert.deepEqual(
    parseStackSetArgs({ args: ['--set', 'XIHE_CP_PORT=12699'], target: 'agent', env: {}, userEnv: {} }).values,
    { XIHE_CP_PORT: '12699' },
  );
  assert.deepEqual(
    parseStackSetArgs({ args: ['--set', 'XIHE_AGENT_PORT=12698'], target: 'cp', env: {}, userEnv: {} }).values,
    { XIHE_AGENT_PORT: '12698' },
  );
  assert.deepEqual(
    parseStackSetArgs({ args: ['--set', 'XIHE_RUNTIME_PORT=13000'], target: 'cp', env: {}, userEnv: {} }).values,
    { XIHE_RUNTIME_PORT: '13000' },
  );
  // Targets with no listening or connection-side consumption are refused.
  assert.throws(
    () => parseStackSetArgs({ args: ['--set', 'XIHE_AGENT_PORT=12698'], target: 'runtime', env: {}, userEnv: {} }),
    /not consumed by target "runtime"/,
  );
  for (const target of ['pg', 'ui', 'watch', 'dev-host', 'env-json', 'slots-json']) {
    assert.throws(
      () => parseStackSetArgs({ args: ['--set', 'XIHE_CP_PORT=12699'], target, env: {}, userEnv: {} }),
      new RegExp(`not consumed by target "${target}"`),
    );
  }
  const empty = parseStackSetArgs({ args: ['--stack', '2'], target: 'ui', env: {}, userEnv: {} });
  assert.deepEqual(empty.values, {});
  assert.deepEqual(empty.warnings, []);
  assert.deepEqual(empty.urlSyncs, []);
});


test('stack --set re-points launcher-derived connection URLs and keeps user-provided ones', () => {
  // Derived URLs (absent from the user env) follow the new port, path preserved.
  const derived = parseStackSetArgs({
    args: ['--set', 'XIHE_AGENT_PORT=12698'],
    target: 'cp',
    env: { XIHE_AGENT_URL: 'http://localhost:12632/internal/v1/agent/chat' },
    userEnv: {},
  });
  assert.deepEqual(derived.urlSyncs, [
    { key: 'XIHE_AGENT_URL', value: 'http://localhost:12698/internal/v1/agent/chat' },
  ]);
  assert.deepEqual(derived.warnings, []);

  const runtimeDerived = parseStackSetArgs({
    args: ['--set', 'XIHE_RUNTIME_PORT=13000'],
    target: 'cp',
    env: { XIHE_RUNTIME_URL: 'http://localhost:12633' },
    userEnv: {},
  });
  assert.deepEqual(runtimeDerived.urlSyncs, [{ key: 'XIHE_RUNTIME_URL', value: 'http://localhost:13000' }]);

  const cpDerived = parseStackSetArgs({
    args: ['--set', 'XIHE_CP_PORT=12699'],
    target: 'agent',
    env: {
      XIHE_CP_URL: 'http://localhost:12631',
      XIHE_CP_BASE_URL: 'http://localhost:12631',
      XIHE_AGENT_URL: 'http://localhost:12632/internal/v1/agent/chat',
    },
    userEnv: {},
  });
  assert.deepEqual(cpDerived.urlSyncs, [
    { key: 'XIHE_CP_URL', value: 'http://localhost:12699' },
    { key: 'XIHE_CP_BASE_URL', value: 'http://localhost:12699' },
  ]);

  // User-provided URLs are kept and produce warnings instead of syncs.
  const explicit = parseStackSetArgs({
    args: ['--set', 'XIHE_CP_PORT=12699'],
    target: 'agent',
    env: { XIHE_CP_URL: 'http://127.0.0.1:12345', XIHE_CP_BASE_URL: 'http://localhost:12631' },
    userEnv: { XIHE_CP_URL: 'http://127.0.0.1:12345' },
  });
  assert.deepEqual(explicit.urlSyncs, [{ key: 'XIHE_CP_BASE_URL', value: 'http://localhost:12699' }]);
  assert.equal(explicit.warnings.length, 1);
  assert.match(explicit.warnings[0], /XIHE_CP_URL is set explicitly/);

  const explicitAgent = parseStackSetArgs({
    args: ['--set', 'XIHE_AGENT_PORT=12698'],
    target: 'cp',
    env: { XIHE_AGENT_URL: 'http://localhost:12632/internal/v1/agent/chat', XIHE_AGENT_BASE_URL: 'http://localhost:1' },
    userEnv: { XIHE_AGENT_URL: 'http://localhost:12632/internal/v1/agent/chat', XIHE_AGENT_BASE_URL: 'http://localhost:1' },
  });
  assert.deepEqual(explicitAgent.urlSyncs, []);
  assert.equal(explicitAgent.warnings.length, 2);
  assert.match(explicitAgent.warnings[0], /XIHE_AGENT_URL is set explicitly/);
  assert.match(explicitAgent.warnings[1], /XIHE_AGENT_BASE_URL is set explicitly/);

  // XIHE_AGENT_BASE_URL is never launcher-derived; when only the user sets it,
  // the port override must warn about the silent break instead of rewriting it.
  const explicitBaseOnly = parseStackSetArgs({
    args: ['--set', 'XIHE_AGENT_PORT=12698'],
    target: 'cp',
    env: { XIHE_AGENT_URL: 'http://localhost:12632/internal/v1/agent/chat', XIHE_AGENT_BASE_URL: 'http://localhost:1' },
    userEnv: { XIHE_AGENT_BASE_URL: 'http://localhost:1' },
  });
  assert.deepEqual(explicitBaseOnly.urlSyncs, [{ key: 'XIHE_AGENT_URL', value: 'http://localhost:12698/internal/v1/agent/chat' }]);
  assert.equal(explicitBaseOnly.warnings.length, 1);
  assert.match(explicitBaseOnly.warnings[0], /XIHE_AGENT_BASE_URL is set explicitly/);
});


test('applyUrlSyncToEnv rewrites only the computed derived URLs', () => {
  const env = { XIHE_AGENT_URL: 'http://localhost:12632/internal/v1/agent/chat', OTHER: 'x' };
  applyUrlSyncToEnv(env, [{ key: 'XIHE_AGENT_URL', value: 'http://localhost:12698/internal/v1/agent/chat' }]);
  assert.equal(env.XIHE_AGENT_URL, 'http://localhost:12698/internal/v1/agent/chat');
  assert.equal(env.OTHER, 'x');
});


test('stack-run refuses --set misuses before launching any process', () => {
  // task-1396: this file moved from scripts/ into scripts/xihe-cli/__tests__/.
  const workdir = path.resolve(import.meta.dirname ?? '.', '../../..');
  const run = (args) => spawnSync(process.execPath, ['packages/xhkit/src/stack-run.mts', ...args], {
    cwd: workdir,
    encoding: 'utf8',
    timeout: 30000,
    windowsHide: true,
  });
  const invalid = run(['cp', '--set', 'XIHE_CP_PORT=abc']);
  assert.equal(invalid.status, 2);
  assert.match(invalid.stderr ?? '', /decimal ASCII integer/);
  assert.equal((invalid.stderr ?? '').includes('abc'), false);

  const wrongTarget = run(['ui', '--set', 'XIHE_CP_PORT=12699']);
  assert.equal(wrongTarget.status, 2);
  assert.match(wrongTarget.stderr ?? '', /not consumed by target "ui"/);

  // Argument-order combinations: --stack (space and inline forms) before and
  // after --set must not affect validation, and nothing is ever launched.
  const stackThenSet = run(['cp', '--stack', '2', '--set', 'XIHE_CP_PORT=abc']);
  assert.equal(stackThenSet.status, 2);
  assert.match(stackThenSet.stderr ?? '', /decimal ASCII integer/);

  const inlineStackThenSet = run(['agent', '--stack=2', '--set', 'XIHE_CP_PORT=abc']);
  assert.equal(inlineStackThenSet.status, 2);
  assert.match(inlineStackThenSet.stderr ?? '', /decimal ASCII integer/);

  const setThenStack = run(['agent', '--set', 'XIHE_CP_PORT=abc', '--stack', '2']);
  assert.equal(setThenStack.status, 2);
  assert.match(setThenStack.stderr ?? '', /decimal ASCII integer/);

  const unconsumed = run(['runtime', '--stack', '2', '--set', 'XIHE_AGENT_PORT=13000']);
  assert.equal(unconsumed.status, 2);
  assert.match(unconsumed.stderr ?? '', /not consumed by target "runtime"/);
});
