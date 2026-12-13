#!/usr/bin/env node
/**
 * CP known-red 基线门 + checkstyle `baseline:` 注释对账。
 *
 * 判据一（known-red 基线）：基线条目必须在当前树上仍成立。
 *   - 当前红里有基线未登记的 ⇒ `NEW`（红）。
 *   - 基线里登记了、实测已转绿（`greenEntries`）⇒ `E_BASELINE_STALE`（红，不再只 WARN）。
 *   - 条目缺 `reviewBy` 或已过期 ⇒ `EXPIRED`（红）。
 *   - 基线文件缺失 ⇒ `entries = []`（零容忍：任何红都直接失败）；不建空壳文件。
 *   - 基线文件存在但 `entries` 为空 ⇒ `E_BASELINE_SHELL`（红）：空壳文件就是腐烂源，该删。
 *   - `entries: []` 是**终态**（当前树无已知红）；新增条目必须带 `reviewBy`，
 *     否则它一出生就是 `EXPIRED`。
 *
 * 判据二（checkstyle 对账）：`packages/control-plane/checkstyle.xml` 与
 * `checkstyle-test.xml` 的 `baseline:` 注释必须与实测一致。该对账脚本随 xhkit 长度门
 * 在 4c67bbb2a 下线后没人跑，这里补回来（不新造脚本）：
 *   - `checks` 含 `FileLength` 且实测行数 ≤ `threshold` ⇒ 条目该删 ⇒ `E_BASELINE_STALE`。
 *   - `checks` 含 `LineLength` 且实测最长行 ≤ `lineThreshold` ⇒ 同样该删。
 *   - 登记的 `lines` / `maxLine` 与实测偏差 > ±10% ⇒ `WARN 登记值过期`（只提示，不判红）。
 *   - `baseline:` 注释后紧跟的模块必须是 `SuppressionSingleFilter`（注释不许悬空）。
 *
 * 用法：
 *   node packages/xhkit/src/gates/check-cp-baseline.mts                 # 对账 + 分类
 *   node packages/xhkit/src/gates/check-cp-baseline.mts --checkstyle    # 只跑 checkstyle 对账
 *   node packages/xhkit/src/gates/check-cp-baseline.mts --reports <dir> --baseline <file> --json
 *
 * 退出码：0 通过 / 1 基线不成立（NEW、EXPIRED、STALE 或 checkstyle 条目该删）
 *         / 2 环境或结构错误。
 */
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// 仓库根按脚本位置推导，而不是 process.cwd()：本门被 lint:cp 调用时 cwd 是
// packages/control-plane，按 cwd 推导会把 packages/control-plane/packages/... 拼两遍。
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../../..");
const DEFAULT_REPORTS = path.join(ROOT, 'packages/control-plane/target/surefire-reports');
// 零容忍：这条路径上**故意没有文件**（空的 cp-known-baseline.json 已删走回收站）。
// entries: [] 是终态；真出现红才按新文件登记，条目必须带 reviewBy，否则一出生就 EXPIRED。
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
    checkstyleOnly: false,
  };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--reports') out.reports = path.resolve(argv[++i]);
    else if (argv[i] === '--baseline') out.baseline = path.resolve(argv[++i]);
    else if (argv[i] === '--json') out.json = true;
    else if (argv[i] === '--allow-stale-reports') out.allowStaleReports = true;
    else if (argv[i] === '--head-time') out.headTime = Number(argv[++i]);
    else if (argv[i] === '--health-file') out.healthFile = path.resolve(argv[++i]);
    else if (argv[i] === '--checkstyle') out.checkstyleOnly = true;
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

/**
 * 读 known-red 基线。文件缺失 = `entries: []`（零容忍），不是错误：`entries` 为空是终态，
 * 空壳文件本身就是腐烂源，所以仓库里不放这个文件。文件存在但结构坏 ⇒ 硬失败（exit 2），
 * 绝不退化成「读不懂就当空」。
 */
