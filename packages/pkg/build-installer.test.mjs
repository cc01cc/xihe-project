#!/usr/bin/env node
/**
 * Assert the two installer payload facts that the packaged CP actually consumes.
 *
 * This is a pure Node test: no Maven, Rust, PyInstaller, NSIS or network work. It exercises the
 * stage helpers directly and keeps the full installer dry-run as an optional full verification.
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import {
  MCP_CATALOG_SOURCE,
  copyMcpCatalogToStage,
  renderInstallerScript,
  resolvePackageWorkRoot,
  resolvePortsDocument,
  verifyPgvectorDist,
} from './build-installer.mjs';
import { parsePortsJson } from './ports-json.mjs';

const PKG_DIR = dirname(fileURLToPath(import.meta.url));
const FROZEN_PGVECTOR = Object.freeze({
  version: '0.8.7',
  dllSha256: 'BB2DC3EBE638E5C15FC278CF145F8C7C325414CB731B42ACB460413507CB05CB',
  controlSha256: '9F7D0FCADA5E68AA41ADF9D5B3AB3FD43C83F2EDD462C391A0F715D72A9941EC',
  sqlSha256: 'A4CECA5931CB614B40BEC09CE6994A57058513D9AF612C15B1458A338134609D',
  licenseSha256: '6BBA9EBEB73E27477463B05E5EF1BF303BCCBDDB3DB9BBC95905D351604D6A87',
  dllBytes: 281088,
});
const INSTALLER = join(PKG_DIR, 'build-installer.mjs');

function runInstaller(args) {
  try {
    const stdout = execFileSync(process.execPath, [INSTALLER, ...args], {
      cwd: join(PKG_DIR, '..', '..'),
      encoding: 'utf8',
      stdio: 'pipe',
      timeout: 120_000,
      windowsHide: true,
    });
    return { code: 0, stdout, stderr: '' };
  } catch (error) {
    return { code: error.status ?? 1, stdout: error.stdout ?? '', stderr: error.stderr ?? String(error) };
  }
}

function findFrozenPgvectorDist() {
  for (const candidate of [
    'G:/zeotmp/xh-first-install-lane/pgvector-pg17-0.8.7/dist',
    'G:/zeotmp/task-1865-20261204/pgvector',
    join(PKG_DIR, '..', '..', '.tmp', 'task-1978-pgvector', 'dist'),
  ]) {
    try {
      assert.equal(
        createHash('sha256').update(readFileSync(join(candidate, 'vector.dll'))).digest('hex').toUpperCase(),
        FROZEN_PGVECTOR.dllSha256,
      );
      return candidate;
    } catch {
      // probe the next candidate
    }
  }
  return null;
}

// Source-inspection assertions follow the implementation across its split modules.
function installerSources() {
  return ['build-installer.mjs', 'installer-support.mjs', 'installer-pg-payload.mjs']
    .map((name) => readFileSync(join(PKG_DIR, name), 'utf8'))
    .join('\n');
}

test('packaged PostgreSQL payload includes pinned backup tools', () => {
  const source = installerSources();
  assert.match(source, /pgDumpSha256: '[0-9A-F]{64}'/);
  assert.match(source, /pgRestoreSha256: '[0-9A-F]{64}'/);
  assert.match(source, /'bin\/pg_dump\.exe'/);
  assert.match(source, /'bin\/pg_restore\.exe'/);
});

test('curated MCP catalog exists and contains the first-install recommendations', () => {
  const catalog = JSON.parse(readFileSync(MCP_CATALOG_SOURCE, 'utf8'));

  assert.equal(catalog.version, 1);
  assert.ok(Array.isArray(catalog.entries) && catalog.entries.length > 0);
  assert.equal(new Set(catalog.entries.map((entry) => entry.id)).size, catalog.entries.length);

  const byId = new Map(catalog.entries.map((entry) => [entry.id, entry]));
  assert.equal(byId.get('context7')?.transport, 'http');
  assert.equal(byId.get('playwright')?.transport, 'stdio');
  assert.equal(byId.get('playwright')?.runtime?.kind, 'node');
  for (const entry of catalog.entries) {
    assert.equal(typeof entry.id, 'string');
    assert.equal(typeof entry.name, 'string');
    assert.ok(entry.credential && typeof entry.credential === 'object');
  }
});

test('staging copies the catalog to the packaged CP cwd', (t) => {
  const stageRoot = mkdtempSync(join(tmpdir(), 'xh-mcp-catalog-'));
  t.after(() => rmSync(stageRoot, { recursive: true, force: true }));

  const destination = copyMcpCatalogToStage(stageRoot);

  assert.equal(destination, join(stageRoot, 'payload', 'cp', 'config', 'mcp-catalog.json'));
  assert.equal(readFileSync(destination, 'utf8'), readFileSync(MCP_CATALOG_SOURCE, 'utf8'));
});

test('default packaged ports stay unchanged', () => {
  const document = resolvePortsDocument();
  assert.deepEqual(document.ports, { ui: 12630, cp: 12631, agent: 12632, runtime: 12633, postgres: 12634 });
});

test('the production NSIS template renders without unresolved tokens', () => {
  const template = readFileSync(join(PKG_DIR, 'installer.nsi.template'), 'utf8');
  const generated = renderInstallerScript({
    template,
    version: '9.9.9-test',
    installerPath: 'G:\\zeotmp\\XH-Setup-test.exe',
    finishText: 'finish',
    estimatedKb: 1234,
  });
  for (const token of ['__APP_VERSION__', '__OUTFILE__', '__FINISH_TEXT__', '__ESTIMATED_KB__']) {
    assert.ok(!generated.includes(token), `template token survived rendering: ${token}`);
  }
  assert.match(generated, /OutFile "G:\\zeotmp\\XH-Setup-test\.exe"/);
  assert.match(generated, /!define APP_VERSION "9\.9\.9-test"/);
  assert.match(generated, /EstimatedSize" 1234/);
});

test('--work-root relocates the stage without changing the packaged layout', () => {
  const repo = 'H:\\repo\\A03-xihe';
  assert.equal(resolvePackageWorkRoot({ repo }), 'H:\\repo\\A03-xihe\\.tmp\\pkg');
  assert.equal(
    resolvePackageWorkRoot({ workRoot: 'G:\\zeotmp\\first-install\\pkg', repo }),
    'G:\\zeotmp\\first-install\\pkg',
  );
});

test('--port-base maps the five packaged ports into a valid contiguous range', () => {
  const document = resolvePortsDocument({ portBase: 12870 });
  assert.deepEqual(document.ports, { ui: 12870, cp: 12871, agent: 12872, runtime: 12873, postgres: 12874 });
  assert.deepEqual(parsePortsJson(document.text).ports, document.ports);
  for (const port of Object.values(document.ports)) {
    assert.ok(Number.isInteger(port) && port >= 1 && port <= 65535);
  }
});

test('--ports-json overrides generated ports and is re-parsed strictly', (t) => {
  const dir = mkdtempSync(join(tmpdir(), 'xh-ports-json-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const path = join(dir, 'ports.json');
  const override = {
    stackId: 'release-port-check',
    ports: { ui: 20000, cp: 20011, agent: 20012, runtime: 20013, postgres: 20014 },
  };
  writeFileSync(path, `${JSON.stringify(override, null, 2)}\n`, 'utf8');

  const document = resolvePortsDocument({ portsJson: path });

  assert.equal(document.stackId, override.stackId);
  assert.deepEqual(document.ports, override.ports);
  assert.deepEqual(parsePortsJson(document.text).ports, override.ports);
});

test('port overrides fail closed at the edges and reject two sources', () => {
  assert.doesNotThrow(() => resolvePortsDocument({ portBase: 1 }));
  assert.doesNotThrow(() => resolvePortsDocument({ portBase: 65531 }));
  assert.throws(() => resolvePortsDocument({ portBase: 0 }), /1\.\.65535/);
  assert.throws(() => resolvePortsDocument({ portBase: 65532 }), /1\.\.65535/);
  assert.throws(() => resolvePortsDocument({ portBase: 12870, portsJson: 'ports.json' }), /mutually exclusive/);
});

const FIXTURE_DIR = mkdtempSync(join(tmpdir(), 'xh-pgvector-pin-'));
const FIXTURE_NAMES = ['vector.dll', 'vector.control', 'vector--0.8.7.sql', 'LICENSE-pgvector.txt'];
const FIXTURE_DLL = Buffer.alloc(281088, 11);
const FIXTURE_EPSILON = Buffer.alloc(281088, 12);
const FIXTURE_SQL = Buffer.alloc(42850, 13);
const FIXTURE_LICENSE = Buffer.alloc(1104, 14);
const FIXTURE_CONTROL = Buffer.alloc(145, 15);

writeFileSync(join(FIXTURE_DIR, 'vector.dll'), FIXTURE_DLL);
writeFileSync(join(FIXTURE_DIR, 'vector.control'), FIXTURE_CONTROL);
writeFileSync(join(FIXTURE_DIR, 'vector--0.8.7.sql'), FIXTURE_SQL);
writeFileSync(join(FIXTURE_DIR, 'LICENSE-pgvector.txt'), FIXTURE_LICENSE);

const FIXTURE_PIN = Object.freeze({
  version: FROZEN_PGVECTOR.version,
  dllSha256: createHash('sha256').update(FIXTURE_DLL).digest('hex').toUpperCase(),
  controlSha256: createHash('sha256').update(FIXTURE_CONTROL).digest('hex').toUpperCase(),
  sqlSha256: createHash('sha256').update(FIXTURE_SQL).digest('hex').toUpperCase(),
  licenseSha256: createHash('sha256').update(FIXTURE_LICENSE).digest('hex').toUpperCase(),
  dllBytes: FIXTURE_DLL.length,
});

test('pgvector pin gate accepts the complete four-file dist', () => {
  assert.equal(verifyPgvectorDist(FIXTURE_DIR, FIXTURE_PIN), FIXTURE_DIR);
});

test('pgvector pin gate rejects a wrong DLL hash even when the four files exist', () => {
  const dir = mkdtempSync(join(tmpdir(), 'xh-pgvector-wrong-dll-'));
  for (const name of FIXTURE_NAMES) writeFileSync(join(dir, name), readFileSync(join(FIXTURE_DIR, name)));
  writeFileSync(join(dir, 'vector.dll'), FIXTURE_EPSILON);
  assert.throws(
    () => verifyPgvectorDist(dir, FIXTURE_PIN),
    /vector\.dll sha256 mismatch.*expected ship pin/,
  );
  rmSync(dir, { recursive: true, force: true });
});

test('pgvector pin gate rejects a missing vector.control', () => {
  const dir = mkdtempSync(join(tmpdir(), 'xh-pgvector-no-control-'));
  for (const name of ['vector.dll', 'vector--0.8.7.sql', 'LICENSE-pgvector.txt']) {
    writeFileSync(join(dir, name), readFileSync(join(FIXTURE_DIR, name)));
  }
  assert.throws(() => verifyPgvectorDist(dir, FIXTURE_PIN), /vector\.control missing/);
  rmSync(dir, { recursive: true, force: true });
});

test('pgvector pin gate rejects SQL drift', () => {
  const dir = mkdtempSync(join(tmpdir(), 'xh-pgvector-wrong-sql-'));
  for (const name of FIXTURE_NAMES) writeFileSync(join(dir, name), readFileSync(join(FIXTURE_DIR, name)));
  writeFileSync(join(dir, 'vector--0.8.7.sql'), Buffer.concat([FIXTURE_SQL, Buffer.from('-- drift\n')]));
  assert.throws(() => verifyPgvectorDist(dir, FIXTURE_PIN), /SQL sha256 mismatch/);
  rmSync(dir, { recursive: true, force: true });
});

test('pgvector pin gate rejects a missing LICENSE', () => {
  const dir = mkdtempSync(join(tmpdir(), 'xh-pgvector-no-license-'));
  for (const name of ['vector.dll', 'vector.control', 'vector--0.8.7.sql']) {
    writeFileSync(join(dir, name), readFileSync(join(FIXTURE_DIR, name)));
  }
  assert.throws(() => verifyPgvectorDist(dir, FIXTURE_PIN), /LICENSE missing/);
  rmSync(dir, { recursive: true, force: true });
});

test('the frozen ship pin is explicit and the older M1 pin is rejected', () => {
  const source = installerSources();
  assert.match(source, /dllSha256: 'BB2DC3EBE638E5C15FC278CF145F8C7C325414CB731B42ACB460413507CB05CB'/);
  assert.match(source, /sqlSha256: 'A4CECA5931CB614B40BEC09CE6994A57058513D9AF612C15B1458A338134609D'/);
  assert.match(source, /licenseSha256: '6BBA9EBEB73E27477463B05E5EF1BF303BCCBDDB3DB9BBC95905D351604D6A87'/);
  assert.match(source, /M1_HISTORICAL_PIN = Object\.freeze\(\{/);
  assert.match(source, /871814F1FBB339DDDA953CA2C2C19C23CDF0334CED6F451692A1665D93574254/);
  const pinsBlock = source.slice(source.indexOf('const PINS = Object.freeze({'), source.indexOf('const M1_HISTORICAL_PIN'));
  assert.doesNotMatch(pinsBlock, /871814F1FBB339DD/);
});

test('pgvector resolution requires an explicit --pgvector path; legacy auto-detection is gone', () => {
  const source = installerSources();
  // resolvePgvector now takes an explicit args parameter: anchor on the signature's `(` so the
  // slice still proves the function was declared (and does not silently match a bare word).
  const block = source.slice(source.search(/function resolvePgvector\s*\(/u), source.search(/function resolveEmpiricalPgvector\s*\(/u));
  assert.doesNotMatch(block, /plan-0632-pgvector/);
  assert.doesNotMatch(block, /task-1978-pgvector/);
  assert.match(block, /if \(!args\.pgvector\)/);
});

test('--pgvector-only accepts the real four-file dist and reports the ship pin', (t) => {
  const dist = findFrozenPgvectorDist();
  if (!dist) {
    t.skip('no frozen four-file pgvector dist is present on this machine');
    return;
  }
  const result = runInstaller(['--pgvector-only', '--pgvector', dist]);
  assert.equal(result.code, 0, result.stderr);
  assert.match(result.stdout, /pgvector ship pin OK: .*pgvector/);
});

test('--pgvector-only rejects a wrong DLL and names the expected ship pin', (t) => {
  const dir = mkdtempSync(join(tmpdir(), 'xh-pgvector-cli-wrong-'));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  for (const name of FIXTURE_NAMES) writeFileSync(join(dir, name), readFileSync(join(FIXTURE_DIR, name)));
  writeFileSync(join(dir, 'vector.dll'), FIXTURE_EPSILON);

  const result = runInstaller(['--pgvector-only', '--pgvector', dir]);
  assert.equal(result.code, 2);
  assert.match(result.stderr, /vector\.dll sha256 mismatch/);
  assert.match(result.stderr, /BB2DC3EBE638E5C15FC278CF145F8C7C325414CB731B42ACB460413507CB05CB/);
});

test('--pgvector-only refuses the empirical bypass', () => {
  const result = runInstaller(['--pgvector-only', '--empirical-pgvector', 'G:/zeotmp/task-1865-20261204/pgvector']);
  assert.equal(result.code, 2);
  assert.match(result.stderr, /cannot be combined/);
});

test.after(() => {
  rmSync(FIXTURE_DIR, { recursive: true, force: true });
});
