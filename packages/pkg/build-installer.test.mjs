#!/usr/bin/env node
/**
 * task-1727: assert the two installer payload facts that the packaged CP actually consumes.
 *
 * This is a pure Node test: no Maven, Rust, PyInstaller, NSIS or network work. It exercises the
 * stage helpers directly and keeps the full installer dry-run as an optional Lead verification.
 */
import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import {
  MCP_CATALOG_SOURCE,
  copyMcpCatalogToStage,
  resolvePackageWorkRoot,
  resolvePortsDocument,
} from './build-installer.mjs';
import { parsePortsJson } from './ports-json.mjs';

const PKG_DIR = dirname(fileURLToPath(import.meta.url));

test('packaged PostgreSQL payload includes pinned backup tools', () => {
  const source = readFileSync(join(PKG_DIR, 'build-installer.mjs'), 'utf8');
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
