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


test('dev init sends the default connection key too', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand([
    'dev', 'init', '--provider', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.action, 'created-and-verified');
  assert.equal(cp.state.lastCreateBody.connectionKey, 'default');
});


test('dev init reuses an existing connection and does not update its key', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  let helperSpawnCount = 0;
  const options = ['dev', 'init', '--provider', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY'];
  const first = await runCommand(options, { env: cp.env, promptSecret: noPrompt, spawnSyncImpl: () => { helperSpawnCount += 1; } });
  const second = await runCommand(options, { env: cp.env, promptSecret: noPrompt, spawnSyncImpl: () => { helperSpawnCount += 1; } });

  assert.equal(first.exitCode, 0);
  assert.equal(second.exitCode, 0);
  assert.equal(second.data.action, 'reused-and-verified');
  assert.equal(second.data.warnings.length, 1);
  assert.equal(cp.state.createRequests, 1);
  assert.equal(cp.state.patchRequests, 0);
  assert.equal(cp.state.connections.length, 1);
  assert.equal(helperSpawnCount, 0);
});


test('concurrent dev init reconciles create conflict without duplicate records', async (t) => {
  const cp = await startCpMock({ barrierFirstTwoLists: true });
  t.after(cp.close);
  cp.state.connections.push(createView('workspace-connection', { scope: 'WORKSPACE', label: 'Do not modify' }));
  const args = ['dev', 'init', '--provider', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY'];
  const [left, right] = await Promise.all([
    runCommand(args, { env: cp.env, promptSecret: noPrompt }),
    runCommand(args, { env: cp.env, promptSecret: noPrompt }),
  ]);

  assert.equal(left.exitCode, 0);
  assert.equal(right.exitCode, 0);
  assert.equal(cp.state.createRequests, 2);
  assert.equal(cp.state.connections.length, 2);
  assert.equal(cp.state.connections.filter((item) => item.scope === 'USER').length, 1);
  assert.equal(cp.state.connections.find((item) => item.id === 'workspace-connection').label, 'Do not modify');
  assert.equal(cp.state.verifyRequests, 2);
});


test('dev init reconciles a lost create response and does not replay POST', async (t) => {
  const cp = await startCpMock({ dropCreateResponse: true });
  t.after(cp.close);
  const result = await runCommand([
    'dev', 'init', '--provider', 'xiaomi', '--scope', 'USER', '--label', 'XH local MiMo', '--api-key-env', 'XIHE_XIAOMI_API_KEY',
  ], { env: cp.env, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.connection.id, 'connection-1');
  assert.equal(cp.state.createRequests, 1);
  assert.equal(cp.state.connections.length, 1);
  assert.equal(cp.state.verifyRequests, 1);
});


test('dev init reconciles an HTTP 5xx after create without replaying POST', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const fetchImpl = async (url, options) => {
    if (String(url).endsWith('/api/v1/provider-connections') && options.method === 'POST') {
      cp.state.createRequests += 1;
      cp.state.connections.push(createView('connection-1'));
      return new Response(JSON.stringify({ code: 'INTERNAL_ERROR', detail: TEST_KEY }), {
        status: 500,
        headers: { 'Content-Type': 'application/problem+json' },
      });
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
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('dev check does not create the host root or print environment secrets', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const absentRoot = path.join(tmpdir(), `xihe-cli-check-${process.pid}-absent`);
  const result = await runCommand(['dev', 'check', '--json'], {
    env: { ...cp.env, XIHE_WORKSPACE_HOST_ROOT: absentRoot, XIHE_XIAOMI_API_KEY: TEST_KEY },
    spawnSyncImpl: () => ({ status: 0, stdout: 'tool version\n', stderr: '' }),
    portProbeFn: async () => ({ free: true }),
    promptSecret: noPrompt,
  });

  assert.equal(fs.existsSync(absentRoot), false);
  assert.equal(result.data.checks.find((check) => check.name === 'Xiaomi API key in current process').status, 'present');
  assert.equal(JSON.stringify(result).includes(TEST_KEY), false);
});


test('dev check reports the frozen docker workspace backend by default', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand(['dev', 'check', '--json'], {
    env: { ...cp.env },
    spawnSyncImpl: () => ({ status: 0, stdout: 'tool version\n', stderr: '' }),
    portProbeFn: async () => ({ free: true }),
    promptSecret: noPrompt,
  });

  const backend = result.data.checks.find((check) => check.name === 'workspace-backend');
  assert.ok(backend, 'workspace-backend check must be present');
  assert.equal(backend.status, 'docker=disabled (frozen) / direct_attach=available');
  assert.deepEqual(result.data.workspaceBackend, {
    docker: 'disabled',
    dockerFrozen: true,
    directAttach: 'available',
  });
  assert.match(backend.hint, /direct_attach/);
});


test('dev check reports an enabled docker backend when explicitly injected', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand(['dev', 'check', '--json'], {
    env: { ...cp.env, XIHE_WORKSPACE_DOCKER_BACKEND: 'enabled' },
    spawnSyncImpl: () => ({ status: 0, stdout: 'tool version\n', stderr: '' }),
    portProbeFn: async () => ({ free: true }),
    promptSecret: noPrompt,
  });

  const backend = result.data.checks.find((check) => check.name === 'workspace-backend');
  assert.equal(backend.status, 'docker=enabled / direct_attach=available');
  assert.equal(result.data.workspaceBackend.dockerFrozen, false);
  assert.equal(backend.hint, undefined);
});


test('dev check reports an actionable owner hint for occupied ports', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand(['dev', 'check', '--json'], {
    env: { ...cp.env },
    spawnSyncImpl: (command) => {
      if (command === 'netstat') {
        return { status: 0, stdout: '  TCP    127.0.0.1:12630    0.0.0.0:0    LISTENING    4321\n', stderr: '' };
      }
      if (command === 'tasklist') {
        return { status: 0, stdout: '"node.exe","4321","Console","1","10,000 K"\n', stderr: '' };
      }
      return { status: 0, stdout: 'tool version\n', stderr: '' };
    },
    portProbeFn: async (port) => (port === 12630 ? { free: false, occupied: true } : { free: true }),
    httpProbeFn: async (url) => (url.includes(':12630/') ? 'unresponsive' : 'ready'),
    tcpProbeFn: async () => 'listening',
    promptSecret: noPrompt,
  });

  const ui = result.data.checks.find((check) => check.category === 'port' && check.name === 'UI');
  assert.equal(ui.status, 'occupied-unresponsive');
  assert.deepEqual(ui.owner, { pid: 4321, process: 'node.exe' });
  assert.match(ui.hint, /端口 12630 被 node\.exe \(pid 4321\) 占用/);
  assert.match(ui.hint, /XIHE_UI_PORT/);
  assert.equal(result.exitCode, 1, 'an occupied-unresponsive port keeps the preflight red');
});


test('dev check reports env key drift between .env.dev and .env.example', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  const result = await runCommand(['dev', 'check', '--json'], {
    env: { ...cp.env },
    spawnSyncImpl: () => ({ status: 0, stdout: 'tool version\n', stderr: '' }),
    portProbeFn: async () => ({ free: true }),
    promptSecret: noPrompt,
  });
  const keyCheck = result.data.checks.find((check) => check.name === 'env key set (.env.dev vs .env.example)');
  assert.ok(keyCheck, 'env key set check must be present');
  // 仓库内两侧当前一致；若新增/删除键未同步，此断言会变成 drift 并提示缺哪些键。
  assert.equal(keyCheck.status, 'ok');
});