export function readKnownBaseline(baselineFile) {
  let raw;
  try {
    raw = fs.readFileSync(baselineFile, 'utf8');
  } catch (error) {
    if (error?.code === 'ENOENT') return { entries: [], missing: true };
    return { error: `cannot read baseline ${baselineFile}: ${error.message}` };
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch (error) {
    return { error: `cannot parse baseline ${baselineFile}: ${error.message}` };
  }
  if (!parsed || !Array.isArray(parsed.entries)) {
    return { error: `${baselineFile}: baseline.entries is not an array` };
  }
  return { entries: parsed.entries, missing: false };
}

export function checkBaseline({ reportsDir, baselineFile, today = todayIso() }) {
  const failures = parseSurefireFailures(reportsDir);
  if (failures === null) {
    return { ok: false, code: 2, error: `no surefire reports at ${reportsDir} (run mvn -o test first)` };
  }
  const loaded = readKnownBaseline(baselineFile);
  if (loaded.error) return { ok: false, code: 2, error: loaded.error };
  const entries = loaded.entries;
  const expired = entries.filter((entry) => !entry.reviewBy || entry.reviewBy < today);
  const key = (test, kind) => `${test}#${kind}`;
  const known = new Map(entries.map((entry) => [key(entry.test, entry.kind), entry]));
  const newFailures = failures.filter((failure) => !known.has(key(failure.test, failure.kind)));
  const seen = new Set(failures.map((failure) => key(failure.test, failure.kind)));
  const greenEntries = entries
    .filter((entry) => !seen.has(key(entry.test, entry.kind)))
    .map((entry) => entry.test);
  // 基线条目必须仍成立：转绿条目留着 = 该测试此后不再被这条基线盯着，判红。
  // 空壳基线（文件在、entries 为空）同样是腐烂源：文件存在就该有内容，否则它是纯负债。
  const shellBaseline = loaded.missing !== true && entries.length === 0;
  const ok =
    expired.length === 0 &&
    newFailures.length === 0 &&
    greenEntries.length === 0 &&
    !shellBaseline;
  return {
    ok,
    code: ok ? 0 : 1,
    failures,
    entries,
    newFailures,
    greenEntries,
    expired,
    today,
    baselineMissing: loaded.missing === true,
    shellBaseline,
  };
}

/**
 * checkstyle `baseline:` 注释对账（原 xhkit 长度门里的对账脚本，随 4c67bbb2a 下线后补回）。
 *
 * 只做三件事：解析登记注释、实测每个 path 的当前行数与最长行、判「该删 / 登记值过期」。
 * 判据不猜阈值：`threshold` / `lineThreshold` 全部取自注释本身。
 */
const CHECKSTYLE_CONFIGS = [
  {
    config: 'packages/control-plane/checkstyle.xml',
    sourceRoot: 'packages/control-plane/src/main/java',
  },
  {
    config: 'packages/control-plane/checkstyle-test.xml',
    sourceRoot: 'packages/control-plane/src/test/java',
  },
];
/** 只认「注释以 `<!-- baseline:` 开头」的登记行，不误伤正文里提到 baseline: 的说明。 */
const BASELINE_ANNOTATION = /<!--\s*baseline:/u;
const BASELINE_FIELDS =
  /path=(?<path>\S+)\s+lines=(?<lines>\d+)\s+maxLine=(?<maxLine>\d+)\s+threshold=(?<threshold>\d+)\s+lineThreshold=(?<lineThreshold>\d+)\s+date=(?<date>\S+)\s+shrinkTo=(?<shrinkTo>.*?)\s+checks=(?<checks>[A-Za-z,]+)/u;

/** 实测：行数按「最后一个换行后的空尾不算一行」，最长行按 UTF-16 长度（与 checkstyle 同口径）。 */
export function measureJavaFile(file) {
  const text = fs.readFileSync(file, 'utf8');
  const lines = text.split(/\r?\n/u);
  if (lines.length > 0 && lines.at(-1) === '') lines.pop();
  let maxLine = 0;
  for (const line of lines) {
    if (line.length > maxLine) maxLine = line.length;
  }
  return { lines: lines.length, maxLine };
}

export function parseCheckstyleBaselines(configFile) {
  const configLines = fs.readFileSync(configFile, 'utf8').split(/\r?\n/u);
  const entries = [];
  configLines.forEach((text, index) => {
    if (!BASELINE_ANNOTATION.test(text)) return;
    const fields = BASELINE_FIELDS.exec(text);
    if (!fields) {
      entries.push({ at: index + 1, malformed: text.trim() });
      return;
    }
    const groups = fields.groups;
    const nextModule = configLines.slice(index + 1).find((line) => line.includes('<module')) ?? '';
    entries.push({
      at: index + 1,
      path: groups.path,
      lines: Number(groups.lines),
      maxLine: Number(groups.maxLine),
      threshold: Number(groups.threshold),
      lineThreshold: Number(groups.lineThreshold),
      date: groups.date,
      shrinkTo: groups.shrinkTo,
      checks: groups.checks.split(','),
      bound: nextModule.includes('SuppressionSingleFilter'),
    });
  });
  return entries;
}

/** 单条判定：该删（红）/ 登记值过期（WARN）。 */
export function judgeCheckstyleEntry(entry, actual) {
  const stale = [];
  const warnings = [];
  if (entry.checks.includes('FileLength') && actual.lines <= entry.threshold) {
    stale.push(`checks=FileLength 但实测 ${actual.lines} 行 ≤ threshold=${entry.threshold} ⇒ 该删`);
  }
  if (entry.checks.includes('LineLength') && actual.maxLine <= entry.lineThreshold) {
    stale.push(
      `checks=LineLength 但实测最长行 ${actual.maxLine} ≤ lineThreshold=${entry.lineThreshold} ⇒ 该删`,
    );
  }
  for (const key of ['lines', 'maxLine']) {
    const registered = entry[key];
    if (registered <= 0) continue;
    const delta = Math.abs(actual[key] - registered);
    if (delta <= registered * 0.1) continue;
    const pct = (((actual[key] - registered) / registered) * 100).toFixed(1);
    warnings.push(`登记值过期 ${key}: 登记 ${registered} / 实测 ${actual[key]}（${pct}%）`);
  }
  return { stale, warnings };
}

export function reconcileCheckstyleBaselines({ root = ROOT } = {}) {
  const findings = [];
  const rows = [];
  for (const spec of CHECKSTYLE_CONFIGS) {
    let entries;
    try {
      entries = parseCheckstyleBaselines(path.join(root, spec.config));
    } catch (error) {
      findings.push({ level: 'error', code: 'E_CHECKSTYLE_CONFIG', text: `${spec.config}: ${error.message}` });
      continue;
    }
    for (const entry of entries) {
      if (entry.malformed) {
        findings.push({
          level: 'error',
          code: 'E_BASELINE_MALFORMED',
          text: `${spec.config}:${entry.at} 注释缺字段：${entry.malformed}`,
        });
        rows.push({ config: spec.config, path: `(malformed:${entry.at})`, verdict: 'MALFORMED' });
        continue;
      }
      if (!entry.bound) {
        findings.push({
          level: 'error',
          code: 'E_BASELINE_UNBOUND',
          text: `${spec.config}:${entry.at} ${entry.path} 的 baseline: 注释后面不是 SuppressionSingleFilter`,
        });
      }
      let actual;
      try {
        actual = measureJavaFile(path.join(root, spec.sourceRoot, entry.path));
      } catch (error) {
        findings.push({
          level: 'error',
          code: 'E_BASELINE_STALE',
          text: `${entry.path}: 源文件读不到（${error?.code ?? 'ERROR'}）⇒ 该条目该删`,
        });
        rows.push({
          config: spec.config,
          path: entry.path,
          registeredLines: entry.lines,
          actualLines: null,
          registeredMaxLine: entry.maxLine,
          actualMaxLine: null,
          checks: entry.checks.join(','),
          verdict: 'STALE(file-missing)',
        });
        continue;
      }
      const judged = judgeCheckstyleEntry(entry, actual);
      for (const text of judged.stale) {
        findings.push({ level: 'error', code: 'E_BASELINE_STALE', text: `${entry.path}: ${text}` });
      }
      for (const text of judged.warnings) {
        findings.push({ level: 'warn', code: 'WARN', text: `${entry.path}: ${text}` });
      }
      rows.push({
        config: spec.config,
        path: entry.path,
        registeredLines: entry.lines,
        actualLines: actual.lines,
        registeredMaxLine: entry.maxLine,
        actualMaxLine: actual.maxLine,
        checks: entry.checks.join(','),
        verdict: judged.stale.length > 0 ? 'STALE' : 'OK',
      });
    }
  }
  return { ok: !findings.some((finding) => finding.level === 'error'), findings, rows };
}

/** 打印对账读数：逐条点名，行数读作「登记/实测」。 */
function reportCheckstyle(result, json) {
  const emit = json ? console.error : console.log;
  emit(`[cp-baseline] checkstyle 对账：${result.rows.length} 条条目 / ${CHECKSTYLE_CONFIGS.length} 个配置`);
  for (const row of result.rows) {
    emit(
      `  ${row.verdict === 'OK' ? 'OK  ' : 'RED '} ${path.basename(row.config)} ${row.path}` +
        ` lines=${row.registeredLines}/${row.actualLines ?? '?'}` +
        ` maxLine=${row.registeredMaxLine}/${row.actualMaxLine ?? '?'} checks=${row.checks}`,
    );
  }
  for (const finding of result.findings) {
    if (finding.level === 'error') console.error(`[cp-baseline] ${finding.code}: ${finding.text}`);
    else console.warn(`[cp-baseline] ${finding.code} 登记值过期: ${finding.text}`);
  }
  if (result.ok) emit('[cp-baseline] checkstyle 对账 PASS（条目均仍成立）');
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
  const checkstyle = reconcileCheckstyleBaselines({ root: ROOT });
  reportCheckstyle(checkstyle, args.json);
  // 退出码合成：checkstyle 条目该删也算基线不成立（1）；报告环境错（2）仍然优先。
  const settle = (code) => {
    if (checkstyle.ok) process.exitCode = code;
    else process.exitCode = code === 2 ? 2 : 1;
  };
  if (args.checkstyleOnly) {
    settle(0);
    return;
  }
  const headTime = args.headTime ?? headCommitTime();
  const staleness = reportsAreStale({ reportsDir: args.reports, headTime });
  if (staleness.stale && !args.allowStaleReports) {
    console.error(`[cp-baseline] STALE: ${staleness.hint}`);
    console.error(`[cp-baseline]   newest report=${new Date(staleness.reportTime * 1000).toLocaleString()} `
      + `head commit=${new Date(staleness.headTime * 1000).toLocaleString()}`);
    settle(2);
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
    settle(2);
    return;
  }
  if (args.json) {
    process.stdout.write(`${JSON.stringify({
      ok: result.ok,
      today: result.today,
      baselineMissing: result.baselineMissing,
      shellBaseline: result.shellBaseline,
      failures: result.failures,
      newFailures: result.newFailures,
      greenEntries: result.greenEntries,
      expired: result.expired.map((entry) => entry.test),
      reportHealth: health,
      checkstyle: { ok: checkstyle.ok, entries: checkstyle.rows, findings: checkstyle.findings },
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
      console.error(
        `[cp-baseline] E_BASELINE_STALE: ${test} 已转绿 —— 基线条目必须在当前树上仍成立，` +
          '条目必须从 known-red 基线删除（entries 为空是终态）',
      );
    }
    if (result.shellBaseline) {
      console.error('[cp-baseline] E_BASELINE_SHELL: 基线文件存在但 entries 为空 ⇒ 空壳文件就是腐烂源，删掉它（缺失即零容忍）');
    }
    const covered = result.failures.length - result.newFailures.length;
    console.log(`[cp-baseline] ${covered}/${result.failures.length} failure(s) covered; `
      + `${result.newFailures.length} new; ${result.expired.length} expired; `
      + `${result.greenEntries.length} green-now ⇒ stale — `
      + `baseline ${result.ok ? 'OK' : 'FAILED'} (exit ${result.ok ? 0 : 1})` +
      (result.baselineMissing ? ' [baseline file absent ⇒ zero tolerance]' : ''));
  }
  settle(result.code);
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
  main(process.argv.slice(2));
}
