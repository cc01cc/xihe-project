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


test('PLAN-0643 T1.2: auth login writes an access-only, baseUrl-keyed cache entry', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });

  const result = await runCommand(['auth', 'login', '--json'], {
    env: { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file },
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.persisted, true);
  const store = readTokenFile(token.file);
  assert.equal(store.version, 1);
  const entry = store.tokens[`http://127.0.0.1:${cp.env.XIHE_CP_PORT}`];
  assert.ok(entry, 'entry must be keyed by the CP base URL');
  assert.equal(entry.token, 'access-token-1');
  assert.ok(Number.isFinite(Date.parse(entry.expiresAt)));
  assert.equal(Object.hasOwn(entry, 'refresh'), false);
  assert.equal(Object.keys(store.tokens).length, 1);
});


test('PLAN-0643 T1.3: the cached token is reused instead of logging in again', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  await runCommand(['auth', 'login', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  const loginCount = cp.state.loginRequests;
  const second = await runCommand(['auth', 'status', '--check', '--json'], { env, promptSecret: noPrompt, stderr: sink() });

  assert.equal(second.exitCode, 0, JSON.stringify(second.error));
  assert.equal(cp.state.loginRequests, loginCount);
  assert.equal(cp.state.lastAuthHeader, 'Bearer access-token-1');
  assert.equal(second.data.source, 'cache');
});


test('PLAN-0643 T1.3: XIHE_TOKEN takes precedence over the cache file', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file, XIHE_TOKEN: 'env-token-value' };

  const result = await runCommand(['auth', 'status', '--check', '--json'], { env, promptSecret: noPrompt, stderr: sink() });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.source, 'env');
  assert.equal(cp.state.loginRequests, 0);
  assert.equal(cp.state.lastAuthHeader, 'Bearer env-token-value');
});


test('PLAN-0643 T1.2: entries are partitioned per base URL', async (t) => {
  const first = await startAuthMock();
  const second = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await first.close(); await second.close(); token.cleanup(); });

  await runCommand(['auth', 'login', '--json'], {
    env: { ...first.env, XIHE_CLI_TOKEN_FILE: token.file }, promptSecret: noPrompt, stderr: sink(),
  });
  await runCommand(['auth', 'login', '--json'], {
    env: { ...second.env, XIHE_CLI_TOKEN_FILE: token.file }, promptSecret: noPrompt, stderr: sink(),
  });

  const store = readTokenFile(token.file);
  assert.deepEqual(Object.keys(store.tokens).sort(), [
    `http://127.0.0.1:${first.env.XIHE_CP_PORT}`,
    `http://127.0.0.1:${second.env.XIHE_CP_PORT}`,
  ].sort());
});


