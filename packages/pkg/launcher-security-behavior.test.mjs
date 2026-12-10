#!/usr/bin/env node
/**
 * BL-204 A（2026-11-04）behavioral proof for the three packaging security gates.
 *
 * `launcher-security.test.mjs` proves the *source* invariants (a typo fails there). This file proves
 * the *behaviour*: it compiles `Launcher.java` with the JDK that builds the installer and drives the
 * real `self-check` entry point against a throw-away install directory and a throw-away
 * `LOCALAPPDATA`, so nothing touches the operator's real `%LOCALAPPDATA%\Xihe`.
 *
 *   A① 出厂态安全可证明 — a CP log line from the explicit security list fails the start (exit 4);
 *       a clean log passes. Both signatures of the list are exercised separately, and the failure
 *       message must name the source (file:line) of the signature that fired.
 *   A② secrets ACL — the generated `launcher.properties` is owner-only (no inherited ACEs).
 *   A③ 缺 key 显式失败 — deleting one key from the generated file turns the next start into a
 *       named refusal (`LAUNCHER_INSECURE_SECRETS_MISSING`) instead of a null in the child env.
 *   B① 失败态不弹窗 — 失败仍要写 `instance/logs/diagnostic.html`，但**不得**打开默认浏览器；否则每跑一次
 *       就在操作员桌面弹一个窗口，浏览器 profile 还会锁住沙盒目录、让 after() 清理失败（task-21 回归）。
 *
 * No skipping: the JDK is a hard prerequisite of the packaging lane, so a missing `javac`/`java`
 * fails here rather than reporting a green run that proved nothing.
 */
import assert from 'node:assert/strict';
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  chmodSync, mkdtempSync, mkdirSync, readFileSync, writeFileSync, rmSync, existsSync, readdirSync,
  statSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';

const PKG_DIR = dirname(fileURLToPath(import.meta.url));
const LAUNCHER = join(PKG_DIR, 'launcher', 'src', 'com', 'cc01cc', 'xihe', 'pkg', 'Launcher.java');
const LAUNCHER_SOURCES = ['Launcher.java', 'RuntimeCache.java', 'InstanceJson.java', 'InstanceSchema.java',
  'ManagerState.java', 'BackupArchive.java']
  .map((name) => join(PKG_DIR, 'launcher', 'src', 'com', 'cc01cc', 'xihe', 'pkg', name));
const MAIN_CLASS = 'com.cc01cc.xihe.pkg.Launcher';
const CP_VALIDATOR = 'SecurityDefaultsValidator.java';

function findTool(name) {
  const exe = process.platform === 'win32' ? `${name}.exe` : name;
  const candidates = [];
  if (process.env.JAVA_HOME) {
    candidates.push(join(process.env.JAVA_HOME, 'bin', exe));
  }
  const probe = spawnSync(process.platform === 'win32' ? 'where' : 'which', [name], { encoding: 'utf8' });
  if (probe.status === 0) {
    candidates.push(...probe.stdout.split(/\r?\n/).map((line) => line.trim()).filter(Boolean));
  }
  const found = candidates.find((candidate) => existsSync(candidate));
  assert.ok(found, `${name} not found (JAVA_HOME or PATH): the packaging lane requires a JDK`);
  return found;
}

let work;
let java;
let classes;
let sandboxSequence = 0;

before(() => {
  const javac = findTool('javac');
  java = findTool('java');
  work = mkdtempSync(join(tmpdir(), 'xihe-bl204-'));
  classes = join(work, 'classes');
  mkdirSync(classes, { recursive: true });
  execFileSync(javac, ['-encoding', 'UTF-8', '-d', classes, ...LAUNCHER_SOURCES], { stdio: 'pipe' });
});

after(() => {
  if (work) {
    // 句柄有时比进程晚一步释放（AV/索引器/上一个 case 的 JVM）：重试几次，别让清理失败把整组安全断言报红。
    rmSync(work, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  }
});

/** One isolated install dir + LOCALAPPDATA, so the generated secrets never reach the real machine. */
function sandbox(name) {
  const root = join(work, name);
  const install = join(root, 'install');
  mkdirSync(join(install, 'app'), { recursive: true });
  const localAppData = join(root, 'localappdata');
  mkdirSync(localAppData, { recursive: true });
  const managerDb = join(root, 'manager', 'manager.db');
  const instanceRoot = join(localAppData, 'Xihe', 'instances', 'default');
  const secretsFile = join(instanceRoot, 'secrets', 'launcher.properties');
  const launcherLog = join(instanceRoot, 'logs', 'launcher.log');
  const portBase = 16_000 + sandboxSequence++ * 5;
  writeFileSync(
    join(install, 'app', 'ports.json'),
    JSON.stringify({
      stackId: `test-${portBase}`,
      ports: {
        ui: portBase,
        cp: portBase + 1,
        agent: portBase + 2,
        runtime: portBase + 3,
        pg: portBase + 4,
      },
    }, null, 2),
    'utf8',
  );
  return { root, install, localAppData, managerDb, instanceRoot, secretsFile, launcherLog, portBase };
}

function launcherEnv(box) {
  return {
    ...process.env,
    LOCALAPPDATA: box.localAppData,
    XIHE_MANAGER_DB: box.managerDb,
  };
}

function selfCheck(box, scanLog, instanceId) {
  // task-21：self-check 的失败态会写 <instance>/logs/diagnostic.html，并在没有 --no-browser 时**打开默认
  // 浏览器**（Launcher.writeDiagnostic）。没有这个开关，每跑一次测试就在操作员桌面上弹一个窗口，且浏览器
  // 的 user-data-dir 落在本沙盒的 LOCALAPPDATA 里、持续占着句柄，让 after() 的 rmSync 报 EPERM/ENOTEMPTY。
  const args = ['-cp', classes, MAIN_CLASS, 'self-check', '--install', box.install, '--quiet', '--no-browser'];
  if (scanLog) {
    args.push('--scan-log', scanLog);
  }
  if (instanceId) {
    args.push('--instance', instanceId);
  }
  const result = spawnSync(java, args, {
    encoding: 'utf8',
    env: launcherEnv(box),
  });
  return { code: result.status, stdout: result.stdout ?? '', stderr: result.stderr ?? '' };
}

function writeLog(box, name, body) {
  const file = join(box.root, 'fixtures', name);
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, body, 'utf8');
  return file;
}

function launcher(box, argv, env = {}) {
  const result = spawnSync(java, ['-cp', classes, MAIN_CLASS, ...argv], {
    encoding: 'utf8',
    env: { ...launcherEnv(box), ...env },
  });
  return { code: result.status, stdout: result.stdout ?? '', stderr: result.stderr ?? '' };
}

function launcherAsync(box, argv) {
  return new Promise((resolve) => {
    const child = spawn(java, ['-cp', classes, MAIN_CLASS, ...argv], {
      env: launcherEnv(box),
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    let stdout = '';
    let stderr = '';
    child.stdout.setEncoding('utf8');
    child.stderr.setEncoding('utf8');
    child.stdout.on('data', (chunk) => { stdout += chunk; });
    child.stderr.on('data', (chunk) => { stderr += chunk; });
    child.on('close', (code) => resolve({ code, stdout, stderr }));
  });
}

function managerRow(box, slug) {
  const db = new DatabaseSync(box.managerDb, { readOnly: true });
  try {
    return db.prepare('SELECT * FROM instances WHERE slug = ?').get(slug);
  } finally {
    db.close();
  }
}

function auditRows(box) {
  const db = new DatabaseSync(box.managerDb, { readOnly: true });
  try {
    return db.prepare('SELECT * FROM instance_audit ORDER BY id').all();
  } finally {
    db.close();
  }
}

function manifestAt(root) {
  return JSON.parse(readFileSync(join(root, 'instance.json'), 'utf8'));
}

function sha256File(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

test('A(3)+A(1): a clean run passes, attests 5/5 keys, and writes the secrets file', () => {
  const box = sandbox('clean');
  const log = writeLog(box, 'clean.log', 'INFO starting control-plane\nINFO Flyway applied\n');
  const result = selfCheck(box, log);
  assert.equal(result.code, 0, `clean self-check must pass, got ${result.code}: ${result.stderr}`);
  assert.match(result.stdout, /self-check OK/);
  assert.ok(existsSync(box.secretsFile), 'the first run must create launcher.properties');
  assert.ok(existsSync(join(box.instanceRoot, 'instance.json')),
    'the first run must create the instance manifest');
  assert.ok(existsSync(join(box.instanceRoot, 'run')), 'the instance run directory must be isolated');
  assert.ok(!existsSync(join(box.install, 'logs')), 'launcher logs must not fall back to the install directory');
  const launcherLog = readFileSync(box.launcherLog, 'utf8');
  assert.match(launcherLog, /security: env=prod keys=5\/5 allowDevKeys=false/,
    'the attestation line must state the env, the key count and the dev-key switches');
  assert.match(launcherLog, /security: acl launcher\.properties\.tmp entries=/,
    'the tmp file must be hardened BEFORE the atomic move (BL-204 A②)');
  assert.match(launcherLog, /secrets: wrote .*\(13 keys, atomic move, owner-only ACL\)/,
    'the write must report the atomic move and the owner-only ACL');
  for (const line of readFileSync(box.secretsFile, 'utf8').split(/\r?\n/)) {
    if (!line || line.startsWith('#')) continue;
    const value = line.slice(line.indexOf('=') + 1).trim();
    if (value) assert.equal(launcherLog.includes(value), false, 'a secret value leaked into launcher.log');
  }
});

test('task-1825: two instances get isolated manifests, secrets, logs, ports and runtime state', () => {
  const box = sandbox('multi-instance');
  const alpha = launcher(box, ['status', '--install', box.install, '--instance', 'alpha',
    '--name', 'Alpha candidate', '--purpose', 'candidate', '--no-browser']);
  const beta = launcher(box, ['status', '--install', box.install, '--instance', 'beta',
    '--name', 'Beta test', '--purpose', 'test', '--no-browser']);
  assert.equal(alpha.code, 1, `an unstarted alpha must report not-up, got ${alpha.code}: ${alpha.stderr}`);
  assert.equal(beta.code, 1, `an unstarted beta must report not-up, got ${beta.code}: ${beta.stderr}`);

  const alphaRoot = join(box.localAppData, 'Xihe', 'instances', 'alpha');
  const betaRoot = join(box.localAppData, 'Xihe', 'instances', 'beta');
  const alphaManifest = manifestAt(alphaRoot);
  const betaManifest = manifestAt(betaRoot);
  const alphaState = managerRow(box, 'alpha');
  const betaState = managerRow(box, 'beta');
  const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
  assert.match(alphaManifest.instanceId, uuid);
  assert.match(betaManifest.instanceId, uuid);
  assert.notEqual(alphaManifest.instanceId, betaManifest.instanceId);
  assert.equal(alphaState.display_name, 'Alpha candidate');
  assert.equal(betaState.display_name, 'Beta test');
  assert.equal(alphaManifest.purpose, 'candidate');
  assert.equal(betaManifest.purpose, 'test');
  assert.equal(alphaManifest.schemaVersion, 1);
  assert.deepEqual(Object.keys(alphaManifest).sort(), [
    'dataRoot', 'description', 'instanceId', 'labels', 'notes', 'ports', 'purpose',
    'schemaVersion', 'storageRoots', 'versions',
  ]);
  assert.equal(alphaManifest.dataRoot, alphaRoot.replaceAll('\\', '/'));
  assert.equal(betaManifest.dataRoot, betaRoot.replaceAll('\\', '/'));
  assert.equal(alphaState.auto_start, 0);
  assert.equal(alphaState.desired_state, 'stopped');
  assert.notEqual(alphaState.stack_id, betaState.stack_id);
  assert.notEqual(alphaState.database_name, betaState.database_name);
  const alphaPorts = new Set(Object.values(alphaManifest.ports));
  const betaPorts = new Set(Object.values(betaManifest.ports));
  assert.equal(alphaPorts.size, 5);
  assert.equal(betaPorts.size, 5);
  assert.equal([...alphaPorts].filter((port) => betaPorts.has(port)).length, 0,
    'the two instance manifests must not share a port');
  assert.deepEqual(Object.keys(alphaManifest.versions).sort(), ['app', 'mxc', 'node', 'pg']);
  assert.equal(alphaManifest.storageRoots.length, 1);
  assert.equal(alphaManifest.storageRoots[0].rootId, 'default');
  assert.equal(alphaManifest.storageRoots[0].path,
    join(alphaRoot, 'data', 'blobs').replaceAll('\\', '/'));
  assert.ok(!('displayName' in alphaManifest));
  assert.ok(!('desiredState' in alphaManifest));
  assert.ok(!('paths' in alphaManifest));
  assert.ok(!('stackId' in alphaManifest));
  assert.ok(existsSync(join(alphaRoot, 'secrets', 'launcher.properties')));
  assert.ok(existsSync(join(betaRoot, 'secrets', 'launcher.properties')));
  assert.notEqual(
    readFileSync(join(alphaRoot, 'secrets', 'launcher.properties'), 'utf8'),
    readFileSync(join(betaRoot, 'secrets', 'launcher.properties'), 'utf8'),
    'each instance must generate its own secrets',
  );
  const operatorOf = (file) => {
    const text = readFileSync(file, 'utf8');
    const match = /^credential\.operator\.token=(.+)$/m.exec(text);
    assert.ok(match, 'credential.operator.token is missing from launcher.properties');
    return match[1].trim();
  };
  assert.notEqual(
    operatorOf(join(alphaRoot, 'secrets', 'launcher.properties')),
    operatorOf(join(betaRoot, 'secrets', 'launcher.properties')),
    'each instance must generate its own operator token',
  );
  assert.ok(existsSync(join(alphaRoot, 'logs', 'launcher.log')));
  assert.ok(existsSync(join(betaRoot, 'logs', 'launcher.log')));
  assert.match(readFileSync(join(alphaRoot, 'logs', 'launcher.log'), 'utf8'),
    new RegExp(`instance=${alphaManifest.instanceId}`));
  assert.match(readFileSync(join(betaRoot, 'logs', 'launcher.log'), 'utf8'),
    new RegExp(`instance=${betaManifest.instanceId}`));
  assert.ok(!existsSync(join(box.install, 'logs')), 'install/logs is not an instance data root');

  const stopAlpha = launcher(box, ['stop', '--install', box.install, '--instance', 'alpha', '--quiet']);
  const stopBeta = launcher(box, ['stop', '--install', box.install, '--instance', 'beta', '--quiet']);
  assert.equal(stopAlpha.code, 0, `alpha stop failed: ${stopAlpha.stderr}`);
  assert.equal(stopBeta.code, 0, `beta stop failed: ${stopBeta.stderr}`);
  const alphaRuntime = JSON.parse(readFileSync(join(alphaRoot, 'runtime.json'), 'utf8'));
  const betaRuntime = JSON.parse(readFileSync(join(betaRoot, 'runtime.json'), 'utf8'));
  assert.equal(alphaRuntime.instanceId, alphaManifest.instanceId);
  assert.equal(betaRuntime.instanceId, betaManifest.instanceId);
  assert.equal(alphaRuntime.phase, 'stopped');
  assert.equal(betaRuntime.phase, 'stopped');
  for (const key of ['stackId', 'desiredState', 'appVersion', 'pgVersion', 'nodeVersion', 'mxcVersion',
    'dataRoot', 'displayName']) {
    assert.ok(!(key in alphaRuntime), `runtime.json must not duplicate static field ${key}`);
  }
  assert.ok(auditRows(box).some((row) => row.instance_id === alphaManifest.instanceId));
});

test('task-1825 D-2001: canonical JSON, hash/revision concurrency and manager-only state', () => {
  const box = sandbox('canonical-manifest');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'alpha',
    '--name', 'Alpha', '--no-browser', '--quiet']).code, 1);
  const file = join(box.localAppData, 'Xihe', 'instances', 'alpha', 'instance.json');
  const first = readFileSync(file, 'utf8');
  assert.notEqual(first.charCodeAt(0), 0xfeff, 'instance.json must not carry a BOM');
  assert.ok(first.endsWith('\n'), 'instance.json must end with one LF');
  assert.ok(!first.includes('\r'), 'canonical JSON must use LF, not CRLF');
  assert.match(first, /"schemaVersion": 1,\n  "instanceId":/,
    'canonical writer must use two-space indentation and the D-2001 key order');
  assert.ok(first.includes('/data/blobs"'), 'manifest paths must serialize with forward slashes');
  const firstState = managerRow(box, 'alpha');
  assert.equal(firstState.revision, 1);
  assert.equal(firstState.manifest_sha256,
    createHash('sha256').update(first, 'utf8').digest('hex'));

  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'alpha',
    '--no-browser', '--quiet']).code, 1);
  assert.equal(readFileSync(file, 'utf8'), first, 'an unchanged status must not rewrite instance.json');
  assert.equal(managerRow(box, 'alpha').revision, 1, 'unchanged status must not bump revision');
  assert.ok(!existsSync(`${file}.bak`), 'an idempotent status must not create a backup');

  const labeled = launcher(box, ['status', '--install', box.install, '--instance', 'alpha',
    '--label', 'team=core', '--no-browser', '--quiet']);
  assert.equal(labeled.code, 1);
  assert.match(labeled.stdout, /manifest .* revision=2 sha256=/);
  assert.ok(existsSync(`${file}.bak`), 'a content change must preserve the previous bytes in .bak');
  const second = readFileSync(file, 'utf8');
  assert.match(second, /"labels": \{\n    "team": "core"\n  \}/);
  assert.equal(managerRow(box, 'alpha').revision, 2);

  const stateOnly = launcher(box, ['instance', 'state', '--install', box.install,
    '--instance', 'alpha', '--desired-state', 'running', '--auto-start', 'true', '--quiet']);
  assert.equal(stateOnly.code, 0, stateOnly.stderr);
  assert.equal(readFileSync(file, 'utf8'), second,
    'desiredState/autoStart are manager state and must not enter instance.json');
  const state = managerRow(box, 'alpha');
  assert.equal(state.desired_state, 'running');
  assert.equal(state.auto_start, 1);
  assert.equal(state.revision, 3);
  assert.ok(auditRows(box).some((row) => row.reason === 'update manager state'));
});

