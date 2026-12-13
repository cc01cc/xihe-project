#!/usr/bin/env node
/**
 * Build the Agent payload for the installer — a PyInstaller **onedir** tree.
 *
 * Why onedir (measured): p50 4.00 s vs 8.17 s for onefile, no 152.7 MiB
 * unpack into %TEMP% per start, no `_MEI*` leftovers after a forced kill.  The payload is what
 * `packages/pkg/launcher.mjs` expects at `<install>/agent/xihe-agent-onedir.exe` (+ `_internal/`),
 * so this script's default `--out` is the same install-relative shape.
 *
 * What it owns (and what it deliberately does not):
 *   owns  -> production-closure venv (`uv sync --no-dev --frozen`), pinned PyInstaller,
 *            the spec template (inlined below), the entry asset, the build, the payload layout,
 *            the JSON summary;
 *   does  -> NOT touch package manifests or lockfiles (a `--frozen` mismatch is a stop-and-report,
 *            never an `uv lock`), does NOT build CP/UI/Runtime, does NOT run the payload.
 *
 * Spec provenance: the datas/binaries/hiddenimports below come from the onedir generator that
 * boots. Every `copy_metadata()` goes through `_metadata()` so a distribution the current lock no
 * longer carries is skipped with a log line instead of aborting the whole build.
 *
 * Usage:
 *   node packages/pkg/build-agent-payload.mjs [--out DIR] [--venv DIR] [--work DIR] [--logdir DIR]
 *                                            [--skip-sync] [--timeout-ms N]
 *
 * Re-runnable: `uv sync` is idempotent, PyInstaller runs with `--noconfirm` (old dist/work are
 * replaced), and the two payload entries (`xihe-agent-onedir.exe`, `_internal/`) are replaced in
 * place. Nothing is committed; the default `--out` lives under `.tmp/` (gitignored).
 *
 * Zero dependencies: Node 24 built-ins only. Progress goes to stderr, the final JSON summary to
 * stdout (so `node ... | jq` stays parseable). Exit code 1 on any failure, with the log path.
 */
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  copyFileSync,
  existsSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  renameSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs';
import { join, resolve } from 'node:path';
import {
  AGENT_API_INPUT_TYPES_DEST_DIR,
  AGENT_API_INPUT_TYPES_NAME,
  AGENT_API_INPUT_TYPES_SOURCE,
  AGENT_DIR,
  AGENT_SRC,
  DEFAULT_TIMEOUT_MS,
  ENTRY_ASSET,
  EXE_NAME,
  HOOKS_CONTRIB_VERSION,
  IS_WINDOWS,
  ONEDIR_NAME,
  PYINSTALLER_VERSION,
  PYTHON_VERSION,
  REPO_ROOT,
  renderSpec,
} from './agent-payload-spec.mjs';
import { byteSizeToMiB, fail, log, runLogged } from './agent-payload-process.mjs';

/* ------------------------------------------------------------------- args */

const USAGE = `Usage: node packages/pkg/build-agent-payload.mjs [options]

  --out DIR         payload output dir (default: <repo>/.tmp/pkg/payload/agent)
  --venv DIR        production-closure venv    (default: <repo>/.tmp/pkg/venv-prod)
  --work DIR        PyInstaller dist/work/spec  (default: <repo>/.tmp/pkg/work)
  --logdir DIR      build logs                  (default: <repo>/.tmp/pkg/logs)
  --skip-sync       reuse the venv as-is (no uv sync / no PyInstaller install)
  --timeout-ms N    per-command timeout (default: ${DEFAULT_TIMEOUT_MS})
  -h, --help        this text`;

function parseArgs(argv) {
  const defaults = {
    out: join(REPO_ROOT, '.tmp', 'pkg', 'payload', 'agent'),
    venv: join(REPO_ROOT, '.tmp', 'pkg', 'venv-prod'),
    work: join(REPO_ROOT, '.tmp', 'pkg', 'work'),
    logdir: join(REPO_ROOT, '.tmp', 'pkg', 'logs'),
    skipSync: false,
    timeoutMs: DEFAULT_TIMEOUT_MS,
  };
  const opts = { ...defaults };
  const valued = new Map([
    ['out', 'out'],
    ['venv', 'venv'],
    ['work', 'work'],
    ['logdir', 'logdir'],
    ['timeout-ms', 'timeoutMs'],
  ]);
  for (let i = 0; i < argv.length; i += 1) {
    const raw = argv[i];
    if (raw === '-h' || raw === '--help') return { help: true };
    if (raw === '--skip-sync') {
      opts.skipSync = true;
      continue;
    }
    if (!raw.startsWith('--')) throw new Error(`unexpected argument: ${raw}`);
    const eq = raw.indexOf('=');
    const name = eq > 0 ? raw.slice(2, eq) : raw.slice(2);
    const key = valued.get(name);
    if (!key) throw new Error(`unknown option: --${name}`);
    const value = eq > 0 ? raw.slice(eq + 1) : argv[(i += 1)];
    if (value === undefined || value.startsWith('--')) throw new Error(`--${name} needs a value`);
    opts[key] = key === 'timeoutMs' ? Number.parseInt(value, 10) : resolve(value);
  }
  if (!Number.isFinite(opts.timeoutMs) || opts.timeoutMs <= 0) {
    throw new Error(`--timeout-ms must be a positive integer, got ${opts.timeoutMs}`);
  }
  return opts;
}