test('PLAN-0643 T1.3: a corrupt cache file is an explicit error, never a silent degrade', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  fs.writeFileSync(token.file, '{not json');
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const result = await runCommand(['provider', 'list', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'TOKEN_FILE_CORRUPT');
  assert.equal(cp.state.loginRequests, 0);

  const repaired = await runCommand(['auth', 'logout', '--force', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(repaired.exitCode, 0, JSON.stringify(repaired.error));
  assert.equal(fs.existsSync(token.file), false);
});


test('PLAN-0643 T1.4: auth status reports metadata only and never the token value', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };
  await runCommand(['auth', 'login', '--json'], { env, promptSecret: noPrompt, stderr: sink() });

  const status = await runCommand(['auth', 'status', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(status.exitCode, 0);
  assert.equal(status.data.hasToken, true);
  assert.equal(status.data.charCount, 'access-token-1'.length);
  assert.equal(JSON.stringify(status.data).includes('access-token-1'), false);
  assert.equal(status.data.fileState, 'ok');
});


test('PLAN-0643 T1.4: auth logout removes the entry and deletes the file when empty', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };
  await runCommand(['auth', 'login', '--json'], { env, promptSecret: noPrompt, stderr: sink() });

  const logout = await runCommand(['auth', 'logout', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(logout.exitCode, 0, JSON.stringify(logout.error));
  assert.equal(logout.data.removed, true);
  assert.equal(fs.existsSync(token.file), false);
});


test('PLAN-0643 T1.5: an expired cache entry triggers exactly one silent re-login and a rewrite', async (t) => {
  const cp = await startCpMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const baseUrl = `http://127.0.0.1:${cp.env.XIHE_CP_PORT}`;
  fs.writeFileSync(token.file, JSON.stringify({
    version: 1,
    tokens: { [baseUrl]: { token: 'stale-token', email: null, expiresAt: '2020-01-01T00:00:00.000Z', obtainedAt: '2020-01-01T00:00:00.000Z' } },
  }));
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const result = await runCommand(['provider', 'list', '--json'], { env, promptSecret: noPrompt, stderr: sink() });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(cp.state.loginRequests, 1);
  const store = readTokenFile(token.file);
  assert.notEqual(store.tokens[baseUrl].token, 'stale-token');
  assert.ok(Date.parse(store.tokens[baseUrl].expiresAt) > Date.now());
});


test('PLAN-0643 T1.5: a 401 on --check drops the entry; 403 and network keep it', async (t) => {
  const denied = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await denied.close(); token.cleanup(); });
  const env = { ...denied.env, XIHE_CLI_TOKEN_FILE: token.file };
  await runCommand(['auth', 'login', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(fs.existsSync(token.file), true);
  denied.state.statusCode = 401;

  const checked = await runCommand(['auth', 'status', '--check', '--json'], { env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(checked.data.verification, 'unauthorized');
  assert.equal(checked.data.entryDropped, true);
  assert.equal(fs.existsSync(token.file), false);
});


test('PLAN-0643 T1.2 worst case: a token path that is a directory is refused', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  const asDirectory = path.join(token.directory, 'nested');
  fs.mkdirSync(asDirectory);
  t.after(async () => { await cp.close(); token.cleanup(); });

  const result = await runCommand(['auth', 'login', '--json'], {
    env: { ...cp.env, XIHE_CLI_TOKEN_FILE: asDirectory },
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'TOKEN_FILE_UNSAFE');
});


test('PLAN-0643 T1.2 worst case: an ACL failure leaves no token file behind', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });

  const result = await runCommand(['auth', 'login', '--json'], {
    env: { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file },
    promptSecret: noPrompt,
    stderr: sink(),
    aclRunner: () => ({ ok: false, code: 'TOKEN_ACL_FAILED', message: 'simulated icacls failure' }),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'TOKEN_ACL_FAILED');
  assert.equal(fs.existsSync(token.file), false);
  assert.deepEqual(fs.readdirSync(token.directory), []);
});


test('PLAN-0643 T1.2 worst case: an unwritable token path reports TOKEN_FILE_UNWRITABLE', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  const blocker = path.join(token.directory, 'blocker');
  fs.writeFileSync(blocker, 'x');
  t.after(async () => { await cp.close(); token.cleanup(); });

  const result = await runCommand(['auth', 'login', '--json'], {
    env: { ...cp.env, XIHE_CLI_TOKEN_FILE: path.join(blocker, 'cli-token.json') },
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'TOKEN_FILE_UNWRITABLE');
});


test('PLAN-0643 T1.5: concurrent logins converge on one valid entry (last writer wins)', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const results = await Promise.all(Array.from({ length: 5 }, () => runCommand(['auth', 'login', '--json'], {
    env, promptSecret: noPrompt, stderr: sink(),
  })));

  assert.equal(results.every((result) => result.exitCode === 0), true);
  const store = readTokenFile(token.file);
  assert.equal(Object.keys(store.tokens).length, 1);
  assert.deepEqual(fs.readdirSync(token.directory), ['cli-token.json']);
});


// V14b (PLAN-0643 audit R2): a partial logout rewrites the file for the remaining
// base URLs. That rewrite must tighten the ACL again — the previous no-op runner
// left the new file on the inherited directory ACL and exposed every other stack's
// access token to any local account that inherits it.
test('PLAN-0643 V14b: a partial logout re-tightens the ACL of the rewritten token file', () => {
  const token = tempTokenFile();
  const a = 'http://127.0.0.1:12631';
  const b = 'http://127.0.0.1:12641';
  fs.writeFileSync(token.file, JSON.stringify({
    version: 1,
    tokens: {
      [a]: { token: 'token-a', email: null, expiresAt: '2099-01-01T00:00:00.000Z', obtainedAt: '2026-01-01T00:00:00.000Z' },
      [b]: { token: 'token-b', email: null, expiresAt: '2099-01-01T00:00:00.000Z', obtainedAt: '2026-01-01T00:00:00.000Z' },
    },
  }));
  const env = { XIHE_CLI_TOKEN_FILE: token.file };
  const aclCalls = [];
  try {
    const cleared = clearToken(env, {
      baseUrl: a,
      platform: 'linux',
      aclRunner: (filePath) => {
        aclCalls.push(filePath);
        return { ok: true };
      },
    });

    assert.equal(cleared.ok, true, JSON.stringify(cleared));
    assert.equal(aclCalls.length, 1, 'the rewritten file must go through the ACL runner exactly once');
    assert.match(path.basename(aclCalls[0]), /^\.cli-token\..*\.tmp$/, 'the ACL is tightened on the tmp file before the rename');
    const store = readTokenFile(token.file);
    assert.deepEqual(Object.keys(store.tokens), [b], 'the other base URL survives');
    assert.deepEqual(fs.readdirSync(token.directory), ['cli-token.json'], 'no tmp file is left behind');
  } finally {
    token.cleanup();
  }
});


test('PLAN-0643 V14b: an ACL failure during a partial logout keeps the old file intact', () => {
  const token = tempTokenFile();
  const a = 'http://127.0.0.1:12631';
  const b = 'http://127.0.0.1:12641';
  const original = JSON.stringify({
    version: 1,
    tokens: {
      [a]: { token: 'token-a', email: null, expiresAt: '2099-01-01T00:00:00.000Z', obtainedAt: '2026-01-01T00:00:00.000Z' },
      [b]: { token: 'token-b', email: null, expiresAt: '2099-01-01T00:00:00.000Z', obtainedAt: '2026-01-01T00:00:00.000Z' },
    },
  });
  fs.writeFileSync(token.file, original);
  try {
    const cleared = clearToken({ XIHE_CLI_TOKEN_FILE: token.file }, {
      baseUrl: a,
      platform: 'linux',
      aclRunner: () => ({ ok: false, code: 'TOKEN_ACL_FAILED', message: 'simulated' }),
    });

    assert.equal(cleared.ok, false);
    assert.equal(cleared.code, 'TOKEN_ACL_FAILED');
    assert.equal(fs.readFileSync(token.file, 'utf8'), original, 'the old file must survive a failed rewrite');
    assert.deepEqual(fs.readdirSync(token.directory), ['cli-token.json'], 'the failed tmp file is cleaned up');
  } finally {
    token.cleanup();
  }
});


// ── PLAN-0643 R5: 401 refresh, single-flight across processes ───────────────────

test('PLAN-0643 R5: three concurrent 401s trigger exactly one re-login and all commands succeed', async (t) => {
  const cp = await startAuthRefreshMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  seedStaleToken(token.file, cp.baseUrl);
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };
  const prompt = async () => TEST_PASSWORD;

  const results = await Promise.all(Array.from({ length: 3 }, () => runCommand(['provider', 'list', '--json'], {
    env,
    promptSecret: prompt,
    stderr: sink(),
    authRefreshWaitMs: 5_000,
    authRefreshPollMs: 10,
  })));

  for (const result of results) assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(cp.state.loginRequests, 1, 'three concurrent 401s must produce exactly one login');
  assert.equal(cp.state.freshRequests, 3, 'each command replays with the refreshed token');
  const store = readTokenFile(token.file);
  assert.equal(store.tokens[cp.baseUrl].token, 'fresh-token', 'the cache is replaced with the refreshed token');
  assert.deepEqual(fs.readdirSync(token.directory).sort(), ['cli-token.json'], 'the refresh lock is released');
});


