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


test('PLAN-0643 V23: five concurrent `xihe status` calls converge on at most two logins', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  // Same-process concurrency (the T1.5 shape): five concurrent status commands
  // against one empty shared token file; the login() in-flight dedup must converge
  // them. The cross-process half (BL-396) is covered by the real-child tests below.
  const results = await Promise.all(Array.from({ length: 5 }, () => runCommand(['status', '--json'], {
    env, promptSecret: noPrompt, stderr: sink(),
  })));

  assert.equal(results.every((result) => result.exitCode === 0), true, JSON.stringify(results.map((r) => r.error)));
  assert.ok(cp.state.loginRequests <= 2, `first-login contention must converge (got ${cp.state.loginRequests})`);
  const store = readTokenFile(token.file);
  assert.equal(Object.keys(store.tokens).length, 1);
  assert.deepEqual(fs.readdirSync(token.directory), ['cli-token.json'], 'no tmp residue');
});


test('BL-396: two real CLI processes converge on a single login (cross-process lock)', async (t) => {
  // The login answer is deliberately slow so both children are provably inside the
  // contention window at the same time; without the lock each would POST (2 logins).
  const cp = await startCounterMock({ loginDelayMs: 150 });
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };

  const results = await Promise.all([spawnCliStatus(env), spawnCliStatus(env)]);

  assert.deepEqual(results.map((result) => result.code), [0, 0], JSON.stringify(results));
  assert.equal(cp.state.loginRequests, 1, 'exactly one process may log in');
  const store = readTokenFile(token.file);
  assert.equal(Object.keys(store.tokens).length, 1);
  assert.equal(store.tokens[`http://127.0.0.1:${cp.env.XIHE_CP_PORT}`].token, 'shared-token');
  assert.deepEqual(fs.readdirSync(token.directory), ['cli-token.json'], 'the lock file is released, no tmp residue');
});


test('BL-396: a login waiting on the lock reuses the peer token and never POSTs', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };
  const apiBase = `http://127.0.0.1:${cp.env.XIHE_CP_PORT}`;

  // "Virtual peer": it holds the lock; during the first backoff it persists a token
  // (what a winning process does) and keeps the lock until it releases it.
  fs.writeFileSync(loginLockPath(env), `${JSON.stringify({ pid: process.pid, acquiredAt: new Date().toISOString() })}\n`);
  let sleeps = 0;
  const sleep = async () => {
    sleeps += 1;
    seedStaleToken(token.file, apiBase, 'peer-token');
  };

  const reused = await login({
    apiBase,
    fetchImpl: fetch,
    env,
    options: {},
    promptSecret: async () => { throw new Error('a waiting login must not prompt for a password'); },
    dependencies: { sleep, budgetMs: 5_000 },
  });

  assert.equal(reused, 'peer-token');
  assert.equal(sleeps, 1, 'one backoff is enough once the peer persisted');
  assert.equal(cp.state.loginRequests, 0, 'the waiter must never log in itself');
});


test('BL-396: a live foreign holder is never stolen; the waiter fails with AUTH_LOGIN_CONTENTION', async (t) => {
  const cp = await startAuthMock();
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });
  const env = { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file };
  const lockFile = loginLockPath(env);
  fs.writeFileSync(lockFile, `${JSON.stringify({ pid: process.pid, acquiredAt: new Date().toISOString() })}\n`);

  // Injected clock + sleep: the budget advances deterministically, no wall-clock wait.
  let clockMs = Date.now();
  const now = () => clockMs;
  const sleep = async (ms) => { clockMs += ms; };

  await assert.rejects(
    () => login({
      apiBase: `http://127.0.0.1:${cp.env.XIHE_CP_PORT}`,
      fetchImpl: fetch,
      env,
      options: {},
      promptSecret: noPrompt,
      dependencies: { now, sleep, budgetMs: 5_000 },
    }),
    (error) => error.code === 'AUTH_LOGIN_CONTENTION' && error.exitCode === 1,
    'an exhausted budget must fail explicitly instead of racing a login',
  );
  assert.equal(cp.state.loginRequests, 0, 'no login may be sent while the holder is alive');
  assert.equal(fs.existsSync(lockFile), true, 'a live holder lock must not be removed');
});