test('config import invokes the existing helper without putting the password in argv', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  let invocation;
  const result = await runCommand(['config', 'import', 'mise.toml'], {
    env: cp.env,
    promptSecret: noPrompt,
    spawnSyncImpl: (command, args, options) => {
      invocation = { command, args, options };
      return { status: 0, stdout: '', stderr: '' };
    },
  });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.importedFile, 'mise.toml');
  assert.equal(invocation.args.includes(TEST_PASSWORD), false);
  assert.equal(invocation.options.env.XIHE_DEV_ADMIN_PASSWORD, TEST_PASSWORD);
});


test('config import maps an ambiguous helper outcome without retrying', async () => {
  let helperCalls = 0;
  const result = await runCommand(['config', 'import', 'mise.toml'], {
    env: { XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    spawnSyncImpl: () => { helperCalls += 1; return { status: 70, stdout: '', stderr: 'OPERATION_OUTCOME_UNKNOWN' }; },
  });
  assert.equal(result.error.code, 'OPERATION_OUTCOME_UNKNOWN');
  assert.equal(helperCalls, 1);
});


test('config import timeout reports unknown outcome and is not replayed', async (t) => {
  const cp = await startCpMock();
  t.after(cp.close);
  let calls = 0;
  const result = await runCommand(['config', 'import', 'mise.toml'], {
    env: cp.env,
    promptSecret: noPrompt,
    spawnSyncImpl: () => {
      calls += 1;
      return { error: { code: 'ETIMEDOUT' }, status: null, stdout: '', stderr: '' };
    },
  });
  assert.equal(calls, 1);
  assert.equal(result.error.code, 'OPERATION_OUTCOME_UNKNOWN');
  assert.equal(JSON.stringify(result).includes(TEST_PASSWORD), false);
});


test('config import helper omits API key fragments and reports ambiguous 5xx outcomes', async (t) => {
  const cp = await startCpMock();
  const tempDirectory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-config-import-'));
  const configPath = path.join(tempDirectory, 'config.jsonc');
  const configSecret = 'APIKEY_SECRET_SENTINEL_29bf71';
  fs.writeFileSync(configPath, JSON.stringify({ 'llm-provider': { xiaomiApiKey: configSecret } }));
  t.after(async () => {
    await cp.close();
    fs.rmSync(tempDirectory, { recursive: true, force: true });
  });

  const success = await runImportHelper(configPath, cp.env);
  assert.equal(success.code, 0);
  assert.equal(cp.state.configImportRequests, 1);
  assert.equal(cp.state.importedConfig['llm-provider'].xiaomiApiKey, configSecret);
  // The summary reports imported/domains/llmProfile instead of per-key present/absent
  // lines, and must never surface the key name or any fragment of its value.
  assert.match(success.stdout, /imported\s+: 1/);
  assert.match(success.stdout, /domains\s+: llm-provider/);
  assert.equal(success.stdout.includes('xiaomiApiKey'), false);
  assert.equal(success.stdout.includes(configSecret), false);
  assert.equal(success.stdout.includes(configSecret.slice(0, 6)), false);
  assert.equal(success.stdout.includes(configSecret.slice(-6)), false);

  cp.state.configImportStatus = 500;
  const ambiguous = await runImportHelper(configPath, cp.env);
  assert.equal(ambiguous.code, 70);
  assert.match(ambiguous.stderr, /OPERATION_OUTCOME_UNKNOWN/);
  assert.equal(cp.state.configImportRequests, 2);
  assert.equal(ambiguous.stderr.includes(configSecret), false);
});


test('real test preflight refuses missing key without starting runner', async () => {
  let spawnCount = 0;
  const result = await runCommand(['test', 'real', 'e2e/real/real-tool-roundtrip.spec.ts'], {
    env: { XIHE_E2E_REAL_ROUTE: 'openai-compat' },
    spawnImpl: () => { spawnCount += 1; throw new Error('should not spawn'); },
  });
  assert.equal(result.error.code, 'REAL_PROVIDER_KEY_REQUIRED');
  assert.equal(spawnCount, 0);
});


test('real test forwards explicit real mode and disables Playwright retries', async () => {
  let spawnArgs;
  let hostSpawnsEnv;
  let stdout = '';
  const stdoutSink = { write: (chunk) => { stdout += chunk.toString(); return true; } };
  const stderrSink = { write: () => true };
  const spawnImpl = (_command, args, options) => {
    spawnArgs = args;
    hostSpawnsEnv = options.env;
    assert.equal(options.env.XIHE_E2E_LLM_MODE, 'real');
    const child = new EventEmitter();
    child.stdout = new PassThrough();
    child.stderr = new PassThrough();
    child.kill = () => true;
    setImmediate(() => {
      child.stdout.write('output: test-provider-');
      child.stdout.write('secret-value\n');
      child.stdout.end();
      child.stderr.end();
      setImmediate(() => child.emit('close', 0, null));
    });
    return child;
  };
  const result = await runCommand(['test', 'real', 'e2e/real/real-tool-roundtrip.spec.ts', '--route', 'openai-compat'], {
    env: { XIHE_E2E_REAL_XIAOMI_KEY: 'test-provider-secret-value', XIHE_E2E_REAL_ROUTE: 'openai-compat' },
    spawnImpl,
    stdout: stdoutSink,
    stderr: stderrSink,
  });
  assert.equal(result.exitCode, 0);
  // The xhkit `e2e-host.mts` runner was retired; `test real` now drives Playwright directly
  // against a stack the caller already owns, so the runner flags became external-server env.
  assert.equal(spawnArgs.includes('--llm-mode=real'), false);
  assert.ok(spawnArgs.includes('--retries=0'));
  assert.ok(spawnArgs.includes('e2e/real/real-tool-roundtrip.spec.ts'));
  assert.equal(hostSpawnsEnv?.XIHE_E2E_PROFILE, 'host');
  assert.equal(hostSpawnsEnv?.XIHE_E2E_EXTERNAL_SERVER, '1');
  assert.match(stdout, /Real test preflight: spec=e2e\/real\/real-tool-roundtrip\.spec\.ts route=openai-compat mode=real retries=0/);
  assert.equal(stdout.includes('test-provider-secret-value'), false);
});


test('real runner failure is returned without replaying the spec', async () => {
  let spawnCount = 0;
  const spawnImpl = () => {
    spawnCount += 1;
    const child = new EventEmitter();
    child.stdout = new PassThrough();
    child.stderr = new PassThrough();
    child.kill = () => true;
    setImmediate(() => {
      child.stdout.end();
      child.stderr.end();
      setImmediate(() => child.emit('close', 1, null));
    });
    return child;
  };
  const result = await runCommand(['test', 'real', 'e2e/real/real-tool-roundtrip.spec.ts'], {
    env: { XIHE_E2E_REAL_XIAOMI_KEY: TEST_KEY, XIHE_E2E_REAL_ROUTE: 'openai-compat' },
    spawnImpl,
    stdout: { write: () => true },
    stderr: { write: () => true },
  });
  assert.equal(result.exitCode, 1);
  assert.equal(spawnCount, 1);
});


test('invalid real route fails preflight without starting the host runner', async () => {
  let spawnCount = 0;
  const result = await runCommand(['test', 'real', 'e2e/real/real-tool-roundtrip.spec.ts', '--route', 'unknown'], {
    env: { XIHE_E2E_REAL_XIAOMI_KEY: TEST_KEY },
    spawnImpl: () => { spawnCount += 1; throw new Error('should not spawn'); },
  });
  assert.equal(result.error.code, 'REAL_PROVIDER_ROUTE_REQUIRED');
  assert.equal(spawnCount, 0);
});
