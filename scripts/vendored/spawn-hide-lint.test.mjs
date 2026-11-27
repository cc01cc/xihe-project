// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/spawn-hide-lint.test.mjs
// sha256: ff4c6a26eb7618acc85de8d4cd259e39f067b7a22645fe3bc7473e2e0f17d0fa  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { after, before, test } from 'node:test';

import {
  RULES,
  scanNodeText,
  scanPsText,
  scanRustText,
} from './spawn-hide-lint.mjs';

const script = fileURLToPath(new URL('./spawn-hide-lint.mjs', import.meta.url));
const workspace = resolve(fileURLToPath(new URL('../../../', import.meta.url)));
const repo = resolve(workspace, 'A03-xihe');
const baseline = fileURLToPath(new URL('./spawn-hide-baseline.txt', import.meta.url));

let temp;
let fixtureRepo;

before(() => {
  temp = mkdtempSync(resolve(process.env.TASK890_TMP || tmpdir(), 'spawn-hide-lint-'));
  console.log(`temporary_root=${temp}`);
  fixtureRepo = resolve(temp, 'fixture-repo');
  mkdirSync(resolve(fixtureRepo, 'scripts'), { recursive: true });
  writeFileSync(
    resolve(fixtureRepo, 'scripts/covered.mjs'),
    [
      "import { spawn } from 'node:child_process';",
      'spawn("node", ["--version"], { windowsHide: true });',
      '',
    ].join('\n'),
  );
  writeFileSync(
    resolve(fixtureRepo, 'scripts/missing.mjs'),
    [
      "import { spawn } from 'node:child_process';",
      'spawn("node", ["--version"], { stdio: "ignore" });',
      '',
    ].join('\n'),
  );
  const git = (args) => execFileSync('git', ['-C', fixtureRepo, ...args], { encoding: 'utf8', windowsHide: true });
  git(['init', '-q']);
  git(['add', '-A']);
  git(['-c', 'user.email=f@f.local', '-c', 'user.name=f', 'commit', '-q', '-m', 'fixtures']);
});

after(() => {
  if (temp) rmSync(temp, { recursive: true, force: true });
});

function runFixture(extra = []) {
  return spawnSync(
    process.execPath,
    [
      script,
      '--repo',
      fixtureRepo,
      '--node-scope',
      'scripts',
      '--rust-scope',
      'scripts',
      '--ps-scope',
      'scripts',
      ...extra,
    ],
    { encoding: 'utf8', windowsHide: true },
  );
}

test('Node: 真实缺 windowsHide 的站点必须报出', () => {
  const rows = scanNodeText('scripts/missing.mjs', [
    "import { spawn } from 'node:child_process';",
    'spawn("node", ["--version"], { stdio: "ignore" });',
  ].join('\n'));
  assert.equal(rows.length, 1);
  assert.equal(rows[0].api, 'spawn');
  assert.equal(rows[0].windowsHide, '-');
});

test('Node: 带 windowsHide: true 的站点不算缺陷', () => {
  const rows = scanNodeText('scripts/covered.mjs', [
    "import { spawn } from 'node:child_process';",
    'spawn("node", ["--version"], { windowsHide: true });',
  ].join('\n'));
  assert.equal(rows.length, 1);
  assert.equal(rows[0].windowsHide, 'true');
});

test('Node: 非 spawn 文本不误报（注释/字符串/正则 .exec/未绑定 foo.spawn）', () => {
  const rows = scanNodeText('scripts/prose.mjs', [
    "import { spawnSync } from 'node:child_process';",
    '// spawn("node") in a comment is not a site',
    'const note = \'spawnSync("node") in a string is not a site\';',
    'const m = /x/.exec("x");',
    'foo.spawn("node");',
    'function exec(cmd) { return cmd; }',
    '',
  ].join('\n'));
  assert.equal(rows.length, 0);
});

test('Node: 对象字面量 options 变量里的 windowsHide 也算覆盖', () => {
  const rows = scanNodeText('scripts/via-var.mjs', [
    "import { spawn } from 'node:child_process';",
    'const opts = { windowsHide: true, stdio: "ignore" };',
    'spawn("node", ["--version"], opts);',
  ].join('\n'));
  assert.equal(rows.length, 1);
  assert.equal(rows[0].windowsHide, 'true');
  assert.equal(rows[0].optionsVia, 'var:opts');
});

test('Rust: 缺 CREATE_NO_WINDOW 报 none，带 creation_flags 算覆盖', () => {
  const missing = scanRustText('packages/runtime/src/a.rs', [
    'fn probe() -> std::io::Result<Child> {',
    '    Command::new("git").arg("--version").spawn()',
    '}',
  ].join('\n'));
  assert.equal(missing.length, 1);
  assert.equal(missing[0].suppression, 'none');

  const covered = scanRustText('packages/runtime/src/b.rs', [
    'fn probe() -> std::io::Result<Child> {',
    '    let mut command = Command::new("git");',
    '    command.arg("--version");',
    '    #[cfg(windows)]',
    '    {',
    '        use std::os::windows::process::CommandExt;',
    '        command.creation_flags(0x0800_0000);',
    '    }',
    '    command.spawn()',
    '}',
  ].join('\n'));
  assert.equal(covered.length, 1);
  assert.equal(covered[0].suppression, 'direct');
});