test('BL-396: the login lock creates a missing cache directory instead of degrading', async (t) => {
  // Real-stack regression (2026-11-06): a cold first login has no cache directory
  // yet, so `wx` failed with ENOENT and every process silently fell back to an
  // unlocked login (5 processes, 9 login POSTs through the counting proxy).
  const base = fs.mkdtempSync(path.join(tmpdir(), 'xihe-lock-cold-'));
  t.after(() => fs.rmSync(base, { recursive: true, force: true }));
  const file = path.join(base, 'missing', 'cli-token.json');
  const env = { XIHE_CLI_TOKEN_FILE: file };
  assert.equal(fs.existsSync(path.dirname(file)), false, 'precondition: cold cache directory');

  const first = await acquireLoginLock({ env });
  assert.equal(first.kind, 'acquired', 'a cold cache directory must not degrade to an unlocked login');
  assert.equal(fs.existsSync(path.dirname(file)), true, 'the lock creates the cache directory');
  assert.equal(first.release(), true);
  assert.equal(fs.existsSync(loginLockPath(env)), false);

  // A peer waiting on a live holder re-reads the store instead of logging in again.
  const holder = await acquireLoginLock({ env });
  assert.equal(holder.kind, 'acquired');
  const waiter = await acquireLoginLock({ env, onWait: () => 'peer-token' });
  assert.equal(waiter.kind, 'reuse');
  assert.equal(waiter.token, 'peer-token');
  assert.equal(holder.release(), true);
});


test('BL-396: stale login locks (dead pid / expired mtime) are swept and acquired', async (t) => {
  const token = tempTokenFile();
  t.after(() => token.cleanup());
  const env = { XIHE_CLI_TOKEN_FILE: token.file };
  const lockFile = loginLockPath(env);
  const holderBody = (pid) => `${JSON.stringify({ pid, acquiredAt: new Date(0).toISOString() })}\n`;

  // 1. holder pid is dead -> stale immediately (covers a hard-killed login).
  fs.writeFileSync(lockFile, holderBody(findDeadPid()));
  const afterDeadPid = await acquireLoginLock({ env });
  assert.equal(afterDeadPid.kind, 'acquired');
  assert.equal(afterDeadPid.clearedStale, 1);
  assert.equal(afterDeadPid.release(), true);
  assert.equal(fs.existsSync(lockFile), false, 'release removes our own lock');

  // 2. live pid but the lock is older than the stale threshold (pid reuse / long hang).
  fs.writeFileSync(lockFile, holderBody(process.pid));
  const ancient = new Date(Date.now() - 3_600_000);
  fs.utimesSync(lockFile, ancient, ancient);
  const afterExpiredMtime = await acquireLoginLock({ env });
  assert.equal(afterExpiredMtime.kind, 'acquired');
  assert.equal(afterExpiredMtime.clearedStale, 1);
  afterExpiredMtime.release();

  // 3. live pid + fresh mtime is honoured: wait, then time out instead of stealing.
  fs.writeFileSync(lockFile, holderBody(process.pid));
  const contended = await acquireLoginLock({ env, budgetMs: 300 });
  assert.equal(contended.kind, 'timeout');
  assert.equal(contended.clearedStale, 0);
  assert.equal(fs.existsSync(lockFile), true, 'a live holder survives the contender');
});


test('BL-396: a 429 login is retried per Retry-After and then succeeds', async (t) => {
  const cp = await startCounterMock({ rateLimitFailures: 1 });
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });

  const result = await runCommand(['status', '--json'], {
    env: { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file }, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(cp.state.loginRequests, 2, 'one throttled attempt + one retry');
  assert.equal(cp.state.statusRequests, 1);
  assert.equal(readTokenFile(token.file).tokens[`http://127.0.0.1:${cp.env.XIHE_CP_PORT}`].token, 'shared-token');
});


