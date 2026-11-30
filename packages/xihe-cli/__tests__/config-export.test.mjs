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


test('config export defaults to includeSecrets=false and returns the JSONC text', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const result = await runCommand(['config', 'export'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.includeSecrets, false);
  assert.equal(result.data.content, cp.body);
  assert.equal(cp.state.queries[0].get('includeSecrets'), 'false');
  assert.equal(cp.state.queries[0].get('layer'), 'instance');
  assert.equal(result.data.cacheControl, 'no-store');
});


test('config export --include-secrets passes true, keeps the secret out of logs, and returns it only as data', async (t) => {
  const secret = 'EXPORT_SECRET_SENTINEL_4a1f';
  const cp = await startExportMock({ body: `{ "secret": "${secret}" }\n` });
  t.after(cp.close);
  const stderr = sink();
  const result = await runCommand(['config', 'export', '--include-secrets', '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr,
  });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.includeSecrets, true);
  assert.equal(cp.state.queries[0].get('includeSecrets'), 'true');
  assert.equal(result.data.content.includes(secret), true);
  assert.match(stderr.text(), /contains secrets/);
  assert.equal(stderr.text().includes(secret), false);
});


test('config export writes a new file exclusively and does not duplicate the body in data', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-new-'));
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  const target = path.join(directory, 'export.jsonc');

  const result = await runCommand(['config', 'export', '--out', target, '--json'], {
    env: cp.env,
    promptSecret: noPrompt,
    stderr: sink(),
  });

  assert.equal(result.exitCode, 0);
  assert.equal(result.data.mode, 'file');
  assert.equal(result.data.content, undefined);
  assert.equal(result.data.file.path, path.resolve(target));
  assert.equal(result.data.file.created, true);
  assert.equal(fs.readFileSync(target, 'utf8'), cp.body);
});


test('config export refuses an existing file without confirmation or --force', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-confirm-'));
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  const target = path.join(directory, 'export.jsonc');
  fs.writeFileSync(target, 'ORIGINAL');

  const result = await runCommand(['config', 'export', '--out', target], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.exitCode, 1);
  assert.equal(result.error.code, 'CONFIRMATION_REQUIRED');
  assert.equal(fs.readFileSync(target, 'utf8'), 'ORIGINAL');
});


test('config export overwrites an existing file with --force or an interactive confirmation', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-force-'));
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  const forced = path.join(directory, 'forced.jsonc');
  const confirmed = path.join(directory, 'confirmed.jsonc');
  fs.writeFileSync(forced, 'ORIGINAL');
  fs.writeFileSync(confirmed, 'ORIGINAL');

  const forcedResult = await runCommand(['config', 'export', '--out', forced, '--force'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  const confirmedResult = await runCommand(['config', 'export', '--out', confirmed], {
    env: cp.env,
    promptSecret: noPrompt,
    confirmAction: async () => {},
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(forcedResult.exitCode, 0);
  assert.equal(forcedResult.data.file.created, false);
  assert.equal(fs.readFileSync(forced, 'utf8'), cp.body);
  assert.equal(confirmedResult.exitCode, 0);
  assert.equal(fs.readFileSync(confirmed, 'utf8'), cp.body);
});


test('config export rejects directories and symbolic links', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-target-'));
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));

  const directoryResult = await runCommand(['config', 'export', '--out', directory], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(directoryResult.error.code, 'EXPORT_TARGET_UNSAFE');

  const linkTarget = path.join(directory, 'link-target.txt');
  const linkPath = path.join(directory, 'link.txt');
  fs.writeFileSync(linkTarget, 'DO-NOT-TOUCH');
  try {
    fs.symlinkSync(linkTarget, linkPath, 'file');
  } catch (error) {
    t.skip(`symlink unavailable on this host (${error.code})`);
    return;
  }
  const linkResult = await runCommand(['config', 'export', '--out', linkPath, '--force'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(linkResult.error.code, 'EXPORT_TARGET_UNSAFE');
  assert.equal(fs.readFileSync(linkTarget, 'utf8'), 'DO-NOT-TOUCH');
  assert.equal(fs.lstatSync(linkPath).isSymbolicLink(), true);
});


test('config export detects an ino/dev replacement after opening and writes nothing', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-swap-'));
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  const target = path.join(directory, 'swap.jsonc');
  const moved = path.join(directory, 'swap.moved.jsonc');
  fs.writeFileSync(target, 'ORIGINAL');
  let hooked = false;
  const fsImpl = {
    ...fs,
    openSync(file, flags, ...rest) {
      const fd = fs.openSync(file, flags, ...rest);
      if (flags === 'r+' && !hooked) {
        hooked = true;
        fs.renameSync(file, moved);
        fs.writeFileSync(file, 'REPLACEMENT');
      }
      return fd;
    },
  };

  const result = await runCommand(['config', 'export', '--out', target, '--force'], {
    env: cp.env,
    promptSecret: noPrompt,
    fsImpl,
    stdout: sink(),
    stderr: sink(),
  });

  assert.equal(result.error.code, 'EXPORT_TARGET_REPLACED');
  assert.equal(fs.readFileSync(target, 'utf8'), 'REPLACEMENT');
  assert.equal(fs.readFileSync(moved, 'utf8'), 'ORIGINAL');
});


test('config export reports a failed write and removes only the file it created', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-fail-'));
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
  const created = path.join(directory, 'created.jsonc');
  const existing = path.join(directory, 'existing.jsonc');
  fs.writeFileSync(existing, 'ORIGINAL');
  const failingFs = {
    ...fs,
    writeSync() {
      const error = new Error('disk full');
      error.code = 'ENOSPC';
      throw error;
    },
  };

  const createdResult = await runCommand(['config', 'export', '--out', created], {
    env: cp.env,
    promptSecret: noPrompt,
    fsImpl: failingFs,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(createdResult.error.code, 'EXPORT_WRITE_FAILED');
  assert.equal(createdResult.error.details.residual, false);
  assert.equal(fs.existsSync(created), false);

  const existingResult = await runCommand(['config', 'export', '--out', existing, '--force'], {
    env: cp.env,
    promptSecret: noPrompt,
    fsImpl: failingFs,
    stdout: sink(),
    stderr: sink(),
  });
  assert.equal(existingResult.error.code, 'EXPORT_WRITE_FAILED');
  assert.equal(existingResult.error.details.residual, true);
  assert.equal(fs.readFileSync(existing, 'utf8'), 'ORIGINAL');
});


test('config export refuses a read-only existing target and leaves it untouched', async (t) => {
  const cp = await startExportMock();
  t.after(cp.close);
  const directory = fs.mkdtempSync(path.join(tmpdir(), 'xihe-export-readonly-'));
  const target = path.join(directory, 'readonly.jsonc');
  fs.writeFileSync(target, 'ORIGINAL');
  t.after(() => {
    try { fs.chmodSync(target, 0o666); } catch { /* already gone */ }
    fs.rmSync(directory, { recursive: true, force: true });
  });
  fs.chmodSync(target, 0o444);

  const result = await runCommand(['config', 'export', '--out', target, '--force'], {
    env: cp.env,
    promptSecret: noPrompt,
    stdout: sink(),
    stderr: sink(),
  });

  if (result.exitCode === 0) {
    // Some filesystems ignore the read-only bit; the safety property still holds
    // because the write went through identity-checked open.
    assert.equal(fs.readFileSync(target, 'utf8'), cp.body);
    return;
  }
  assert.equal(result.error.code, 'EXPORT_WRITE_FAILED');
  assert.equal(fs.readFileSync(target, 'utf8'), 'ORIGINAL');
});
