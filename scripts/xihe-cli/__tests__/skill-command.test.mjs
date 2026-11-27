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


test('skill list is registered at runCommand and renders the rows', async (t) => {
  const cp = await startSkillCpMock();
  t.after(cp.close);

  const result = await runCommand(['skill', 'list'], {
    env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink(),
  });

  // Registration: without the `if (group === 'skill')` branch this returns
  // INVALID_ARGUMENT "Unknown XH command" and never touches CP.
  assert.equal(result.error, undefined, JSON.stringify(result.error));
  assert.equal(result.exitCode, 0);
  const listRequests = cp.state.requests.filter((call) => call.pathname === '/api/v1/skills');
  assert.equal(listRequests.length, 1, 'skill list must reach listSkills');
  assert.equal(listRequests[0].search, '?definitionScope=instance');
  assert.equal(listRequests[0].authorization, 'Bearer skill-token');

  // Rendering: without the `Array.isArray(result.data?.skills)` branch this prints
  // `Command completed.` instead of the rows a user can act on.
  assert.equal(
    captureStdout(() => printResult(result)),
    's-1  writing  instance  v3\n'
    + 's-2  notes  workspace:ws-1  v1  OVERSIZE  trusted\n',
  );
});


test('skill list and skill bindings say so when there is nothing to show', () => {
  assert.equal(
    captureStdout(() => printResult({ exitCode: 0, json: false, data: { skills: [] } })),
    'No visible skills.\n',
  );
  assert.equal(
    captureStdout(() => printResult({ exitCode: 0, json: false, data: { bindings: [] } })),
    'No bindings.\n',
  );
});


test('skill show renders the version, the token estimate and the oversize flag', async (t) => {
  const cp = await startSkillCpMock();
  t.after(cp.close);

  const result = await runCommand(['skill', 'show', 's-1', '--include-body'], {
    env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  const showRequest = cp.state.requests.find((call) => call.pathname === '/api/v1/skills/s-1');
  assert.equal(showRequest.search, '?includeBody=true');
  assert.equal(
    captureStdout(() => printResult(result)),
    's-1  writing  v3  812 tok  OVERSIZE\n',
  );
});


test('skill bindings renders one line per binding', async (t) => {
  const cp = await startSkillCpMock();
  t.after(cp.close);

  const result = await runCommand(['skill', 'bindings', 's-1'], {
    env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.equal(
    captureStdout(() => printResult(result)),
    'b-1  user:u-1  instance\n'
    + 'b-2  agent_principal:p-1  workspace:ws-1\n',
  );
});


test('skill bind posts the binding and confirms with the id the server returned', async (t) => {
  const cp = await startSkillCpMock();
  t.after(cp.close);

  const result = await runCommand(['skill', 'bind', '--skill', 's-1', '--subject-id', 'u-1'], {
    env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  const bindRequest = cp.state.requests.find((call) => call.pathname === '/api/v1/skill-bindings');
  assert.deepEqual(bindRequest.body, {
    skillId: 's-1', subjectType: 'user', subjectId: 'u-1', scopeType: 'instance',
  });
  assert.equal(captureStdout(() => printResult(result)), 'bound b-9\n');
});


test('skill delete --yes deletes through CP and reports the removed id', async (t) => {
  const cp = await startSkillCpMock();
  t.after(cp.close);

  const result = await runCommand(['skill', 'delete', 's-1', '--yes'], {
    env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  const deletes = cp.state.requests.filter((call) => call.method === 'DELETE');
  assert.equal(deletes.length, 1);
  assert.equal(deletes[0].pathname, '/api/v1/skills/s-1');
  assert.equal(captureStdout(() => printResult(result)), 'removed s-1\n');
});


test('skill import prints the summary and every rejected row', async (t) => {
  const cp = await startSkillCpMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-skill-import-'));
  const file = path.join(directory, 'request.json');
  const request = { definitionScope: { type: 'instance' }, skills: [{ name: 'writing' }] };
  fs.writeFileSync(file, JSON.stringify(request));

  const result = await runCommand(['skill', 'import', '--file', file], {
    env: cp.env, promptSecret: noPrompt, stdout: sink(), stderr: sink(),
  });

  assert.equal(result.exitCode, 0, JSON.stringify(result.error));
  assert.deepEqual(cp.state.importBody, request);
  const printed = captureOutput(() => printResult(result));
  assert.equal(printed.stdout, 'created=1 updated=0 unchanged=0 rejected=1 oversize=0\n');
  assert.equal(
    printed.stderr,
    '[SKILL_NAME_INVALID] bad/SKILL.md: name must be lowercase\n',
  );
});


test('help lists every skill command form', async () => {
  const result = await runCommand(['help'], { env: {}, promptSecret: noPrompt });

  assert.equal(result.exitCode, 0);
  for (const form of [
    'skill list', 'skill show', 'skill import', 'skill bind', 'skill bindings', 'skill unbind', 'skill delete',
  ]) {
    assert.ok(result.data.help.includes(form), `help is missing: ${form}`);
  }
});


// task-25 C（盘点 P2-1）：五处「已实现未列 help」漂移的静态门 —— 每条 usage 必须列出对应参数。
test('help documents the five formerly-missing flags (task-25 P2-1)', async () => {
  const result = await runCommand(['help'], { env: {}, promptSecret: noPrompt });
  assert.equal(result.exitCode, 0);
  const text = result.data.help;
  const expectations = [
    ['skill bindings', /skill bindings <skillId>/],
    ['drive --content-file', /drive --workspace <wsId> \(--content <text> \| --content-file <path>\)/],
    ['auth status --check', /auth status \[--check\]/],
    ['config-locks set --mode', /config-locks set <domain> <key> --reason <text> \[--value <v>\] \[--mode <m>\]/],
    ['provider limit --clear-model-limits', /provider limit set --connection <c> .*\[--clear-model-limits\]/],
  ];
  for (const [label, pattern] of expectations) {
    assert.match(text, pattern, `help is missing the implemented flag: ${label}`);
  }
  // agent usage lines must advertise the local-filter semantics, not a wire scope.
  assert.match(text, /agent create --name <n> \[--workspace <wsId>\] \[--scope personal\|workspace\|instance\]/);
  assert.match(text, /--scope filters locally by ownership\/ownerUserId/);
});


test('an unknown skill subcommand is refused instead of completing silently', async () => {
  const result = await runCommand(['skill', 'frobnicate'], { env: {}, promptSecret: noPrompt });

  // PLAN-0643 T3.6: INVALID_ARGUMENT is a usage error and answers 2 (was 1 before the frozen table).
  assert.equal(result.exitCode, 2);
  assert.equal(result.error.code, 'INVALID_ARGUMENT');
  assert.match(result.error.message, /Unknown skill command/);
});
