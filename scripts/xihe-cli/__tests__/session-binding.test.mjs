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


test('task-32 session-binding: object-keyed /models catalog yields a usable model binding', async () => {
  // 真 CP 契约形态：models 是 connectionId → string[] 的普通对象（openapi.yaml:8436）。
  const cp = sessionBindingFakeCp({
    'c-other': ['model-for-other-connection'],
    'c-1': ['catalog-model-1', 'catalog-model-2'],
  });
  const result = await resolveSessionBinding({ client: cp.client, stack: 'stack-2' });
  assert.equal(result.error, undefined, JSON.stringify(result.error));
  assert.equal(result.binding.modelName, 'catalog-model-1');
  assert.equal(result.binding.connectionId, 'c-1');
  assert.equal(result.binding.templateId, 't-1');
  assert.equal(cp.calls.some((call) => call.pathname === '/api/v1/models'), true);
});


test('task-32 session-binding: legacy array /models catalog keeps working', async () => {
  const cp = sessionBindingFakeCp([{ id: 'legacy-model-1' }, { id: 'legacy-model-2' }]);
  const result = await resolveSessionBinding({ client: cp.client, stack: 'stack-2' });
  assert.equal(result.error, undefined, JSON.stringify(result.error));
  assert.equal(result.binding.modelName, 'legacy-model-1');
});


test('task-32 session-binding: empty object /models catalog fails closed with a readable reason', async () => {
  const cp = sessionBindingFakeCp({});
  const result = await resolveSessionBinding({ client: cp.client, stack: 'stack-2' });
  assert.equal(result.binding, undefined);
  assert.equal(result.error.code, 'VERIFY_MODEL_MISSING');
  assert.match(result.error.message, /Connection c-1 exposes no usable chat model/);
  assert.match(result.error.message, /xihe verify/);
});


test('task-32 session-binding: catalog first entry ASR, second chat ⇒ must pick the chat model', async () => {
  // infra-1c 真栈探针：首项 mimo-v2.5-asr 是语音模型，裸取第一项会把非 chat 模型钉进会话。
  const cp = sessionBindingFakeCp({ 'c-1': ['mimo-v2.5-asr', 'mimo-v2.5-chat'] });
  const result = await resolveSessionBinding({ client: cp.client, stack: 'stack-2' });
  assert.equal(result.error, undefined, JSON.stringify(result.error));
  assert.equal(result.binding.modelName, 'mimo-v2.5-chat');
});


test('task-32 session-binding: all-non-chat catalog fails closed with a readable reason', async () => {
  const cp = sessionBindingFakeCp({ 'c-1': ['mimo-v2.5-asr', 'text-embedding-3-large', 'tts-1'] });
  const result = await resolveSessionBinding({ client: cp.client, stack: 'stack-2' });
  assert.equal(result.binding, undefined);
  assert.equal(result.error.code, 'VERIFY_MODEL_MISSING');
  assert.match(result.error.message, /no usable chat model/);
  assert.match(result.error.message, /ASR\/TTS\/embedding\/image/);
});


test('task-32 session-binding: capability flags override the name screen', async () => {
  // ProviderModel objects carry capabilities.chat; an explicitly chat:false entry is rejected
  // even when its name looks neutral, and chat:true wins over a suspicious-looking name.
  const cp = sessionBindingFakeCp({ 'c-1': [
    { name: 'neutral-name', capabilities: { chat: false, vision: false, tools: false } },
    { name: 'weird-asr-sounding-but-chat', capabilities: { chat: true, vision: false, tools: true } },
  ] });
  const result = await resolveSessionBinding({ client: cp.client, stack: 'stack-2' });
  assert.equal(result.error, undefined, JSON.stringify(result.error));
  assert.equal(result.binding.modelName, 'weird-asr-sounding-but-chat');
});
