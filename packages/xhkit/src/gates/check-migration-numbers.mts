#!/usr/bin/env node
import { readdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

export const DEFAULT_REPO_ROOT = resolve(process.cwd());
export const DEFAULT_MIGRATION_DIR = join(
  DEFAULT_REPO_ROOT,
  'packages/control-plane/src/main/resources/db/migration',
);

export const CODES = {
  INVALID_NAME: 'E_INVALID_MIGRATION_NAME',
  DUPLICATE: 'E_DUPLICATE_MIGRATION_NUMBER',
  GAP: 'E_MIGRATION_NUMBER_GAP',
};

export function parseMigrationVersion(name: string): number | null {
  const match = /^V(\d+)__[A-Za-z0-9_]+\.sql$/.exec(name);
  return match ? Number.parseInt(match[1], 10) : null;
}

export function checkMigrationDir(dir: string) {
  const names = readdirSync(dir)
    .filter((name) => name.endsWith('.sql'))
    .sort();
  const byVersion = new Map<number, string[]>();
  const findings: Array<{ code: string; message: string }> = [];

  for (const name of names) {
    const version = parseMigrationVersion(name);
    if (version === null) {
      findings.push({
        code: CODES.INVALID_NAME,
        message: `invalid migration filename: ${name} (expected V<n>__<slug>.sql)`,
      });
      continue;
    }
    const bucket = byVersion.get(version);
    if (bucket) bucket.push(name);
    else byVersion.set(version, [name]);
  }

  const versions = [...byVersion.keys()].sort((a, b) => a - b);
  for (const version of versions) {
    const bucket = byVersion.get(version)!;
    if (bucket.length > 1) {
      findings.push({
        code: CODES.DUPLICATE,
        message: `version V${version} appears ${bucket.length} times: ${bucket.join(', ')}`,
      });
    }
  }

  for (let i = 0; i < versions.length; i += 1) {
    const expected = i + 1;
    if (versions[i] !== expected) {
      findings.push({
        code: CODES.GAP,
        message: `expected contiguous migration V${expected}, found V${versions[i]}`,
      });
      break;
    }
  }

  const max = versions.length ? versions[versions.length - 1] : 0;
  return {
    findings,
    readings: { files: names.length, max, next: max + 1, distinct: byVersion.size },
  };
}

function main(argv: string[]): number {
  const json = argv.includes('--json');
  const dirIndex = argv.indexOf('--dir');
  const dir = dirIndex >= 0 && argv[dirIndex + 1] ? resolve(argv[dirIndex + 1]) : DEFAULT_MIGRATION_DIR;
  const result = checkMigrationDir(dir);
  if (json) {
    process.stdout.write(`${JSON.stringify(result, null, 2)}\n`);
  } else {
    const r = result.readings;
    process.stdout.write(`[migration-numbers] files=${r.files} max=V${r.max} next=V${r.next}\n`);
    for (const f of result.findings) {
      process.stderr.write(`[migration-numbers] ${f.code}: ${f.message}\n`);
    }
    if (result.findings.length === 0) process.stdout.write('[migration-numbers] OK\n');
  }
  return result.findings.length === 0 ? 0 : 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  process.exit(main(process.argv.slice(2)));
}
