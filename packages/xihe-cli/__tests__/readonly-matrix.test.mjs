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


test('PLAN-0643 T5.3: five different read-only commands run concurrently against one CP', async (t) => {
  const cp = await startReadOnlyMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const results = await Promise.all(READ_ONLY_COMMANDS.map(([, argv]) => runReadOnly(argv, env)));

  assert.deepEqual(results.map((result) => result.exitCode), [0, 0, 0, 0, 0],
    JSON.stringify(results.map((result) => result.error)));
  assert.deepEqual(results.map((result) => result.data.kind),
    READ_ONLY_COMMANDS.map(([, , kind]) => kind));
  // Success faces: each command's `--json` data carries its documented discriminators.
  assert.equal(results[0].data.overall, 'healthy');
  assert.deepEqual(results[0].data.endpoints.status.body, { status: 'ok' });
  assert.deepEqual(results[1].data.providers, []);
  assert.deepEqual(results[2].data.permissions, ['instance:admin']);
  assert.deepEqual(results[3].data.sessions, []);
  assert.deepEqual(results[4].data.entries, { runMaxTurns: 5 });
  assert.equal(results[4].data.domain, 'agent-runtime');
  // Concurrency invariants: one converged login, and exactly one request per endpoint.
  assert.ok(cp.state.loginRequests <= 2,
    `concurrent first-login must converge (got ${cp.state.loginRequests})`);
  const counts = {};
  for (const hit of cp.state.hits) counts[hit] = (counts[hit] ?? 0) + 1;
  assert.deepEqual(counts, {
    'GET /api/v1/status': 1,
    'GET /api/v1/health': 1,
    'GET /api/v1/version': 1,
    'GET /api/v1/provider-catalog': 1,
    'GET /api/v1/me/permissions': 1,
    'GET /api/v1/sessions': 1,
    'GET /api/v1/config/agent-runtime': 1,
  });
  // Every tokened call reuses the converged bearer token; /health is permitAll (no header).
  const tokened = cp.state.hits
    .map((hit, index) => ({ hit, header: cp.state.authHeaders[index] }))
    .filter(({ hit }) => hit !== 'GET /api/v1/health');
  assert.equal(tokened.every(({ header }) => header === 'Bearer read-only-token'), true,
    JSON.stringify(tokened));
});


test('PLAN-0643 T5.3: the same five commands reject positional usage with exit 2 and send nothing', async (t) => {
  const cp = await startReadOnlyMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  // Warm the token first: `session list` logs in before it validates positionals, so a cold
  // cache would add a login POST; this asserts "no *business* request", not "no HTTP at all".
  const warm = await runReadOnly(['status', '--json'], env);
  assert.equal(warm.exitCode, 0, JSON.stringify(warm.error));
  const hitsBefore = cp.state.hits.length;

  const usageCases = [
    // `status` has no per-command usage face of its own: the status-style group drops a
    // stray sub-command silently (observed — a product gap to register, not a contract to
    // freeze). Its usage class is asserted through the shared global --base-url validator
    // (D5/V8), which fails closed before dispatch for every command.
    ['status --base-url not-a-url', ['--base-url', 'not-a-url', 'status', '--json'], 'INVALID_BASE_URL'],
    ['provider catalog extra', ['provider', 'catalog', 'extra', '--json'], 'INVALID_ARGUMENT'],
    ['me permissions extra', ['me', 'permissions', 'extra', '--json'], 'INVALID_ARGUMENT'],
    ['session list extra', ['session', 'list', 'extra', '--json'], 'INVALID_ARGUMENT'],
    ['config get without a domain', ['config', 'get', '--json'], 'INVALID_ARGUMENT'],
  ];
  const results = await Promise.all(usageCases.map(([, argv]) => runReadOnly(argv, env)));

  assert.deepEqual(results.map((result) => result.exitCode), [2, 2, 2, 2, 2],
    JSON.stringify(results.map((result) => result.error)));
  assert.deepEqual(results.map((result) => result.error.code),
    usageCases.map(([, , code]) => code));
  assert.equal(cp.state.hits.length, hitsBefore, 'a usage error must not reach the CP');
});


