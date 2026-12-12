#!/usr/bin/env node

import {
  readFileSync,
  readdirSync,
  mkdtempSync,
  mkdirSync,
  writeFileSync,
  rmSync,
  existsSync,
} from 'node:fs';
import { execFileSync } from 'node:child_process';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';

export const DEFAULT_REPO_ROOT = resolve(process.cwd());
export const DEFAULT_MIGRATION_DIR = join(
  DEFAULT_REPO_ROOT,
  'packages/control-plane/src/main/resources/db/migration',
);
export const DEFAULT_REGISTRY = resolve(DEFAULT_REPO_ROOT, '../internal/A03-xihe/docs/migration-numbers.md');

export function pickRegistry({ explicit, repoRoot, mainCheckoutRoot, exists }) {
  const seen = typeof exists === 'function' ? exists : existsSync;
  if (explicit) return { path: resolve(explicit), via: 'explicit', note: null };
  const local = join(repoRoot, '../internal/A03-xihe/docs/migration-numbers.md');
  if (seen(local)) return { path: local, via: 'repo-sibling', note: null };
  if (mainCheckoutRoot) {
    const cross = join(mainCheckoutRoot, '../internal/A03-xihe/docs/migration-numbers.md');
    if (seen(cross)) {
      return {
        path: cross,
        via: 'main-checkout',
        note:
          'NOTE 跨仓登记册：本仓是 worktree ⇒ 登记册由主检出 ' +
          mainCheckoutRoot +
          ' 提供（不是本仓文件；改它要回主检出，且属于 workspace 层的改动）',
      };
    }
  }
  return { path: local, via: 'missing', note: null };
}

export function detectMainCheckoutRoot(repoRoot) {
  try {
    const out = execFileSync(
      'git',
      ['-C', repoRoot, 'rev-parse', '--path-format=absolute', '--git-common-dir'],
      { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] },
    ).trim();
    if (!out) return null;
    return resolve(out, '..');
  } catch {
    return null;
  }
}

export const CODES = {
  DUPLICATE: 'E_DUPLICATE_MIGRATION_NUMBER',
  STALE: 'E_REGISTRY_STALE',
  UNREGISTERED: 'E_MIGRATION_NOT_REGISTERED',
};

export function parseMigrationVersion(name) {
  const match = /^V(\d+)__.*\.sql$/.exec(name);
  if (!match) return null;
  return Number.parseInt(match[1], 10);
}

export function collectMigrations(dir) {
  const names = readdirSync(dir).filter((name) => name.endsWith('.sql'));
  const byVersion = new Map();
  const files = [];
  for (const name of names) {
    const version = parseMigrationVersion(name);
    if (version === null) continue;
    files.push({ name, version });
    const bucket = byVersion.get(version);
    if (bucket) bucket.push(name);
    else byVersion.set(version, [name]);
  }
  const versions = [...byVersion.keys()].sort((a, b) => a - b); // numeric, not string
  return {
    files,
    byVersion,
    versions,
    fileCount: files.length,
    max: versions.length ? versions[versions.length - 1] : 0,
  };
}

const stripBold = (cell) => cell.replace(/\*\*/g, '').trim();

function splitRow(line) {
  const trimmed = line.trim();
  if (!trimmed.startsWith('|')) return null;
  const cells = trimmed.slice(1, trimmed.endsWith('|') ? -1 : undefined).split('|');
  return cells.map((cell) => cell.trim());
}

export function parseRegistry(text) {
  const upper = { bounds: null, fileCount: null, next: null };
  const registered = new Set();
  const rowVersions = [];

  for (const line of text.split(/\r?\n/)) {
    const cells = splitRow(line);
    if (!cells || cells.length < 2) continue;
    const label = stripBold(cells[0]);
    const value = stripBold(cells[1]);

    if (upper.bounds === null && label.includes('主干上界')) {
      const match = /V(\d+)/.exec(value);
      if (match) upper.bounds = Number.parseInt(match[1], 10);
    }
    if (upper.fileCount === null && label.includes('迁移文件数')) {
      const match = /(?<!V)(\d+)(?!\d)/.exec(value);
      if (match) upper.fileCount = Number.parseInt(match[1], 10);
    }
    if (upper.next === null && label.includes('下一条可用号')) {
      const match = /V(\d+)/.exec(value);
      if (match) upper.next = Number.parseInt(match[1], 10);
    }

    const rowMatch = /^V(\d+)$/.exec(label);
    if (rowMatch) {
      const version = Number.parseInt(rowMatch[1], 10);
      registered.add(version);
      rowVersions.push(version);
    }
  }

  return { upper, registered, rowVersions };
}