test('BL-396: consecutive 429s still surface AUTH_RATE_LIMITED after bounded retries', async (t) => {
  const cp = await startCounterMock({ rateLimitFailures: 5 });
  const token = tempTokenFile();
  t.after(async () => { await cp.close(); token.cleanup(); });

  const result = await runCommand(['status', '--json'], {
    env: { ...cp.env, XIHE_CLI_TOKEN_FILE: token.file }, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'AUTH_RATE_LIMITED', 'the CLI never swallows the throttle');
  assert.equal(cp.state.loginRequests, 3, 'the initial attempt plus two bounded retries');
  assert.equal(cp.state.statusRequests, 0, 'a failed login must not issue business calls');
  assert.equal(fs.existsSync(token.file), false, 'a failed login persists nothing');
  assert.equal(fs.existsSync(loginLockPath(cp.env)), false, 'the lock is released on the error path too');
});


test('PLAN-0643 V24: killing a concurrent token-store writer leaves a parseable store (old or new value)', async (t) => {
  const token = tempTokenFile();
  t.after(() => token.cleanup());
  const storeModule = pathToFileURL(path.resolve('packages/xihe-cli/token-store.mts')).href;
  const script = `
    import { persistToken } from ${JSON.stringify(storeModule)};
    for (let i = 0; i < 200; i += 1) {
      await persistToken({ XIHE_CLI_TOKEN_FILE: ${JSON.stringify(token.file)} }, {
        baseUrl: 'http://127.0.0.1:12631',
        token: 'v'.repeat(2000) + i,
        email: null,
        expiresAt: '2099-01-01T00:00:00.000Z',
        obtainedAt: '2026-01-01T00:00:00.000Z',
        platform: 'linux',
      });
      await new Promise((resolve) => setTimeout(resolve, 4));
    }
  `;
  const child = spawn(process.execPath, ['--input-type=module', '-e', script], {
    cwd: process.cwd(), windowsHide: true, stdio: ['ignore', 'ignore', 'pipe'],
  });

  // Wait until the first write has landed (bounded poll, no fixed sleep), then kill
  // mid-loop — the store must stay parseable (old or new value, never torn).
  const deadline = Date.now() + 10_000;
  while (!fs.existsSync(token.file) && Date.now() < deadline) {
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
  assert.equal(fs.existsSync(token.file), true, 'the writer must have completed at least one atomic write');
  child.kill('SIGKILL');
  const killed = new Promise((resolve) => child.on('close', (code, signal) => resolve({ code, signal })));
  const outcome = await Promise.race([killed, new Promise((resolve) => setTimeout(() => resolve(null), 10_000))]);
  assert.ok(outcome, 'the child must die promptly after the kill');

  assert.equal(fs.existsSync(token.file), true, 'the loop writes long before the kill lands');
  const store = JSON.parse(fs.readFileSync(token.file, 'utf8'));
  assert.equal(store.version, 1);
  const entry = store.tokens['http://127.0.0.1:12631'];
  assert.match(entry.token, /^v{2000}\d+$/, 'the store holds either the old or the new value, fully written');
});


test('PLAN-0643 V24 fix: loading the store sweeps leaked temps and keeps a live writer temp', async (t) => {
  const token = tempTokenFile();
  t.after(() => token.cleanup());
  const now = Date.now();
  const twoHoursAgo = new Date(now - 2 * 60 * 60 * 1000);
  const leaked = path.join(token.directory, `.cli-token.${findDeadPid()}.${now}.tmp`);
  const aged = path.join(token.directory, `.cli-token.${process.pid}.${now - 7_200_000}.tmp`);
  const inflight = path.join(token.directory, `.cli-token.${process.pid}.${now}.tmp`);
  const foreign = path.join(token.directory, 'keep-me.tmp');
  for (const file of [leaked, aged, inflight, foreign]) fs.writeFileSync(file, '{}');
  fs.utimesSync(aged, twoHoursAgo, twoHoursAgo);

  const state = readStore({ XIHE_CLI_TOKEN_FILE: token.file });

  assert.equal(state.kind, 'absent', 'sweeping must not fabricate a store');
  assert.equal(fs.existsSync(leaked), false, 'a temp whose writer was killed is swept immediately');
  assert.equal(fs.existsSync(aged), false, 'a temp older than the stale bound is swept even when its pid was recycled');
  assert.equal(fs.existsSync(inflight), true, 'a live writer temp must never be deleted');
  assert.equal(fs.existsSync(foreign), true, 'only .cli-token.<pid>.<ts>.tmp is considered');
});