/* -------------------------------------------------------------- payload io */

function walkFiles(root) {
  const files = [];
  const stack = [root];
  while (stack.length > 0) {
    const dir = stack.pop();
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch (error) {
      throw new Error(`cannot read ${dir}: ${error.message}`);
    }
    for (const entry of entries) {
      const full = join(dir, entry.name);
      if (entry.isDirectory()) stack.push(full);
      else if (entry.isFile()) files.push(full);
      else files.push(full); // symlink/junction: counted, size taken by statSync below
    }
  }
  return files;
}

function fileSizeSafe(file) {
  try {
    return statSync(file).size;
  } catch (error) {
    throw new Error(`cannot stat ${file}: ${error.message}`);
  }
}

/** Replace `dst` with `src` (rename first; Windows AV/indexer occasionally holds a handle briefly). */
function moveEntry(src, dst, attempts = 3) {
  if (existsSync(dst)) {
    rmSync(dst, { recursive: true, force: true });
    log(`relocate: replaced existing ${dst}`);
  }
  let lastError;
  for (let attempt = 1; attempt <= attempts; attempt += 1) {
    try {
      renameSync(src, dst);
      return;
    } catch (error) {
      lastError = error;
      log(`relocate: ${src} -> ${dst} attempt ${attempt}/${attempts} failed: ${error.message}`);
      if (attempt < attempts) sleepSync(400 * attempt);
    }
  }
  throw new Error(`cannot move ${src} -> ${dst}: ${lastError?.message}`);
}

/** Blocking sleep — only used between bounded Windows rename retries. */
function sleepSync(ms) {
  const shared = new SharedArrayBuffer(4);
  Atomics.wait(new Int32Array(shared), 0, 0, ms);
}

/* ------------------------------------------------------------------- main */