export function checkNumbers({ migrations, registry }) {
  const findings = [];
  const readings = {
    files: migrations.fileCount,
    max: migrations.max,
    next: migrations.max + 1,
    distinct: migrations.byVersion.size,
  };

  for (const version of migrations.versions) {
    const bucket = migrations.byVersion.get(version);
    if (bucket.length > 1) {
      findings.push({
        code: CODES.DUPLICATE,
        version,
        files: bucket,
        message: 'version ' + version + ' appears ' + bucket.length + ' times: ' + bucket.join(', '),
      });
    }
  }

  const parity = [
    { item: '主干上界', registered: registry.upper.bounds, measured: migrations.max },
    { item: '迁移文件数', registered: registry.upper.fileCount, measured: migrations.fileCount },
    { item: '下一条可用号', registered: registry.upper.next, measured: migrations.max + 1 },
  ];
  const stale = parity.filter((row) => row.registered !== row.measured);
  if (stale.length > 0) {
    findings.push({
      code: CODES.STALE,
      message:
        'registry is out of date: ' +
        stale.map((row) => row.item + ' 登记=' + row.registered + ' 实测=' + row.measured).join('; '),
      detail: parity,
    });
  }

  const unregistered = migrations.versions.filter((version) => !registry.registered.has(version));
  if (unregistered.length > 0) {
    findings.push({
      code: CODES.UNREGISTERED,
      message: 'measured but not in the registry: ' + unregistered.map((v) => 'V' + v).join(', '),
      versions: unregistered,
    });
  }

  return { findings, readings, parity };
}

function load(io) {
  const migrations = collectMigrations(io.migrationDir);
  const text = readFileSync(io.registryPath, 'utf8');
  const registry = parseRegistry(text);
  const missing = Object.entries(registry.upper)
    .filter(([, value]) => value === null)
    .map(([key]) => key);
  return { migrations, registry, missing };
}

function main(argv) {
  if (argv.includes('--selftest')) return selftest();
  const json = argv.includes('--json');
  const argOf = (flag) => {
    const index = argv.indexOf(flag);
    return index >= 0 ? argv[index + 1] : undefined;
  };
  const explicitRegistry = argOf('--registry');
  const repoRoot = argOf('--repo-root') ?? DEFAULT_REPO_ROOT;
  const picked = pickRegistry({
    explicit: explicitRegistry,
    repoRoot,
    mainCheckoutRoot: detectMainCheckoutRoot(repoRoot),
  });
  if (!json && picked.note) console.log('[migration-numbers] ' + picked.note);
  const io = {
    migrationDir: argOf('--dir') ?? DEFAULT_MIGRATION_DIR,
    registryPath: picked.path,
  };

  let loaded;
  try {
    loaded = load(io);
  } catch (error) {
    const message = 'cannot read inputs: ' + (error && error.message ? error.message : String(error));
    if (json) console.log(JSON.stringify({ ok: false, code: 'E_UNREADABLE_INPUT', message, registryVia: picked.via }));
    else {
      console.log('[migration-numbers] E_UNREADABLE_INPUT ' + message);
      if (picked.via === 'explicit') {
        console.log(
          '[migration-numbers] HINT 传的 --registry 读不到：路径写错，或该文件还没生成（登记册在 workspace 的 one/internal/A03-xihe/docs/）',
        );
      }
      if (picked.via === 'missing') {
        console.log(
          '[migration-numbers] HINT 登记册是 workspace 文件（one/internal/A03-xihe/docs/migration-numbers.md）：',
        );
        console.log(
          '[migration-numbers] HINT ① 传 --registry <one>/internal/A03-xihe/docs/migration-numbers.md；' +
            '② 或先满足 workspace 前置（本仓位于 one/ 之下，worktree 由主检出提供登记册）',
        );
        console.log('[migration-numbers] HINT exit 2 = 判不了 ≠ 通过（这条门不会把「读不到」当绿）');
      }
    }
    return 2;
  }

  if (loaded.missing.length > 0) {
    const message = 'registry headline values not parseable: ' + loaded.missing.join(', ');
    if (json) console.log(JSON.stringify({ ok: false, code: 'E_REGISTRY_UNREADABLE', message }));
    else console.log('[migration-numbers] E_REGISTRY_UNREADABLE ' + message);
    return 2;
  }

  const { findings, readings } = checkNumbers(loaded);
  const headline =
    'files=' + readings.files + ' max=V' + readings.max + ' next=V' + (readings.max + 1);

  if (json) {
    console.log(
      JSON.stringify(
        {
          ok: findings.length === 0,
          headline,
          readings,
          findings,
          registryRows: loaded.registry.rowVersions.length,
        },
        null,
        2,
      ),
    );
  } else {
    console.log(
      '[migration-numbers] ' + headline + ' registeredRows=' + loaded.registry.rowVersions.length,
    );
    for (const finding of findings) {
      console.log('[migration-numbers] ' + finding.code + ' ' + finding.message);
    }
    if (findings.length === 0) console.log('[migration-numbers] OK');
  }
  return findings.length === 0 ? 0 : 1;
}

