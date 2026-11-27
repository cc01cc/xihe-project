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


test('provider add creates through CP, verifies, and never returns the key', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.action, 'created-and-verified');
  assert.equal(result.data.connection.status, 'READY');
  assert.equal(cp.state.createRequests, 1);
  assert.equal(cp.state.verifyRequests, 1);
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);

  const listed = await runCommand(['provider', 'list', '--scope', 'USER'], { env: cp.env, promptSecret: noPrompt });
  assert.equal(listed.exitCode, 0);
  assert.equal(listed.data.connections[0].id, 'connection-1');
  assert.equal(JSON.stringify(listed).includes(TEST_KEY), false);

  const verified = await runCommand(['provider', 'verify', 'connection-1'], { env: cp.env, promptSecret: noPrompt });
  assert.equal(verified.exitCode, 0);
  assert.equal(verified.data.connection.status, 'READY');
  assert.equal(cp.state.verifyRequests, 2);
});


test('provider add sends the default connection key so CP accepts the create', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.action, 'created-and-verified');
  // The regression this pins: the body used to omit connectionKey entirely, so CP answered 400
  // PROVIDER_CONNECTION_KEY_INVALID for every provider and no CLI create could ever succeed.
  assert.equal(cp.state.lastCreateBody.connectionKey, 'default');
  assert.equal(cp.state.connections[0].connectionKey, 'default');
});


test('provider add sends an explicit connection key and lists it', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--connection-key', 'my-key',
  ], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  assert.equal(cp.state.lastCreateBody.connectionKey, 'my-key');
  const listed = await runCommand(['provider', 'list', '--scope', 'USER'], { env: cp.env, promptSecret: noPrompt });
  assert.equal(listed.exitCode, 0);
  assert.equal(listed.data.connections[0].connectionKey, 'my-key');
});


test('provider add rejects an illegal connection key locally, before sending any request', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  for (const bad of ['My-Key', 'has space', '', 'key_', '-lead']) {
    const args = [
      'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
      '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--connection-key', bad,
    ];
    const result = await runCommand(args, { env: cp.env, promptSecret: noPrompt });
    assert.equal(result.exitCode, 2, `expected usage exit for ${JSON.stringify(bad)}`);
    assert.equal(result.error.code, 'INVALID_ARGUMENT');
  }
  // Usage errors must not touch the network at all: no catalog, no create, no list.
  assert.equal(cp.state.createRequests, 0);
  assert.equal(cp.state.catalogRequests, 0);
  assert.equal(cp.state.listRequests, 0);
});


test('provider add surfaces a duplicate connection key as its own error and suggests the flag', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const first = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(first.exitCode, 0);

  const duplicate = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'Second MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(duplicate.exitCode, 1);
  assert.equal(duplicate.error.code, 'PROVIDER_CONNECTION_KEY_CONFLICT');
  // Never silently rename: the message must name the flag, and the key must be unchanged on the record.
  assert.equal(duplicate.error.message.includes('--connection-key'), true);
  assert.equal(cp.state.connections.length, 1);
  assert.equal(cp.state.connections[0].connectionKey, 'default');

  const distinct = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'Second MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--connection-key', 'second',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(distinct.exitCode, 0);
  assert.equal(cp.state.connections.length, 2);
});


test('provider update refuses to change the connection key and says why', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  cp.state.connections.push(createView('connection-1'));
  const result = await runCommand([
    'provider', 'update', 'connection-1', '--label', 'Renamed', '--connection-key', 'other',
  ], { env: cp.env, promptSecret: noPrompt });

  // CP answers KeyImmutableException for any key change, so the CLI must refuse locally rather
  // than send a PATCH that can only fail.
  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.equal(result.error.message.includes('immutable'), true);
  assert.equal(cp.state.patchRequests, 0);
});