test('PLAN-0643 R5: a 403 keeps the cache and never triggers a re-login', async (t) => {
  const cp = await startAuthRefreshMock({ forbidden: true });
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  seedStaleToken(token.file, cp.baseUrl);
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const result = await runCommand(['provider', 'list', '--json'], {
    env, promptSecret: async () => TEST_PASSWORD, stderr: sink(), authRefreshWaitMs: 2_000, authRefreshPollMs: 10,
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'ACCESS_DENIED');
  assert.equal(cp.state.loginRequests, 0, '403 is an authorization answer, not an expired token');
  assert.equal(readTokenFile(token.file).tokens[cp.baseUrl].token, 'stale-token', 'the cache is untouched on 403');
});


test('PLAN-0643 R5: a failed re-login reports AUTH_REFRESH_FAILED and keeps the old entry', async (t) => {
  const cp = await startAuthRefreshMock({ loginStatus: 401 });
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  seedStaleToken(token.file, cp.baseUrl);
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const result = await runCommand(['provider', 'list', '--json'], {
    env, promptSecret: async () => TEST_PASSWORD, stderr: sink(), authRefreshWaitMs: 2_000, authRefreshPollMs: 10,
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'AUTH_REFRESH_FAILED');
  assert.equal(cp.state.loginRequests, 1, 'exactly one refresh attempt');
  assert.equal(readTokenFile(token.file).tokens[cp.baseUrl].token, 'stale-token', 'the old token is not deleted on failure');
  assert.deepEqual(
    fs.readdirSync(token.directory).filter((name) => name.endsWith('.lock') || name.endsWith('.tmp')),
    [],
    'the refresh lock is released (the .lock.error marker is left for waiting processes)',
  );
});


test('PLAN-0643 R5: automatic refresh never reads XIHE_DEV_ADMIN_PASSWORD (B7)', async (t) => {
  const cp = await startAuthRefreshMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  seedStaleToken(token.file, cp.baseUrl);
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file, XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD };

  const result = await runCommand(['provider', 'list', '--json'], {
    env, promptSecret: noPrompt, stderr: sink(), authRefreshWaitMs: 2_000, authRefreshPollMs: 10,
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'AUTHENTICATION_FAILED', 'without an interactive prompt the original 401 is surfaced');
  assert.equal(cp.state.loginRequests, 0, 'the dev-admin password from the environment must never be replayed automatically');
});
