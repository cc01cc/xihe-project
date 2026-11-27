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


test('PLAN-0643 T1.1: xihe api forwards a GET and returns the {ok,status,body} envelope', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const result = await runCommand(['api', 'GET', '/api/v1/status', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.deepEqual(result.envelope, { ok: true, status: 200, body: { status: 'ok', instance: 'xihe' } });
  assert.equal(cp.state.lastHeaders.authorization, 'Bearer test-token');
});


test('BL-418: --body-file is judged before anything is sent to CP', async (t) => {
  // Three controls. The point of the first two is NOT "it errors" but "nothing left the CLI":
  // body resolution happens at api.mjs:219-233, while login() and the request are at :235/:248,
  // so a bad --body-file must produce zero network traffic. That only became observable once
  // node:fs stopped being an optional injection (before BL-418 the empty default dependency bag
  // threw "No filesystem reader is available" before any of this was reachable).
  const dir = fs.mkdtempSync(path.join(tmpdir(), 'xihe-body-file-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const noPrompt = async () => {
    throw new Error('must not prompt');
  };
  const countingFetch = () => {
    let calls = 0;
    return {
      fetchImpl: async () => {
        calls += 1;
        throw new Error('no request may leave the CLI');
      },
      calls: () => calls,
    };
  };

  // Control 1: the file does not exist.
  const missingFetch = countingFetch();
  const missing = await runCommand(
    ['api', 'POST', '/api/v1/whatever', '--yes', '--body-file', path.join(dir, 'nope.json'), '--json'],
    { env: { XIHE_CP_PORT: '1' }, promptSecret: noPrompt, stderr: sink(), fetchImpl: missingFetch.fetchImpl },
  );
  assert.equal(missing.exitCode, 2);
  assert.equal(missing.error.code, 'API_BODY_INVALID');
  assert.match(missing.error.message, /Cannot read body file/);
  assert.equal(missingFetch.calls(), 0, 'a missing --body-file must not reach the network');

  // Control 2: the file is there but is not JSON.
  const brokenPath = path.join(dir, 'broken.json');
  fs.writeFileSync(brokenPath, '{"a":1,');
  const invalidFetch = countingFetch();
  const invalid = await runCommand(
    ['api', 'POST', '/api/v1/whatever', '--yes', '--body-file', brokenPath, '--json'],
    { env: { XIHE_CP_PORT: '1' }, promptSecret: noPrompt, stderr: sink(), fetchImpl: invalidFetch.fetchImpl },
  );
  assert.equal(invalid.exitCode, 2);
  assert.equal(invalid.error.code, 'API_BODY_INVALID');
  assert.match(invalid.error.message, /must be valid JSON/);
  assert.equal(invalidFetch.calls(), 0, 'invalid --body-file JSON must not reach the network');

  // Control 3: valid JSON really is forwarded — otherwise "sent nothing" above would be vacuous.
  const cp = await startApiEscapeMock();
  t.after(cp.close);
  const goodPath = path.join(dir, 'good.json');
  fs.writeFileSync(goodPath, '{"a":1,"b":[2,3]}');
  const good = await runCommand(['api', 'POST', '/api/v1/whatever', '--yes', '--body-file', goodPath, '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
  });
  assert.equal(good.exitCode, 0, JSON.stringify(good.error));
  assert.equal(cp.state.lastMethod, 'POST');
  const sentBody = typeof cp.state.lastBody === 'string' ? JSON.parse(cp.state.lastBody) : cp.state.lastBody;
  assert.deepEqual(sentBody, { a: 1, b: [2, 3] });
  assert.equal(cp.state.lastHeaders['content-type'], 'application/json');
});


test('PLAN-0643 T1.6: non-2xx answers keep status in the envelope', async (t) => {
  const cp = await startApiEscapeMock({ status: 404 });
  t.after(cp.close);

  const result = await runCommand(['api', 'GET', '/api/v1/nope', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.envelope.ok, false);
  assert.equal(result.envelope.status, 404);
  assert.equal(result.envelope.body.code, 'NOT_FOUND');
});


test('PLAN-0643 T1.1: /api/v1/mcp is denied unless --allow-dangerous is passed', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const denied = await runCommand(['api', 'POST', '/api/v1/mcp', '--yes', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(denied.exitCode, 2);
  assert.equal(denied.error.code, 'API_DANGEROUS_REQUIRES_ALLOW');

  const allowed = await runCommand(['api', 'POST', '/api/v1/mcp', '--yes', '--allow-dangerous', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(allowed.exitCode, 0, JSON.stringify(allowed.error));
  assert.equal(cp.state.lastQuery.get('includeSecrets'), null);
});


test('PLAN-0643 T1.1: the audit line is printed on stderr for every dangerous call', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);
  const stderr = sink();

  await runCommand(['api', 'POST', '/api/v1/mcp', '--yes', '--allow-dangerous', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr,
  });

  assert.match(stderr.text(), /audit: --allow-dangerous/);
});


test('PLAN-0643 T1.1: credential reveal and /internal targets are forbidden', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const reveal = await runCommand(['api', 'POST', '/api/v1/credentials/c-1/reveal', '--yes', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(reveal.exitCode, 2);
  assert.equal(reveal.error.code, 'API_TARGET_INVALID');

  const internal = await runCommand(['api', 'GET', '/internal/v1/status', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(internal.exitCode, 2);
  assert.equal(internal.error.code, 'API_TARGET_INVALID');
});


// V51 (PLAN-0643 audit R1): Node/undici normalise dot segments client-side, so a
// raw-string gate would let `/api/v1/x/%2e%2e/mcp` go out as `/api/v1/mcp`. Every
// non-canonical form must be refused *before* any request is sent.
test('PLAN-0643 V51: percent-encoded / dot-segment targets can never bypass the api gates', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const attempts = [
    ['POST', '/api/v1/x/%2e%2e/mcp', '--yes'], // tool-execution gate (needs --allow-dangerous)
    ['GET', '/api/v1/config/x/%2e%2e/export', ''], // includeSecrets=false force
    ['POST', '/api/v1/credentials/c-1/x/%2e%2e/reveal', '--yes'], // reveal prohibition
    ['GET', '/api/v1/%2e%2e/%2e%2e/internal/v1/agent/health', ''], // service surface
    ['GET', '/api/v1/x/../mcp', ''], // plain dot segment
    ['GET', '/api/v1//status', ''], // empty segment
  ];

  for (const [method, target, extra] of attempts) {
    const args = ['api', method, target, ...(extra === '' ? [] : [extra]), '--json'];
    const result = await runCommand(args, { env: cp.env, promptSecret: noPrompt, stderr: sink() });
    assert.equal(result.exitCode, 2, `${method} ${target} -> ${JSON.stringify(result)}`);
    assert.equal(result.error.code, 'API_TARGET_INVALID', `${method} ${target}`);
  }
  assert.equal(cp.state.requests.length, 0, 'no rejected target may reach the CP');
});


test('PLAN-0643 T1.1: config/export is forced to includeSecrets=false', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const result = await runCommand(['api', 'GET', '/api/v1/config/export', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(cp.state.lastQuery.get('includeSecrets'), 'false');
});


test('PLAN-0643 T1.1: mutating methods require --yes and --body never exists', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const deleteDenied = await runCommand(['api', 'DELETE', '/api/v1/provider-connections/c-1', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(deleteDenied.exitCode, 2);
  assert.equal(deleteDenied.error.code, 'API_METHOD_REQUIRES_YES');

  const bodyFlag = await runCommand(['api', 'POST', '/api/v1/whatever', '--yes', '--body', '{"a":1}', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(bodyFlag.exitCode, 2);
  assert.equal(bodyFlag.error.code, 'INVALID_ARGUMENT');
});


test('PLAN-0643 T1.1: the request body comes from stdin', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const result = await runCommand(['api', 'POST', '/api/v1/whatever', '--yes', '--stdin', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
    stdin: Readable.from(['{"hello":"world"}']),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.deepEqual(cp.state.lastBody, { hello: 'world' });
  assert.equal(cp.state.lastHeaders['content-type'], 'application/json');
});


test('PLAN-0643 T1.6: SSE is refused with a pointer to events tail', async (t) => {
  const cp = await startApiEscapeMock({ responseType: 'sse' });
  t.after(cp.close);

  const result = await runCommand(['api', 'GET', '/api/v1/events', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'API_RESPONSE_UNSUPPORTED');
  assert.match(result.error.message, /events tail/);
});


test('PLAN-0643 T1.6: non-JSON needs --raw', async (t) => {
  const cp = await startApiEscapeMock({ responseType: 'text' });
  t.after(cp.close);

  const refused = await runCommand(['api', 'GET', '/api/v1/whatever', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(refused.exitCode, 2);
  assert.equal(refused.error.code, 'API_RESPONSE_NOT_JSON');

  const raw = await runCommand(['api', 'GET', '/api/v1/whatever', '--raw', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });
  assert.equal(raw.exitCode, 0);
  assert.equal(raw.envelope.body, 'plain body');
});


test('PLAN-0643 T1.8: XIHE_CLI_DISABLE_API_ESCAPE=1 disables the escape hatch', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);

  const result = await runCommand(['api', 'GET', '/api/v1/status', '--json'], {
    env: { ...cp.env, XIHE_CLI_DISABLE_API_ESCAPE: '1' },
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'API_ESCAPE_DISABLED');
});


// ── PLAN-0643 R7: byte-capped, streaming response reads ─────────────────────────

test('PLAN-0643 R7: readResponseText caps by BYTES and reports truncation', async () => {
  const exact = new Response('abcdef');
  const exactRead = await readResponseText(exact, 6);
  assert.deepEqual(exactRead, { text: 'abcdef', truncated: false }, 'exactly at the cap is not truncation');

  const over = new Response('abcdefg');
  const overRead = await readResponseText(over, 6);
  assert.equal(overRead.text, 'abcdef');
  assert.equal(overRead.truncated, true);

  // 2 chars but 6 UTF-8 bytes: a character-based cap would have admitted this.
  const multibyte = new Response('中文');
  const multibyteRead = await readResponseText(multibyte, 4);
  assert.equal(multibyteRead.truncated, true, 'the cap is measured in bytes, not UTF-16 units');
  assert.ok(Buffer.byteLength(multibyteRead.text, 'utf8') <= 4);
});


test('PLAN-0643 R7: an oversized CP response fails with CP_RESPONSE_TOO_LARGE + truncated details', async (t) => {
  const state = { requests: 0 };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://127.0.0.1');
    state.requests += 1;
    await requestBody(request);
    if (url.pathname === '/api/v1/auth/login') {
      json(response, 200, { accessToken: 'token-1' });
      return;
    }
    if (url.pathname === '/api/v1/provider-connections') {
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(`{"connections":[{"id":"c-1","big":"${'x'.repeat(1_200_000)}"}]}`);
      return;
    }
    json(response, 404, { code: 'NOT_FOUND' });
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise((resolve) => server.close(resolve)));

  const result = await runCommand(['provider', 'list', '--json'], {
    env: { XIHE_CP_PORT: String(server.address().port), XIHE_DEV_ADMIN_PASSWORD: TEST_PASSWORD },
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'CP_RESPONSE_TOO_LARGE');
  assert.equal(result.error.details.truncated, true);
  assert.equal(result.error.details.limitBytes, 1_000_000);
});


test('PLAN-0643 R7: xihe api reports truncation (stderr marker + truncated:true + exit 1)', async (t) => {
  const cp = await startApiEscapeMock();
  t.after(cp.close);
  const stderr = sink();

  const result = await runCommand(['api', 'GET', '/api/v1/status', '--max-bytes', '5', '--json'], {
    env: cp.env, promptSecret: noPrompt, stderr,
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.envelope.ok, false);
  assert.equal(result.envelope.truncated, true);
  assert.equal(typeof result.envelope.body, 'string', 'a truncated JSON body stays text and is not half-parsed');
  assert.match(stderr.text(), /# truncated: response exceeded --max-bytes \(5 bytes\)/);
});


test('PLAN-0643 R7: --raw truncation keeps the partial bytes and never claims success', async (t) => {
  // 2 chars / 6 UTF-8 bytes: the old `text.length` check (2 <= 4) would have passed it whole.
  const cp = await startApiEscapeMock({ bodyText: '中文' });
  t.after(cp.close);

  const result = await runCommand(['api', 'GET', '/api/v1/whatever', '--raw', '--max-bytes', '4'], {
    env: cp.env, promptSecret: noPrompt, stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.envelope.truncated, true);
  assert.equal(result.envelope.ok, false);
  assert.ok(Buffer.byteLength(result.data.bodyText, 'utf8') <= 4, 'the printed body is capped at the byte limit');
  assert.ok(result.data.bodyText.startsWith('中'), 'the readable prefix is preserved');
});
