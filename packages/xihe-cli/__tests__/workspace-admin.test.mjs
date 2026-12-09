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


test('PLAN-0643 T4.3/V48: workspace create posts direct_attach body with idempotency key', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand([
    'workspace', 'create', '--name', 'demo', '--storage-mode', 'direct_attach',
    '--host-path', 'C:/data/demo', '--idempotency-key', 'idem-1', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'workspace-created');
  assert.equal(result.data.workspace.id, 'ws-new');

  const post = cp.hits('POST', '/api/v1/workspaces');
  assert.equal(post.length, 1);
  assert.deepEqual(post[0].body, {
    name: 'demo', storageMode: 'direct_attach', hostPath: 'C:/data/demo',
  });
  assert.equal(post[0].idempotencyKey, 'idem-1');
});


test('task-10: workspace create --roots sends CP object shape [{path,alias}] (comma form)', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand([
    'workspace', 'create', '--name', 'multi', '--storage-mode', 'direct_attach',
    '--roots', 'C:/data/a,C:/data/b', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'workspace-created');

  const post = cp.hits('POST', '/api/v1/workspaces');
  assert.equal(post.length, 1);
  // The regression this card fixes: these used to be the strings 'C:/data/a' / 'C:/data/b',
  // which CP's List<Map<String,String>> binding rejects with 400 INVALID_REQUEST.
  assert.deepEqual(post[0].body.roots, [{ path: 'C:/data/a' }, { path: 'C:/data/b' }]);
  for (const entry of post[0].body.roots) {
    assert.equal(typeof entry, 'object');
    assert.equal(Array.isArray(entry), false);
    assert.equal(typeof entry.path, 'string');
  }
});


test('task-10: workspace create --roots accepts the JSON object array (path + alias)', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand([
    'workspace', 'create', '--name', 'multi', '--storage-mode', 'direct_attach',
    '--roots', '[{"path":"C:/data/a","alias":"one"},{"path":"C:/data/b"}]', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));

  const post = cp.hits('POST', '/api/v1/workspaces');
  assert.deepEqual(post[0].body.roots, [{ path: 'C:/data/a', alias: 'one' }, { path: 'C:/data/b' }]);
});


test('task-10: workspace create --roots rejects a JSON string array (no legacy wire shape)', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand([
    'workspace', 'create', '--name', 'multi', '--storage-mode', 'direct_attach',
    '--roots', '["C:/data/a","C:/data/b"]', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 2, JSON.stringify(result.error));
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.match(result.error.message, /must be an object \{path, alias\?\}/);
  assert.equal(cp.hits('POST', '/api/v1/workspaces').length, 0);
});


test('task-10: workspace create rejects malformed --roots before any CP call (usage)', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const cases = [
    ['--roots', '[]', /at least one root/],
    ['--roots', '[{not json', /not valid JSON/],
    ['--roots', '[{"alias":"one"}]', /--roots\[0\]\.path requires/],
    ['--roots', '[{"path":"C:/data/a","typo":"x"}]', /unknown key/],
    ['--roots', '[["C:/data/a"]]', /must be an object/],
    ['--roots', '{"path":"C:/data/a"}', /must be an array/],
    ['--roots', ', ,', /at least one directory/],
    ['--roots', '[,]', /not valid JSON/],
  ];
  for (const [flag, value, expected] of cases) {
    const result = await runCommand([
      'workspace', 'create', '--name', 'multi', '--storage-mode', 'direct_attach', flag, value, '--json',
    ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
    assert.equal(result.exitCode, 2, `${value} must be a usage error`);
    assert.equal(result.error.code, 'INVALID_ARGUMENT');
    assert.match(result.error.message, expected);
  }
  assert.equal(cp.state.requests.length, 0, 'no CP call may leave the CLI before --roots validation');
});


test('PLAN-0643 T4.3: workspace create warns before a managed_import call (docker frozen)', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const warnings = [];
  const stderr = { write: (chunk) => { warnings.push(String(chunk)); } };
  const result = await runCommand([
    'workspace', 'create', '--name', 'legacy', '--storage-mode', 'managed_import', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr });
  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  const joined = warnings.join('');
  assert.match(joined, /docker workspace backend is frozen/);
  assert.match(joined, /direct_attach/);
  assert.equal(cp.hits('POST', '/api/v1/workspaces').length, 1);
});


