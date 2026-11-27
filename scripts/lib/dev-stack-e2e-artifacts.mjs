#!/usr/bin/env node
/**
 * task-1385：校验 stack-5 陈旧 DB 一次性 e2e 的原始证据（只读、可复跑）。
 *
 * 为什么脚本住 `scripts/lib/` 而不是 evidence 目录：xh-lane 的复跑树只对 `scripts/**` 做
 * 路径字面量 harvest；放 evidence 里（该 tree 被整体排除）时，脚本里写的证据路径不会被搬进树，
 * 复跑必 ENOENT。这里的**全路径字面量**就是 harvest 的输入，请勿改成 basename 拼接。
 *
 * 破坏性动作（drop xihe_5 + 起四端）不在复跑里二次执行；这里核对的是它留下的文件。
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const oneRoot = path.resolve(here, '../../..');

const FILES = {
  stale: 'internal/A03-xihe/evidence/2026-11-27-dev-stack-stale-db/start-stack5-stale.txt',
  reset: 'internal/A03-xihe/evidence/2026-11-27-dev-stack-stale-db/start-stack5-reset.txt',
  heartbeat: 'internal/A03-xihe/evidence/2026-11-27-dev-stack-stale-db/runtime-heartbeat-after-reset.txt',
  dbAfter: 'internal/A03-xihe/evidence/2026-11-27-dev-stack-stale-db/db-after-reset.txt',
  migration: 'internal/A03-xihe/evidence/2026-11-27-dev-stack-stale-db/migration-status.txt',
  status: 'internal/A03-xihe/evidence/2026-11-27-dev-stack-stale-db/status-stack5.json',
};

const read = (relative) => fs.readFileSync(path.join(oneRoot, relative), 'utf8');

export function runArtifactCheck({ log = console.log, logError = console.error } = {}) {
  const checks = [];
  const must = (name, condition) => checks.push({ name, ok: Boolean(condition) });

  const stale = read(FILES.stale);
  must('stale: E_STALE_DB', stale.includes('E_STALE_DB'));
  must('stale: reason=stale-db', /failed after \d+s \(stale-db\)/.test(stale));
  must('stale: versions include 162 and 172', /version 64.*162.*172/.test(stale));
  must('stale: exit1 reset-db', stale.includes('exit 1) reset THIS dev database') && stale.includes('--stack 5 --reset-db'));
  must('stale: exit2 manual psql', stale.includes('exit 2) reset by hand') && stale.includes("drop schema public cascade;"));
  must('stale: exit3 new stack', stale.includes('exit 3) keep the old DB and use a new stack') && stale.includes('--stack 7 --with-pg'));

  const reset = read(FILES.reset);
  must('reset: target printed', reset.includes('--reset-db: target database=xihe_5'));
  must('reset: dsn has no password', /dsn=jdbc:postgresql:\/\/localhost:12704\/xihe_5/.test(reset));
  must('reset: schema recreated', reset.includes('schema public recreated on xihe_5 (public tables=0)'));
  must('reset: flyway migrate ok', /--reset-db: Flyway migrate OK \(applied \d+ migration\(s\)\)/.test(reset));
  must('reset: four ready', reset.includes('all four services are ready'));
  for (const service of ['cp', 'runtime', 'agent', 'ui']) {
    must(`reset: ${service} ready`, new RegExp(`^\\s+${service}\\s+pid=.*ready=true`, 'm').test(reset));
  }

  const heartbeat = read(FILES.heartbeat);
  must('heartbeat: status=ready', heartbeat.includes('status=ready'));
  must('heartbeat: launcher-exit absent (not -1)', heartbeat.includes('ABSENT') && !/content=\[-1\]/.test(heartbeat));

  const dbAfter = read(FILES.dbAfter);
  must('db: 162 checksum is the current one', dbAfter.includes('162|-318742439'));
  must('db: 172 checksum is the current one', dbAfter.includes('172|-888753333'));

  const migrationStatus = read(FILES.migration);
  must('migration files untouched', /output_bytes:\s*0\b/.test(migrationStatus) && migrationStatus.includes('MIGRATION-CLEAN'));

  const status = JSON.parse(read(FILES.status));
  must('status: healthy', status.verdict === 'healthy' && status.ok === true);
  must('status: 4 services ready', (status.services ?? []).filter((s) => s.ready).length === 4);

  const failed = checks.filter((c) => !c.ok);
  for (const c of checks) log(`${c.ok ? 'PASS' : 'FAIL'} ${c.name}`);
  if (failed.length) {
    logError(`[artifacts] FAIL ${failed.length}/${checks.length}`);
    return 1;
  }
  log(`E2E-ARTIFACTS-OK ${checks.length}/${checks.length}`);
  return 0;
}

const invokedDirectly = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (invokedDirectly) process.exit(runArtifactCheck());
