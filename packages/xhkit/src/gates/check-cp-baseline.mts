#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(process.cwd());
const DEFAULT_REPORTS = path.join(ROOT, 'packages/control-plane/target/surefire-reports');
const DEFAULT_BASELINE = path.join(ROOT, 'packages/xhkit/src/gates/cp-known-baseline.json');
const FAILURE_LINE = /^([\w.$]+) -- Time elapsed: .*<<< (FAILURE|ERROR)!$/;

function parseArgs(argv) {
  const out = {
    reports: DEFAULT_REPORTS,
    baseline: DEFAULT_BASELINE,
    json: false,
    allowStaleReports: false,
    headTime: null,
    healthFile: null,
  };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--reports') out.reports = path.resolve(argv[++i]);
    else if (argv[i] === '--baseline') out.baseline = path.resolve(argv[++i]);
    else if (argv[i] === '--json') out.json = true;
    else if (argv[i] === '--allow-stale-reports') out.allowStaleReports = true;
    else if (argv[i] === '--head-time') out.headTime = Number(argv[++i]);
    else if (argv[i] === '--health-file') out.healthFile = path.resolve(argv[++i]);
  }
  return out;
}

export function newestReportTime(reportsDir) {
  if (!fs.existsSync(reportsDir)) return null;
  let newest = null;
  for (const name of fs.readdirSync(reportsDir)) {
    if (!name.endsWith('.txt')) continue;
    const { mtimeMs } = fs.statSync(path.join(reportsDir, name));
    if (newest === null || mtimeMs > newest) newest = mtimeMs;
  }
  return newest === null ? null : Math.floor(newest / 1000);
}

export function reportsAreStale({ reportsDir, headTime }) {
  if (!headTime) return { stale: false };
  const newest = newestReportTime(reportsDir);
  if (newest === null) return { stale: false };
  if (newest >= headTime) return { stale: false };
  return {
    stale: true,
    reportTime: newest,
    headTime,
    hint: 'surefire reports predate HEAD; run `mise run test:cp` first (or pass --allow-stale-reports)',
  };
}

export function parseSurefireFailures(reportsDir) {
  if (!fs.existsSync(reportsDir)) return null;
  const failures = [];
  for (const name of fs.readdirSync(reportsDir)) {
    if (!name.endsWith('.txt')) continue;
    const file = path.join(reportsDir, name);
    for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
      const match = FAILURE_LINE.exec(line.trim());
      if (!match) continue;
      failures.push({ test: match[1], kind: match[2] === 'FAILURE' ? 'fail' : 'error', file: name });
    }
  }
  return failures;
}

function todayIso() {
  return new Date().toLocaleDateString('sv-SE');
}

export function parseReportHealth(reportsDir) {
  if (!fs.existsSync(reportsDir)) return null;
  const zeroTestClasses = [];
  let reportCount = 0;
  let skipped = 0;
  for (const name of fs.readdirSync(reportsDir)) {
    if (!name.endsWith('.txt')) continue;
    reportCount += 1;
    const text = fs.readFileSync(path.join(reportsDir, name), 'utf8');
    const summary = /^Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)/mu.exec(text);
    if (!summary) continue;
    if (Number(summary[1]) === 0) zeroTestClasses.push(name.replace(/\.txt$/u, ''));
    skipped += Number(summary[4]);
  }
  return { reportCount, skipped, zeroTestClasses: zeroTestClasses.sort() };
}

export function checkReportHealth({ reportsDir, healthFile }) {
  const current = parseReportHealth(reportsDir);
  if (current === null) return null;
  let previous = null;
  try {
    previous = JSON.parse(fs.readFileSync(healthFile, 'utf8'));
  } catch {
    previous = null; // first run (or unreadable state): record a baseline, warn about nothing
  }
  const warnings = [];
  for (const name of current.zeroTestClasses) warnings.push(`zero-test class: ${name}`);
  if (previous && Number.isInteger(previous.reportCount) && current.reportCount < previous.reportCount) {
    warnings.push(`report count dropped: ${previous.reportCount} → ${current.reportCount}`);
  }
  if (previous && Number.isInteger(previous.skipped) && current.skipped - previous.skipped >= 3) {
    warnings.push(`skipped jumped: ${previous.skipped} → ${current.skipped}`);
  }
  try {
    fs.mkdirSync(path.dirname(healthFile), { recursive: true });
    fs.writeFileSync(healthFile, `${JSON.stringify({
      reportCount: current.reportCount,
      skipped: current.skipped,
      zeroTestClasses: current.zeroTestClasses,
      updatedAt: new Date().toISOString(),
    }, null, 2)}\n`);
  } catch {
    warnings.push(`cannot record report health at ${healthFile}`);
  }
  return { ...current, previousReportCount: previous?.reportCount ?? null,
    previousSkipped: previous?.skipped ?? null, warnings };
}