test('PLAN-0643 T4.3: workspace create rejects direct_attach without a location (usage, no request)', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const result = await runCommand([
    'workspace', 'create', '--name', 'demo', '--storage-mode', 'direct_attach', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.requests.length, 0, 'no CP call may leave the CLI before validation');
});


test('PLAN-0643 T4.3/V48: workspace delete requires --yes in a non-interactive session', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const denied = await runCommand(['workspace', 'delete', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(denied.exitCode, 1);
  assert.equal(denied.error.code, 'CONFIRMATION_REQUIRED');
  assert.equal(cp.hits('DELETE', '/api/v1/workspaces/ws-1').length, 0);

  const ok = await runCommand(['workspace', 'delete', 'ws-1', '--yes', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(ok.exitCode, 0, JSON.stringify(ok.error));
  assert.equal(ok.data.kind, 'workspace-deleted');
  assert.equal(cp.hits('DELETE', '/api/v1/workspaces/ws-1').length, 1);
});


test('PLAN-0643 T4.3/V48: workspace members read/add/role/remove hit the expected method+path', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const list = await runCommand(['workspace', 'members', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(list.exitCode, 0, JSON.stringify(list.error));
  assert.equal(list.data.kind, 'workspace-members');
  assert.equal(list.data.items[0].role, 'OWNER');

  const added = await runCommand([
    'workspace', 'members', 'ws-1', '--add', 'bob', '--role', 'EDITOR', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(added.exitCode, 0, JSON.stringify(added.error));
  assert.equal(added.data.kind, 'workspace-member');
  assert.equal(added.data.action, 'add');

  const role = await runCommand([
    'workspace', 'members', 'ws-1', '--set-role', 'u-2', '--role', 'VIEWER', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(role.exitCode, 0, JSON.stringify(role.error));
  assert.equal(role.data.action, 'role');

  const removed = await runCommand([
    'workspace', 'members', 'ws-1', '--remove', 'u-2', '--yes', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(removed.exitCode, 0, JSON.stringify(removed.error));
  assert.equal(removed.data.action, 'remove');

  assert.deepEqual(cp.hits('GET', '/api/v1/workspaces/ws-1/members').length, 1);
  const post = cp.hits('POST', '/api/v1/workspaces/ws-1/members')[0];
  assert.deepEqual(post.body, { username: 'bob', role: 'EDITOR' });
  assert.equal(post.workspaceHeader, 'ws-1');
  const patch = cp.hits('PATCH', '/api/v1/workspaces/ws-1/members/u-2')[0];
  assert.deepEqual(patch.body, { role: 'VIEWER' });
  assert.equal(cp.hits('DELETE', '/api/v1/workspaces/ws-1/members/u-2').length, 1);
});


test('PLAN-0643 T4.3/V48: workspace roots write verbs hit the expected method+path', async (t) => {
  const cp = await startM63Mock();
  t.after(() => cp.close());

  const bare = await runCommand(['workspace', 'roots', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(bare.exitCode, 2, 'roots without a write flag is a usage error (reads ride workspace get)');

  const added = await runCommand([
    'workspace', 'roots', 'ws-1', '--add', 'C:/data/extra', '--alias', 'extra', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(added.exitCode, 0, JSON.stringify(added.error));
  assert.equal(added.data.kind, 'workspace-root');

  const renamed = await runCommand([
    'workspace', 'roots', 'ws-1', '--rename', 'root-2', '--alias', 'renamed', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(renamed.exitCode, 0, JSON.stringify(renamed.error));

  const moved = await runCommand([
    'workspace', 'roots', 'ws-1', '--reposition', 'root-2', '--position', '3', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(moved.exitCode, 0, JSON.stringify(moved.error));

  const removed = await runCommand([
    'workspace', 'roots', 'ws-1', '--remove', 'root-2', '--yes', '--json',
  ], { env: cp.env, promptSecret: noPrompt, stderr: sink() });
  assert.equal(removed.exitCode, 0, JSON.stringify(removed.error));

  const post = cp.hits('POST', '/api/v1/workspaces/ws-1/roots')[0];
  assert.deepEqual(post.body, { path: 'C:/data/extra', alias: 'extra' });
  assert.equal(cp.hits('PATCH', '/api/v1/workspaces/ws-1/roots/root-2').length, 2);
  assert.equal(cp.hits('DELETE', '/api/v1/workspaces/ws-1/roots/root-2').length, 1);
});
