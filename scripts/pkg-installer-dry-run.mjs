#!/usr/bin/env node
/**
 * task-2125: compile the production NSIS template against an existing packaged stage.
 *
 * This lane is deliberately a dry-run: it writes only under the selected work root, never runs the
 * generated Setup.exe, never writes HKLM/HKCU, and never creates a Start Menu or desktop shortcut.
 * It answers the build-side question that static source tests cannot: does the exact template that
 * ships with this HEAD still compile into an installer against a real `app/` + `payload/` stage?
 *
 * The uninstall contract is checked against the generated script:
 * - shortcuts are refreshed/removed for every instance;
 * - the uninstaller never calls `instance remove` or `--purge`;
 * - the uninstaller never recursively deletes `%LOCALAPPDATA%\Xihe` or its instance roots.
 *
 * Usage:
 *   node scripts/pkg-installer-dry-run.mjs --stage <packaged-stage> [--work-root <dir>]
 *       [--version <label>] [--makensis <path>]
 */
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  statSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  renderFinishText,
  renderInstallerScript,
} from '../packages/pkg/build-installer.mjs';

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const PKG_DIR = join(REPO, 'packages', 'pkg');
const TEMPLATE = join(PKG_DIR, 'installer.nsi.template');
const CAPABILITIES = join(PKG_DIR, 'capabilities.json');
const STANDARD_MAKENSIS = 'C:\\Program Files (x86)\\NSIS\\makensis.exe';

function fail(message) {
  throw new Error(message);
}

function valueAfter(argv, flag) {
  const index = argv.indexOf(flag);
  if (index < 0) return undefined;
  if (!argv[index + 1] || argv[index + 1].startsWith('--')) fail(`${flag} requires a value`);
  return argv[index + 1];
}

function defaultWorkRoot() {
  const stamp = new Date().toISOString().replaceAll(':', '').replaceAll('.', '').replace('T', '-');
  const base = existsSync('G:\\') ? 'G:\\zeotmp' : tmpdir();
  return join(base, `task-2125-installer-${stamp}`);
}

function resolveMakensis(explicit) {
  if (explicit) {
    if (!existsSync(explicit)) fail(`makensis not found: ${explicit}`);
    return explicit;
  }
  const probe = spawnSync('where.exe', ['makensis'], { encoding: 'utf8', windowsHide: true });
  const fromPath = (probe.stdout ?? '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .find(Boolean);
  if (fromPath && existsSync(fromPath)) return fromPath;
  if (existsSync(STANDARD_MAKENSIS)) return STANDARD_MAKENSIS;
  fail('makensis not found; install NSIS or pass --makensis <path>');
}

function dirStats(directory) {
  let bytes = 0;
  let files = 0;
  const walk = (current) => {
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const full = join(current, entry.name);
      if (entry.isDirectory()) {
        walk(full);
      } else if (entry.isFile()) {
        bytes += statSync(full).size;
        files += 1;
      }
    }
  };
  walk(directory);
  return { bytes, files };
}