test('provider update reports an HTTP 5xx as unknown and does not replay PATCH', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  const fetchImpl = async (url, options) => {
    if (String(url).endsWith('/provider-connections/connection-1') && options.method === 'PATCH') {
      cp.state.patchRequests += 1;
      Object.assign(cp.state.connections[0], JSON.parse(options.body));
      return new Response(JSON.stringify({ code: 'INTERNAL_ERROR', detail: TEST_KEY }), {
        status: 500,
        headers: { 'Content-Type': 'application/problem+json' },
      });
    }
    return fetch(url, options);
  };
  const result = await runCommand(['provider', 'update', 'connection-1', '--label', 'Updated'], {
    env: cp.env,
    fetchImpl,
    promptSecret: noPrompt,
  });

  assert.equal(result.error.code, 'OPERATION_OUTCOME_UNKNOWN');
  assert.equal(cp.state.patchRequests, 1);
  assert.equal(cp.state.connections[0].label, 'Updated');
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('provider update reports an unknown outcome without replaying PATCH', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  cp.state.dropPatchResponse = true;
  const result = await runCommand([
    'provider', 'update', 'connection-1', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: { ...cp.env, XIHE_DROP_PATCH_RESPONSE: '1' }, promptSecret: noPrompt });

  assert.equal(cp.state.patchRequests, 1);
  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'OPERATION_OUTCOME_UNKNOWN');
});


test('provider verify reconciles a lost response without replaying POST', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  cp.state.dropVerifyResponse = true;

  const result = await runCommand(['provider', 'verify', 'connection-1'], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.error.code, 'OPERATION_OUTCOME_UNKNOWN');
  assert.equal(cp.state.verifyRequests, 2);
  assert.equal(cp.state.connections[0].status, 'READY');
});


test('provider update requires an explicit field before login or prompting', async () => {
  let fetchCount = 0;
  let promptCount = 0;
  const result = await runCommand(['provider', 'update', 'connection-1'], {
    env: {},
    fetchImpl: async () => { fetchCount += 1; throw new Error('unexpected request'); },
    promptSecret: async () => { promptCount += 1; throw new Error('unexpected prompt'); },
  });

  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.equal(fetchCount, 0);
  assert.equal(promptCount, 0);
});


test('invalid provider arguments fail before login', async () => {
  let fetchCount = 0;
  let promptCount = 0;
  const result = await runCommand(['provider', 'add', 'xiaomi', '--label', 'local'], {
    env: {},
    fetchImpl: async () => { fetchCount += 1; throw new Error('unexpected request'); },
    promptSecret: async () => { promptCount += 1; throw new Error('unexpected prompt'); },
  });

  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.equal(fetchCount, 0);
  assert.equal(promptCount, 0);
});


test('successful create with invalid JSON is reconciled without replay', async () => {
  const cp = await startCpMock();
  try {
    const fetchImpl = async (url, options) => {
      if (String(url).endsWith('/api/v1/provider-connections') && options.method === 'POST') {
        cp.state.createRequests += 1;
        cp.state.connections.push(createView('connection-1'));
        return new Response('not-json', { status: 201, headers: { 'Content-Type': 'application/json' } });
      }
      return fetch(url, options);
    };
    const result = await runCommand([
      'dev', 'init', '--provider', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
    ], { env: cp.env, fetchImpl, promptSecret: noPrompt });

    assert.equal(result.exitCode, 0);
    assert.equal(result.data.action, 'reused-after-create-conflict');
    assert.equal(cp.state.createRequests, 1);
    assert.equal(cp.state.connections.length, 1);
  } finally {
    await cp.close();
  }
});