function renderRegistry({ bounds, fileCount, next, rows }) {
  const lines = [
    '# fixture registry',
    '',
    '| 项 | 值 | 依据 |',
    '| --- | --- | --- |',
    '| 主干上界（develop） | **V' + bounds + '**（fixture） | fixture |',
    '| 迁移文件数 | **' + fileCount + '**（V1–V' + bounds + '，含 0 个空号） | fixture |',
    '| 下一条可用号 | **V' + next + '** | fixture |',
    '',
    '## 2. 已用',
    '',
    '| 号 | 文件 | 备注 |',
    '| --- | --- | --- |',
    ...rows.map((version) => '| V' + version + ' | V' + version + '__fixture.sql | fixture |'),
    '',
  ];
  return lines.join('\n');
}

const FIXTURES = [
  {
    name: 'duplicate version (V170 twice)',
    files: [170, 170, 171],
    registry: { bounds: 171, fileCount: 3, next: 172, rows: [170, 171] },
    expect: [CODES.DUPLICATE],
    assert: (result) => result.findings[0].files.length === 2,
  },
  {
    name: 'numeric order: V16 < V19 < V100 < V160 (string order would answer 19)',
    files: [16, 19, 100, 160],
    registry: { bounds: 160, fileCount: 4, next: 161, rows: [16, 19, 100, 160] },
    expect: [],
    assert: (result) => result.readings.max === 160 && result.readings.next === 161,
  },
  {
    name: 'registry upper bound lags by one',
    files: [170, 171],
    registry: { bounds: 170, fileCount: 2, next: 172, rows: [170, 171] },
    expect: [CODES.STALE],
    assert: (result) => {
      const detail = result.findings.find((f) => f.code === CODES.STALE).detail;
      return detail.some(
        (row) => row.item === '主干上界' && row.registered === 170 && row.measured === 171,
      );
    },
  },
  {
    name: 'registry file count does not match',
    files: [170, 171, 172],
    registry: { bounds: 172, fileCount: 2, next: 173, rows: [170, 171, 172] },
    expect: [CODES.STALE],
    assert: (result) => {
      const detail = result.findings.find((f) => f.code === CODES.STALE).detail;
      return detail.some(
        (row) => row.item === '迁移文件数' && row.registered === 2 && row.measured === 3,
      );
    },
  },
  {
    name: 'new number not registered (V171 missing from the document)',
    files: [170, 171],
    registry: { bounds: 171, fileCount: 2, next: 172, rows: [170] },
    expect: [CODES.UNREGISTERED],
    assert: (result) =>
      result.findings[0].versions.length === 1 && result.findings[0].versions[0] === 171,
  },
];