async function main() {
  let opts;
  try {
    opts = parseArgs(process.argv.slice(2));
  } catch (error) {
    process.stderr.write(`${error.message}\n\n${USAGE}\n`);
    process.stdout.write(`${JSON.stringify({ ok: false, error: error.message }, null, 2)}\n`);
    process.exit(2);
  }
  if (opts.help) {
    process.stdout.write(`${USAGE}\n`);
    return;
  }

  const pythonPath = IS_WINDOWS
    ? join(opts.venv, 'Scripts', 'python.exe')
    : join(opts.venv, 'bin', 'python');
  const pyinstallerPath = IS_WINDOWS
    ? join(opts.venv, 'Scripts', 'pyinstaller.exe')
    : join(opts.venv, 'bin', 'pyinstaller');
  const logDir = opts.logdir;
  const specDir = join(opts.work, 'spec');
  const distPath = join(opts.work, 'dist');
  const workPath = join(opts.work, 'build');
  const specPath = join(specDir, `${ONEDIR_NAME}.spec`);
  const entryPath = join(specDir, 'agent-entry.py');
  const summaryPath = join(logDir, 'build-summary.json');

  mkdirSync(logDir, { recursive: true });
  mkdirSync(specDir, { recursive: true });
  mkdirSync(opts.out, { recursive: true });

  const timings = {};
  const logs = {};

  // 1) production-closure venv: uv sync is exact — it also PRUNES the build tooling, which is why
  //    the PyInstaller install below runs unconditionally after it (instead of "only if missing").
  if (opts.skipSync) {
    log('sync: skipped (--skip-sync); venv used as-is');
    if (!existsSync(pythonPath)) fail(`--skip-sync but no interpreter at ${pythonPath}`);
  } else {
    const uvProbe = spawnSync('uv', ['--version'], { encoding: 'utf8' });
    if (uvProbe.error || uvProbe.status !== 0) {
      fail(`uv is not runnable (${uvProbe.error?.message ?? `exit ${uvProbe.status}`}); install uv first`);
    }
    log(`sync: ${uvProbe.stdout.trim()} | project=${AGENT_DIR} | UV_PROJECT_ENVIRONMENT=${opts.venv}`);
    const sync = await runLogged({
      label: 'uv-sync',
      cmd: 'uv',
      args: ['sync', '--no-dev', '--frozen', '--python', PYTHON_VERSION],
      cwd: AGENT_DIR,
      env: { ...process.env, UV_PROJECT_ENVIRONMENT: opts.venv },
      logPath: join(logDir, 'uv-sync.log'),
      timeoutMs: opts.timeoutMs,
    });
    timings.uvSyncMs = sync.elapsedMs;
    logs.uvSync = sync.logPath;
    if (sync.code !== 0) {
      fail(
        `uv sync --no-dev --frozen failed (exit ${sync.code}); if the log says the lock is out of ` +
          `date with pyproject, that is a stop-and-report, not something this script may fix (no uv lock)`,
        sync.logPath,
      );
    }

    const install = await runLogged({
      label: 'uv-pip-install',
      cmd: 'uv',
      args: [
        'pip',
        'install',
        '--python',
        pythonPath,
        `pyinstaller==${PYINSTALLER_VERSION}`,
        `pyinstaller-hooks-contrib==${HOOKS_CONTRIB_VERSION}`,
      ],
      cwd: REPO_ROOT,
      env: { ...process.env },
      logPath: join(logDir, 'uv-pip-pyinstaller.log'),
      timeoutMs: opts.timeoutMs,
    });
    timings.pyinstallerInstallMs = install.elapsedMs;
    logs.pyinstallerInstall = install.logPath;
    if (install.code !== 0) {
      fail(`pinned PyInstaller install failed (exit ${install.code})`, install.logPath);
    }
  }

  if (!existsSync(ENTRY_ASSET)) fail(`entry asset missing: ${ENTRY_ASSET}`);
  if (!existsSync(join(AGENT_SRC, 'xihe_agent', 'main.py'))) {
    fail(`agent source not found at ${join(AGENT_SRC, 'xihe_agent', 'main.py')}`);
  }
  let apiInputTypesSourceSha256;
  try {
    apiInputTypesSourceSha256 = sha256FileStrict(AGENT_API_INPUT_TYPES_SOURCE);
  } catch (error) {
    fail(error.message);
  }

  // 2) spec + entry. The entry is an asset file rather than an inlined string: it is Python that a
  //    reviewer reads on its own, and the spec template stays free of embedded-source quoting.
  copyFileSync(ENTRY_ASSET, entryPath);
  writeFileSync(specPath, renderSpec({ name: ONEDIR_NAME, entryPath, srcPath: AGENT_SRC }), 'utf8');
  log(`spec: ${specPath}`);

  // 3) build. --noconfirm replaces a previous dist/work tree, so a second run always succeeds.
  const buildStart = Date.now();
  const args = [
    '--noconfirm',
    '--distpath',
    distPath,
    '--workpath',
    workPath,
    '--log-level',
    'INFO',
    specPath,
  ];
  const usePyinstallerExe = existsSync(pyinstallerPath);
  const build = await runLogged({
    label: 'pyinstaller-onedir',
    cmd: usePyinstallerExe ? pyinstallerPath : pythonPath,
    args: usePyinstallerExe ? args : ['-m', 'PyInstaller', ...args],
    cwd: REPO_ROOT,
    env: { ...process.env, PYTHONUTF8: '1' },
    logPath: join(logDir, 'pyinstaller-onedir.log'),
    timeoutMs: opts.timeoutMs,
  });
  timings.pyinstallerMs = build.elapsedMs;
  logs.pyinstaller = build.logPath;
  if (build.code !== 0) {
    fail(`pyinstaller failed (exit ${build.code}${build.timedOut ? ', timed out' : ''})`, build.logPath);
  }

  // 4) payload layout: the launcher wants <install>/agent/xihe-agent-onedir.exe + _internal/,
  //    i.e. the CONTENTS of PyInstaller's onedir folder, not the folder itself.
  const stagedDir = join(distPath, ONEDIR_NAME);
  const stagedExe = join(stagedDir, EXE_NAME);
  if (!existsSync(stagedExe)) fail(`pyinstaller produced no ${stagedExe}`, build.logPath);

  const stagedEntries = readdirSync(stagedDir, { withFileTypes: true });
  if (stagedEntries.length === 0) fail(`staged onedir is empty: ${stagedDir}`, build.logPath);
  for (const entry of stagedEntries) {
    if (!entry.isDirectory() && !entry.isFile()) {
      fail(`unexpected entry type in staged onedir: ${entry.name}`, build.logPath);
    }
    moveEntry(join(stagedDir, entry.name), join(opts.out, entry.name));
  }
  log(`payload: ${stagedEntries.map((e) => e.name).join(', ')} -> ${opts.out}`);

  const apiInputTypesOutputPath = join(
    opts.out,
    '_internal',
    AGENT_API_INPUT_TYPES_DEST_DIR,
    AGENT_API_INPUT_TYPES_NAME,
  );
  try {
    const copied = assertFileSha256Matches(AGENT_API_INPUT_TYPES_SOURCE, apiInputTypesOutputPath);
    if (copied.sourceSha256 !== apiInputTypesSourceSha256) {
      throw new Error(
        `agent API input types changed during build: ${apiInputTypesSourceSha256} != ${copied.sourceSha256}`,
      );
    }
  } catch (error) {
    fail(error.message, build.logPath);
  }
  log(`api-input-types: ${apiInputTypesSourceSha256} -> ${apiInputTypesOutputPath}`);

  // 5) summary: size, file count, exe hash. Measured on the relocated payload (what ships), not
  //    on the staging tree.
  const exePath = join(opts.out, EXE_NAME);
  if (!existsSync(exePath)) fail(`payload exe missing after relocation: ${exePath}`);
  const files = walkFiles(opts.out);
  let totalBytes = 0;
  for (const file of files) totalBytes += fileSizeSafe(file);
  const exeBytes = fileSizeSafe(exePath);
  const exeSha256 = createHash('sha256').update(readFileSync(exePath)).digest('hex');

  // package count, via a log file (not a pipe) so a chatty uv cannot block on a full buffer
  const freezeLog = join(logDir, 'uv-pip-freeze.txt');
  const freeze = await runLogged({
    label: 'uv-pip-freeze',
    cmd: 'uv',
    args: ['pip', 'freeze', '--python', pythonPath],
    cwd: REPO_ROOT,
    env: { ...process.env },
    logPath: freezeLog,
    timeoutMs: opts.timeoutMs,
  });
  logs.uvPipFreeze = freeze.logPath;
  const venvPackages = freeze.code === 0
    ? readFileSync(freezeLog, 'utf8')
        .split('\n')
        .filter((line) => line.trim().length > 0 && !line.startsWith('#'))
        .length
    : null;

  const summary = {
    ok: true,
    exe: exePath,
    outDir: opts.out,
    exeBytes,
    exeMiB: byteSizeToMiB(exeBytes),
    exeSha256,
    totalBytes,
    totalMiB: byteSizeToMiB(totalBytes),
    fileCount: files.length,
    layout: { exe: EXE_NAME, internal: existsSync(join(opts.out, '_internal')) ? '_internal/' : null },
    apiInputTypes: {
      source: AGENT_API_INPUT_TYPES_SOURCE,
      output: apiInputTypesOutputPath,
      sha256: apiInputTypesSourceSha256,
    },
    kind: 'pyinstaller-onedir',
    spec: specPath,
    entry: entryPath,
    venv: { path: opts.venv, python: pythonPath, packages: venvPackages },
    toolchain: {
      python: PYTHON_VERSION,
      pyinstaller: PYINSTALLER_VERSION,
      'pyinstaller-hooks-contrib': HOOKS_CONTRIB_VERSION,
      upx: false,
    },
    timings: { ...timings, totalMs: Date.now() - buildStart },
    logs,
    summaryPath,
    synced: !opts.skipSync,
  };
  writeFileSync(summaryPath, `${JSON.stringify(summary, null, 2)}\n`, 'utf8');
  log(`done: ${summary.fileCount} files, ${summary.totalMiB} MiB, exe ${summary.exeMiB} MiB`);
  log(`summary: ${summaryPath}`);
  process.stdout.write(`${JSON.stringify(summary, null, 2)}\n`);
}

export function sha256FileStrict(file) {
  try {
    if (!statSync(file).isFile()) throw new Error('not a regular file');
    return createHash('sha256').update(readFileSync(file)).digest('hex');
  } catch (error) {
    throw new Error(`required file missing or unreadable: ${file} (${error.message})`);
  }
}

export function assertFileSha256Matches(source, destination) {
  const sourceSha256 = sha256FileStrict(source);
  const destinationSha256 = sha256FileStrict(destination);
  if (sourceSha256 !== destinationSha256) {
    throw new Error(
      `sha256 mismatch: ${source} (${sourceSha256}) != ${destination} (${destinationSha256})`,
    );
  }
  return { sourceSha256, destinationSha256 };
}

if (
  process.argv[1] &&
  resolve(process.argv[1]) === resolve(import.meta.filename)
) {
  main().catch((error) => {
    fail(error?.stack ?? String(error));
  });
}

// Layout constants and the spec template live in agent-payload-spec.mjs; re-exported
// here so `./build-agent-payload.mjs` stays the single import surface for callers.
export {
  AGENT_API_INPUT_TYPES_DEST_DIR, AGENT_API_INPUT_TYPES_SOURCE, renderSpec,
} from './agent-payload-spec.mjs';