test('provider update changes only the explicit connection and verifies it', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  const result = await runCommand([
    'provider', 'update', 'connection-1', '--label', 'XH updated MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.connection.label, 'XH updated MiMo');
  assert.equal(result.data.connection.status, 'READY');
  assert.equal(cp.state.patchRequests, 1);
  assert.equal(cp.state.connections.length, 1);
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('create-only add does not silently reuse an existing connection', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const addArgs = ['provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY'];
  await runCommand(addArgs, { env: cp.env, promptSecret: noPrompt });
  const duplicate = await runCommand(addArgs, { env: cp.env, promptSecret: noPrompt });

  assert.equal(duplicate.exitCode, 1);
  // The mock now answers like CP: a second create on the same provider+scope+key is a 409
  // KEY_CONFLICT (not a generic 400), so the CLI names that conflict and points at the flag.
  assert.equal(duplicate.error.code, 'PROVIDER_CONNECTION_KEY_CONFLICT');
  assert.equal(cp.state.connections.length, 1);
  assert.equal(cp.state.patchRequests, 0);
});


test('provider add rejects a custom base URL not allowed by the catalog', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--base-url', 'https://custom.invalid/v1',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(result.error.code, 'CUSTOM_BASE_URL_UNSUPPORTED');
  assert.equal(cp.state.createRequests, 0);
});


test('secret values are rejected in argv and are not echoed in parser errors', async () => {
  const result = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', `--api-key=${TEST_KEY}`,
  ], { env: {}, promptSecret: noPrompt });
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('manual-discovery providers require explicit, unique model IDs', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const missing = await runCommand([
    'provider', 'add', 'volcengine-ark', '--scope', 'USER', '--label', 'Ark', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(missing.error.code, 'MANUAL_MODELS_REQUIRED');
  assert.equal(cp.state.createRequests, 0);
  const duplicate = await runCommand([
    'provider', 'add', 'volcengine-ark', '--scope', 'USER', '--label', 'Ark',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--models', 'doubao-pro,doubao-pro',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(duplicate.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.createRequests, 0);

  const added = await runCommand([
    'provider', 'add', 'volcengine-ark', '--scope', 'USER', '--label', 'Ark',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--models', 'doubao-pro,deepseek-v3',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(added.exitCode, 0);
  assert.equal(added.data.connection.providerId, 'volcengine-ark');
  assert.equal(cp.state.lastCreateBody.modelDiscovery, undefined);
  assert.deepEqual(cp.state.connections[0].manualModels, ['doubao-pro', 'deepseek-v3']);
  assert.equal(JSON.stringify(added).includes(TEST_KEY), false);

  const updated = await runCommand([
    'provider', 'update', 'connection-1', '--models', 'ark-pro,ark-lite', '--label', 'Ark updated',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(updated.exitCode, 0);
  assert.equal(cp.state.connections[0].modelDiscovery, 'manual');
  assert.deepEqual(cp.state.connections[0].manualModels, ['ark-pro', 'ark-lite']);
});


test('model discovery strictly follows the CP Catalog', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const override = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--model-discovery', 'manual',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(override.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.createRequests, 0);

  const remoteModels = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY', '--models', 'mimo-v2.5',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(remoteModels.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.createRequests, 0);

  const created = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });
  assert.equal(created.exitCode, 0);
  assert.equal(cp.state.lastCreateBody.modelDiscovery, undefined);
  assert.equal(cp.state.connections[0].modelDiscovery, 'remote-models');
});


test('CP connection refusal is retried once before sending the request', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  let failOnce = true;
  const fetchImpl = async (url, options) => {
    if (failOnce) {
      failOnce = false;
      const error = new TypeError('fetch failed');
      error.cause = { code: 'ECONNREFUSED' };
      throw error;
    }
    return fetch(url, options);
  };
  const result = await runCommand(['provider', 'list'], { env: cp.env, fetchImpl, promptSecret: noPrompt });
  assert.equal(result.exitCode, 0);
  assert.equal(cp.state.loginRequests, 1);
});


test('TTY secret prompt does not echo the entered value', async () => {
  class FakeTty extends EventEmitter {
    isTTY = true;
    isRaw = false;
    setRawMode(value) { this.isRaw = value; }
    resume() {}
    pause() {}
  }
  const stdin = new FakeTty();
  let output = '';
  const stdout = { write(value) { output += value; return true; } };
  const pending = promptSecret('Provider key', { stdin, stdout });
  stdin.emit('data', Buffer.from(`${TEST_KEY}\r`));
  assert.equal(await pending, TEST_KEY);
  assert.equal(output.includes(TEST_KEY), false);
  assert.equal(stdin.isRaw, false);
});


test('CP error details never enter CLI error output', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const fetchImpl = async (url, options) => {
    const response = await fetch(url, options);
    if (String(url).endsWith('/api/v1/provider-connections')) {
      return new Response(JSON.stringify({ code: 'ACCESS_DENIED', detail: TEST_KEY }), {
        status: 403,
        headers: { 'Content-Type': 'application/problem+json' },
      });
    }
    return response;
  };
  const result = await runCommand(['provider', 'list'], { env: cp.env, fetchImpl, promptSecret: noPrompt });
  assert.equal(result.error.code, 'ACCESS_DENIED');
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('CP 401 and 403 map to stable CLI errors without exposing response details', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  for (const [status, code] of [[401, 'AUTHENTICATION_FAILED'], [403, 'ACCESS_DENIED']]) {
    const fetchImpl = async (url, options) => {
      if (String(url).endsWith('/api/v1/provider-connections')) {
        return new Response(JSON.stringify({ code, detail: TEST_KEY }), {
          status,
          headers: { 'Content-Type': 'application/problem+json' },
        });
      }
      return fetch(url, options);
    };
    const result = await runCommand(['provider', 'list'], { env: cp.env, fetchImpl, promptSecret: noPrompt });
    assert.equal(result.error.code, code);
    assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
  }
});


test('provider verification reports provider credential and reachability failures', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  for (const providerErrorCode of ['LLM_PROVIDER_UNAUTHORIZED', 'LLM_PROVIDER_UNAVAILABLE']) {
    const fetchImpl = async (url, options) => {
      if (String(url).endsWith('/connection-1/verify') && options.method === 'POST') {
        return new Response(JSON.stringify({
          connection: createView('connection-1', { status: 'UNREACHABLE', lastErrorCode: providerErrorCode }),
          models: [],
        }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      return fetch(url, options);
    };
    const result = await runCommand(['provider', 'verify', 'connection-1'], { env: cp.env, fetchImpl, promptSecret: noPrompt });
    assert.equal(result.error.code, 'PROVIDER_VERIFY_FAILED');
    assert.equal(result.error.details.providerErrorCode, providerErrorCode);
  }
});


// task-50: the defect this pins was a casing bug, not a missing key. CP answers `status: READY`
// (ProviderConnection.STATUS_READY, openapi ProviderConnectionView enum) while this module
// compared against lowercase 'ready', so every successful verify was reported as a failure and
// `provider list` disagreed with `provider verify` about the same record. These tests state the
// contract's uppercase values directly; the fixtures used to mirror the CLI's mistake, which is
// precisely why the whole suite stayed green while the bug shipped.
test('provider verify accepts the contract READY status (uppercase), so list and verify agree', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const added = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  // create+verify already succeeded; the point is that the CLI must report it as success.
  assert.equal(added.exitCode, 0);
  assert.equal(added.data.connection.status, 'READY');

  const verified = await runCommand(['provider', 'verify', 'connection-1'], { env: cp.env, promptSecret: noPrompt });
  assert.equal(verified.exitCode, 0);
  assert.equal(verified.data.connection.status, 'READY');

  // Criterion 4: both readings of the same connection must agree.
  const listed = await runCommand(['provider', 'list', '--scope', 'USER'], { env: cp.env, promptSecret: noPrompt });
  assert.equal(listed.exitCode, 0);
  assert.equal(listed.data.connections[0].status, verified.data.connection.status);
});


test('provider verify fails on every non-READY status in the contract enum, naming the status', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  // Closed enumeration of CP's non-READY states. VERIFYING is the one that matters most: it is a
  // non-terminal state, and a comparator written as `status !== 'ready' && status !== 'verifying'`
  // (or any future allow-list) would silently swallow it. Equivalence must be exact.
  const failures = [
    { status: 'UNVERIFIED', lastErrorCode: null },
    { status: 'VERIFYING', lastErrorCode: null },
    { status: 'INVALID_CREDENTIALS', lastErrorCode: 'LLM_CREDENTIALS_INVALID' },
    { status: 'UNREACHABLE', lastErrorCode: 'LLM_PROVIDER_UNREACHABLE' },
    { status: 'DISABLED', lastErrorCode: null },
  ];
  for (const failure of failures) {
    const fetchImpl = async (url, options) => {
      if (String(url).endsWith('/connection-1/verify') && options.method === 'POST') {
        return new Response(JSON.stringify({
          connection: createView('connection-1', failure),
          models: [],
        }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      return fetch(url, options);
    };
    const result = await runCommand(['provider', 'verify', 'connection-1'], { env: cp.env, fetchImpl, promptSecret: noPrompt });
    assert.equal(result.exitCode, 1, `${failure.status} must be reported as a failure`);
    assert.equal(result.error.code, 'PROVIDER_VERIFY_FAILED', `${failure.status} must fail on the verify step`);
    // The message has to name the status; otherwise a user cannot tell which state it stopped in.
    assert.equal(result.error.message.includes(`status=${failure.status}`), true,
      `message must name the observed status, got: ${result.error.message}`);
    assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
  }
});


test('provider add fails with the credential status when CP rejects the key at verify time', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  // Wrong-key leg, modelled on the real chain: CP stores whatever key it is given and only
  // discovers the key is bad when /verify calls the provider's /models endpoint and gets 401,
  // which maps to INVALID_CREDENTIALS + LLM_CREDENTIALS_INVALID (ProviderConnectionService
  // .markVerificationFailure). The create itself still returns 201, so the CLI must fail on the
  // verify step - and it must never degrade into 'created-and-verified'.
  const badKey = 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx';
  const fetchImpl = async (url, options) => {
    if (String(url).endsWith('/api/v1/provider-connections') && options.method === 'POST') {
      const created = createView('connection-1', { status: 'VERIFYING' });
      cp.state.connections.push(created);
      return new Response(JSON.stringify(created), { status: 201, headers: { 'Content-Type': 'application/json' } });
    }
    if (String(url).endsWith('/connection-1/verify') && options.method === 'POST') {
      const failed = { ...cp.state.connections[0], status: 'INVALID_CREDENTIALS', lastErrorCode: 'LLM_CREDENTIALS_INVALID' };
      return new Response(JSON.stringify({ connection: failed, models: [] }),
        { status: 200, headers: { 'Content-Type': 'application/json' } });
    }
    return fetch(url, options);
  };
  const result = await runCommand([
    'provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo',
    '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: { ...cp.env, XIHE_XIAOMI_API_KEY: badKey }, fetchImpl, promptSecret: noPrompt });

  assert.equal(result.exitCode, 1);
  assert.notEqual(result.data?.action, 'created-and-verified');
  assert.equal(result.error.code, 'PROVIDER_VERIFY_FAILED');
  assert.equal(result.error.details.providerErrorCode, 'LLM_CREDENTIALS_INVALID');
  // Criterion 2: the credential-class status must be named, not swallowed into a generic failure.
  assert.equal(result.error.message.includes('status=INVALID_CREDENTIALS'), true,
    `message must name INVALID_CREDENTIALS, got: ${result.error.message}`);
  assert.equal(result.error.message.includes('lastErrorCode=LLM_CREDENTIALS_INVALID'), true,
    `message must name the provider error code, got: ${result.error.message}`);
  // Credential hygiene: neither the bad key nor the real one may reach the output.
  assert.equal(JSON.stringify(result).includes(badKey), false);
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('invalid CP JSON is reported without exposing the response body', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const fetchImpl = async (url, options) => {
    if (String(url).endsWith('/api/v1/provider-catalog')) {
      return new Response(TEST_KEY, { status: 200, headers: { 'Content-Type': 'application/json' } });
    }
    return fetch(url, options);
  };
  const result = await runCommand(['provider', 'add', 'xiaomi', '--scope', 'USER', '--label', 'local'], {
    env: cp.env,
    fetchImpl,
    promptSecret: noPrompt,
  });
  assert.equal(result.error.code, 'CP_RESPONSE_INVALID');
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
  assert.equal(cp.state.createRequests, 0);
});


test('provider delete shows impact, requires confirmation, and deletes after --yes', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const blocked = await runCommand(['provider', 'delete', 'connection-1'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(blocked.error.code, 'CONFIRMATION_REQUIRED');
  assert.equal(cp.state.deleteImpactRequests, 1);
  assert.equal(cp.state.deleteRequests, 0);

  const confirmedResult = await runCommand(['provider', 'delete', 'connection-1', '--yes'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(confirmedResult.exitCode, 0);
  assert.equal(confirmedResult.data.action, 'deleted');
  assert.equal(cp.state.deleteRequests, 1);
  assert.equal(cp.state.deleteImpactRequests, 2);
});


test('provider delete supports interactive confirmation and maps 409 without leaking detail', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const confirmed = await runCommand(['provider', 'delete', 'connection-1'], {
    env: cp.env,
    promptSecret: noPrompt,
    confirmAction: async () => {},
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(confirmed.exitCode, 0);
  assert.equal(cp.state.deleteRequests, 1);

  cp.state.deleteStatus = 409;
  cp.state.deleteBody = {
    code: 'CONNECTION_IN_USE',
    sessionCount: 2,
    connectionId: 'connection-1',
    requestId: 'req-9',
    detail: TEST_KEY,
  };
  const blocked = await runCommand(['provider', 'delete', 'connection-1', '--yes', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(blocked.error.code, 'CONNECTION_IN_USE');
  assert.equal(blocked.error.details.sessionCount, 2);
  assert.equal(blocked.error.details.connectionId, 'connection-1');
  assert.equal(blocked.error.details.requestId, 'req-9');
  assert.equal(JSON.stringify(blocked).includes(TEST_KEY), false);
});