function selftest() {
  let passed = 0;
  const failures = [];
  for (const fixture of FIXTURES) {
    const root = mkdtempSync(join(tmpdir(), 'mignum-'));
    try {
      const migrationDir = join(root, 'db/migration');
      mkdirSync(migrationDir, { recursive: true });
      fixture.files.forEach((version, index) => {
        writeFileSync(
          join(migrationDir, 'V' + version + '__fixture' + index + '.sql'),
          '-- fixture\n',
        );
      });
      const registryPath = join(root, 'migration-numbers.md');
      writeFileSync(registryPath, renderRegistry(fixture.registry));

      const loaded = load({ migrationDir, registryPath });
      const result = checkNumbers(loaded);
      const codes = result.findings.map((finding) => finding.code);
      const missingCodes = fixture.expect.filter((code) => !codes.includes(code));
      const unexpectedCodes = codes.filter((code) => !fixture.expect.includes(code));
      let assertOk = true;
      try {
        assertOk = fixture.assert ? fixture.assert(result) : true;
      } catch (error) {
        assertOk = 'threw: ' + (error && error.message ? error.message : String(error));
      }

      if (missingCodes.length === 0 && unexpectedCodes.length === 0 && assertOk) {
        passed += 1;
        const shown = fixture.expect.length
          ? fixture.expect.join('+')
          : 'no findings (readings correct)';
        console.log('[selftest] PASS ' + fixture.name + ' => ' + shown);
      } else {
        failures.push(fixture.name);
        console.log(
          '[selftest] FAIL ' +
            fixture.name +
            ' : missing=' +
            missingCodes.join(',') +
            ' unexpected=' +
            unexpectedCodes.join(',') +
            ' assert=' +
            assertOk,
        );
      }
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  }
  const pickCases = [
    {
      name: 'explicit 优先',
      input: { explicit: 'X:/reg.md', repoRoot: 'R:/repo', mainCheckoutRoot: null },
      exists: () => true,
      expect: (p) => p.via === 'explicit' && p.note === null,
    },
    {
      name: '本仓兄弟目录存在 ⇒ repo-sibling（不提示跨仓）',
      input: { explicit: undefined, repoRoot: 'R:/repo', mainCheckoutRoot: null },
      exists: (p) => !String(p).includes('.worktrees'),
      expect: (p) => p.via === 'repo-sibling' && p.note === null,
    },
    {
      name: '本仓没有、主检出让有 ⇒ main-checkout + 明确 NOTE',
      input: { explicit: undefined, repoRoot: 'R:/repo/.worktrees/lane', mainCheckoutRoot: 'R:/repo' },
      exists: (p) => !String(p).includes('.worktrees'),
      expect: (p) => p.via === 'main-checkout' && /跨仓登记册/.test(p.note ?? ''),
    },
    {
      name: '两处都没有 ⇒ missing（由调用方 exit 2，不许回落成绿）',
      input: { explicit: undefined, repoRoot: 'R:/repo/.worktrees/lane', mainCheckoutRoot: 'R:/repo' },
      exists: () => false,
      expect: (p) => p.via === 'missing' && p.note === null,
    },
  ];
  let pickPassed = 0;
  const pickFailures = [];
  for (const item of pickCases) {
    let ok = false;
    try {
      ok = item.expect(pickRegistry({ ...item.input, exists: item.exists }));
    } catch (error) {
      ok = 'threw: ' + (error && error.message ? error.message : String(error));
    }
    if (ok === true) {
      pickPassed += 1;
      console.log('[selftest] PASS registry-pick: ' + item.name);
    } else {
      pickFailures.push(item.name);
      console.log('[selftest] FAIL registry-pick: ' + item.name + ' assert=' + ok);
    }
  }
  console.log(
    '[selftest] fixtures=' + FIXTURES.length + ' passed=' + passed + ' failed=' + failures.length,
  );
  console.log(
    '[selftest] registry-picks=' +
      pickCases.length +
      ' passed=' +
      pickPassed +
      ' failed=' +
      pickFailures.length,
  );
  return failures.length === 0 && pickFailures.length === 0 ? 0 : 1;
}

process.exit(main(process.argv.slice(2)));
