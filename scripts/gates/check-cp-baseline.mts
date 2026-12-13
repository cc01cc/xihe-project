#!/usr/bin/env node
/**
 * CP checkstyle `baseline:` 注释对账。
 *
 * 判据：`packages/control-plane/checkstyle.xml` 与 `checkstyle-test.xml` 的 `baseline:`
 * 注释必须与实测一致（该对账脚本随 xhkit 长度门在 4c67bbb2a 下线后，由本门补回）：
 *   - `checks` 含 `FileLength` 且实测行数 ≤ `threshold` ⇒ 条目该删 ⇒ `E_BASELINE_STALE`。
 *   - `checks` 含 `LineLength` 且实测最长行 ≤ `lineThreshold` ⇒ 同样该删。
 *   - 登记的 `lines` / `maxLine` 与实测偏差 > ±10% ⇒ `WARN 登记值过期`（只提示，不判红）。
 *   - `baseline:` 注释后紧跟的模块必须是 `SuppressionSingleFilter`（注释不许悬空）。
 *
 * <p>known-red 那一半（`cp-known-baseline.json` 判定、surefire 报告新鲜度、
 * `cp-report-health.json` 统计）已删除：`test:cp:baseline` 任务在 f31f1ddbd 删除后，
 * 这些判定没有任何消费者。本门现在只有 checkstyle 对账一种模式，由 `lint:cp` 调用。</p>
 *
 * 用法：
 *   node scripts/gates/check-cp-baseline.mts --checkstyle [--json]
 *
 * 退出码：0 通过 / 1 有 checkstyle 条目该删 / 2 参数或结构错误。
 * 无参数时打印用法并退 2 —— 本门不存在「无参即静默通过」的模式。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// 仓库根按脚本位置推导，而不是 process.cwd()：本门被 lint:cp 调用时 cwd 是
// packages/control-plane，按 cwd 推导会把 packages/control-plane/packages/... 拼两遍。
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");

const USAGE = '用法：node scripts/gates/check-cp-baseline.mts --checkstyle [--json]';

/** 一条合法的 `<!-- baseline: … -->` 登记。 */
export interface CheckstyleBaselineEntry {
  at: number;
  path: string;
  lines: number;
  maxLine: number;
  threshold: number;
  lineThreshold: number;
  date: string;
  shrinkTo: string;
  checks: string[];
  bound: boolean;
}

/** 注释以 `<!-- baseline:` 开头但字段解析失败的登记（结构错误，判红）。 */
export interface MalformedBaselineEntry {
  at: number;
  malformed: string;
}

export type ParsedBaselineEntry = CheckstyleBaselineEntry | MalformedBaselineEntry;

/** 实测读数。 */
export interface JavaFileMeasure {
  lines: number;
  maxLine: number;
}

export interface CheckstyleReconcileRow {
  config: string;
  path: string;
  verdict: string;
  registeredLines?: number;
  actualLines?: number | null;
  registeredMaxLine?: number;
  actualMaxLine?: number | null;
  checks?: string;
}

export interface CheckstyleFinding {
  level: 'error' | 'warn';
  code: string;
  text: string;
}

export interface CheckstyleReconcileResult {
  ok: boolean;
  findings: CheckstyleFinding[];
  rows: CheckstyleReconcileRow[];
}

/** 把抛出的任意值收窄成可打印的错误信息。 */
function errorMessage(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

/** 从抛出的值里读 Node 风格错误码；读不到就是 undefined。 */
function errorCode(error: unknown): string | undefined {
  if (typeof error !== 'object' || error === null || !('code' in error)) return undefined;
  return typeof error.code === 'string' ? error.code : undefined;
}

function parseArgs(argv: string[]): { json: boolean; checkstyleOnly: boolean } {
  const out = { json: false, checkstyleOnly: false };
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === '--checkstyle') out.checkstyleOnly = true;
    else if (argv[i] === '--json') out.json = true;
    else {
      console.error(`[cp-baseline] 未知参数：${argv[i]}`);
      console.error(USAGE);
      process.exit(2);
    }
  }
  return out;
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
export function measureJavaFile(file: string): JavaFileMeasure {
  const text = fs.readFileSync(file, 'utf8');
  const lines = text.split(/\r?\n/u);
  if (lines.length > 0 && lines.at(-1) === '') lines.pop();
  let maxLine = 0;
  for (const line of lines) {
    if (line.length > maxLine) maxLine = line.length;
  }
  return { lines: lines.length, maxLine };
}

export function parseCheckstyleBaselines(configFile: string): ParsedBaselineEntry[] {
  const configLines = fs.readFileSync(configFile, 'utf8').split(/\r?\n/u);
  const entries: ParsedBaselineEntry[] = [];
  configLines.forEach((text, index) => {
    if (!BASELINE_ANNOTATION.test(text)) return;
    const fields = BASELINE_FIELDS.exec(text);
    if (!fields) {
      entries.push({ at: index + 1, malformed: text.trim() });
      return;
    }
    const groups = fields.groups;
    if (!groups) {
      entries.push({ at: index + 1, malformed: text.trim() });
      return;
    }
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
export function judgeCheckstyleEntry(entry: CheckstyleBaselineEntry, actual: JavaFileMeasure): { stale: string[]; warnings: string[] } {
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
  for (const key of ['lines', 'maxLine'] as const) {
    const registered = entry[key];
    if (registered <= 0) continue;
    const delta = Math.abs(actual[key] - registered);
    if (delta <= registered * 0.1) continue;
    const pct = (((actual[key] - registered) / registered) * 100).toFixed(1);
    warnings.push(`登记值过期 ${key}: 登记 ${registered} / 实测 ${actual[key]}（${pct}%）`);
  }
  return { stale, warnings };
}

export function reconcileCheckstyleBaselines({ root = ROOT }: { root?: string } = {}): CheckstyleReconcileResult {
  const findings: CheckstyleFinding[] = [];
  const rows: CheckstyleReconcileRow[] = [];
  for (const spec of CHECKSTYLE_CONFIGS) {
    let entries;
    try {
      entries = parseCheckstyleBaselines(path.join(root, spec.config));
    } catch (error) {
      findings.push({ level: 'error', code: 'E_CHECKSTYLE_CONFIG', text: `${spec.config}: ${errorMessage(error)}` });
      continue;
    }
    for (const entry of entries) {
      if ('malformed' in entry) {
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
          text: `${entry.path}: 源文件读不到（${errorCode(error) ?? 'ERROR'}）⇒ 该条目该删`,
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
function reportCheckstyle(result: CheckstyleReconcileResult, json: boolean): void {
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

function main(argv: string[]): void {
  const args = parseArgs(argv);
  if (!args.checkstyleOnly) {
    console.error('[cp-baseline] known-red 基线判定已移除；本门只做 checkstyle `baseline:` 注释对账。');
    console.error(USAGE);
    process.exitCode = 2;
    return;
  }
  const checkstyle = reconcileCheckstyleBaselines({ root: ROOT });
  reportCheckstyle(checkstyle, args.json);
  process.exitCode = checkstyle.ok ? 0 : 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
  main(process.argv.slice(2));
}
