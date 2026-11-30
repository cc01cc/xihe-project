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


test('PLAN-0643 V36: config get effective view includes envOverridden, the single layer does not', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const effective = await runCommand(['config', 'get', 'agent-runtime', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(effective.exitCode, 0, JSON.stringify(effective.error));
  assert.equal(effective.data.kind, 'config-get');
  assert.equal(effective.data.layer, 'effective');
  assert.equal(effective.data.entries.runMaxTurns, '12', 'the env value wins the merged view');
  assert.equal(effective.data.envOverridden.runMaxTurns, '12');
  assert.equal(cp.state.lastConfigQuery.get('includeMeta'), 'true');
  assert.equal(cp.state.lastConfigQuery.get('layer'), null);

  const layered = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'instance', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(layered.exitCode, 0, JSON.stringify(layered.error));
  assert.equal(layered.data.layer, 'instance');
  assert.equal(layered.data.entries.runMaxTurns, '10', 'the raw instance row has no env overlay');
  assert.equal(layered.data.envOverridden, undefined);
  assert.equal(cp.state.lastConfigQuery.get('layer'), 'instance');
  assert.equal(cp.state.lastConfigQuery.get('includeMeta'), null);

  const optIn = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'instance', '--include-meta', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(optIn.data.includeMeta, true);
  assert.equal(cp.state.lastConfigQuery.get('includeMeta'), 'true');
});


test('PLAN-0643 V37: a non-ADMIN instance-layer 403 is surfaced as FORBIDDEN', async (t) => {
  const cp = await startConfigCpMock({ configGetStatus: 403, configGetCode: 'FORBIDDEN' });
  t.after(cp.close);

  const result = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'instance', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(result.exitCode, 1, JSON.stringify(result.error));
  assert.equal(result.error.code, 'FORBIDDEN');
  assert.equal(result.error.details.status, 403);
  assert.equal(JSON.stringify(result).includes('must not be printed'), false, 'CP detail must not enter the result');

  // The printed CLI boundary must keep both the machine-readable envelope and the
  // human-readable stderr line; asserting only runCommand's return would not prove
  // that `--json` and stderr still carry the CP code.
  const baseUrl = `http://127.0.0.1:${cp.env.XIHE_CP_PORT}`;
  const token = tempTokenFile();
  t.after(token.cleanup);
  fs.writeFileSync(token.file, JSON.stringify({
    version: 1,
    tokens: {
      [baseUrl]: {
        token: 'test-access-token',
        email: null,
        expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
        obtainedAt: new Date().toISOString(),
      },
    },
  }));
  const runSpawned = async (argv) => {
    const child = spawn(process.execPath, ['packages/xihe-cli/bin.mjs', ...argv], {
      cwd: process.cwd(),
      env: { ...process.env, XIHE_CP_URL: baseUrl, XIHE_CLI_TOKEN_FILE: token.file },
      windowsHide: true,
    });
    let stdout = '';
    let stderr = '';
    child.stdout.setEncoding('utf8');
    child.stderr.setEncoding('utf8');
    child.stdout.on('data', (chunk) => { stdout += chunk; });
    child.stderr.on('data', (chunk) => { stderr += chunk; });
    const status = await new Promise((resolve, reject) => {
      child.on('error', reject);
      child.on('close', resolve);
    });
    return { status, stdout, stderr };
  };

  const jsonRun = await runSpawned(['config', 'get', 'agent-runtime', '--layer', 'instance', '--json']);
  assert.equal(jsonRun.status, 1, `stdout=${jsonRun.stdout}\nstderr=${jsonRun.stderr}`);
  const envelope = JSON.parse(jsonRun.stdout);
  assert.deepEqual(Object.keys(envelope).sort(), ['error', 'ok']);
  assert.equal(envelope.ok, false);
  assert.equal(envelope.error.code, 'FORBIDDEN', `stdout=${jsonRun.stdout}\nstderr=${jsonRun.stderr}`);
  assert.equal(jsonRun.stderr.includes('must not be printed'), false, 'JSON stderr must not echo CP detail');

  // `--json` intentionally writes only the machine envelope; the human face must
  // still put the same CP code on stderr instead of swallowing the failure.
  const humanRun = await runSpawned(['config', 'get', 'agent-runtime', '--layer', 'instance']);
  assert.equal(humanRun.status, 1, `stdout=${humanRun.stdout}\nstderr=${humanRun.stderr}`);
  assert.equal(humanRun.stdout, '');
  assert.match(humanRun.stderr, /\[FORBIDDEN\] CP request failed \(HTTP 403\)\./);
  assert.equal(humanRun.stderr.includes('must not be printed'), false, 'human stderr must not echo CP detail');
});


test('PLAN-0643 V38: explicit-only domains pass --layer through to the CP read', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const result = await runCommand(['config', 'get', 'agent-templates', '--layer', 'instance', '--workspace', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.entries['tpl.default'], 'base-v2');
  assert.equal(cp.state.lastConfigQuery.get('layer'), 'instance');
  assert.equal(cp.state.lastConfigQuery.get('workspaceId'), 'ws-1');
});


test('PLAN-0643 V39: --layer user read succeeds while config set --layer user is a usage error before any request', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const read = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'user', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(read.exitCode, 0, JSON.stringify(read.error));
  assert.equal(read.data.layer, 'user');

  const rejected = await runCommand(['config', 'set', 'agent-runtime', 'runMaxTurns', '5', '--layer', 'user'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(rejected.exitCode, 2);
  assert.equal(rejected.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.instancePutRequests, 0, 'the user-layer write is rejected CLI-side (T2.6 boundary)');
});


test('PLAN-0643 V40: config set round-trips the instance rows and config unset removes the key', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const set = await runCommand(['config', 'set', 'agent-runtime', 'runMaxTurns', '5', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(set.exitCode, 0, JSON.stringify(set.error));
  assert.equal(set.data.kind, 'config-set');
  assert.equal(set.data.before, '10');
  assert.equal(set.data.after, '5');
  assert.equal(set.data.changed, true);
  assert.equal(set.data.verified, true);
  assert.deepEqual(cp.state.lastPutBody, { rateLimitPerMin: '3', runMaxTurns: '5' });
  assert.equal(cp.state.lastPutDomain, 'agent-runtime');

  cp.state.lastConfigQuery = null;
  const readBack = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'instance', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(readBack.data.entries.runMaxTurns, '5');

  const unset = await runCommand(['config', 'unset', 'agent-runtime', 'runMaxTurns', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(unset.exitCode, 0, JSON.stringify(unset.error));
  assert.equal(unset.data.status, 'ok');
  assert.equal(cp.state.lastDeleteKey, 'runMaxTurns');

  const afterUnset = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'instance', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(afterUnset.data.entries.runMaxTurns, undefined);
  assert.equal(afterUnset.data.entries.rateLimitPerMin, '3', 'the untouched key survives the whole-domain write');
});


test('PLAN-0643 V41: a locked key keeps the CP 409 code and hints at config-locks (set)', async (t) => {
  const cp = await startConfigCpMock({ putInstanceStatus: 409, putInstanceCode: 'CONFIG_KEY_LOCKED' });
  t.after(cp.close);
  const stderr = sink();

  const result = await runCommand(['config', 'set', 'agent-runtime', 'runMaxTurns', '5'], {
    env: cp.env, promptSecret: noPrompt, stderr,
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'CONFIG_KEY_LOCKED');
  assert.match(stderr.text(), /config-locks/);
});


test('PLAN-0643 V41: config unset keeps CONFIG_ENV_LOCKED and hints at config-locks', async (t) => {
  const cp = await startConfigCpMock({ deleteKeyStatus: 409, deleteKeyCode: 'CONFIG_ENV_LOCKED' });
  t.after(cp.close);
  const stderr = sink();

  const result = await runCommand(['config', 'unset', 'agent-runtime', 'runMaxTurns'], {
    env: cp.env, promptSecret: noPrompt, stderr,
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'CONFIG_ENV_LOCKED');
  assert.match(stderr.text(), /config-locks/);
});


test('PLAN-0643 V42: config meta defaults to the instance layer and reports source/locked/writable', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const result = await runCommand(['config', 'meta', 'agent-runtime', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'config-meta');
  assert.equal(result.data.layer, 'instance');
  assert.equal(cp.state.lastMetaQuery.get('layer'), 'instance');
  assert.equal(result.data.keys.length, 3);
  assert.deepEqual(
    result.data.keys.map((entry) => ({ source: entry.source, locked: entry.locked, writable: entry.writable })),
    [
      { source: 'env', locked: true, writable: false },
      { source: 'instance', locked: false, writable: true },
      { source: 'default', locked: false, writable: true },
    ],
  );
});


test('PLAN-0643 V43: config export stays instance-only (--layer user answers 2)', async () => {
  const result = await runCommand(['config', 'export', '--layer', 'user'], {
    env: {}, promptSecret: noPrompt,
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
});


test('PLAN-0643 V43: config-locks list forwards the optional domain filter', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const all = await runCommand(['config-locks', 'list', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(all.exitCode, 0, JSON.stringify(all.error));
  assert.equal(all.data.kind, 'config-locks-list');
  assert.equal(all.data.revision, 3);
  assert.equal(all.data.keys.length, 2);
  assert.equal(cp.state.lastLocksQuery.get('domain'), null);

  const filtered = await runCommand(['config-locks', 'list', 'agent-runtime', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(filtered.data.domain, 'agent-runtime');
  assert.equal(cp.state.lastLocksQuery.get('domain'), 'agent-runtime');
});


test('PLAN-0643 V43: config-locks set requires --reason and forwards the lock request body', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const missing = await runCommand(['config-locks', 'set', 'agent-runtime', 'runMaxTurns', '--value', '5'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(missing.exitCode, 2);
  assert.equal(missing.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.locksSetRequests, 0);

  const set = await runCommand(['config-locks', 'set', 'agent-runtime', 'runMaxTurns', '--reason', 'pin for demo', '--value', '5', '--revision', '2', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(set.exitCode, 0, JSON.stringify(set.error));
  assert.equal(set.data.kind, 'config-locks-set');
  assert.equal(set.data.locked, true);
  assert.deepEqual(cp.state.lastLocksPutBody, { reason: 'pin for demo', value: '5', revision: 2 });
  assert.match(cp.state.lastLocksPutPath, /\/api\/v1\/config-locks\/agent-runtime\/runMaxTurns$/);
});


test('PLAN-0643 V43: config-locks delete forwards revision and clearValue as query parameters', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const result = await runCommand(['config-locks', 'delete', 'agent-runtime', 'runMaxTurns', '--revision', '2', '--clear-value', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.status, 'ok');
  assert.equal(result.data.clearValue, true);
  assert.equal(cp.state.lastLocksDeleteQuery.get('revision'), '2');
  assert.equal(cp.state.lastLocksDeleteQuery.get('clearValue'), 'true');
});


test('PLAN-0643 V43 fix: a 13-digit CP revision (epoch millis) is forwarded as-is', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const result = await runCommand(['config-locks', 'delete', 'agent-runtime', 'runMaxTurns', '--revision', '1793960949576', '--clear-value', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(cp.state.lastLocksDeleteQuery.get('revision'), '1793960949576');
  assert.equal(cp.state.lastLocksDeleteQuery.get('clearValue'), 'true');
});


test('PLAN-0643 V43 fix: a non-numeric --revision is a usage error before any request', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const result = await runCommand(['config-locks', 'delete', 'agent-runtime', 'runMaxTurns', '--revision', 'soon', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.match(result.error.message, /non-negative integer/);
  assert.equal(cp.state.locksDeleteRequests, 0, 'a usage error must not reach the CP');
});


test('PLAN-0643 V43 fix: a 20-digit --revision is rejected as a usage error', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const result = await runCommand(['config-locks', 'delete', 'agent-runtime', 'runMaxTurns', '--revision', '1'.repeat(20), '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.match(result.error.message, /non-negative integer/);
  assert.equal(cp.state.locksDeleteRequests, 0, 'a usage error must not reach the CP');
});


test('PLAN-0643 V11: config get injects workspaceId as a query from --workspace and XIHE_WORKSPACE_ID', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const flag = await runCommand(['config', 'get', 'agent-runtime', '--layer', 'workspace', '--workspace', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(flag.exitCode, 0, JSON.stringify(flag.error));
  assert.equal(flag.data.workspaceId, 'ws-1');
  assert.equal(cp.state.lastConfigQuery.get('workspaceId'), 'ws-1');

  const fromEnv = await runCommand(['--workspace', 'ws-lead', 'config', 'get', 'agent-runtime', '--layer', 'workspace', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(fromEnv.data.workspaceId, 'ws-lead', 'the leading global --workspace lands in the same query');
  assert.equal(cp.state.lastConfigQuery.get('workspaceId'), 'ws-lead');
});


test('PLAN-0643 T2.4: config put writes the whole user domain from --file', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);
  const file = writeTempEntriesFile(t, { defaultModel: 'xiaomi:mimo-v2', retryLimit: '2' });

  const result = await runCommand(['config', 'put', 'llm-provider', '--layer', 'user', '--file', file, '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.kind, 'config-put');
  assert.equal(result.data.layer, 'user');
  assert.equal(result.data.keys, 2);
  assert.deepEqual(cp.state.lastDomainPutBody, { defaultModel: 'xiaomi:mimo-v2', retryLimit: '2' });
  assert.equal(cp.state.lastDomainPutLayer, 'user');
  assert.equal(cp.state.lastDomainPutDomain, 'llm-provider');
});


test('PLAN-0643 T2.4: config put --layer workspace requires workspace context and rides the query', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);
  const file = writeTempEntriesFile(t, { defaultModel: 'xiaomi:mimo-v2' });

  const missing = await runCommand(['config', 'put', 'llm-provider', '--layer', 'workspace', '--file', file], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(missing.exitCode, 2);
  assert.equal(missing.error.code, 'INVALID_ARGUMENT');
  assert.equal(cp.state.domainPutRequests, 0);

  const ok = await runCommand(['config', 'put', 'llm-provider', '--layer', 'workspace', '--file', file, '--workspace', 'ws-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(ok.exitCode, 0, JSON.stringify(ok.error));
  assert.equal(cp.state.lastDomainPutQuery.get('workspaceId'), 'ws-1');
  assert.equal(cp.state.lastDomainPutLayer, 'workspace');
});


test('PLAN-0643 T2.4: config put rejects the instance layer, a missing file and malformed entries', async (t) => {
  const cp = await startConfigCpMock();
  t.after(cp.close);

  const instance = await runCommand(['config', 'put', 'llm-provider', '--layer', 'instance', '--file', 'x.json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(instance.exitCode, 2);
  assert.equal(instance.error.code, 'INVALID_ARGUMENT');
  assert.match(instance.error.message, /config set/);

  const noFile = await runCommand(['config', 'put', 'llm-provider', '--layer', 'user'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(noFile.exitCode, 2);
  assert.equal(cp.state.domainPutRequests, 0);

  const badJson = await runCommand(['config', 'put', 'llm-provider', '--layer', 'user', '--file', writeTempEntriesFile(t, 'not json')], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(badJson.exitCode, 2);

  const nonString = await runCommand(['config', 'put', 'llm-provider', '--layer', 'user', '--file', writeTempEntriesFile(t, { retryLimit: 2 })], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(nonString.exitCode, 2);
  assert.match(nonString.error.message, /retryLimit/);
  assert.equal(cp.state.domainPutRequests, 0);
});


test('PLAN-0643 T2.7: unknown config and config-locks commands answer 2', async () => {
  const configUnknown = await runCommand(['config', 'nosuch'], { env: {}, promptSecret: noPrompt });
  assert.equal(configUnknown.exitCode, 2);
  assert.match(configUnknown.error.message, /get\/set\/unset\/meta\/put\/import\/export/);

  const locksUnknown = await runCommand(['config-locks', 'nosuch'], { env: {}, promptSecret: noPrompt });
  assert.equal(locksUnknown.exitCode, 2);
  assert.match(locksUnknown.error.message, /list\/set\/delete/);
});


test('PLAN-0643 T2.1: CP 4xx error codes surface verbatim (INVALID_DOMAIN, locks 403)', async (t) => {
  const cp = await startConfigCpMock({ locksStatus: 403 });
  t.after(cp.close);

  const domain = await runCommand(['config', 'get', 'not-a-domain', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(domain.exitCode, 1);
  assert.equal(domain.error.code, 'INVALID_DOMAIN', 'preserveServerCodes keeps the CP body code');
  assert.equal(domain.error.details.status, 400);

  const locks = await runCommand(['config-locks', 'list'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(locks.exitCode, 1);
  assert.equal(locks.error.code, 'FORBIDDEN');
});


test('PLAN-0643 T2.7: --json keeps the frozen {ok,data|error} envelope on stdout (spawned CLI)', () => {
  // printResult builds the envelope at print time, so this checks the printed
  // bytes end-to-end with offline commands (version / usage error).
  const env = { ...process.env, XIHE_CLI_TOKEN_CACHE: 'off', XIHE_CP_PORT: '1' };
  const okRun = spawnSync(process.execPath, ['packages/xihe-cli/bin.mjs', 'version', '--json'], {
    cwd: process.cwd(), env, encoding: 'utf8', timeout: 30_000, windowsHide: true,
  });
  assert.equal(okRun.status, 0, okRun.stderr);
  const okEnvelope = JSON.parse(okRun.stdout);
  assert.deepEqual(Object.keys(okEnvelope).sort(), ['data', 'ok']);
  assert.equal(okEnvelope.ok, true);

  const errorRun = spawnSync(process.execPath, ['packages/xihe-cli/bin.mjs', 'config', 'nosuch', '--json'], {
    cwd: process.cwd(), env, encoding: 'utf8', timeout: 30_000, windowsHide: true,
  });
  assert.equal(errorRun.status, 2);
  const errorEnvelope = JSON.parse(errorRun.stdout);
  assert.deepEqual(Object.keys(errorEnvelope).sort(), ['error', 'ok']);
  assert.equal(errorEnvelope.ok, false);
  assert.equal(errorEnvelope.error.code, 'INVALID_ARGUMENT');
});


test('PLAN-0643 V8: --base-url wins over XIHE_CP_URL (auth status reports the chosen base)', async () => {
  const result = await runCommand(['--base-url', 'http://10.1.1.1:9', 'auth', 'status', '--json'], {
    env: { XIHE_CP_URL: 'http://10.2.2.2:8' },
    promptSecret: noPrompt,
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.baseUrl, 'http://10.1.1.1:9');
});


test('PLAN-0643 V9: with no --base-url, XIHE_CP_URL or XIHE_CP_PORT the CLI targets loopback 12631', async () => {
  const result = await runCommand(['auth', 'status', '--json'], {
    env: {},
    promptSecret: noPrompt,
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(result.data.baseUrl, 'http://127.0.0.1:12631');
});
