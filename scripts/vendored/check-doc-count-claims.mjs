#!/usr/bin/env node
// vendored — 禁止手改
// upstream: .agents/skills/doc/scripts/check-doc-count-claims.mjs
// sha256: 4c64e759473f54e04e85f00b23406c8768da41ce902483ef155fea635c6b9d85  synced: 2026-11-28
// 改上游后重跑: node scripts/sync-vendored.mjs --repo A03-xihe --skill doc --file check-doc-count-claims.mjs --upstream-path .agents/skills/doc/scripts/check-doc-count-claims.mjs ｜ 本副本另含 --root / XIHE_A03_ROOT 覆写与旧兜底深度（HERE 未搬家），正文与上游有差异
/**
 * task-898 / D-1930: DEV-038 resource-family count gate.
 *
 * DEV-038 stated two different numbers for the same thing: §1 said "5 shapes" while
 * §5 said "six shapes" above a six-row table. Both numbers were right — 5 registered
 * namespaces plus the bare form (a table row that is not a namespace) — but neither
 * sentence named its unit, so the pair read as a contradiction.
 *
 * This gate pins the unit, not just the digits:
 *   1. count `register(namespaces, …)` in ResourceNamespaces.java        → N
 *   2. zh/en §1 resource-family row must declare N registered namespaces → N
 *   3. zh/en §5 must declare "N namespaces + bare form, K rows"         → N / K
 *   4. the first table under §5 must have exactly K body rows           → K
 *
 * Anchors are stable phrases on the count sentences, never full-text NER. A missing
 * anchor is a parse failure (exit 2); a mismatch, including a unit-less legacy phrase
 * such as "5 shapes", is a finding (exit 1).
 */
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));

function gitOut(args, cwd) {
  const result = spawnSync('git', ['-C', cwd, ...args], {
    encoding: 'utf8',
    timeout: 20000,
    windowsHide: true,
  });
  return result.error || result.status !== 0 ? null : result.stdout.trim();
}

function isA03Checkout(root) {
  return Boolean(root) && fs.existsSync(path.join(root, 'packages', 'control-plane'));
}

/**
 * 默认仓库根解析：先看 **cwd 所在 git 工作树**（worktree 的 `.git` 是指针文件，
 * 交给 `git rev-parse` 解析，不假设 `<root>/.git` 是目录）；cwd 不是 A03 检出时，
 * 再从本脚本所在仓的 `--git-common-dir` 回到主 checkout 的 `A03-xihe`。
 */
export function resolveDefaultRepo({ cwd = process.cwd(), here = HERE } = {}) {
  const cwdToplevel = gitOut(['rev-parse', '--path-format=absolute', '--show-toplevel'], cwd);
  const cwdCommon = gitOut(['rev-parse', '--path-format=absolute', '--git-common-dir'], cwd);
  if (isA03Checkout(cwdToplevel)) {
    return { repo: cwdToplevel, source: 'cwd-toplevel', commonDir: cwdCommon };
  }

  const hereCommon = gitOut(['rev-parse', '--path-format=absolute', '--git-common-dir'], here);
  if (hereCommon) {
    const candidate = path.resolve(path.dirname(hereCommon), 'A03-xihe');
    if (isA03Checkout(candidate)) {
      return { repo: candidate, source: 'git-common-dir', commonDir: hereCommon };
    }
  }
  return { repo: null, source: 'unresolved', commonDir: null };
}

const RESOLVED_REPO = resolveDefaultRepo();
const REPO =
  (process.env.XIHE_A03_ROOT ? path.resolve(process.env.XIHE_A03_ROOT) : null) ??
  RESOLVED_REPO.repo ??
  path.resolve(HERE, '../../../A03-xihe');

export const DEFAULT_JAVA = path.join(
  REPO,
  'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/ResourceNamespaces.java',
);
export const DEFAULT_ZH = path.join(REPO, 'docs/i18n/zh-Hans/DEV-038-authorization-vocabulary.md');
export const DEFAULT_EN = path.join(REPO, 'docs/i18n/en/DEV-038-authorization-vocabulary.md');

const NUMBER_WORDS = {
  '一': 1,
  '二': 2,
  '三': 3,
  '四': 4,
  '五': 5,
  '六': 6,
  '七': 7,
  '八': 8,
  '九': 9,
  '十': 10,
  one: 1,
  two: 2,
  three: 3,
  four: 4,
  five: 5,
  six: 6,
  seven: 7,
  eight: 8,
  nine: 9,
  ten: 10,
  eleven: 11,
  twelve: 12,
};

const DOCS = [
  {
    label: 'zh',
    file: DEFAULT_ZH,
    section1: /^\|\s*资源族\s*\|\s*(\d+)\s*个已登记命名空间/m,
    legacySection1: /^\|\s*资源族\s*\|\s*(\d+)\s*类形态/m,
    section5Namespaces: /当前有\s*(\d+)\s*个命名空间\s*[+＋]\s*裸形态[，,]\s*共\s*(\d+)\s*行/m,
    legacySection5: /当前有\s*([一二三四五六七八九十\d]+)\s*类形态/m,
  },
  {
    label: 'en',
    file: DEFAULT_EN,
    section1: /^\|\s*Resource family\s*\|\s*(\d+)\s+registered namespaces\b/m,
    legacySection1: /^\|\s*Resource family\s*\|\s*(\d+)\s+shapes\b/m,
    section5Namespaces:
      /There are\s*(\d+)\s+registered namespaces\s+plus\s+the\s+bare\s+form[^.]*?(\d+|[A-Za-z]+)\s+rows\s+in\s+total/m,
    legacySection5: /There are\s*(\d+|[A-Za-z]+)\s+shapes\s+today/m,
  },
];