function sha256(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

function gitHead() {
  const result = spawnSync('git', ['-C', REPO, 'rev-parse', 'HEAD'], {
    encoding: 'utf8',
    windowsHide: true,
  });
  return result.status === 0 ? result.stdout.trim() : null;
}

function assertUninstallContract(generated) {
  const marker = generated.indexOf('Section "Uninstall"');
  if (marker < 0) fail('generated installer has no Uninstall section');
  const uninstall = generated.slice(marker);
  const checks = [
    ['app-level uninstall registration', /DisplayName"\s+"\$\{APP_NAME\} \(\$\{APP_VERSION\}\)"/.test(generated)],
    ['per-user install', /RequestExecutionLevel user/.test(generated)],
    ['program-only install dir', /InstallDir "\$LOCALAPPDATA\\Programs\\Xihe"/.test(generated)],
    ['all-instance shortcut refresh', /instance shortcuts --all-instances --quiet/.test(generated)],
    ['all-instance shortcut cleanup', /instance remove-shortcuts --all-instances --quiet/.test(generated)],
    ['uninstaller has no instance remove', !/instance remove --instance/.test(uninstall)],
    ['uninstaller has no purge', !/instance remove[^\r\n]*--purge/.test(uninstall)],
    ['uninstaller keeps instance roots', !uninstall.includes('RMDir /r "$LOCALAPPDATA\\Xihe\\instances')],
    ['uninstaller keeps the Xihe data home', !uninstall.includes('RMDir /r "$LOCALAPPDATA\\Xihe"')],
  ];
  const failed = checks.filter(([, ok]) => !ok).map(([name]) => name);
  if (failed.length > 0) fail(`uninstall contract failed: ${failed.join(', ')}`);
  return checks.map(([name]) => name);
}

function main(argv) {
  if (argv.includes('--help') || argv.includes('-h')) {
    process.stdout.write(
      'usage: node scripts/pkg-installer-dry-run.mjs --stage <packaged-stage> '
      + '[--work-root <dir>] [--version <label>] [--makensis <path>]\n',
    );
    return;
  }
  const stage = resolve(valueAfter(argv, '--stage') ?? fail('--stage <packaged-stage> is required'));
  if (!existsSync(join(stage, 'app')) || !existsSync(join(stage, 'payload'))) {
    fail(`stage must contain app/ and payload/: ${stage}`);
  }
  const workRoot = resolve(valueAfter(argv, '--work-root') ?? defaultWorkRoot());
  const version = valueAfter(argv, '--version') ?? '0.0.0-dry-run';
  const makensis = resolveMakensis(valueAfter(argv, '--makensis'));
  const dist = join(workRoot, 'dist');
  mkdirSync(dist, { recursive: true });

  const stageStats = dirStats(stage);
  const output = join(dist, `XH-Setup-${version}-x64-dry-run.exe`);
  const template = readFileSync(TEMPLATE, 'utf8');
  const capabilities = JSON.parse(readFileSync(CAPABILITIES, 'utf8'));
  const generated = renderInstallerScript({
    template,
    version,
    installerPath: output,
    finishText: renderFinishText(capabilities),
    estimatedKb: Math.round(stageStats.bytes / 1024),
  });
  for (const token of ['__APP_VERSION__', '__OUTFILE__', '__FINISH_TEXT__', '__ESTIMATED_KB__']) {
    if (generated.includes(token)) fail(`generated NSIS still contains ${token}`);
  }
  const checks = assertUninstallContract(generated);
  // NSIS resolves `File /r "app\*.*"` relative to the .nsi file, not to the spawn cwd. The
  // production builder writes the generated script inside the stage for the same reason.
  const nsi = join(stage, 'installer.generated.nsi');
  writeFileSync(nsi, `\ufeff${generated}`, 'utf8');

  const started = Date.now();
  const compiled = spawnSync(makensis, ['/V2', nsi], {
    cwd: stage,
    encoding: 'utf8',
    timeout: 45 * 60_000,
    windowsHide: true,
    maxBuffer: 64 * 1024 * 1024,
  });
  const buildMs = Date.now() - started;
  if (compiled.error) fail(`makensis failed to start: ${compiled.error.message}`);
  if (compiled.status !== 0) {
    process.stderr.write(`${(compiled.stdout ?? '').slice(-4000)}\n`);
    process.stderr.write(`${(compiled.stderr ?? '').slice(-4000)}\n`);
    fail(`makensis exited ${compiled.status}`);
  }
  if (!existsSync(output)) fail(`makensis exited 0 but ${output} is missing`);

  const report = {
    ok: true,
    task: 'task-2125',
    mode: 'compile-only',
    realInstallExecuted: false,
    gitHead: gitHead(),
    stage,
    stageBytes: stageStats.bytes,
    stageFiles: stageStats.files,
    template: {
      path: TEMPLATE,
      sha256: sha256(TEMPLATE),
    },
    generatedNsi: {
      path: nsi,
      sha256: sha256(nsi),
    },
    makensis,
    installer: {
      path: output,
      bytes: statSync(output).size,
      sha256: sha256(output),
      buildMs,
    },
    uninstallContract: checks,
  };
  const reportPath = join(workRoot, 'report.json');
  writeFileSync(reportPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');
  console.log(JSON.stringify({
    ok: true,
    mode: report.mode,
    installer: report.installer.path,
    bytes: report.installer.bytes,
    buildMs,
    checks: checks.length,
    report: reportPath,
    realInstallExecuted: false,
  }, null, 2));
}

try {
  main(process.argv.slice(2));
} catch (error) {
  console.error(`[pkg-installer-dry-run] ERROR: ${error.message}`);
  process.exitCode = 2;
}