export function checkBaseline({ reportsDir, baselineFile, today = todayIso() }) {
  const failures = parseSurefireFailures(reportsDir);
  if (failures === null) {
    return { ok: false, code: 2, error: `no surefire reports at ${reportsDir} (run mvn -o test first)` };
  }
  let baseline;
  try {
    baseline = JSON.parse(fs.readFileSync(baselineFile, 'utf8'));
  } catch (error) {
    return { ok: false, code: 2, error: `cannot read baseline ${baselineFile}: ${error.message}` };
  }
  const entries = Array.isArray(baseline.entries) ? baseline.entries : [];
  const expired = entries.filter((entry) => !entry.reviewBy || entry.reviewBy < today);
  const key = (test, kind) => `${test}#${kind}`;
  const known = new Map(entries.map((entry) => [key(entry.test, entry.kind), entry]));
  const newFailures = failures.filter((failure) => !known.has(key(failure.test, failure.kind)));
  const seen = new Set(failures.map((failure) => key(failure.test, failure.kind)));
  const greenEntries = entries
    .filter((entry) => !seen.has(key(entry.test, entry.kind)))
    .map((entry) => entry.test);
  const ok = expired.length === 0 && newFailures.length === 0;
  return { ok, code: ok ? 0 : 1, failures, entries, newFailures, greenEntries, expired, today };
}

function headCommitTime() {
  try {
    const raw = execFileSync('git', ['log', '-1', '--format=%ct', 'HEAD'], { cwd: ROOT, encoding: 'utf8' });
    const parsed = Number(raw.trim());
    return Number.isFinite(parsed) && parsed > 0 ? parsed : null;
  } catch {
    return null;
  }
}

function main(argv) {
  const args = parseArgs(argv);
  const headTime = args.headTime ?? headCommitTime();
  const staleness = reportsAreStale({ reportsDir: args.reports, headTime });
  if (staleness.stale && !args.allowStaleReports) {
    console.error(`[cp-baseline] STALE: ${staleness.hint}`);
    console.error(`[cp-baseline]   newest report=${new Date(staleness.reportTime * 1000).toLocaleString()} `
      + `head commit=${new Date(staleness.headTime * 1000).toLocaleString()}`);
    process.exitCode = 2;
    return;
  }
  const health = checkReportHealth({
    reportsDir: args.reports,
    healthFile: args.healthFile
      ?? path.join(path.dirname(args.reports), 'cp-report-health.json'),
  });
  if (health) {
    for (const warning of health.warnings) console.warn(`[cp-baseline] WARN: ${warning}`);
  }
  const result = checkBaseline({ reportsDir: args.reports, baselineFile: args.baseline });
  if (result.error) {
    console.error(`[cp-baseline] ERROR: ${result.error}`);
    process.exitCode = 2;
    return;
  }
  if (args.json) {
    process.stdout.write(`${JSON.stringify({
      ok: result.ok,
      today: result.today,
      failures: result.failures,
      newFailures: result.newFailures,
      greenEntries: result.greenEntries,
      expired: result.expired.map((entry) => entry.test),
      reportHealth: health,
    })}\n`);
  } else {
    if (result.expired.length > 0) {
      for (const entry of result.expired) {
        console.error(`[cp-baseline] EXPIRED: ${entry.test} (reviewBy=${entry.reviewBy || '(missing)'})`);
      }
    }
    for (const failure of result.newFailures) {
      console.error(`[cp-baseline] NEW ${failure.kind.toUpperCase()}: ${failure.test} (${failure.file})`);
    }
    for (const test of result.greenEntries) {
      console.warn(`[cp-baseline] WARN: ${test} is green now — delete it from cp-known-baseline.json`);
    }
    const covered = result.failures.length - result.newFailures.length;
    console.log(`[cp-baseline] ${covered}/${result.failures.length} failure(s) covered; `
      + `${result.newFailures.length} new; ${result.expired.length} expired — `
      + `baseline ${result.ok ? 'OK' : 'FAILED'} (exit ${result.ok ? 0 : 1})`);
  }
  process.exitCode = result.code;
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
  main(process.argv.slice(2));
}