function parseArgs(argv) {
  const options = { java: DEFAULT_JAVA, zh: DEFAULT_ZH, en: DEFAULT_EN };
  const rootFlag = argv.indexOf('--root');
  if (rootFlag !== -1) {
    const root = path.resolve(argv[rootFlag + 1] ?? '');
    options.java = path.join(root, 'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy/ResourceNamespaces.java');
    options.zh = path.join(root, 'docs/i18n/zh-Hans/DEV-038-authorization-vocabulary.md');
    options.en = path.join(root, 'docs/i18n/en/DEV-038-authorization-vocabulary.md');
    argv.splice(rootFlag, 2);
  }
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--java') options.java = path.resolve(argv[++i]);
    else if (arg === '--zh') options.zh = path.resolve(argv[++i]);
    else if (arg === '--en') options.en = path.resolve(argv[++i]);
    else throw new Error('unknown argument: ' + arg);
  }
  return options;
}

function read(file) {
  if (!fs.existsSync(file)) throw new Error('missing file: ' + file);
  return fs.readFileSync(file, 'utf8');
}

function lineOf(text, index) {
  return text.slice(0, index).split('\n').length;
}

export function countRegistrations(javaText) {
  return (javaText.match(/register\(\s*namespaces\s*,/g) || []).length;
}

function section5(text) {
  const head = /^##\s*5\./m.exec(text);
  if (!head) throw new Error('missing §5 heading');
  const rest = text.slice(head.index + head[0].length);
  const next = /^##\s*\d+\./m.exec(rest);
  return { start: head.index + head[0].length, text: next ? rest.slice(0, next.index) : rest };
}

function countTableBodyRows(text, offset) {
  const lines = text.split('\n');
  let i = 0;
  while (i < lines.length && !lines[i].trimStart().startsWith('|')) i += 1;
  if (i === lines.length) throw new Error('missing table under §5');
  const tableStart = i;
  while (i < lines.length && lines[i].trimStart().startsWith('|')) i += 1;
  const rows = lines.slice(tableStart, i);
  const body = rows.filter(
    (line, index) => index > 0 && !/^\|[\s:|-]+\|$/.test(line.trim()),
  );
  return { rows: body.length, line: lineOf(text, offset) + tableStart };
}

function parseCount(raw) {
  if (/^\d+$/.test(raw)) return Number(raw);
  const word = NUMBER_WORDS[raw.toLowerCase()];
  if (word === undefined) throw new Error('not a number: ' + raw);
  return word;
}

export function check(options) {
  const findings = [];
  const registered = countRegistrations(read(options.java));
  if (registered === 0) throw new Error('no register(namespaces, …) call found');

  for (const spec of DOCS) {
    const file = options[spec.label];
    const text = read(file);
    const section = section5(text);

    const section1 = spec.section1.exec(text);
    if (!section1) {
      const legacy = spec.legacySection1.exec(text);
      if (legacy) {
        findings.push({
          code: 'E_UNIT_MISSING',
          file,
          line: lineOf(text, legacy.index),
          declared: legacy[1],
          measured: registered,
          message: '§1 count has no unit (registered namespaces vs table rows)',
        });
      } else {
        throw new Error('missing §1 resource-family count anchor: ' + file);
      }
    } else if (Number(section1[1]) !== registered) {
      findings.push({
        code: 'E_NS_COUNT',
        file,
        line: lineOf(text, section1.index),
        declared: section1[1],
        measured: registered,
        message: '§1 registered-namespace count differs from ResourceNamespaces',
      });
    }

    const declared5 = spec.section5Namespaces.exec(section.text);
    if (!declared5) {
      const legacy = spec.legacySection5.exec(section.text);
      if (!legacy) throw new Error('missing §5 namespaces/rows sentence: ' + file);
      findings.push({
        code: 'E_UNIT_MISSING',
        file,
        line: lineOf(text, section.start + legacy.index),
        declared: parseCount(legacy[1]),
        measured: registered,
        message: '§5 count has no unit (registered namespaces vs table rows)',
      });
      continue;
    }
    const declaredNamespaces = Number(declared5[1]);
    const declaredRows = parseCount(declared5[2]);
    const section5Line = lineOf(text, section.start + declared5.index);

    if (declaredNamespaces !== registered) {
      findings.push({
        code: 'E_NS_COUNT',
        file,
        line: section5Line,
        declared: declaredNamespaces,
        measured: registered,
        message: '§5 namespace count differs from ResourceNamespaces',
      });
    }

    const table = countTableBodyRows(section.text, section.start);
    if (declaredRows !== table.rows) {
      findings.push({
        code: 'E_ROW_COUNT',
        file,
        line: section5Line,
        declared: declaredRows,
        measured: table.rows,
        message: '§5 declared rows differ from the first table body',
      });
    }
  }

  return { registered, findings };
}

function main() {
  let result;
  try {
    result = check(parseArgs(process.argv.slice(2)));
  } catch (error) {
    console.error('E_PARSE: ' + error.message);
    process.exit(2);
  }

  console.log('namespaces=' + result.registered);
  if (result.findings.length === 0) {
    console.log('count-claims OK');
    process.exit(0);
  }
  for (const finding of result.findings) {
    const where = path.relative(REPO, finding.file).replaceAll('\\', '/');
    console.error(
      `${where}:${finding.line} 声明=${finding.declared} 实测=${finding.measured} ` +
        `[${finding.code}] ${finding.message}`,
    );
  }
  process.exit(1);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main();