test('Rust: #[cfg(test)] 站点不计，builder 由调用方 flag 判定', () => {
  const filler = Array.from({ length: 16 }, () => '    let _ = 1;');
  const source = [
    '#[cfg(test)]',
    'mod tests {',
    '    #[test]',
    '    fn t() {',
    '        let _ = std::process::Command::new("git").status();',
    '    }',
    '}',
    'fn build_command() -> Command {',
    '    Command::new("git")',
    '}',
    'fn pad() {',
    ...filler,
    '}',
    'fn caller() {',
    '    let mut command = build_command();',
    '    command.creation_flags(0x0800_0000);',
    '    command.spawn();',
    '}',
  ];
  const callLine = source.indexOf('    let mut command = build_command();') + 1;
  const rows = scanRustText('packages/runtime/src/c.rs', source.join('\n'));
  const testSite = rows.find((r) => r.line === 5);
  assert.equal(testSite.inTest, true);
  const builder = rows.find((r) => r.line === 9);
  const flagMatch = /^builder\(flag-at:([\d/]+)\)$/.exec(builder.suppression);
  assert.ok(flagMatch, builder.suppression);
  assert.ok(flagMatch[1].split('/').includes(String(callLine)), builder.suppression);
});

test('PowerShell: Start-Process 缺 -WindowStyle Hidden 报出，& 调用不计', () => {
  const rows = scanPsText('scripts/a.ps1', [
    'Start-Process -FilePath node -ArgumentList "--version"',
    'Start-Process -FilePath node -WindowStyle Hidden',
    '& node --version',
  ].join('\n'));
  assert.equal(rows.length, 2);
  assert.equal(rows[0].hidden, false);
  assert.equal(rows[1].hidden, true);
});

test('CLI: 空基线遇缺抑制站点 ⇒ exit 1 且点名 E_SPAWN_HIDE_NEW（漏写即红）', () => {
  const baselineFile = resolve(temp, 'empty-baseline.txt');
  writeFileSync(baselineFile, '# empty\n');
  const result = runFixture(['--baseline', baselineFile]);
  console.log(`empty baseline exit=${result.status}\n${result.stdout.trim()}`);
  assert.equal(result.status, 1);
  assert.match(result.stdout, /E_SPAWN_HIDE_NEW/);
  assert.match(result.stdout, new RegExp(`${RULES.NODE_MISSING_WINDOWS_HIDE}`));
  assert.match(result.stdout, /scripts\/missing\.mjs:2 spawn/);
  assert.doesNotMatch(result.stdout, /scripts\/covered\.mjs/);
});

test('CLI: 写入基线后转绿；新增站点再红；站点修复后只 WARN', () => {
  const baselineFile = resolve(temp, 'ratchet-baseline.txt');
  const written = runFixture(['--baseline', baselineFile, '--write-baseline']);
  console.log(`write baseline exit=${written.status}\n${written.stdout.trim()}`);
  assert.equal(written.status, 0);
  const body = execFileSync('node', ['-e', 'process.stdout.write(require("fs").readFileSync(process.argv[1],"utf8"))', baselineFile], {
    encoding: 'utf8',
  });
  assert.match(body, /scripts\/missing\.mjs:2 spawn/);
  assert.doesNotMatch(body, /scripts\/covered\.mjs/);

  const green = runFixture(['--baseline', baselineFile]);
  console.log(`ratchet green exit=${green.status}\n${green.stdout.trim()}`);
  assert.equal(green.status, 0);
  assert.match(green.stdout, /new=0/);

  // 新增站点：追加第二个缺抑制站点 ⇒ 基线外命中
  writeFileSync(
    resolve(fixtureRepo, 'scripts/new-site.mjs'),
    [
      "import { execFileSync } from 'node:child_process';",
      'execFileSync("git", ["--version"]);',
      '',
    ].join('\n'),
  );
  execFileSync('git', ['-C', fixtureRepo, 'add', 'scripts/new-site.mjs'], { encoding: 'utf8', windowsHide: true });
  const red = runFixture(['--baseline', baselineFile]);
  console.log(`new site exit=${red.status}\n${red.stdout.trim()}`);
  assert.equal(red.status, 1);
  assert.match(red.stdout, /scripts\/new-site\.mjs:2 execFileSync/);

  // 修掉原站点但不收基线 ⇒ 仍绿，但必须 WARN STALE
  writeFileSync(
    resolve(fixtureRepo, 'scripts/missing.mjs'),
    [
      "import { spawn } from 'node:child_process';",
      'spawn("node", ["--version"], { windowsHide: true });',
      '',
    ].join('\n'),
  );
  execFileSync('git', ['-C', fixtureRepo, 'add', 'scripts/missing.mjs'], { encoding: 'utf8', windowsHide: true });
  const stale = runFixture(['--baseline', baselineFile]);
  console.log(`stale exit=${stale.status}\n${stale.stdout.trim()}`);
  assert.equal(stale.status, 1); // new-site.mjs is still unregistered in this baseline
  assert.match(stale.stdout, /STALE scripts\/missing\.mjs:2 spawn/);
});

test('CLI: 基线缺失是结构性失败（exit 2，不按安全处理）', () => {
  const missing = runFixture(['--baseline', resolve(temp, 'no-such-baseline.txt')]);
  console.log(`missing baseline exit=${missing.status}\n${missing.stderr.trim()}`);
  assert.equal(missing.status, 2);
  assert.match(missing.stderr, /E_NO_BASELINE/);
});

test('CLI: 真仓 HEAD 在基线内 exit 0（存量只计数）', () => {
  const result = spawnSync(process.execPath, [script, '--repo', repo, '--baseline', baseline], {
    encoding: 'utf8',
    windowsHide: true,
    maxBuffer: 16 * 1024 * 1024,
  });
  console.log(`real repo exit=${result.status}\n${result.stdout.trim()}`);
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /new=0/);
  assert.match(result.stdout, /scanned\(node\/rust\/ps\)=[1-9]\d*\/[1-9]\d*\/\d+/);
});