test('task-1825 D-2001: unknown keys, comments and non-standard JSON are rejected', () => {
  const box = sandbox('schema-negative');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'strict',
    '--no-browser', '--quiet']).code, 1);
  const file = join(box.localAppData, 'Xihe', 'instances', 'strict', 'instance.json');
  const manifest = JSON.parse(readFileSync(file, 'utf8'));
  manifest.extensions = { future: true };
  writeFileSync(file, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  const unknown = launcher(box, ['status', '--install', box.install, '--instance', 'strict',
    '--no-browser', '--quiet']);
  assert.equal(unknown.code, 2);
  assert.match(unknown.stderr, /unknown key extensions/);

  manifest.extensions = undefined;
  writeFileSync(file, `// not JSON\n${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  const comment = launcher(box, ['status', '--install', box.install, '--instance', 'strict',
    '--no-browser', '--quiet']);
  assert.equal(comment.code, 2);
  assert.match(comment.stderr, /expected value|invalid value/);
});

test('task-1825 D-2001: instance edit requires an explicit manifest expectation', () => {
  const box = sandbox('manifest-edit');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'editor',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'editor');
  const file = join(root, 'instance.json');
  const initial = readFileSync(file, 'utf8');
  const revision = managerRow(box, 'editor').revision;

  const readOnly = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'editor']);
  assert.equal(readOnly.code, 0, readOnly.stderr);
  assert.match(readOnly.stdout, new RegExp(`revision=${revision}`));
  assert.equal(readFileSync(file, 'utf8'), initial, 'a read-only edit must not rewrite the manifest');

  const missingExpect = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'editor', '--label', 'team=core', '--quiet']);
  assert.equal(missingExpect.code, 2);
  assert.match(missingExpect.stderr, /必须携带 --expect/);
  assert.equal(readFileSync(file, 'utf8'), initial, 'a mutation without --expect must not write');

  const staleRevision = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'editor', '--label', 'team=core', '--expect', String(revision - 1), '--quiet']);
  assert.equal(staleRevision.code, 2);
  assert.match(staleRevision.stderr, /revision 冲突/);
  assert.equal(readFileSync(file, 'utf8'), initial, 'a stale revision must not write');

  const staleSha = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'editor', '--label', 'team=core',
    '--expect', `sha256:${'0'.repeat(64)}`, '--quiet']);
  assert.equal(staleSha.code, 2);
  assert.match(staleSha.stderr, /sha256 冲突/);
  assert.equal(readFileSync(file, 'utf8'), initial, 'a stale hash must not write');

  const committed = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'editor', '--label', 'team=core', '--note', 'manifest edit smoke',
    '--expect', String(revision), '--quiet']);
  assert.equal(committed.code, 0, committed.stderr);
  const updated = JSON.parse(readFileSync(file, 'utf8'));
  assert.equal(updated.labels.team, 'core');
  assert.equal(updated.notes.length, 1);
  assert.equal(updated.notes[0].author, 'launcher');
  assert.ok(existsSync(`${file}.bak`), 'a committed edit must preserve the previous bytes');
  assert.equal(managerRow(box, 'editor').revision, revision + 1);

  const currentSha = createHash('sha256').update(readFileSync(file, 'utf8')).digest('hex');
  const removed = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'editor', '--remove-label', 'team', '--remove-note', updated.notes[0].id,
    '--expect', `sha256:${currentSha}`, '--quiet']);
  assert.equal(removed.code, 0, removed.stderr);
  const cleared = JSON.parse(readFileSync(file, 'utf8'));
  assert.deepEqual(cleared.labels, {});
  assert.deepEqual(cleared.notes, []);
});

test('task-2031: instance edit --json is a stable read-only manifest projection', () => {
  const box = sandbox('manifest-json');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'json', '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'json');
  const file = join(root, 'instance.json');

  const first = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'json', '--json']);
  assert.equal(first.code, 0, first.stderr);
  const beforeSha = sha256File(file);
  const beforeMtime = statSync(file).mtimeMs;
  const marker = '__XIHE_JSON__ ';
  const readJson = (text) => {
    const index = text.indexOf(marker);
    assert.ok(index >= 0, `expected one ${marker} marker in launcher output: ${text}`);
    return JSON.parse(text.slice(index + marker.length).trim());
  };
  const manifest = readJson(first.stdout);

  assert.deepEqual(Object.keys(manifest), [
    'schemaVersion', 'instanceId', 'purpose', 'description', 'dataRoot', 'versions', 'ports',
    'storageRoots', 'labels', 'notes', 'revision', 'sha256', 'createdAt', 'updatedAt',
  ]);
  assert.equal(manifest.schemaVersion, 1);
  assert.equal(manifest.revision, managerRow(box, 'json').revision);
  assert.equal(manifest.sha256, beforeSha);
  assert.equal(manifest.dataRoot, root.replaceAll('\\', '/'));
  assert.equal(manifest.storageRoots[0].path, join(root, 'data', 'blobs').replaceAll('\\', '/'));
  assert.equal(manifest.ports.cp, manifestAt(root).ports.cp);
  assert.ok(first.stdout.trimEnd().endsWith('}'),
    'the JSON projection must not be followed by a human summary');
  assert.ok(!/secrets?=|runtime health|actual port/i.test(first.stdout),
    'the read face must not expose secrets, health or observed ports');

  const second = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'json',
    '--json', '--expect', String(manifest.revision)]);
  assert.equal(second.code, 0, second.stderr);
  assert.deepEqual(readJson(second.stdout), manifest, 'a repeated read must be semantic-stable');
  assert.equal(sha256File(file), beforeSha, 'a --json read must not rewrite instance.json');
  assert.equal(statSync(file).mtimeMs, beforeMtime, 'a --json read must not touch the manifest mtime');
  assert.ok(!existsSync(`${file}.bak`), 'a --json read must not create .bak');

  const stale = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'json',
    '--json', '--expect', String(manifest.revision - 1)]);
  assert.equal(stale.code, 2, stale.stderr);
  const error = readJson(stale.stdout);
  assert.equal(error.error.code, 'INSTANCE_MANIFEST_READ_FAILED');
  assert.match(error.error.detail, /revision 冲突/);
  assert.ok(!stale.stdout.includes(root), 'the error payload must not leak the instance host path');
  assert.equal(sha256File(file), beforeSha, 'a rejected read must not write');

  const invalidManifest = manifestAt(root);
  invalidManifest.extensions = { future: true };
  writeFileSync(file, `${JSON.stringify(invalidManifest, null, 2)}\n`, 'utf8');
  const unknown = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'json', '--json']);
  assert.equal(unknown.code, 2, unknown.stderr);
  const unknownError = readJson(unknown.stdout);
  assert.equal(unknownError.error.code, 'INSTANCE_MANIFEST_READ_FAILED');
  assert.match(unknownError.error.detail, /unknown key extensions/);
  assert.ok(!unknown.stdout.includes(root), 'schema errors must not leak the instance host path');
});

test('task-2031 D-2014: root add/edit/remove and note body edit are the narrowed contract', () => {
  const box = sandbox('manifest-d2014');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'narrow',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'narrow');
  const file = join(root, 'instance.json');
  const revision = managerRow(box, 'narrow').revision;
  const extra = join(box.root, 'extra-blobs');

  const added = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'narrow',
    '--storage-root', `extra=${extra}`, '--note', 'first body', '--expect', String(revision),
    '--quiet']);
  assert.equal(added.code, 0, added.stderr);
  let manifest = manifestAt(root);
  assert.equal(manifest.storageRoots.length, 2);
  assert.equal(manifest.storageRoots.find((entry) => entry.rootId === 'extra').path,
    extra.replaceAll('\\', '/'));
  assert.equal(manifest.notes.length, 1);
  const note = manifest.notes[0];
  assert.equal(note.text, 'first body');
  assert.equal(note.author, 'launcher');

  const editedSha = sha256File(file);
  const edited = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'narrow',
    '--storage-root', `extra=${join(box.root, 'extra-blobs-renamed')}`,
    '--update-note', `${note.id}=edited body`, '--expect', `sha256:${editedSha}`, '--quiet']);
  assert.equal(edited.code, 0, edited.stderr);
  manifest = manifestAt(root);
  assert.equal(manifest.storageRoots.find((entry) => entry.rootId === 'extra').path,
    join(box.root, 'extra-blobs-renamed').replaceAll('\\', '/'));
  assert.equal(manifest.notes[0].text, 'edited body');
  assert.equal(manifest.notes[0].author, note.author);
  assert.equal(manifest.notes[0].createdAt, note.createdAt);
  assert.equal(manifest.notes[0].id, note.id);

  const beforeRemoveDefault = readFileSync(file, 'utf8');
  const removeDefault = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'narrow', '--remove-storage-root', 'default',
    '--expect', `sha256:${sha256File(file)}`, '--quiet']);
  assert.equal(removeDefault.code, 2);
  assert.match(removeDefault.stderr, /缺 default root/);
  assert.equal(readFileSync(file, 'utf8'), beforeRemoveDefault);

  const removed = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'narrow',
    '--remove-storage-root', 'extra', '--expect', `sha256:${sha256File(file)}`, '--quiet']);
  assert.equal(removed.code, 0, removed.stderr);
  manifest = manifestAt(root);
  assert.deepEqual(manifest.storageRoots.map((entry) => entry.rootId), ['default']);
  assert.equal(manifest.notes[0].text, 'edited body');
  assert.ok(existsSync(`${file}.bak`));
});

test('task-2031: schemaVersion above 1, overlapping roots and junction escape refuse without writing', () => {
  const box = sandbox('manifest-negative');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'negative',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'negative');
  const file = join(root, 'instance.json');
  const initial = readFileSync(file, 'utf8');

  const future = JSON.parse(initial);
  future.schemaVersion = 2;
  writeFileSync(file, `${JSON.stringify(future, null, 2)}\n`, 'utf8');
  const futureBytes = readFileSync(file, 'utf8');
  const futureEdit = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'negative', '--label', 'future=no',
    '--expect', `sha256:${sha256File(file)}`, '--quiet']);
  assert.equal(futureEdit.code, 2);
  assert.match(futureEdit.stderr, /schemaVersion|only version 1/);
  assert.equal(readFileSync(file, 'utf8'), futureBytes);

  writeFileSync(file, initial, 'utf8');
  const overlap = launcher(box, ['instance', 'edit', '--install', box.install,
    '--instance', 'negative', '--storage-root',
    `nested=${join(root, 'data', 'blobs', 'nested')}`,
    '--expect', `sha256:${sha256File(file)}`, '--quiet']);
  assert.equal(overlap.code, 2);
  assert.match(overlap.stderr, /storageRoot 路径重叠/);
  assert.equal(readFileSync(file, 'utf8'), initial);

  const junctionPath = join(box.root, 'junction-to-install');
  const made = spawnSync('cmd.exe', ['/c', 'mklink', '/J', junctionPath, box.install],
    { encoding: 'utf8' });
  assert.equal(made.status, 0, made.stderr);
  try {
    const escaped = launcher(box, ['instance', 'edit', '--install', box.install,
      '--instance', 'negative', '--storage-root', `escape=${junctionPath}`,
      '--expect', `sha256:${sha256File(file)}`, '--quiet']);
    assert.equal(escaped.code, 2);
    assert.match(escaped.stderr, /storageRoot 不能指向安装/);
    assert.equal(readFileSync(file, 'utf8'), initial);
  } finally {
    spawnSync('cmd.exe', ['/c', 'rmdir', junctionPath], { encoding: 'utf8' });
  }
  assert.ok(!existsSync(`${file}.bak`), 'none of the refused edits may write a .bak');
});

test('task-2031: concurrent edits with one expectation keep one winner and one valid manifest', async () => {
  const box = sandbox('manifest-cas');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'cas',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'cas');
  const file = join(root, 'instance.json');
  const initial = readFileSync(file, 'utf8');
  const revision = managerRow(box, 'cas').revision;
  const expected = `sha256:${sha256File(file)}`;

  const [first, second] = await Promise.all([
    launcherAsync(box, ['instance', 'edit', '--install', box.install, '--instance', 'cas',
      '--label', 'writer=first', '--expect', expected, '--quiet']),
    launcherAsync(box, ['instance', 'edit', '--install', box.install, '--instance', 'cas',
      '--label', 'writer=second', '--expect', expected, '--quiet']),
  ]);
  assert.deepEqual([first.code, second.code].sort(), [0, 2],
    `first=${first.code}:${first.stderr}\nsecond=${second.code}:${second.stderr}`);
  const rejected = first.code === 0 ? second : first;
  assert.match(rejected.stderr, /conflict|冲突/i);

  const manifest = manifestAt(root);
  assert.equal(manifest.labels.writer === 'first' || manifest.labels.writer === 'second', true);
  assert.equal(Object.keys(manifest.labels).length, 1);
  assert.equal(managerRow(box, 'cas').revision, revision + 1);
  assert.equal(readFileSync(`${file}.bak`, 'utf8'), initial);
  assert.equal(sha256File(file), managerRow(box, 'cas').manifest_sha256);

  const read = launcher(box, ['instance', 'edit', '--install', box.install, '--instance', 'cas',
    '--json', '--quiet']);
  assert.equal(read.code, 0, read.stderr);
  const marker = '__XIHE_JSON__ ';
  const projected = JSON.parse(read.stdout.slice(read.stdout.indexOf(marker) + marker.length).trim());
  assert.equal(projected.revision, revision + 1);
  assert.equal(projected.sha256, sha256File(file));
});

test('task-1825 D-2001: instanceId is read as a canonical lowercase UUID', () => {
  const box = sandbox('canonical-uuid');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'uuid',
    '--no-browser', '--quiet']).code, 1);
  const file = join(box.localAppData, 'Xihe', 'instances', 'uuid', 'instance.json');
  const manifest = JSON.parse(readFileSync(file, 'utf8'));

  manifest.instanceId = manifest.instanceId.toUpperCase();
  writeFileSync(file, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  const uppercase = launcher(box, ['status', '--install', box.install, '--instance', 'uuid',
    '--no-browser', '--quiet']);
  assert.equal(uppercase.code, 2);
  assert.match(uppercase.stderr, /instanceId.*canonical UUID/);

  manifest.instanceId = 'default';
  writeFileSync(file, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  const slug = launcher(box, ['status', '--install', box.install, '--instance', 'uuid',
    '--no-browser', '--quiet']);
  assert.equal(slug.code, 2);
  assert.match(slug.stderr, /instanceId.*canonical UUID/);
});

test('task-1825 D-2001: Windows separators are accepted on read and canonicalized to slash', () => {
  const box = sandbox('path-normalization');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'paths');
  const file = join(root, 'instance.json');
  const manifest = JSON.parse(readFileSync(file, 'utf8'));
  manifest.dataRoot = manifest.dataRoot.replaceAll('/', '\\');
  manifest.storageRoots[0].path = manifest.storageRoots[0].path.replaceAll('/', '\\');
  writeFileSync(file, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  const read = launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--no-browser', '--quiet']);
  assert.equal(read.code, 1, read.stderr);
  const rewrite = launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--label', 'normalized=yes', '--no-browser', '--quiet']);
  assert.equal(rewrite.code, 1, rewrite.stderr);
  const canonical = JSON.parse(readFileSync(file, 'utf8'));
  assert.ok(canonical.dataRoot.includes('/'));
  assert.ok(!canonical.dataRoot.includes('\\'));
  assert.ok(canonical.storageRoots.every((entry) => !entry.path.includes('\\')));
});

test('task-1825 D-2001: default instance and injected UUIDs are distinct', () => {
  const box = sandbox('uuid-identity');
  assert.equal(launcher(box, ['status', '--install', box.install, '--no-browser', '--quiet']).code, 1);
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'other',
    '--no-browser', '--quiet']).code, 1);
  const defaultManifest = manifestAt(join(box.localAppData, 'Xihe', 'instances', 'default'));
  const otherManifest = manifestAt(join(box.localAppData, 'Xihe', 'instances', 'other'));
  const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
  assert.match(defaultManifest.instanceId, uuid);
  assert.match(otherManifest.instanceId, uuid);
  assert.notEqual(defaultManifest.instanceId, otherManifest.instanceId);
  const listed = launcher(box, ['instance', 'list', '--install', box.install]);
  assert.match(listed.stdout, new RegExp(`id=${defaultManifest.instanceId} slug=default`));
  assert.match(listed.stdout, new RegExp(`id=${otherManifest.instanceId} slug=other`));
});

test('task-1825 D-2001: sibling app/PG versions are rejected before the second manifest exists', () => {
  const box = sandbox('mixed-version');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'base',
    '--app-version', '1.0.0', '--pg-version', 'pg-1', '--no-browser', '--quiet']).code, 1);
  const refused = launcher(box, ['status', '--install', box.install, '--instance', 'sibling',
    '--app-version', '2.0.0', '--pg-version', 'pg-1', '--no-browser', '--quiet']);
  assert.equal(refused.code, 2);
  assert.match(refused.stderr, /版本混跑被拒绝/);
  assert.ok(!existsSync(join(box.localAppData, 'Xihe', 'instances', 'sibling', 'instance.json')));
});

test('task-1825 D-2001: storageRoots are instance-owned and passed to CP as a root array', () => {
  const box = sandbox('storage-roots');
  const extra = join(box.root, 'blob-extra');
  const first = launcher(box, ['status', '--install', box.install, '--instance', 'one',
    '--storage-root', `extra=${extra}`, '--no-browser', '--quiet']);
  assert.equal(first.code, 1, first.stderr);
  const manifest = manifestAt(join(box.localAppData, 'Xihe', 'instances', 'one'));
  assert.deepEqual(manifest.storageRoots.map((entry) => entry.rootId).sort(), ['default', 'extra']);
  assert.equal(manifest.storageRoots.find((entry) => entry.rootId === 'extra').path,
    extra.replaceAll('\\', '/'));
  const source = readFileSync(LAUNCHER, 'utf8');
  assert.ok(source.includes('cpEnv.put("XIHE_BLOB_STORAGE_ROOTS", storageRootsJson(instance))'),
    'CP must receive the root array, not a single-tenant base path');
  for (const key of ['XIHE_LAUNCHER_JAR', 'XIHE_INSTALL_DIR', 'XIHE_DATA_DIR']) {
    assert.ok(source.includes(`cpEnv.put("${key}"`),
      `task-2031: the CP must receive ${key} from the launcher, not guess it`);
  }
  const overlap = launcher(box, ['status', '--install', box.install, '--instance', 'two',
    '--storage-root', `extra=${extra}`, '--no-browser', '--quiet']);
  assert.equal(overlap.code, 2);
  assert.match(overlap.stderr, /storageRoot 与实例 one 重叠/);
  assert.ok(!existsSync(join(box.localAppData, 'Xihe', 'instances', 'two', 'instance.json')));
});

test('task-1825: launcher source has no single-instance stack/database constants', () => {
  const source = readFileSync(LAUNCHER, 'utf8');
  assert.ok(!source.includes('"xihe_1"'), 'database name must not be hardcoded');
  assert.ok(!source.includes('"stack-1"'), 'stack id must not be hardcoded');
  assert.ok(!source.includes('BROWSER_ALLOWED_ORIGINS_DEFAULT'),
    'browser allowlist must be instance-exact, not a localhost-wide default');
  for (const key of ['XIHE_INSTANCE_ID', 'XIHE_INSTANCE_PURPOSE', 'XIHE_SANDBOX_STACK_ID', 'XIHE_DATA_DIR',
    'XIHE_SANDBOX_CONTAINER_PREFIX', 'CP_MCP_PACKAGE_ROOT', 'CP_MCP_NODE_ROOT',
    'XIHE_WORKSPACE_MXC_INSTALL_DIR']) {
    assert.ok(source.includes(key), `launcher must inject ${key}`);
  }
});

test('task-1825 D-2001: published instance.schema.json matches the frozen root key set', () => {
  const schema = JSON.parse(readFileSync(join(PKG_DIR, 'launcher', 'instance.schema.json'), 'utf8'));
  assert.equal(schema.additionalProperties, false);
  assert.deepEqual(Object.keys(schema.properties).sort(), [
    'dataRoot', 'description', 'instanceId', 'labels', 'notes', 'ports', 'purpose',
    'schemaVersion', 'storageRoots', 'versions',
  ]);
  assert.deepEqual([...schema.required].sort(), Object.keys(schema.properties).sort());
  assert.equal(schema.properties.storageRoots.items.additionalProperties, false);
  assert.equal(schema.properties.notes.items.additionalProperties, false);
});

test('task-1825 D-2001: relative paths and relocated default roots fail closed', () => {
  const box = sandbox('manifest-paths');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'paths');
  const file = join(root, 'instance.json');
  const original = JSON.parse(readFileSync(file, 'utf8'));

  original.storageRoots[0].path = 'data/blobs';
  writeFileSync(file, `${JSON.stringify(original, null, 2)}\n`, 'utf8');
  const relative = launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--no-browser', '--quiet']);
  assert.equal(relative.code, 2);
  assert.match(relative.stderr, /storageRoots\[\]\.path.*absolute path/);

  original.storageRoots[0].path = join(root, 'data', 'other').replaceAll('\\', '/');
  writeFileSync(file, `${JSON.stringify(original, null, 2)}\n`, 'utf8');
  const relocated = launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--no-browser', '--quiet']);
  assert.equal(relocated.code, 2);
  assert.match(relocated.stderr, /default root must be <dataRoot>\/data\/blobs/);

  original.storageRoots[0].path = join(root, 'data', 'blobs').replaceAll('\\', '/');
  original.notes.push({
    id: 'bad-pointer',
    path: '/demo/~2',
    text: 'invalid RFC 6901 escape',
    author: 'test',
    createdAt: new Date().toISOString(),
  });
  writeFileSync(file, `${JSON.stringify(original, null, 2)}\n`, 'utf8');
  const pointer = launcher(box, ['status', '--install', box.install, '--instance', 'paths',
    '--no-browser', '--quiet']);
  assert.equal(pointer.code, 2);
  assert.match(pointer.stderr, /notes\[\]\.path.*JSON Pointer/);
});

test('task-1825: explicit ports cannot be reused by a custom-data-root instance', () => {
  const box = sandbox('port-ownership');
  const ports = {
    stackId: 'port-ownership',
    ports: {
      ui: box.portBase,
      cp: box.portBase + 1,
      agent: box.portBase + 2,
      runtime: box.portBase + 3,
      pg: box.portBase + 4,
    },
  };
  const portsFile = join(box.root, 'ports.json');
  writeFileSync(portsFile, JSON.stringify(ports), 'utf8');
  const firstRoot = join(box.root, 'first-instance');
  const secondRoot = join(box.root, 'second-instance');
  const first = launcher(box, ['status', '--install', box.install, '--instance', 'first',
    '--data-root', firstRoot, '--ports', portsFile, '--no-browser', '--quiet']);
  assert.equal(first.code, 1, `first instance creation failed: ${first.stderr}`);
  const second = launcher(box, ['status', '--install', box.install, '--instance', 'second',
    '--data-root', secondRoot, '--ports', portsFile, '--no-browser', '--quiet']);
  assert.equal(second.code, 2, 'a second instance must not reuse another instance port block');
  assert.match(second.stderr, /端口已被实例/);
  assert.ok(!existsSync(join(secondRoot, 'instance.json')), 'the rejected manifest must not be written');
});

test('task-1825: explicit data root, ports file and port base are persisted in the manifest', () => {
  const box = sandbox('explicit-instance');
  const customRoot = join(box.root, 'custom-root');
  const portsFile = join(box.root, 'custom-ports.json');
  writeFileSync(portsFile, JSON.stringify({
    stackId: 'explicit-ports',
    ports: { ui: 18_000, cp: 18_001, agent: 18_002, runtime: 18_003, pg: 18_004 },
  }), 'utf8');

  const fromFile = launcher(box, ['status', '--install', box.install, '--instance', 'custom',
    '--data-root', customRoot, '--ports', portsFile, '--no-browser']);
  assert.equal(fromFile.code, 1, `status should report not-up, got ${fromFile.code}: ${fromFile.stderr}`);
  const fromFileManifest = JSON.parse(readFileSync(join(customRoot, 'instance.json'), 'utf8'));
  assert.equal(fromFileManifest.dataRoot, customRoot.replaceAll('\\', '/'));
  assert.deepEqual(fromFileManifest.ports,
    { ui: 18_000, cp: 18_001, agent: 18_002, runtime: 18_003, pg: 18_004 });

  const secondRoot = join(box.root, 'port-base-root');
  const fromBase = launcher(box, ['status', '--install', box.install, '--instance', 'base',
    '--data-root', secondRoot, '--port-base', '18100', '--no-browser']);
  assert.equal(fromBase.code, 1, `status should report not-up, got ${fromBase.code}: ${fromBase.stderr}`);
  const fromBaseManifest = JSON.parse(readFileSync(join(secondRoot, 'instance.json'), 'utf8'));
  assert.deepEqual(fromBaseManifest.ports,
    { ui: 18_100, cp: 18_101, agent: 18_102, runtime: 18_103, pg: 18_104 });
});

test('task-1825: a manifest cannot redirect mutable instance state into shared payload', () => {
  const box = sandbox('path-escape');
  const instanceId = 'escape';
  const first = launcher(box, ['status', '--install', box.install, '--instance', instanceId, '--no-browser']);
  assert.equal(first.code, 1, `initial status should be not-up, got ${first.code}: ${first.stderr}`);
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  const manifestFile = join(root, 'instance.json');
  const manifest = JSON.parse(readFileSync(manifestFile, 'utf8'));
  manifest.storageRoots[0].path = join(box.install, 'payload', 'blobs').replaceAll('\\', '/');
  writeFileSync(manifestFile, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');

  const second = launcher(box, ['status', '--install', box.install, '--instance', instanceId, '--no-browser']);
  assert.equal(second.code, 2, `an escaping path must fail closed, got ${second.code}: ${second.stderr}`);
  assert.match(second.stderr, /default root must be <dataRoot>\/data\/blobs|storageRoot 不能指向安装/);
});

test('task-1825: a version change is refused unless explicitly recorded', () => {
  const box = sandbox('version-change');
  const instanceId = 'versioned';
  assert.equal(
    launcher(box, ['status', '--install', box.install, '--instance', instanceId,
      '--app-version', '1.0.0', '--no-browser']).code,
    1,
  );
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  const manifestFile = join(root, 'instance.json');
  writeFileSync(join(box.install, 'app', 'VERSION'), '2.0.0\n', 'utf8');

  const refused = launcher(box, ['status', '--install', box.install, '--instance', instanceId, '--no-browser']);
  assert.equal(refused.code, 2, `a silent version change must fail, got ${refused.code}: ${refused.stderr}`);
  assert.match(refused.stderr, /app 版本发生变化：1\.0\.0 -> 2\.0\.0/);

  const accepted = launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--app-version', '2.0.0', '--no-browser']);
  assert.equal(accepted.code, 1, `an explicit version record must proceed, got ${accepted.code}: ${accepted.stderr}`);
  assert.equal(JSON.parse(readFileSync(manifestFile, 'utf8')).versions.app, '2.0.0');
});

test('task-1825/1828: unsafe version tokens are rejected before a manifest is written', () => {
  const box = sandbox('unsafe-version');
  const result = launcher(box, ['status', '--install', box.install, '--instance', 'unsafe',
    '--app-version', '..\\escape', '--no-browser']);
  assert.equal(result.code, 2, `unsafe version must fail closed, got ${result.code}`);
  assert.match(result.stderr, /版本标识不合法/);
  assert.ok(!existsSync(join(box.localAppData, 'Xihe', 'instances', 'unsafe', 'instance.json')),
    'an unsafe version must not produce an instance manifest');
});

test('task-1825: a failed start backoff is visible and blocks rapid retry', () => {
  const box = sandbox('backoff');
  const instanceId = 'retry';
  assert.equal(
    launcher(box, ['status', '--install', box.install, '--instance', instanceId, '--no-browser']).code,
    1,
  );
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  writeFileSync(join(root, 'runtime.json'), `${JSON.stringify({
    instanceId,
    phase: 'failed',
    failureCount: 1,
    backoffUntil: new Date(Date.now() + 60_000).toISOString(),
  }, null, 2)}\n`, 'utf8');
  const retry = launcher(box, ['start', '--install', box.install, '--instance', instanceId,
    '--no-browser', '--quiet']);
  assert.equal(retry.code, 2, `retry during backoff must fail closed, got ${retry.code}: ${retry.stderr}`);
  assert.match(retry.stderr, /启动退避中/);
  assert.ok(JSON.parse(readFileSync(join(root, 'runtime.json'), 'utf8')).failureCount >= 2,
    'the retry must be recorded in runtime.json');
});

test('task-1825: a candidate cannot initialize mutable shared PostgreSQL payload', () => {
  const box = sandbox('candidate-payload');
  const result = launcher(box, ['start', '--install', box.install, '--instance', 'candidate',
    '--purpose', 'candidate', '--no-browser', '--quiet']);
  assert.equal(result.code, 2, `candidate start without payload must fail closed, got ${result.code}`);
  assert.match(result.stderr, /candidate 实例不能初始化共享 PostgreSQL payload/);
  assert.ok(!existsSync(join(box.install, 'payload', 'pgsql')),
    'the candidate instance must not extract into the shared payload directory');
});

test('task-1825/1828: status exits 0 for a healthy stack and excludes owned ports', async () => {
  const box = sandbox('status-healthy');
  const instanceId = 'healthy';
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  const ports = JSON.parse(readFileSync(join(root, 'instance.json'), 'utf8')).ports;
  const fixture = `
const http = require('node:http');
const net = require('node:net');
const ports = JSON.parse(process.env.PORTS);
let pending = 5;
const ready = () => { if (--pending === 0) console.log('READY'); };
for (const name of ['ui', 'cp', 'agent', 'runtime']) {
  http.createServer((req, res) => {
    res.writeHead(200, {'Content-Type': 'text/html; charset=utf-8'});
    res.end('<html>ok</html>');
  }).listen(ports[name], '127.0.0.1', ready);
}
net.createServer((socket) => socket.end()).listen(ports.pg, '127.0.0.1', ready);
setInterval(() => {}, 1000);
`;
  const server = spawn(process.execPath, ['-e', fixture], {
    env: { ...process.env, PORTS: JSON.stringify(ports) },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  try {
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('fixture server did not become ready')), 10_000);
      server.stdout.on('data', (chunk) => {
        if (String(chunk).includes('READY')) {
          clearTimeout(timer);
          resolve();
        }
      });
      server.once('exit', (code) => {
        clearTimeout(timer);
        reject(new Error(`fixture server exited before READY: ${code}`));
      });
    });
    const services = {};
    for (const name of ['pg', 'cp', 'agent', 'runtime', 'ui']) {
      services[name] = {
        pid: server.pid,
        port: ports[name],
        exe: '',
        startedAt: new Date().toISOString(),
      };
    }
    writeFileSync(join(root, 'runtime.json'), JSON.stringify({
      schemaVersion: 1,
      instanceId,
      phase: 'running',
      services,
    }, null, 2));
    mkdirSync(join(root, 'logs'), { recursive: true });
    writeFileSync(join(root, 'logs', 'pg.err.log'),
      'LOG: database system is ready to accept connections\n', 'utf8');

    const status = launcher(box, ['status', '--install', box.install, '--instance', instanceId,
      '--no-browser']);
    assert.equal(status.code, 0,
      `healthy status must exit 0, got ${status.code}: ${status.stdout}${status.stderr}`);
    assert.match(status.stdout, /stack is up/);
    assert.match(status.stdout, /ports held by processes this launcher does not own: none/);
  } finally {
    server.kill();
    await new Promise((resolve) => {
      server.once('exit', resolve);
      setTimeout(resolve, 3000);
    });
  }
});

test('task-1829: shared runtime cache reuses versions, keeps versions side by side, and quarantines corruption', () => {
  const box = sandbox('runtime-cache');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-source');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'node-v1\n');
  writeFileSync(join(source, 'install.json'), '{"version":"1.0.0"}\n');

  const importArgs = ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe', '--required', 'install.json'];
  const first = launcher(box, importArgs);
  assert.equal(first.code, 0, `first cache import failed: ${first.stderr}`);
  assert.match(first.stdout, /result=created/);
  const second = launcher(box, importArgs);
  assert.equal(second.code, 0, `reuse cache import failed: ${second.stderr}`);
  assert.match(second.stdout, /result=reused/);
  assert.ok(existsSync(join(cacheRoot, 'node', '1.0.0', 'node.exe')));
  chmodSync(join(cacheRoot, 'node', '1.0.0', 'node.exe'), 0o666);
  writeFileSync(join(cacheRoot, 'node', '1.0.0', 'node.exe'), 'tampered-without-required\n');
  const verifyWithoutRequired = launcher(box, ['cache', 'verify', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0']);
  assert.equal(verifyWithoutRequired.code, 1,
    'cache verify must use the import marker checksums even when --required is omitted');

  const appSource = join(box.root, 'app-source');
  mkdirSync(join(appSource, 'cp'), { recursive: true });
  writeFileSync(join(appSource, 'cp', 'xihe-control-plane.jar'), 'app\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'app', '--version', 'app-1',
    '--source', appSource, '--required', 'cp/xihe-control-plane.jar']).code, 0);
  assert.ok(existsSync(join(cacheRoot, 'app', 'app-1', 'cp', 'xihe-control-plane.jar')));

  const pgSource = join(box.root, 'pgsql-source');
  mkdirSync(join(pgSource, 'bin'), { recursive: true });
  writeFileSync(join(pgSource, 'bin', 'postgres.exe'), 'pg\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'pgsql', '--version', 'pg-1',
    '--source', pgSource, '--required', 'bin/postgres.exe']).code, 0);
  assert.ok(existsSync(join(cacheRoot, 'pgsql', 'pg-1', 'bin', 'postgres.exe')));

  const source2 = join(box.root, 'node-source-2');
  mkdirSync(source2, { recursive: true });
  writeFileSync(join(source2, 'node.exe'), 'node-v2\n');
  writeFileSync(join(source2, 'install.json'), '{"version":"2.0.0"}\n');
  const secondVersion = launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '2.0.0',
    '--source', source2, '--required', 'node.exe', '--required', 'install.json']);
  assert.equal(secondVersion.code, 0, `second cache version failed: ${secondVersion.stderr}`);
  assert.ok(existsSync(join(cacheRoot, 'node', '1.0.0')));
  assert.ok(existsSync(join(cacheRoot, 'node', '2.0.0')));

  chmodSync(join(cacheRoot, 'node', '1.0.0', 'node.exe'), 0o666);
  writeFileSync(join(cacheRoot, 'node', '1.0.0', 'node.exe'), 'tampered\n');
  const repaired = launcher(box, importArgs);
  assert.equal(repaired.code, 0, `corrupt cache repair failed: ${repaired.stderr}`);
  assert.match(repaired.stdout, /result=created/);
  assert.ok(existsSync(join(cacheRoot, 'node', '.quarantine')),
    'the corrupt version must be quarantined, not overwritten in place');
  assert.equal(readFileSync(join(cacheRoot, 'node', '1.0.0', 'node.exe'), 'utf8'), 'node-v1\n');
});

test('task-1829: a known corrupt cache version fails closed on start', () => {
  const box = sandbox('cache-corrupt-start');
  const cacheRoot = join(box.root, 'runtime-cache');
  const instanceId = 'cache-corrupt';
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheRoot, '--app-version', 'app-corrupt', '--no-browser', '--quiet']).code, 1);
  const corrupt = join(cacheRoot, 'app', 'app-corrupt');
  mkdirSync(corrupt, { recursive: true });
  writeFileSync(join(corrupt, 'unexpected.txt'), 'not a verified cache\n', 'utf8');
  const started = launcher(box, ['start', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheRoot, '--no-browser', '--quiet']);
  assert.equal(started.code, 2, 'a corrupt known cache version must not fall back silently');
  assert.match(started.stderr, /runtime cache app=app-corrupt 已损坏/);
});

test('task-1829: cache import and verify require at least one checksummed file', () => {
  const box = sandbox('cache-empty-manifest');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-source-empty-manifest');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'node\n');

  const emptyImport = launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source]);
  assert.equal(emptyImport.code, 2,
    `an import without --required must fail closed, got ${emptyImport.code}`);
  assert.match(emptyImport.stderr, /at least one --required/);
  assert.ok(!existsSync(join(cacheRoot, 'node', '1.0.0')),
    'a failed import must not publish an unverifiable cache version');

  const imported = launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe']);
  assert.equal(imported.code, 0, imported.stderr);
  const marker = join(cacheRoot, 'node', '1.0.0', '.xh-runtime.json');
  chmodSync(marker, 0o666);
  const document = JSON.parse(readFileSync(marker, 'utf8'));
  document.required = {};
  writeFileSync(marker, `${JSON.stringify(document, null, 2)}\n`, 'utf8');
  const verify = launcher(box, ['cache', 'verify', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0']);
  assert.equal(verify.code, 1, 'an empty checksum manifest must never verify as valid');
});

test('task-1829: a failed cache preparation rolls the upgrade manifest back', () => {
  const box = sandbox('upgrade-cache-rollback');
  const cacheRoot = join(box.root, 'runtime-cache');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'upgrade-cache',
    '--runtime-cache-root', cacheRoot, '--app-version', 'app-1', '--pg-version', 'pg-1',
    '--no-browser', '--quiet']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'upgrade-cache');
  const manifestBefore = manifestAt(root);
  const corrupt = join(cacheRoot, 'app', 'app-2');
  mkdirSync(corrupt, { recursive: true });
  writeFileSync(join(corrupt, 'unexpected.txt'), 'not a verified cache\n', 'utf8');

  const backup = join(box.root, 'upgrade-cache-backup');
  const upgraded = launcher(box, ['upgrade', '--install', box.install,
    '--instance', 'upgrade-cache', '--backup', backup, '--files-only',
    '--app-version', 'app-2', '--no-browser', '--quiet']);
  assert.equal(upgraded.code, 2,
    `a corrupt replacement cache must fail the upgrade, got ${upgraded.code}`);
  assert.match(upgraded.stderr, /runtime cache app=app-2 已损坏/);
  const backupManifest = JSON.parse(readFileSync(join(backup, 'manifest.json'), 'utf8'));
  assert.equal(backupManifest.appVersion, 'app-1',
    'the upgrade backup must describe the manifest that was active before the switch');
  assert.equal(manifestAt(root).versions.app, manifestBefore.versions.app,
    'a failed upgrade must restore the previous manifest version');
  assert.equal(managerRow(box, 'upgrade-cache').desired_state, 'stopped');
});

test('task-1829: cache delete refuses versions referenced by an instance manifest', () => {
  const box = sandbox('cache-refs');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'mxc-source');
  mkdirSync(join(source, 'x64'), { recursive: true });
  writeFileSync(join(source, 'x64', 'wxc-exec.exe'), 'mxc\n');
  const imported = launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '1.1.0',
    '--source', source, '--required', 'x64/wxc-exec.exe']);
  assert.equal(imported.code, 0, `mxc cache import failed: ${imported.stderr}`);

  const instances = join(box.root, 'instances-refs');
  mkdirSync(join(instances, 'ref-one'), { recursive: true });
  const referencedId = '00000000-0000-4000-8000-000000000777';
  writeFileSync(join(instances, 'ref-one', 'instance.json'), JSON.stringify({
    schemaVersion: 1,
    instanceId: referencedId,
    purpose: 'test',
    description: '',
    dataRoot: join(instances, 'ref-one').replaceAll('\\', '/'),
    versions: { app: 'app-1', pg: 'pg-1', node: 'node-1', mxc: '1.1.0' },
    ports: { ui: 19000, cp: 19001, agent: 19002, runtime: 19003, pg: 19004 },
    storageRoots: [{
      rootId: 'default',
      kind: 'local',
      path: join(instances, 'ref-one', 'data', 'blobs').replaceAll('\\', '/'),
      quotaBytes: 1,
      priority: 0,
      enabled: true,
    }],
    labels: {},
    notes: [],
  }, null, 2), 'utf8');
  const refused = launcher(box, ['cache', 'delete', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '1.1.0',
    '--instances-root', instances]);
  assert.equal(refused.code, 3, `referenced deletion must be refused, got ${refused.code}`);
  assert.match(refused.stdout, new RegExp(`result=referenced refs=${referencedId}`));
  assert.ok(existsSync(join(cacheRoot, 'mxc', '1.1.0')));

  const unrefSource = join(box.root, 'mxc-source-2');
  mkdirSync(join(unrefSource, 'x64'), { recursive: true });
  writeFileSync(join(unrefSource, 'x64', 'wxc-exec.exe'), 'mxc2\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '2.0.0',
    '--source', unrefSource, '--required', 'x64/wxc-exec.exe']).code, 0);
  const deleted = launcher(box, ['cache', 'delete', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '2.0.0',
    '--instances-root', instances]);
  assert.equal(deleted.code, 0, `unreferenced deletion failed: ${deleted.stderr}`);
  assert.match(deleted.stdout, /result=quarantined/);
  assert.ok(!existsSync(join(cacheRoot, 'mxc', '2.0.0')));
});

test('task-1829: cache delete also honors manager references after a manifest is gone', () => {
  const box = sandbox('cache-manager-refs');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-source-manager-refs');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'node-manager-ref\n');
  writeFileSync(join(source, 'install.json'), '{"version":"1.0.0"}\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe', '--required', 'install.json']).code, 0);

  const externalRoot = join(box.root, 'external-instance');
  const created = launcher(box, ['status', '--install', box.install, '--instance', 'external-ref',
    '--data-root', externalRoot, '--app-version', 'app-1', '--pg-version', 'pg-1',
    '--node-version', '1.0.0', '--no-browser']);
  assert.equal(created.code, 1, `status should be not-up, got ${created.code}: ${created.stderr}`);
  rmSync(join(externalRoot, 'instance.json'), { force: true });

  const refused = launcher(box, ['cache', 'delete', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--instances-root', join(box.root, 'empty-instances')]);
  assert.equal(refused.code, 3,
    `manager state must protect an external data root, got ${refused.code}: ${refused.stdout}${refused.stderr}`);
  assert.match(refused.stdout, /external-ref\(/);
  assert.ok(existsSync(join(cacheRoot, 'node', '1.0.0', 'node.exe')));
});

test('task-1829: cache delete fails closed on a legacy or corrupt instance manifest', () => {
  const box = sandbox('cache-corrupt-ref');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-source-corrupt-ref');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'node-corrupt-ref\n');
  writeFileSync(join(source, 'install.json'), '{"version":"1.0.0"}\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe', '--required', 'install.json']).code, 0);

  const instances = join(box.root, 'instances-corrupt-ref');
  mkdirSync(join(instances, 'legacy-ref'), { recursive: true });
  writeFileSync(join(instances, 'legacy-ref', 'instance.json'), JSON.stringify({
    instanceId: '00000000-0000-4000-8000-000000000778',
    nodeVersion: '1.0.0',
  }, null, 2), 'utf8');
  const refused = launcher(box, ['cache', 'delete', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--instances-root', instances]);
  assert.equal(refused.code, 3,
    `corrupt/legacy references must refuse deletion, got ${refused.code}: ${refused.stdout}${refused.stderr}`);
  assert.match(refused.stdout, /legacy-ref\(unreadable\)/);
  assert.ok(existsSync(join(cacheRoot, 'node', '1.0.0', 'node.exe')));
});

test('task-1829/D-2001: runtime cache paths stay in launcher code, not instance.json', () => {
  const box = sandbox('cache-paths');
  const instanceId = 'cache-path-instance';
  const cacheRoot = join(box.root, 'runtime-cache');
  const result = launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheRoot, '--app-version', 'app-1', '--pg-version', 'pg-1',
    '--node-version', 'node-1', '--mxc-version', 'mxc-1', '--no-browser']);
  assert.equal(result.code, 1, `status should be not-up, got ${result.code}: ${result.stderr}`);
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  const manifest = manifestAt(root);
  assert.deepEqual(manifest.versions, { app: 'app-1', pg: 'pg-1', node: 'node-1', mxc: 'mxc-1' });
  assert.ok(!('runtimeCacheRoot' in manifest));
  assert.ok(!('paths' in manifest), 'derived runtime paths are not manifest state');
  assert.equal(managerRow(box, instanceId).runtime_cache_root, cacheRoot.replaceAll('\\', '/'));
  const source = readFileSync(LAUNCHER, 'utf8');
  for (const fragment of ['paths.put("appRuntime"', 'paths.put("pgRuntime"', 'paths.put("mxcManaged"']) {
    assert.ok(source.includes(fragment), `launcher must still derive ${fragment}`);
  }
});

test('task-1829: a cached Node version materializes into the instance view, not the shared cache', () => {
  const box = sandbox('cache-view');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-view-source');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'cached-node\n');
  writeFileSync(join(source, 'install.json'), '{"version":"1.0.0"}\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe', '--required', 'install.json']).code, 0);
  const instanceId = 'cache-view-instance';
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheRoot, '--node-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  const started = launcher(box, ['start', '--install', box.install, '--instance', instanceId,
    '--no-browser', '--quiet']);
  assert.equal(started.code, 2, 'start is expected to fail before a real PG payload is present');
  assert.ok(existsSync(join(root, 'data', 'node', '1.0.0', 'node.exe')),
    'the cached Node version must be materialized into the instance-local view');
  assert.equal(readFileSync(join(root, 'data', 'node', '1.0.0', 'node.exe'), 'utf8'), 'cached-node\n');
  assert.ok(existsSync(join(cacheRoot, 'node', '1.0.0', 'node.exe')),
    'materializing a view must not move or delete the shared cache');
});

test('task-1829: two instances keep independent Node views over one shared cache version', () => {
  const box = sandbox('cache-view-ab');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-view-source-ab');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'shared-node\n');
  writeFileSync(join(source, 'install.json'), '{"version":"1.0.0"}\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe', '--required', 'install.json']).code, 0);

  for (const instanceId of ['view-a', 'view-b']) {
    assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
      '--runtime-cache-root', cacheRoot, '--node-version', '1.0.0', '--no-browser',
      '--quiet']).code, 1);
    assert.equal(launcher(box, ['start', '--install', box.install, '--instance', instanceId,
      '--no-browser', '--quiet']).code, 2);
  }

  const viewA = join(box.localAppData, 'Xihe', 'instances', 'view-a', 'data', 'node',
    '1.0.0', 'node.exe');
  const viewB = join(box.localAppData, 'Xihe', 'instances', 'view-b', 'data', 'node',
    '1.0.0', 'node.exe');
  writeFileSync(viewA, 'instance-a-mutation\n');
  assert.equal(readFileSync(viewB, 'utf8'), 'shared-node\n');
  assert.equal(readFileSync(join(cacheRoot, 'node', '1.0.0', 'node.exe'), 'utf8'),
    'shared-node\n');
});

test('task-1829/P1: instance views are writable copies and can never write through to the shared cache', () => {
  const box = sandbox('cache-view-copy');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'node-copy-source');
  mkdirSync(source, { recursive: true });
  writeFileSync(join(source, 'node.exe'), 'cached-node-copy\n');
  writeFileSync(join(source, 'install.json'), '{"version":"1.0.0"}\n');
  const imported = launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0',
    '--source', source, '--required', 'node.exe', '--required', 'install.json']);
  assert.equal(imported.code, 0, `cache import failed: ${imported.stderr}`);
  assert.match(imported.stdout, /readOnly=[1-9]\d* readOnlyFailures=\d+/,
    `cache import must report the hardening result: ${imported.stdout}`);
  const cacheExe = join(cacheRoot, 'node', '1.0.0', 'node.exe');
  const cacheStat = statSync(cacheExe);
  const cacheHash = createHash('sha256').update(readFileSync(cacheExe)).digest('hex');
  if (/readOnlyFailures=0$/.test(imported.stdout.trim())) {
    assert.equal(cacheStat.mode & 0o200, 0, 'shared cache files must not carry the write bit');
    assert.throws(() => writeFileSync(cacheExe, 'direct-cache-tamper\n'), /EPERM|EACCES/,
      'the hardened shared cache must reject a direct write');
  } else {
    // Filesystems where read-only cannot be enforced (for example a root-owned POSIX CI runner)
    // must surface a warning; they must never pretend the cache is protected.
    assert.match(imported.stderr, /cache WARN: read-only hardening failed/,
      'a failed cache hardening must be an explicit warning, not a silent pass');
  }

  const runtimeCacheSource = readFileSync(join(PKG_DIR, 'launcher', 'src', 'com', 'cc01cc',
    'xihe', 'pkg', 'RuntimeCache.java'), 'utf8');
  assert.ok(!runtimeCacheSource.includes('Files.createLink('),
    'RuntimeCache must not create hard links: a view write would corrupt the shared cache');

  const instanceId = 'cache-view-copy-instance';
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheRoot, '--node-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  assert.equal(launcher(box, ['start', '--install', box.install, '--instance', instanceId,
    '--no-browser', '--quiet']).code, 2);

  const viewExe = join(root, 'data', 'node', '1.0.0', 'node.exe');
  const viewStat = statSync(viewExe);
  assert.equal(viewStat.nlink, 1, 'the instance view must be an independent copy');
  assert.notEqual(viewStat.ino, cacheStat.ino, 'the instance view must not share the cache inode');
  writeFileSync(viewExe, 'instance-local-mutation\n');
  assert.equal(readFileSync(viewExe, 'utf8'), 'instance-local-mutation\n',
    'the instance view must stay writable for the runtime');
  assert.equal(readFileSync(cacheExe, 'utf8'), 'cached-node-copy\n',
    'writing the instance view must never change the shared cache');
  assert.equal(createHash('sha256').update(readFileSync(cacheExe)).digest('hex'), cacheHash,
    'the shared cache hash must be unchanged after an instance view write');
  assert.equal(launcher(box, ['cache', 'verify', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0']).code, 0,
  'the shared cache must still verify after an instance view write');

  chmodSync(cacheExe, 0o666);
  writeFileSync(cacheExe, 'tampered\n');
  assert.equal(launcher(box, ['cache', 'verify', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0']).code, 1,
  'verify must detect a modified cache file');
  writeFileSync(cacheExe, 'cached-node-copy\n');
  chmodSync(join(cacheRoot, 'node', '1.0.0', 'install.json'), 0o666);
  rmSync(join(cacheRoot, 'node', '1.0.0', 'install.json'));
  assert.equal(launcher(box, ['cache', 'verify', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'node', '--version', '1.0.0']).code, 1,
  'verify must detect a missing required cache file');
});

test('task-1829: MXC materializes managed content without touching the instance override', () => {
  const box = sandbox('mxc-view');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'mxc-view-source');
  mkdirSync(join(source, 'x64'), { recursive: true });
  writeFileSync(join(source, 'x64', 'wxc-exec.exe'), 'mxc-cache\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '1.1.0',
    '--source', source, '--required', 'x64/wxc-exec.exe']).code, 0);
  const instanceId = 'mxc-view-instance';
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheRoot, '--mxc-version', '1.1.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
  const mxcRoot = join(root, 'data', 'mxc');
  mkdirSync(mxcRoot, { recursive: true });
  writeFileSync(join(mxcRoot, 'override.json'), '{"executable":"local-override.exe"}\n', 'utf8');
  const started = launcher(box, ['start', '--install', box.install, '--instance', instanceId,
    '--no-browser', '--quiet']);
  assert.equal(started.code, 2, 'start is expected to fail before a real PG payload is present');
  assert.ok(existsSync(join(mxcRoot, '1.1.0', 'x64', 'wxc-exec.exe')));
  assert.ok(existsSync(join(mxcRoot, 'install.json')), 'MXC view must expose a managed manifest');
  assert.equal(readFileSync(join(mxcRoot, 'override.json'), 'utf8'),
    '{"executable":"local-override.exe"}\n');
  const cacheExecutable = join(cacheRoot, 'mxc', '1.1.0', 'x64', 'wxc-exec.exe');
  const viewExecutable = join(mxcRoot, '1.1.0', 'x64', 'wxc-exec.exe');
  assert.ok(existsSync(cacheExecutable));
  const cacheStat = statSync(cacheExecutable);
  const viewStat = statSync(viewExecutable);
  assert.equal(viewStat.nlink, 1,
    'the instance MXC view must be a copy, never a hard link that writes through to the cache');
  assert.notEqual(viewStat.ino, cacheStat.ino,
    'the instance MXC view must not share the cache inode');
});

test('task-1829: two instances keep independent MXC overrides and both protect the cache', () => {
  const box = sandbox('mxc-ab-isolation');
  const cacheRoot = join(box.root, 'runtime-cache');
  const source = join(box.root, 'mxc-ab-source');
  mkdirSync(join(source, 'x64'), { recursive: true });
  writeFileSync(join(source, 'x64', 'wxc-exec.exe'), 'shared-mxc\n');
  assert.equal(launcher(box, ['cache', 'import', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '1.1.0',
    '--source', source, '--required', 'x64/wxc-exec.exe']).code, 0);

  for (const id of ['mxc-a', 'mxc-b']) {
    assert.equal(launcher(box, ['status', '--install', box.install, '--instance', id,
      '--runtime-cache-root', cacheRoot, '--app-version', '1.0.0', '--pg-version', '1.0.0',
      '--mxc-version', '1.1.0', '--no-browser']).code, 1);
    const root = join(box.localAppData, 'Xihe', 'instances', id);
    mkdirSync(join(root, 'data', 'mxc'), { recursive: true });
    writeFileSync(join(root, 'data', 'mxc', 'override.json'),
      `{"instance":"${id}"}\n`, 'utf8');
    assert.equal(launcher(box, ['start', '--install', box.install, '--instance', id,
      '--no-browser', '--quiet']).code, 2);
    assert.ok(existsSync(join(root, 'data', 'mxc', '1.1.0', 'x64', 'wxc-exec.exe')));
  }

  const rootA = join(box.localAppData, 'Xihe', 'instances', 'mxc-a');
  const rootB = join(box.localAppData, 'Xihe', 'instances', 'mxc-b');
  writeFileSync(join(rootA, 'data', 'mxc', 'override.json'), '{"instance":"mxc-a-v2"}\n', 'utf8');
  assert.equal(readFileSync(join(rootB, 'data', 'mxc', 'override.json'), 'utf8'),
    '{"instance":"mxc-b"}\n', 'instance A override must not leak into B');
  const refused = launcher(box, ['cache', 'delete', '--install', box.install,
    '--runtime-cache-root', cacheRoot, '--kind', 'mxc', '--version', '1.1.0']);
  assert.equal(refused.code, 3, `both instances must protect the cache: ${refused.stdout}${refused.stderr}`);
  assert.ok(existsSync(join(cacheRoot, 'mxc', '1.1.0', 'x64', 'wxc-exec.exe')));
});

test('task-1829: Node, MXC and MCP package roots stay inside each instance data root', () => {
  const box = sandbox('instance-runtime-roots');
  for (const instanceId of ['roots-a', 'roots-b']) {
    const result = launcher(box, ['start', '--install', box.install, '--instance', instanceId,
      '--no-browser', '--quiet']);
    assert.notEqual(result.code, 0, `${instanceId} start should fail without a real payload`);
    const root = join(box.localAppData, 'Xihe', 'instances', instanceId);
    for (const directory of ['node', 'mxc', 'mcp-packages']) {
      assert.ok(existsSync(join(root, 'data', directory)),
        `${instanceId} must own data/${directory}`);
    }
  }
  const source = readFileSync(LAUNCHER, 'utf8');
  assert.match(source, /CP_MCP_NODE_ROOT", nodeRoot\.toString\(\)/);
  assert.match(source, /CP_MCP_PACKAGE_ROOT", mcpPackages\.toString\(\)/);
  assert.match(source, /XIHE_WORKSPACE_MXC_INSTALL_DIR", mxcRoot\.toString\(\)/);
});

test('task-1829: an instance cannot silently switch its shared cache root', () => {
  const box = sandbox('cache-root-fixed');
  const instanceId = 'fixed-cache-root';
  const cacheA = join(box.root, 'cache-a');
  const cacheB = join(box.root, 'cache-b');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheA, '--no-browser']).code, 1);
  const switched = launcher(box, ['status', '--install', box.install, '--instance', instanceId,
    '--runtime-cache-root', cacheB, '--no-browser']);
  assert.equal(switched.code, 2, `cache root switch must fail closed, got ${switched.code}`);
  assert.match(switched.stderr, /runtimeCacheRoot 不匹配/);
  assert.equal(managerRow(box, instanceId).runtime_cache_root, cacheA.replaceAll('\\', '/'));
});

test('task-1828: instance list and per-instance shortcuts use the manifest identity', () => {
  const box = sandbox('instance-shortcuts');
  const root = join(box.root, 'shortcut-root');
  const status = launcher(box, ['status', '--install', box.install, '--instance', 'one',
    '--app-version', '1.0.0', '--no-browser']);
  assert.equal(status.code, 1);
  assert.match(status.stdout, /status instance=[0-9a-f-]+ purpose=production app=1\.0\.0/);
  const listed = launcher(box, ['instance', 'list', '--install', box.install]);
  assert.equal(listed.code, 0, `instance list failed: ${listed.stderr}`);
  assert.match(listed.stdout, /id=[0-9a-f-]+ slug=one .*purpose=production app=1\.0\.0/);

  const shortcuts = launcher(box, ['instance', 'shortcuts', '--install', box.install,
    '--instance', 'one', '--shortcut-root', root]);
  assert.equal(shortcuts.code, 0, `instance shortcut failed: ${shortcuts.stderr}`);
  assert.ok(existsSync(join(root, 'Programs', 'XH', '启动 XH (one - production 1.0.0).lnk')));
  assert.ok(existsSync(join(root, 'Desktop', 'XH (one - production 1.0.0).lnk')));
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'two',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const otherShortcuts = launcher(box, ['instance', 'shortcuts', '--install', box.install,
    '--instance', 'two', '--shortcut-root', root]);
  assert.equal(otherShortcuts.code, 0, `other instance shortcut failed: ${otherShortcuts.stderr}`);
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'one-test',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const prefixShortcuts = launcher(box, ['instance', 'shortcuts', '--install', box.install,
    '--instance', 'one-test', '--shortcut-root', root]);
  assert.equal(prefixShortcuts.code, 0, `prefix instance shortcut failed: ${prefixShortcuts.stderr}`);

  const removed = launcher(box, ['instance', 'remove', '--install', box.install,
    '--instance', 'one', '--shortcut-root', root, '--quiet']);
  assert.equal(removed.code, 0, `instance remove failed: ${removed.stderr}`);
  assert.ok(!existsSync(join(root, 'Programs', 'XH', '启动 XH (one - production 1.0.0).lnk')),
    'remove must delete the target instance start shortcut');
  assert.ok(!existsSync(join(root, 'Programs', 'XH', '停止 XH (one - production 1.0.0).lnk')),
    'remove must delete the target instance stop shortcut');
  assert.ok(!existsSync(join(root, 'Programs', 'XH', '移除 XH 实例入口 (one - production 1.0.0).lnk')),
    'remove must delete the target instance remove shortcut');
  assert.ok(!existsSync(join(root, 'Desktop', 'XH (one - production 1.0.0).lnk')),
    'remove must delete the target instance desktop shortcut');
  assert.ok(existsSync(join(root, 'Programs', 'XH', '启动 XH (two - production 1.0.0).lnk')),
    'remove must not delete another instance shortcut');
  assert.ok(existsSync(join(root, 'Desktop', 'XH (two - production 1.0.0).lnk')),
    'remove must not delete another instance desktop shortcut');
  assert.ok(existsSync(join(root, 'Programs', 'XH', '启动 XH (one-test - production 1.0.0).lnk')),
    'remove must not treat a longer instance id as the same instance');
  assert.ok(existsSync(join(root, 'Desktop', 'XH (one-test - production 1.0.0).lnk')),
    'remove must not delete a prefix-colliding instance desktop shortcut');
  assert.ok(existsSync(join(box.localAppData, 'Xihe', 'instances', 'one', 'instance.json')),
    'default instance removal must keep data');
});

test('task-1828: installer shortcut refresh covers every existing instance', () => {
  const box = sandbox('instance-shortcuts-all');
  const root = join(box.root, 'shortcut-root-all-create');
  for (const id of ['one', 'two']) {
    assert.equal(launcher(box, ['status', '--install', box.install, '--instance', id,
      '--app-version', '1.0.0', '--no-browser']).code, 1);
  }
  const created = launcher(box, ['instance', 'shortcuts', '--install', box.install,
    '--all-instances', '--shortcut-root', root]);
  assert.equal(created.code, 0, `all-instance shortcuts failed: ${created.stderr}`);
  assert.match(created.stdout, /instance shortcuts count=2 failures=0/);
  for (const id of ['one', 'two']) {
    assert.ok(existsSync(join(root, 'Programs', 'XH', `启动 XH (${id} - production 1.0.0).lnk`)));
    assert.ok(existsSync(join(root, 'Desktop', `XH (${id} - production 1.0.0).lnk`)));
  }
});

test('task-1828: installer shortcut refresh succeeds before the first instance exists', () => {
  const box = sandbox('instance-shortcuts-all-empty');
  const root = join(box.root, 'shortcut-root-all-empty');
  const created = launcher(box, ['instance', 'shortcuts', '--install', box.install,
    '--all-instances', '--shortcut-root', root]);
  assert.equal(created.code, 0, `empty all-instance shortcut refresh failed: ${created.stderr}`);
  assert.match(created.stdout, /instance shortcuts count=0 failures=0/);
  assert.ok(!existsSync(join(root, 'Programs', 'XH')), 'no instance means no per-instance shortcuts');
});

test('task-1828: instance purge moves only the selected instance root to trash', () => {
  const box = sandbox('instance-purge');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'one', '--no-browser']).code, 1);
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'two', '--no-browser']).code, 1);
  const oneRoot = join(box.localAppData, 'Xihe', 'instances', 'one');
  const twoRoot = join(box.localAppData, 'Xihe', 'instances', 'two');
  const shortcutRoot = join(box.root, 'purge-shortcuts');
  const stopped = launcher(box, ['stop', '--install', box.install, '--all-instances', '--quiet']);
  assert.equal(stopped.code, 0, `stop --all-instances failed: ${stopped.stderr}`);
  assert.match(stopped.stdout, /stopping instance=one/);
  assert.match(stopped.stdout, /stopping instance=two/);
  assert.equal(launcher(box, ['instance', 'remove', '--install', box.install,
    '--instance', 'one', '--purge', '--shortcut-root', shortcutRoot, '--quiet']).code, 0);
  assert.ok(!existsSync(oneRoot));
  assert.ok(existsSync(twoRoot), 'purging one instance must not remove another');
  assert.ok(existsSync(join(box.localAppData, 'Xihe', 'instances', '.trash', 'instances')),
    'purge must be recoverable in trash');
});

test('task-1828: uninstall shortcut cleanup removes every instance shortcut and keeps data', () => {
  const box = sandbox('instance-remove-shortcuts-all');
  const root = join(box.root, 'shortcut-root-all');
  for (const id of ['one', 'two']) {
    assert.equal(launcher(box, ['status', '--install', box.install, '--instance', id,
      '--app-version', '1.0.0', '--no-browser']).code, 1);
    assert.equal(launcher(box, ['instance', 'shortcuts', '--install', box.install,
      '--instance', id, '--shortcut-root', root]).code, 0);
  }
  const removed = launcher(box, ['instance', 'remove-shortcuts', '--install', box.install,
    '--all-instances', '--shortcut-root', root, '--quiet']);
  assert.equal(removed.code, 0, `remove-shortcuts failed: ${removed.stderr}`);
  for (const id of ['one', 'two']) {
    assert.ok(!existsSync(join(root, 'Programs', 'XH', `启动 XH (${id} - production 1.0.0).lnk`)));
    assert.ok(!existsSync(join(root, 'Desktop', `XH (${id} - production 1.0.0).lnk`)));
    assert.ok(existsSync(join(box.localAppData, 'Xihe', 'instances', id, 'instance.json')),
      `shortcut cleanup must preserve ${id} data`);
  }
});

test('task-1828: removing an instance entry keeps its data until an explicit purge', () => {
  const box = sandbox('instance-remove-keeps-data');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'keep-data',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'keep-data');
  writeFileSync(join(root, 'config', 'keep.txt'), 'keep\n', 'utf8');
  const removed = launcher(box, ['instance', 'remove', '--install', box.install,
    '--instance', 'keep-data', '--quiet']);
  assert.equal(removed.code, 0, `remove without purge failed: ${removed.stderr}`);
  assert.ok(existsSync(join(root, 'instance.json')));
  assert.equal(readFileSync(join(root, 'config', 'keep.txt'), 'utf8'), 'keep\n');
  assert.equal(managerRow(box, 'keep-data').desired_state, 'stopped');
});

test('task-1828: backup-v1 records every item hash, excludes runtime state, and restores files', () => {
  const box = sandbox('backup-files');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'backup-one',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'backup-one');
  mkdirSync(join(root, 'config'), { recursive: true });
  mkdirSync(join(root, 'data', 'blobs'), { recursive: true });
  mkdirSync(join(root, 'data', 'workspaces', 'alpha'), { recursive: true });
  writeFileSync(join(root, 'config', 'settings.txt'), 'before\n', 'utf8');
  writeFileSync(join(root, 'data', 'blobs', 'attachment.txt'), 'attachment\n', 'utf8');
  writeFileSync(join(root, 'data', 'workspaces', 'alpha', 'README.md'), 'workspace\n', 'utf8');
  writeFileSync(join(root, 'runtime.json'), '{"phase":"running"}\n', 'utf8');
  const backup = join(box.root, 'backup-out');
  const made = launcher(box, ['backup', '--install', box.install, '--instance', 'backup-one',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(made.code, 0, `files backup failed: ${made.stderr}`);
  assert.ok(existsSync(join(backup, 'manifest.json')));
  assert.ok(existsSync(join(backup, 'instance.json')));
  assert.ok(existsSync(join(backup, 'config', 'settings.txt')));
  assert.ok(existsSync(join(backup, 'data', 'blobs', 'attachment.txt')));
  assert.ok(existsSync(join(backup, 'data', 'workspaces', 'alpha', 'README.md')));
  assert.ok(!existsSync(join(backup, 'runtime.json')), 'runtime state is not part of backup-v1');
  const metadata = JSON.parse(readFileSync(join(backup, 'manifest.json'), 'utf8'));
  assert.equal(metadata.backupVersion, 'backup-v1');
  assert.equal(metadata.instanceId, manifestAt(root).instanceId);
  assert.equal(metadata.includesDatabase, false);
  assert.deepEqual(metadata.storageRoots.map((entry) => entry.rootId), ['default']);
  for (const item of metadata.items) {
    assert.equal(item.sha256, sha256File(join(backup, item.path)), `hash mismatch for ${item.path}`);
    assert.equal(item.sizeBytes, readFileSync(join(backup, item.path)).length);
  }

  writeFileSync(join(root, 'config', 'settings.txt'), 'after\n', 'utf8');
  writeFileSync(join(root, 'data', 'blobs', 'attachment.txt'), 'changed\n', 'utf8');
  writeFileSync(join(root, 'data', 'workspaces', 'alpha', 'README.md'), 'changed\n', 'utf8');
  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'backup-one',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restored.code, 0, `files restore failed: ${restored.stderr}`);
  assert.equal(readFileSync(join(root, 'config', 'settings.txt'), 'utf8'), 'before\n');
  assert.equal(readFileSync(join(root, 'data', 'blobs', 'attachment.txt'), 'utf8'), 'attachment\n');
  assert.equal(readFileSync(join(root, 'data', 'workspaces', 'alpha', 'README.md'), 'utf8'),
    'workspace\n');
  assert.equal(managerRow(box, 'backup-one').desired_state, 'stopped');
});

test('task-1828: backup and restore of one instance leave another instance untouched', () => {
  const box = sandbox('backup-isolation');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'backup-a',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'backup-b',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const rootA = join(box.localAppData, 'Xihe', 'instances', 'backup-a');
  const rootB = join(box.localAppData, 'Xihe', 'instances', 'backup-b');
  for (const root of [rootA, rootB]) {
    mkdirSync(join(root, 'config'), { recursive: true });
  }
  writeFileSync(join(rootA, 'config', 'state.txt'), 'a-before\n', 'utf8');
  writeFileSync(join(rootB, 'config', 'state.txt'), 'b-before\n', 'utf8');
  writeFileSync(join(rootB, 'config', 'b-only.txt'), 'b-only\n', 'utf8');
  const backup = join(box.root, 'backup-a-out');
  assert.equal(launcher(box, ['backup', '--install', box.install, '--instance', 'backup-a',
    '--backup', backup, '--files-only', '--quiet']).code, 0);
  assert.equal(readFileSync(join(backup, 'config', 'state.txt'), 'utf8'), 'a-before\n');
  assert.ok(!existsSync(join(backup, 'config', 'b-only.txt')), 'backup must contain only the target instance');

  writeFileSync(join(rootA, 'config', 'state.txt'), 'a-after\n', 'utf8');
  writeFileSync(join(rootB, 'config', 'state.txt'), 'b-after\n', 'utf8');
  const restoredA = launcher(box, ['restore', '--install', box.install, '--instance', 'backup-a',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restoredA.code, 0, `isolated restore failed: ${restoredA.stderr}`);
  assert.equal(readFileSync(join(rootA, 'config', 'state.txt'), 'utf8'), 'a-before\n');
  assert.equal(readFileSync(join(rootB, 'config', 'state.txt'), 'utf8'), 'b-after\n',
    'restoring one instance must not touch another instance');
});

test('task-1828: a stopped empty same-version target restores files from backup-v1', () => {
  const box = sandbox('backup-empty-stopped');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'empty-target',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'empty-target');
  mkdirSync(join(root, 'config'), { recursive: true });
  mkdirSync(join(root, 'data', 'blobs'), { recursive: true });
  mkdirSync(join(root, 'data', 'workspaces', 'alpha'), { recursive: true });
  writeFileSync(join(root, 'config', 'state.txt'), 'backup-state\n', 'utf8');
  writeFileSync(join(root, 'data', 'blobs', 'blob.txt'), 'backup-blob\n', 'utf8');
  writeFileSync(join(root, 'data', 'workspaces', 'alpha', 'readme.txt'), 'backup-ws\n', 'utf8');
  const backup = join(box.root, 'empty-target-backup');
  assert.equal(launcher(box, ['backup', '--install', box.install, '--instance', 'empty-target',
    '--backup', backup, '--files-only', '--quiet']).code, 0);

  rmSync(join(root, 'config'), { recursive: true, force: true });
  rmSync(join(root, 'data'), { recursive: true, force: true });
  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'empty-target',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restored.code, 0, `empty stopped restore failed: ${restored.stderr}`);
  assert.equal(readFileSync(join(root, 'config', 'state.txt'), 'utf8'), 'backup-state\n');
  assert.equal(readFileSync(join(root, 'data', 'blobs', 'blob.txt'), 'utf8'), 'backup-blob\n');
  assert.equal(readFileSync(join(root, 'data', 'workspaces', 'alpha', 'readme.txt'), 'utf8'),
    'backup-ws\n');
  assert.equal(managerRow(box, 'empty-target').desired_state, 'stopped');
});

test('task-1828: backup refuses a destination that overlaps the instance root', () => {
  const box = sandbox('backup-overlap');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'backup-overlap',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'backup-overlap');
  const inside = join(root, 'data', 'backup-inside');
  const insideResult = launcher(box, ['backup', '--install', box.install, '--instance',
    'backup-overlap', '--backup', inside, '--files-only', '--quiet']);
  assert.equal(insideResult.code, 2, `backup inside the instance must fail, got ${insideResult.code}`);
  assert.match(insideResult.stderr, /重叠/);
  assert.ok(!existsSync(inside), 'a refused backup must not create the destination');

  const containingResult = launcher(box, ['backup', '--install', box.install, '--instance',
    'backup-overlap', '--backup', dirname(root), '--files-only', '--quiet']);
  assert.equal(containingResult.code, 2,
    `backup containing the instance must fail, got ${containingResult.code}`);
  assert.match(containingResult.stderr, /重叠/);
});

test('task-1828: restore refuses a files-only backup before stopping the instance', () => {
  const box = sandbox('restore-guard');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'restore-guard',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'restore-guard');
  mkdirSync(join(root, 'config'), { recursive: true });
  writeFileSync(join(root, 'config', 'keep.txt'), 'keep\n', 'utf8');
  const backup = join(box.root, 'files-only-backup');
  const made = launcher(box, ['backup', '--install', box.install, '--instance', 'restore-guard',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(made.code, 0, `files-only backup failed: ${made.stderr}`);

  const refused = launcher(box, ['restore', '--install', box.install, '--instance', 'restore-guard',
    '--backup', backup, '--quiet']);
  assert.equal(refused.code, 2, `full restore from files-only backup must fail, got ${refused.code}`);
  assert.match(refused.stderr, /不包含数据库/);
  assert.equal(readFileSync(join(root, 'config', 'keep.txt'), 'utf8'), 'keep\n',
    'restore validation must happen before any target data is changed');
});

test('task-1828: multi-root backup restores the default and secondary blob roots', () => {
  const box = sandbox('backup-multi-root');
  const extra = join(box.root, 'extra-blobs');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'multi-root',
    '--app-version', '1.0.0', '--storage-root', `extra=${extra}`, '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'multi-root');
  mkdirSync(join(root, 'config'), { recursive: true });
  mkdirSync(join(root, 'data', 'blobs'), { recursive: true });
  mkdirSync(extra, { recursive: true });
  writeFileSync(join(root, 'config', 'settings.txt'), 'before\n', 'utf8');
  writeFileSync(join(root, 'data', 'blobs', 'default.txt'), 'default\n', 'utf8');
  writeFileSync(join(extra, 'second.txt'), 'second\n', 'utf8');
  const backup = join(box.root, 'multi-root-backup');
  const made = launcher(box, ['backup', '--install', box.install, '--instance', 'multi-root',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(made.code, 0, `multi-root backup failed: ${made.stderr}`);
  assert.ok(existsSync(join(backup, 'data', 'blobs', 'default.txt')));
  assert.ok(existsSync(join(backup, 'data', 'storage-roots', 'extra', 'second.txt')));
  const metadata = JSON.parse(readFileSync(join(backup, 'manifest.json'), 'utf8'));
  assert.deepEqual(metadata.storageRoots.map((entry) => entry.rootId).sort(), ['default', 'extra']);
  assert.ok(metadata.items.some((item) => item.path === 'data/storage-roots/extra/second.txt'
    && item.storageRootId === 'extra'));
  writeFileSync(join(root, 'data', 'blobs', 'default.txt'), 'changed\n', 'utf8');
  writeFileSync(join(extra, 'second.txt'), 'changed\n', 'utf8');
  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'multi-root',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restored.code, 0, `multi-root restore failed: ${restored.stderr}`);
  assert.equal(readFileSync(join(root, 'data', 'blobs', 'default.txt'), 'utf8'), 'default\n');
  assert.equal(readFileSync(join(extra, 'second.txt'), 'utf8'), 'second\n');
});

test('task-1828: backup refuses a non-empty destination without overwriting it', () => {
  const box = sandbox('backup-nonempty');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'nonempty',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const destination = join(box.root, 'occupied-backup');
  mkdirSync(destination, { recursive: true });
  writeFileSync(join(destination, 'keep.txt'), 'keep\n', 'utf8');
  const result = launcher(box, ['backup', '--install', box.install, '--instance', 'nonempty',
    '--backup', destination, '--files-only', '--quiet']);
  assert.equal(result.code, 2);
  assert.match(result.stderr, /非空/);
  assert.equal(readFileSync(join(destination, 'keep.txt'), 'utf8'), 'keep\n');
});

test('task-1828: full backup fails explicitly when PostgreSQL backup tools are unavailable', () => {
  const box = sandbox('backup-no-pg');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'no-pg',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const destination = join(box.root, 'no-pg-backup');
  const result = launcher(box, ['backup', '--install', box.install, '--instance', 'no-pg',
    '--backup', destination, '--quiet']);
  assert.equal(result.code, 2);
  assert.match(result.stderr, /PostgreSQL 载荷|pg_dump/);
});

test('task-1828: full backup fails closed when the instance secrets file is missing', () => {
  const box = sandbox('backup-no-secrets');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'no-secrets',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'no-secrets');
  rmSync(join(root, 'secrets', 'launcher.properties'), { force: true });
  const destination = join(box.root, 'no-secrets-backup');
  const result = launcher(box, ['backup', '--install', box.install, '--instance', 'no-secrets',
    '--backup', destination, '--quiet']);
  assert.equal(result.code, 2);
  assert.match(result.stderr, /LAUNCHER_INSECURE_SECRETS_MISSING/);
  assert.doesNotMatch(result.stderr, /NullPointerException/);
  assert.ok(!existsSync(destination), 'a refused full backup must not leave an empty destination');
});

test('task-1828: full backup/restore excludes bootstrap-owned extensions and never captures pg_ctl pipes', () => {
  const source = readFileSync(LAUNCHER, 'utf8');
  assert.match(source, /--exclude-extension=vector/);
  assert.match(source, /--exclude-extension=ltree/);
  assert.match(source, /runProcessToFile\(List\.of\(\s*pgCtl\.toString\(\), "start"/s);
  assert.match(source, /builder\.redirectOutput\(ProcessBuilder\.Redirect\.appendTo/);
});

test('task-1828: restore rejects a corrupted item before touching target data', () => {
  const box = sandbox('restore-corrupt');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'corrupt',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'corrupt');
  mkdirSync(join(root, 'config'), { recursive: true });
  writeFileSync(join(root, 'config', 'state.txt'), 'before\n', 'utf8');
  const backup = join(box.root, 'corrupt-backup');
  const made = launcher(box, ['backup', '--install', box.install, '--instance', 'corrupt',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(made.code, 0, `corruption baseline backup failed: ${made.stderr}`);
  writeFileSync(join(root, 'config', 'state.txt'), 'target\n', 'utf8');
  writeFileSync(join(backup, 'config', 'state.txt'), 'tampered\n', 'utf8');
  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'corrupt',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restored.code, 2);
  assert.match(restored.stderr, /SHA-256/);
  assert.equal(readFileSync(join(root, 'config', 'state.txt'), 'utf8'), 'target\n');
});

test('task-2126: restore rejects a hash-valid db.dump that is not a PostgreSQL archive', () => {
  const box = sandbox('restore-bogus-dump');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'bogus-dump',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'bogus-dump');
  mkdirSync(join(root, 'config'), { recursive: true });
  writeFileSync(join(root, 'config', 'state.txt'), 'before\n', 'utf8');
  const backup = join(box.root, 'bogus-dump-backup');
  assert.equal(launcher(box, ['backup', '--install', box.install, '--instance', 'bogus-dump',
    '--backup', backup, '--files-only', '--quiet']).code, 0);

  const bogus = Buffer.from('not-a-pg-dump\n');
  writeFileSync(join(backup, 'db.dump'), bogus);
  const manifestFile = join(backup, 'manifest.json');
  const manifest = JSON.parse(readFileSync(manifestFile, 'utf8'));
  manifest.includesDatabase = true;
  manifest.items.push({
    path: 'db.dump',
    kind: 'postgres-dump',
    storageRootId: '',
    sizeBytes: bogus.length,
    sha256: createHash('sha256').update(bogus).digest('hex'),
  });
  manifest.items.sort((a, b) => a.path.localeCompare(b.path));
  writeFileSync(manifestFile, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  writeFileSync(join(root, 'config', 'state.txt'), 'target\n', 'utf8');

  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'bogus-dump',
    '--backup', backup, '--quiet']);
  assert.equal(restored.code, 2);
  assert.match(restored.stderr, /PostgreSQL custom-format archive/);
  assert.equal(readFileSync(join(root, 'config', 'state.txt'), 'utf8'), 'target\n');
});

test('task-1828: restore rejects a different app version before touching target data', () => {
  const box = sandbox('restore-cross-version');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'versioned',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'versioned');
  mkdirSync(join(root, 'config'), { recursive: true });
  writeFileSync(join(root, 'config', 'state.txt'), 'before\n', 'utf8');
  const backup = join(box.root, 'versioned-backup');
  assert.equal(launcher(box, ['backup', '--install', box.install, '--instance', 'versioned',
    '--backup', backup, '--files-only', '--quiet']).code, 0);
  const instanceFile = join(backup, 'instance.json');
  const instance = JSON.parse(readFileSync(instanceFile, 'utf8'));
  instance.versions.app = '2.0.0';
  const instanceText = `${JSON.stringify(instance, null, 2)}\n`;
  writeFileSync(instanceFile, instanceText, 'utf8');
  const manifestFile = join(backup, 'manifest.json');
  const manifest = JSON.parse(readFileSync(manifestFile, 'utf8'));
  manifest.appVersion = '2.0.0';
  const item = manifest.items.find((entry) => entry.kind === 'instance-manifest');
  item.sizeBytes = Buffer.byteLength(instanceText);
  item.sha256 = createHash('sha256').update(instanceText).digest('hex');
  writeFileSync(manifestFile, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  writeFileSync(join(root, 'config', 'state.txt'), 'target\n', 'utf8');
  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'versioned',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restored.code, 2);
  assert.match(restored.stderr, /版本不一致/);
  assert.equal(readFileSync(join(root, 'config', 'state.txt'), 'utf8'), 'target\n');
});

test('task-2095: restore rejects an unknown app version before touching target data', () => {
  const box = sandbox('restore-unknown-version');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'unknown-version',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'unknown-version');
  mkdirSync(join(root, 'config'), { recursive: true });
  writeFileSync(join(root, 'config', 'state.txt'), 'before\n', 'utf8');
  const backup = join(box.root, 'unknown-version-backup');
  assert.equal(launcher(box, ['backup', '--install', box.install, '--instance', 'unknown-version',
    '--backup', backup, '--files-only', '--quiet']).code, 0);

  writeFileSync(join(root, 'config', 'state.txt'), 'target\n', 'utf8');

  const restored = launcher(box, ['restore', '--install', box.install, '--instance',
    'unknown-version', '--backup', backup, '--files-only', '--quiet'],
  { XIHE_APP_VERSION: 'unknown' });
  assert.equal(restored.code, 2);
  assert.match(restored.stderr, /app 版本未知/);
  assert.equal(readFileSync(join(root, 'config', 'state.txt'), 'utf8'), 'target\n');
});

test('task-1828: restore maps a backup from another dataRoot onto the target instance paths', () => {
  const box = sandbox('restore-remap-root');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'mapped',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  const root = join(box.localAppData, 'Xihe', 'instances', 'mapped');
  mkdirSync(join(root, 'config'), { recursive: true });
  writeFileSync(join(root, 'config', 'state.txt'), 'before\n', 'utf8');
  const backup = join(box.root, 'mapped-backup');
  assert.equal(launcher(box, ['backup', '--install', box.install, '--instance', 'mapped',
    '--backup', backup, '--files-only', '--quiet']).code, 0);
  const instanceFile = join(backup, 'instance.json');
  const instance = JSON.parse(readFileSync(instanceFile, 'utf8'));
  instance.dataRoot = 'X:/moved/instance';
  instance.storageRoots[0].path = 'X:/moved/instance/data/blobs';
  const instanceText = `${JSON.stringify(instance, null, 2)}\n`;
  writeFileSync(instanceFile, instanceText, 'utf8');
  const manifestFile = join(backup, 'manifest.json');
  const manifest = JSON.parse(readFileSync(manifestFile, 'utf8'));
  const item = manifest.items.find((entry) => entry.kind === 'instance-manifest');
  item.sizeBytes = Buffer.byteLength(instanceText);
  item.sha256 = createHash('sha256').update(instanceText).digest('hex');
  writeFileSync(manifestFile, `${JSON.stringify(manifest, null, 2)}\n`, 'utf8');
  writeFileSync(join(root, 'config', 'state.txt'), 'target\n', 'utf8');
  const restored = launcher(box, ['restore', '--install', box.install, '--instance', 'mapped',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(restored.code, 0, `remapped restore failed: ${restored.stderr}`);
  assert.equal(readFileSync(join(root, 'config', 'state.txt'), 'utf8'), 'before\n');
  assert.equal(manifestAt(root).dataRoot.replaceAll('\\', '/'),
    root.replaceAll('\\', '/'), 'target dataRoot must not be replaced by the backup source path');
});

test('task-1828: restore rejects another instance and a running instance before mutation', () => {
  const box = sandbox('restore-guards');
  for (const id of ['guard-a', 'guard-b']) {
    assert.equal(launcher(box, ['status', '--install', box.install, '--instance', id,
      '--app-version', '1.0.0', '--no-browser']).code, 1);
    mkdirSync(join(box.localAppData, 'Xihe', 'instances', id, 'config'), { recursive: true });
  }
  const rootA = join(box.localAppData, 'Xihe', 'instances', 'guard-a');
  const rootB = join(box.localAppData, 'Xihe', 'instances', 'guard-b');
  writeFileSync(join(rootA, 'config', 'state.txt'), 'a\n', 'utf8');
  writeFileSync(join(rootB, 'config', 'state.txt'), 'b\n', 'utf8');
  const backup = join(box.root, 'guard-backup');
  const made = launcher(box, ['backup', '--install', box.install, '--instance', 'guard-a',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(made.code, 0, `guard backup failed: ${made.stderr}`);
  const cross = launcher(box, ['restore', '--install', box.install, '--instance', 'guard-b',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(cross.code, 2);
  assert.match(cross.stderr, /其他实例/);
  assert.equal(readFileSync(join(rootB, 'config', 'state.txt'), 'utf8'), 'b\n');

  assert.equal(launcher(box, ['instance', 'state', '--install', box.install,
    '--instance', 'guard-a', '--desired-state', 'running', '--quiet']).code, 0);
  writeFileSync(join(rootA, 'config', 'state.txt'), 'target\n', 'utf8');
  const running = launcher(box, ['restore', '--install', box.install, '--instance', 'guard-a',
    '--backup', backup, '--files-only', '--quiet']);
  assert.equal(running.code, 2);
  assert.match(running.stderr, /仍标记为 running/);
  assert.equal(readFileSync(join(rootA, 'config', 'state.txt'), 'utf8'), 'target\n');
});

test('task-1828: default backups retain the latest three and move older ones to trash', () => {
  const box = sandbox('backup-retention');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'retain',
    '--app-version', '1.0.0', '--no-browser']).code, 1);
  for (let i = 0; i < 4; i += 1) {
    const made = launcher(box, ['backup', '--install', box.install, '--instance', 'retain',
      '--files-only', '--quiet']);
    assert.equal(made.code, 0, `retention backup ${i} failed: ${made.stderr}`);
  }
  const backupRoot = join(box.localAppData, 'Xihe', 'backups');
  const kept = readdirSync(backupRoot, { withFileTypes: true })
    .filter((entry) => entry.isDirectory() && entry.name !== '.trash');
  const trashed = readdirSync(join(backupRoot, '.trash'), { withFileTypes: true })
    .filter((entry) => entry.isDirectory());
  assert.equal(kept.length, 3);
  assert.equal(trashed.length, 1);
});

test('task-1825/1828: upgrade refuses sibling version mix before touching any manifest', () => {
  const box = sandbox('upgrade-rollback');
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'upgrade-one',
    '--app-version', '1.0.0', '--pg-version', 'pg-1', '--no-browser']).code, 1);
  assert.equal(launcher(box, ['status', '--install', box.install, '--instance', 'upgrade-peer',
    '--app-version', '1.0.0', '--pg-version', 'pg-1', '--no-browser']).code, 1);
  const peerManifestPath = join(box.localAppData, 'Xihe', 'instances', 'upgrade-peer', 'instance.json');
  const peerManifestBefore = readFileSync(peerManifestPath, 'utf8');
  const backup = join(box.root, 'upgrade-backup');
  const upgraded = launcher(box, ['upgrade', '--install', box.install, '--instance', 'upgrade-one',
    '--backup', backup, '--files-only', '--app-version', '2.0.0', '--no-browser', '--quiet']);
  assert.equal(upgraded.code, 2, `mixed-version upgrade must fail, got ${upgraded.code}: ${upgraded.stderr}`);
  assert.match(upgraded.stderr, /版本混跑被拒绝/);
  const manifest = JSON.parse(readFileSync(join(box.localAppData, 'Xihe', 'instances', 'upgrade-one',
    'instance.json'), 'utf8'));
  assert.equal(manifest.versions.app, '1.0.0', 'refused upgrade must leave the manifest untouched');
  assert.equal(managerRow(box, 'upgrade-one').desired_state, 'stopped');
  assert.equal(readFileSync(peerManifestPath, 'utf8'), peerManifestBefore,
    'a refused upgrade must not touch another instance manifest');
  assert.ok(!existsSync(backup), 'version policy must reject before creating a backup');
});

test('task-1828: NSIS uninstall removes program files and preserves every instance root', () => {
  const template = readFileSync(join(PKG_DIR, 'installer.nsi.template'), 'utf8');
  const uninstall = template.slice(template.indexOf('Section "Uninstall"'));
  assert.match(template, /DEFAULT_INSTANCE_ID "default"/);
  assert.match(template, /stop --all-instances --quiet/);
  assert.match(template, /start --instance \$\{DEFAULT_INSTANCE_ID\}/);
  assert.match(template, /启动 XH \(\$\{DEFAULT_INSTANCE_ID\} - production \$\{APP_VERSION\}\)\.lnk/);
  assert.match(template, /instance shortcuts --all-instances --quiet/);
  assert.match(template, /instance remove-shortcuts --all-instances --quiet/);
  assert.doesNotMatch(uninstall, /instance remove --instance/,
    'program uninstall must not remove an instance entry');
  assert.ok(!/instance remove[^\r\n]*--purge/.test(uninstall),
    'uninstall must never purge instance data');
  assert.ok(!uninstall.includes('RMDir /r "$LOCALAPPDATA\\Xihe\\instances'),
    'uninstall must not remove an instance data root');
  assert.ok(!uninstall.includes('RMDir /r "$LOCALAPPDATA\\Xihe"'),
    'uninstall must not delete all instances');
  assert.match(template, /DisplayName" "\$\{APP_NAME\} \(\$\{APP_VERSION\}\)"/,
    'the uninstall entry is app-level, not tied to the default instance');
});

test('A(1): the WARN signature from the explicit list fails the start with exit 4 and names its source', () => {
  const box = sandbox('warn');
  const secretsBefore = (() => {
    selfCheck(box, null); // create the secrets file first: a security failure must not depend on it
    return readFileSync(box.secretsFile, 'utf8');
  })();
  const log = writeLog(box, 'cp.out.log',
    'INFO Starting ControlPlane\n'
    + 'WARN 1 --- [main] c.c.p.x.c.SecurityDefaultsValidator : Insecure default configuration detected '
    + '(dev mode: WARN only; a prod start would refuse)\nINFO Tomcat started on port 12631\n');
  const result = selfCheck(box, log);
  assert.equal(result.code, 4, `a security WARN must be exit 4 (security refusal), got ${result.code}`);
  assert.match(result.stderr, /LAUNCHER_SECURITY_DEFAULTS_REJECTED/,
    'the refusal must carry the named code, not a generic failure');
  assert.ok(result.stderr.includes(`${CP_VALIDATOR}:49`),
    `the refusal must name the CP source of the signature, got: ${result.stderr}`);
  assert.equal(readFileSync(box.secretsFile, 'utf8'), secretsBefore,
    'a security refusal must not touch the existing secrets file');
});

test('A(1): the prod-refusal signature is matched too (narrowed literal, own source line)', () => {
  const box = sandbox('refused');
  selfCheck(box, null);
  const log = writeLog(box, 'cp.err.log',
    'ERROR 1 --- [main] c.c.p.x.c.SecurityDefaultsValidator : Refusing to start: insecure default '
    + 'configuration in prod mode:\n - XIHE_CP_JWT_SECRET is blank\n');
  const result = selfCheck(box, log);
  assert.equal(result.code, 4, `the prod refusal must be exit 4, got ${result.code}`);
  assert.ok(result.stderr.includes(`${CP_VALIDATOR}:45`),
    `the refusal must cite the ERROR source line, got: ${result.stderr}`);
});

test('A(3): a missing key is a named refusal, not a null in the child environment', () => {
  const box = sandbox('missing-key');
  assert.equal(selfCheck(box, null).code, 0, 'the seeded run must succeed');
  const truncated = readFileSync(box.secretsFile, 'utf8')
    .split(/\r?\n/)
    .filter((line) => !line.startsWith('jwt.secret'))
    .join('\n');
  writeFileSync(box.secretsFile, truncated, 'utf8');
  const result = selfCheck(box, null);
  assert.equal(result.code, 4, `a missing key must be exit 4 (security refusal), got ${result.code}`);
  assert.match(result.stderr, /LAUNCHER_INSECURE_SECRETS_MISSING/);
  assert.match(result.stderr, /jwt\.secret/, 'the refusal must name the missing key');
});

test('A(2): the generated secrets file carries no inherited ACEs (owner-only)', () => {
  if (process.platform !== 'win32') {
    return; // POSIX mode is asserted by the source gate (hardenPosix → 600); icacls is Windows-only
  }
  const box = sandbox('acl');
  assert.equal(selfCheck(box, null).code, 0, 'the seeding run must succeed');
  const icacls = execFileSync('icacls', [box.secretsFile], { encoding: 'utf8' });
  assert.ok(!/\(I\)/.test(icacls),
    `the secrets file still inherits ACEs (a copied DACL leaks the file to other users):\n${icacls}`);
  assert.ok(!/BUILTIN\\Users/i.test(icacls) && !/Everyone/i.test(icacls),
    `the secrets file is readable beyond the owner:\n${icacls}`);
});

/** 浏览器把 profile 写进 %LOCALAPPDATA%：沙盒 LOCALAPPDATA 里出现这些目录 = 本次运行有浏览器被拉起过。 */
const BROWSER_PROFILE_PATHS = [
  ['Google', 'Chrome'],
  ['Google', 'Chrome Beta'],
  ['Microsoft', 'Edge'],
  ['BraveSoftware'],
  ['Mozilla', 'Firefox'],
];

function browserProfileDirs(box) {
  return BROWSER_PROFILE_PATHS.map((parts) => join(box.localAppData, ...parts)).filter((dir) => existsSync(dir));
}

/** win32：命令行指向本次运行沙盒的活浏览器进程 —— 本测试若弹窗，命令行里一定带着沙盒下的 diagnostic.html。 */
function liveBrowserProcesses(needle) {
  if (process.platform !== 'win32') {
    return [];
  }
  const script =
    'Get-CimInstance Win32_Process'
    + ' | Where-Object { $_.Name -match "^(chrome|msedge|brave|firefox|vivaldi)" -and $_.CommandLine -like "*'
    + needle
    + '*" }'
    + ' | ForEach-Object { "$($_.ProcessId):$($_.Name)" }';
  const out = execFileSync('powershell', ['-NoProfile', '-NonInteractive', '-Command', script], { encoding: 'utf8' });
  return out.split(/\r?\n/).map((line) => line.trim()).filter(Boolean);
}

test('B(1): a failing self-check writes diagnostic.html but never opens a browser', () => {
  const box = sandbox('no-browser');
  const log = writeLog(box, 'cp.out.log',
    'INFO Starting ControlPlane\n'
    + 'WARN 1 --- [main] c.c.p.x.c.SecurityDefaultsValidator : Insecure default configuration detected '
    + '(dev mode: WARN only; a prod start would refuse)\nINFO Tomcat started on port 12631\n');
  const result = selfCheck(box, log);
  assert.equal(result.code, 4, 'this scenario must still fail — the failure is what triggers the diagnostic page');

  assert.ok(existsSync(join(box.instanceRoot, 'logs', 'diagnostic.html')),
    'the diagnostic page must still be written: --no-browser suppresses the window, not the artifact');

  const profiles = browserProfileDirs(box);
  assert.deepEqual(profiles, [],
    'self-check opened a browser: its profile landed under the throw-away LOCALAPPDATA ('
    + profiles.join(', ') + ')');

  const live = liveBrowserProcesses(work);
  assert.deepEqual(live, [],
    'self-check left browser processes whose command line points into this run\'s sandbox '
    + '(one visible window per failure): ' + live.join(', '));
});