test('PLAN-0643 T5.3: a CP 403 maps to ACCESS_DENIED for four commands; status degrades', async (t) => {
  const cp = await startReadOnlyMock({ deny: true });
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const results = await Promise.all(READ_ONLY_COMMANDS.map(([, argv]) => runReadOnly(argv, env)));

  // `status` is a status-style command: partial failure is a `degraded` payload (exit 0),
  // never an error exit — the CLI must not hide which endpoint failed.
  assert.equal(results[0].exitCode, 0, JSON.stringify(results[0].error));
  assert.equal(results[0].data.overall, 'degraded');
  assert.equal(results[0].data.endpoints.status.status, 'failed');
  assert.equal(results[0].data.endpoints.status.code, 'ACCESS_DENIED');
  // The four plain read-only commands surface the 403 as a stable code without CP detail.
  for (const [index, [, , kind]] of READ_ONLY_COMMANDS.entries()) {
    if (index === 0) continue;
    assert.equal(results[index].exitCode, 1, `${kind}: ${JSON.stringify(results[index].data)}`);
    assert.equal(results[index].error.code, 'ACCESS_DENIED', kind);
    assert.equal(JSON.stringify(results[index]).includes(TEST_KEY), false,
      `${kind} must not echo the CP detail`);
  }
});


// ── BL-414: `xihe status <anything>` used to drop the stray token silently ──────
// The status-style group parsed the second token as a sub-command name, found nothing to
// dispatch for it, and answered success without a request. `models` already rejects a
// sub-command; `status` now does the same (usage error, exit 2, no CP call).
test('BL-414: status rejects a stray sub-command instead of dropping it silently', async (t) => {
  const cp = await startReadOnlyMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  // Regression guard: the normal face still succeeds after the new validation.
  const ok = await runReadOnly(['status', '--json'], env);
  assert.equal(ok.exitCode, 0, JSON.stringify(ok.error));
  assert.equal(ok.data.kind, 'status');
  const hitsBefore = cp.state.hits.length;
  const loginsBefore = cp.state.loginRequests;

  for (const argv of [['status', 'extra', '--json'], ['status', 'extra']]) {
    const result = await runReadOnly(argv, env);
    assert.equal(result.exitCode, 2, `${argv.join(' ')}: ${JSON.stringify(result.data)}`);
    assert.equal(result.error.code, 'INVALID_ARGUMENT');
    assert.equal(result.json, argv.includes('--json'),
      `${argv.join(' ')}: --json must still select the envelope`);
  }
  assert.equal(cp.state.hits.length, hitsBefore, 'a usage error must not reach the CP');
  assert.equal(cp.state.loginRequests, loginsBefore, 'a usage error must not log in');

  // `--json` keeps the frozen {ok:false,error} envelope end-to-end (spawned, offline: the
  // usage check runs before any login, so no CP is needed).
  const spawnedEnv = { ...process.env, XIHE_CLI_TOKEN_CACHE: 'off', XIHE_CP_PORT: '1' };
  delete spawnedEnv.XIHE_CP_URL;
  delete spawnedEnv.XIHE_CLI_TOKEN_FILE;
  const spawned = spawnSync(process.execPath, ['packages/xihe-cli/bin.mjs', 'status', 'extra', '--json'], {
    cwd: process.cwd(), env: spawnedEnv, encoding: 'utf8', timeout: 30_000, windowsHide: true,
  });
  assert.equal(spawned.status, 2, spawned.stderr);
  const envelope = JSON.parse(spawned.stdout);
  assert.deepEqual(Object.keys(envelope).sort(), ['error', 'ok']);
  assert.equal(envelope.ok, false);
  assert.equal(envelope.error.code, 'INVALID_ARGUMENT');
});
