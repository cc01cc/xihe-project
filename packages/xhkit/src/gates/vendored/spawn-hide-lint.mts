#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/spawn-hide-lint.mjs
// sha256: 765307a735819b232f9196079934b446fbe15862b788eb56345f1e9597cc2492  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 本副本另含 --root 覆写，正文与上游有差异
/**
 * task-890：console 闪现门的固化——「子进程必须抑制新控制台窗口」。
 *
 * 事故背景（task-881 决定性探针，非推断）：从 detached（无控制台）父进程
 * spawn 控制台子系统子进程时，不带窗口抑制 ⇒ Windows 分配新控制台窗口
 * （owner = `OpenConsole`）并抢焦点。同一类缺陷在本仓已第三次出现
 * （task-828 MXC job / task-888 L2 runner / task-890 本轮普查），前两次都是
 * 逐点补，没有任何机制阻止新站点再犯。这个脚本就是那个机制。
 *
 * 判据（三语言各一条，只统计真正绑定到子进程 API 的调用）：
 *   Node   调用点语句窗（含同文件对象字面量 options 变量）必须出现
 *          `windowsHide: true`。缺省即不抑制（Node 24：`!!options.windowsHide`）。
 *   Rust   `Command::new` 站点必须在语句窗或所在 fn/impl 内出现抑制
 *          （`creation_flags` / `CREATE_NO_WINDOW` / `JOB_CREATION_FLAGS` /
 *          `hide_console_window`）。builder 形态（本 item 不 spawn、调用方
 *          抑制）按调用方判定；`#[cfg(test)]` 站点不计。
 *   PS     `Start-Process` 必须带 `-WindowStyle Hidden`（或 `-NoNewWindow`）。
 *          `&` 调用运算符继承当前控制台，不新建窗口，天然不计。
 *
 * 存量棘轮：`spawn-hide-baseline.txt` 逐行 `文件:行号 命令名`，只减不增。
 *   新增站点（当前命中不在基线）⇒ `E_SPAWN_HIDE_NEW` + exit 1。
 *   站点已修但基线未收 ⇒ WARN（提示跑 --write-baseline），不阻断。
 *   结构性失败（非 git 工作树 / 基线缺失或损坏 / 一个文件都没扫到）⇒ exit 2。
 *   「什么也没扫到」不按安全处理。
 *
 * Node 枚举逻辑与 task-881 的 `enumerate-node-spawns.mjs` 同源（注释/字符串
 * 视图分离、别名与 namespace 绑定解析、对象字面量 options 变量回读），Rust
 * 侧与 `enumerate-rust-spawns.mjs` 同源（direct / fn-scope / builder 三级）。
 * 本文件不 import 那两个普查脚本：它们是证据目录里的可执行脚本，import 会
 * 触发其顶层 repo 扫描；这里是同一套判据的固化版本。
 *
 * 用法：
 *   node internal/A03-xihe/scripts/spawn-hide-lint.mjs
 *   node ... --repo <A03-xihe> --baseline <file> --write-baseline
 *   node ... --node-scope <dir> --rust-scope <dir> --ps-scope <dir> --json
 *
 * 退出码：0 = 干净/全在基线内；1 = 有新增站点；2 = 结构性失败。
 */
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_BASELINE = path.resolve(HERE, 'spawn-hide-baseline.txt');
const LF = '\n';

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
const DEFAULT_REPO =
  (process.env.XIHE_A03_ROOT ? path.resolve(process.env.XIHE_A03_ROOT) : null) ??
  RESOLVED_REPO.repo ??
  path.resolve(HERE, '../../../A03-xihe');

const DEFAULT_NODE_SCOPES = [
  'packages/xhkit/src',
  'packages/pkg',
  'packages/xihe-cli',
  'packages/ui',
  'packages/agent',
  'packages/control-plane/src/main/resources',
  'packages/runtime',
  'config',
  // task-1181：devkit-core 此前不在任何 lint 面。只纳入 src —— 它是随 A03 公开的
  // 库代码；test/** 里还有 1 处未隐藏站点（boundary-gate.test.mjs:22），那张卡
  // 的写域不含 test/**，留给后续卡补 flag 后再扩面，不在这里悄悄放宽。
  'packages/devkit-core/src',
];
const DEFAULT_RUST_SCOPES = ['packages/runtime/src', 'packages/control-plane/src'];
const DEFAULT_PS_SCOPES = ['packages/xhkit/src'];

export const RULES = Object.freeze({
  NODE_MISSING_WINDOWS_HIDE: 'node-missing-windowsHide',
  RUST_MISSING_CREATE_NO_WINDOW: 'rust-missing-CREATE_NO_WINDOW',
  PS_MISSING_WINDOW_STYLE_HIDDEN: 'ps-missing-WindowStyle-Hidden',
});

export class GateError extends Error {
  constructor(code, message) {
    super(message);
    this.name = 'GateError';
    this.code = code;
  }
}

// ---------------------------------------------------------------------------
// Node: same binding-resolution rules as enumerate-node-spawns.mjs (task-881).
// ---------------------------------------------------------------------------
const CP_APIS = new Set([
  'spawn',
  'spawnSync',
  'exec',
  'execSync',
  'execFile',
  'execFileSync',
  'fork',
]);

/**
 * 把注释与字符串字面量替换成等长空格（保留换行与偏移），用于调用点匹配。
 * `keepStrings=true` 时保留字符串内容，用来解析 import 源（剥掉字符串会
 * 连同 `"node:child_process"` 一起删掉）。
 */
export function stripNonCode(text, keepStrings = false) {
  let out = '';
  let i = 0;
  const n = text.length;
  while (i < n) {
    const c = text[i];
    const two = text.slice(i, i + 2);
    if (two === '//') {
      const start = i;
      while (i < n && text[i] !== '\n') i += 1;
      out += ' '.repeat(i - start);
      continue;
    }
    if (two === '/*') {
      const start = i;
      i += 2;
      while (i < n && text.slice(i, i + 2) !== '*/') i += 1;
      i += 2;
      out += text.slice(start, i).replace(/[^\n]/g, ' ');
      continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      const quote = c;
      const start = i;
      i += 1;
      while (i < n) {
        if (text[i] === '\\') {
          i += 2;
          continue;
        }
        if (text[i] === quote) {
          i += 1;
          break;
        }
        i += 1;
      }
      if (keepStrings) out += text.slice(start, i);
      else out += text.slice(start, i).replace(/[^\n]/g, ' ');
      continue;
    }
    out += c;
    i += 1;
  }
  return out;
}

export function resolveBindings(code) {
  const direct = new Map();
  const namespaces = new Set();
  let m;

  const namedImport = /import\s*\{([^}]*)\}\s*from\s*["'](?:node:)?child_process["']/g;
  while ((m = namedImport.exec(code))) {
    for (const raw of m[1].split(',')) {
      const parts = raw.trim().split(/\s+as\s+/);
      const orig = (parts[0] || '').trim();
      const local = (parts[1] || parts[0] || '').trim();
      if (CP_APIS.has(orig) && local) direct.set(local, orig);
    }
  }

  const defaultOrNs =
    /import\s+(?:(\*\s+as\s+([A-Za-z0-9_$]+))|([A-Za-z0-9_$]+))\s+from\s+["'](?:node:)?child_process["']/g;
  while ((m = defaultOrNs.exec(code))) {
    const name = m[2] || m[3];
    if (name) namespaces.add(name);
  }

  const destructuredRequire =
    /(?:const|let|var)\s*\{([^}]*)\}\s*=\s*require\(\s*["'](?:node:)?child_process["']\s*\)/g;
  while ((m = destructuredRequire.exec(code))) {
    for (const raw of m[1].split(',')) {
      const parts = raw.trim().split(/\s*:\s*/);
      const orig = (parts[0] || '').trim();
      const local = (parts[1] || parts[0] || '').trim();
      if (CP_APIS.has(orig) && local) direct.set(local, orig);
    }
  }

  const nsRequire =
    /(?:const|let|var)\s+([A-Za-z0-9_$]+)\s*=\s*require\(\s*["'](?:node:)?child_process["']\s*\)/g;
  while ((m = nsRequire.exec(code))) namespaces.add(m[1]);

  return { direct, namespaces };
}

function lineOf(text, idx) {
  let line = 1;
  for (let i = 0; i < idx; i += 1) if (text[i] === '\n') line += 1;
  return line;
}

function callWindow(text, openIdx) {
  let depth = 0;
  for (let i = openIdx; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '(') depth += 1;
    else if (ch === ')') {
      depth -= 1;
      if (depth === 0) return text.slice(openIdx, i + 1);
    }
  }
  return text.slice(openIdx, openIdx + 1200);
}

function roleOf(file) {
  if (/(^|\/)e2e\//.test(file) || /\.spec\.[cm]?[jt]s$/.test(file)) return 'e2e';
  if (/\.(test|mjs\.test)\.[cm]?[jt]s$/.test(file) || /(^|\/)__tests__(\/|$)/.test(file)) return 'test';
  if (/^scripts\//.test(file)) return 'script';
  if (/^packages\/ui\/scripts\//.test(file)) return 'script';
  if (/^packages\/agent\/evaluation\//.test(file)) return 'eval';
  return 'other';
}

function escapeRe(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

/** 扫一个 Node/TS/JS 源文本，返回真实的 child_process 调用站点。 */
export function scanNodeText(file, text) {
  const code = stripNonCode(text, false);
  const noComment = stripNonCode(text, true);
  const { direct, namespaces } = resolveBindings(noComment);
  const rows = [];

  const objectVars = new Map();
  {
    const varRe = /(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*\{/g;
    let vm;
    while ((vm = varRe.exec(code))) {
      const openIdx = vm.index + vm[0].length - 1;
      let depth = 0;
      let end = openIdx;
      for (let j = openIdx; j < code.length; j += 1) {
        if (code[j] === '{') depth += 1;
        else if (code[j] === '}') {
          depth -= 1;
          if (depth === 0) {
            end = j;
            break;
          }
        }
      }
      objectVars.set(vm[1], code.slice(openIdx, end + 1));
    }
  }

  const resolveOptions = (win) => {
    if (/windowsHide\s*:/.test(win)) return { text: win, indirect: false };
    const idents = [...win.matchAll(/,\s*([A-Za-z_$][\w$]*)\s*\)$/g)].map((x) => x[1]);
    for (const name of idents) {
      const lit = objectVars.get(name);
      if (lit) return { text: win + '\n' + lit, indirect: true, via: name };
    }
    return { text: win, indirect: false };
  };

  const directList = [...direct.keys()].filter((n) => /^[A-Za-z_$][\w$]*$/.test(n));
  if (directList.length === 0 && namespaces.size === 0) return rows;
  const names = namespaces.size > 0 ? [...new Set([...directList, ...CP_APIS])] : directList;
  if (names.length === 0) return rows;

  const alt = names.map(escapeRe).join('|');
  const re = new RegExp(`(?:^|[^\\w$.])((?:([A-Za-z0-9_$]+)\\.?)?(${alt}))\\s*\\(`, 'g');
  let m;
  while ((m = re.exec(code))) {
    const nsPrefix = m[2];
    const localName = m[3];
    let api;
    let kind;
    if (nsPrefix) {
      if (!namespaces.has(nsPrefix)) continue;
      api = localName;
      if (!CP_APIS.has(api)) continue;
      kind = `${nsPrefix}.${api}`;
    } else {
      if (!direct.has(localName)) continue;
      api = direct.get(localName);
      const localDef = new RegExp(
        `(?:function\\s+${escapeRe(localName)}\\s*\\(|(?:const|let|var)\\s+${escapeRe(localName)}\\s*=[^=])`,
      ).test(code);
      if (localDef) continue;
      kind = localName;
    }
    const openIdx = m.index + m[0].length - 1;
    const calleeStart = m.index + m[0].indexOf(m[1]);
    const win = callWindow(code, openIdx);
    const resolved = resolveOptions(win);
    const hide = /windowsHide\s*:\s*(true|false)/.exec(resolved.text);
    rows.push({
      file,
      // m[0] includes the one-char lookbehind; line from the callee itself.
      line: lineOf(code, calleeStart),
      role: roleOf(file),
      api,
      callee: kind,
      windowsHide: hide ? hide[1] : '-',
      optionsVia: resolved.indirect ? `var:${resolved.via}` : 'inline',
    });
  }
  return rows;
}

// ---------------------------------------------------------------------------
// Rust: same three-level suppression classification as enumerate-rust-spawns.mjs.
// ---------------------------------------------------------------------------
const RUST_SUPPRESSION_PATTERNS = [
  { re: /hide_console_window\s*\(/, via: 'hide_console_window()' },
  { re: /creation_flags\s*\(/, via: 'creation_flags()' },
  { re: /CREATE_NO_WINDOW/, via: 'CREATE_NO_WINDOW' },
  { re: /JOB_CREATION_FLAGS/, via: 'JOB_CREATION_FLAGS' },
];
const RUST_EXECUTE_RE = /\.(spawn|spawn_blocking|status|output|wait|wait_with_output|kill_with)\s*\(/;

function rustBlockRange(lines, startIdx) {
  let depth = 0;
  for (let j = startIdx; j < lines.length; j += 1) {
    const stripped = lines[j].replace(/\/\/[^\n]*/g, '').replace(/"(?:[^"\\]|\\.)*"/g, "''");
    for (const ch of stripped) {
      if (ch === '{') depth += 1;
      else if (ch === '}') depth -= 1;
    }
    if (j > startIdx && depth <= 0) return [startIdx + 1, j + 1];
  }
  return [startIdx + 1, lines.length];
}

function rustTestModules(lines) {
  const ranges = [];
  for (let i = 0; i < lines.length; i += 1) {
    const m = /^\s*(pub )?mod ([A-Za-z_0-9]+)\s*\{/.exec(lines[i]);
    if (!m) continue;
    const name = m[2];
    if (!(name === 'tests' || name.endsWith('_tests') || name.endsWith('_test') || name === 'test_utils')) {
      continue;
    }
    let gated = false;
    for (let k = i - 1; k >= Math.max(0, i - 5); k -= 1) {
      if (lines[k].trim() === '') continue;
      if (/#\[cfg\(test\)\]/.test(lines[k])) gated = true;
      break;
    }
    if (gated) ranges.push(rustBlockRange(lines, i));
  }
  return ranges;
}

function rustEnclosingItem(lines, line) {
  let best = null;
  for (let i = 0; i < lines.length; i += 1) {
    const m = /^\s*(?:#\[[^\]]*\]\s*)?(pub(?:\([^)]*\))? )?(?:const )?(?:async )?fn ([A-Za-z_0-9]+)|(^\s*(?:pub(?:\([^)]*\))? )?(?:async )?impl\b)/.exec(lines[i]);
    if (!m) continue;
    const name = m[2] || 'impl';
    const [a, b] = rustBlockRange(lines, i);
    if (line >= a && line <= b) {
      if (!best || a >= best.start) best = { name, start: a, end: b };
    }
  }
  return best;
}

function rustProgramOf(text) {
  const m = /Command::new\(\s*([^)]+?)\s*\)/.exec(text);
  if (!m) return '?';
  let p = m[1].trim();
  if (p.startsWith('&')) p = p.slice(1);
  if (p.startsWith('self.')) p = p.slice(5);
  return p;
}

/** 扫一个 Rust 源文本，返回 `Command::new` 站点及抑制分类。 */
export function scanRustText(file, text) {
  const lines = text.split(/\r?\n/);
  const mods = rustTestModules(lines);
  const rows = [];
  for (let idx0 = 0; idx0 < lines.length; idx0 += 1) {
    if (!/Command::new/.test(lines[idx0])) continue;
    const line = idx0 + 1;
    const inTest = mods.some(([a, b]) => line >= a && line <= b);
    const window = lines.slice(idx0, idx0 + 15).join('\n');
    const item = rustEnclosingItem(lines, line);
    const itemText = item ? lines.slice(item.start - 1, item.end).join('\n') : '';
    const hit = (text0) => RUST_SUPPRESSION_PATTERNS.find((p) => p.re.test(text0));
    const direct = hit(window);
    const inFn = !direct && itemText ? hit(itemText) : undefined;
    const suppression = direct ? 'direct' : inFn ? 'fn-scope' : 'none';
    const executes = RUST_EXECUTE_RE.test(window) || RUST_EXECUTE_RE.test(itemText);
    let final = suppression;
    if (suppression === 'none' && !executes) {
      const builderName = item && item.name !== 'impl' ? item.name : '';
      if (builderName) {
        const callRe = new RegExp(`${builderName}\\s*\\(`);
        const callers = [];
        for (let i = 0; i < lines.length; i += 1) {
          if (i + 1 === line) continue;
          if (!callRe.test(lines[i])) continue;
          const around = lines.slice(Math.max(0, i - 6), i + 60).join('\n');
          if (hit(around)) callers.push(i + 1);
        }
        final = callers.length ? `builder(flag-at:${callers.join('/')})` : 'builder(no-flag-caller)';
      } else {
        final = 'builder(unknown-caller)';
      }
    }
    rows.push({
      file,
      line,
      program: rustProgramOf(lines[idx0]),
      item: item ? item.name : '?',
      inTest,
      suppression: final,
    });
  }
  return rows;
}

function rustFinding(row) {
  if (row.inTest) return false;
  return row.suppression === 'none' || row.suppression.startsWith('builder(no-flag');
}

// ---------------------------------------------------------------------------
// PowerShell: only `Start-Process` allocates a window; `&` inherits the console.
// ---------------------------------------------------------------------------
export function scanPsText(file, text) {
  const lines = text.split(/\r?\n/);
  const rows = [];
  for (let idx0 = 0; idx0 < lines.length; idx0 += 1) {
    if (!/\bStart-Process\b/i.test(lines[idx0])) continue;
    // Only backtick continuations belong to this statement; scanning a fixed
    // window would borrow `-WindowStyle Hidden` from the next Start-Process.
    let end = idx0;
    while (end < lines.length - 1 && /`\s*$/.test(lines[end])) end += 1;
    const window = lines.slice(idx0, end + 1).join('\n');
    const hidden = /-WindowStyle\s+Hidden/i.test(window) || /-NoNewWindow\b/i.test(window);
    rows.push({ file, line: idx0 + 1, command: 'Start-Process', hidden });
  }
  return rows;
}

// ---------------------------------------------------------------------------
// CLI plumbing
// ---------------------------------------------------------------------------
function gitList(repo, scopes, pattern) {
  if (!fs.existsSync(repo)) throw new GateError('E_REPO_MISSING', 'repo 不存在：' + repo);
  const inside = spawnSync('git', ['-C', repo, 'rev-parse', '--is-inside-work-tree'], {
    encoding: 'utf8',
    timeout: 20000,
    windowsHide: true,
  });
  if (inside.error || inside.status !== 0 || inside.stdout.trim() !== 'true') {
    throw new GateError('E_NOT_A_GIT_TREE', '扫描根不在 git 工作树内：' + repo + '（unknown 不按安全处理）');
  }
  const result = spawnSync('git', ['-C', repo, 'grep', '--untracked', '-l', '-E', pattern, '--', ...scopes], {
    encoding: 'utf8',
    timeout: 60000,
    maxBuffer: 64 * 1024 * 1024,
    windowsHide: true,
  });
  if (result.error) throw new GateError('E_GIT_FAILED', 'git grep 失败：' + result.error.message);
  if (result.status === 1) return [];
  if (result.status !== 0) {
    throw new GateError('E_GIT_FAILED', 'git grep exit ' + result.status + '：' + (result.stderr || '').trim());
  }
  return result.stdout
    .split(/\r?\n/)
    .filter(Boolean)
    .filter((f) => fs.existsSync(path.join(repo, f)));
}

function collectNode(repo, scopes) {
  // `.mts` is a legal module source (task-1251): a rename must not drop the file
  // out of the scan face, otherwise devkit-core silently disappears from the gate.
  const files = gitList(repo, scopes, 'child_process').filter(
    (f) => /\.(mjs|mts|cjs|js|ts)$/.test(f) && !f.endsWith('.d.mts'),
  );
  const rows = [];
  for (const file of files) {
    rows.push(...scanNodeText(file, fs.readFileSync(path.join(repo, file), 'utf8')));
  }
  return { files: files.length, findings: rows.filter((r) => r.windowsHide !== 'true') };
}

function collectRust(repo, scopes) {
  const files = gitList(repo, scopes, 'Command::new').filter((f) => f.endsWith('.rs'));
  const rows = [];
  for (const file of files) {
    rows.push(...scanRustText(file, fs.readFileSync(path.join(repo, file), 'utf8')));
  }
  return { files: files.length, findings: rows.filter(rustFinding) };
}

function collectPs(repo, scopes) {
  const files = gitList(repo, scopes, 'Start-Process').filter((f) => /\.(ps1|psm1)$/i.test(f));
  const rows = [];
  for (const file of files) {
    rows.push(...scanPsText(file, fs.readFileSync(path.join(repo, file), 'utf8')));
  }
  return { files: files.length, findings: rows.filter((r) => !r.hidden) };
}

function keyOf(entry) {
  return `${entry.file}:${entry.line} ${entry.command}`;
}

export function loadBaseline(file) {
  if (!fs.existsSync(file)) {
    throw new GateError('E_NO_BASELINE', '基线不存在：' + file + '（先跑 --write-baseline 并 review 差异）');
  }
  const entries = new Set();
  const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
  for (const raw of lines) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    if (!/^\S+:\d+ \S+/.test(line)) {
      throw new GateError('E_BAD_BASELINE', file + ' 行格式非法（应为 `文件:行号 命令名`）：' + line);
    }
    entries.add(line);
  }
  return entries;
}

function renderBaseline(entries) {
  const sorted = [...entries].sort((a, b) => {
    const [af, al] = a.split(' ')[0].split(':');
    const [bf, bl] = b.split(' ')[0].split(':');
    if (af !== bf) return af.localeCompare(bf);
    return Number(al) - Number(bl);
  });
  return [
    '# task-890 spawn-hide ratchet baseline (grandfather, decrease only).',
    '# Format: <file>:<line> <command> — one real child-process site per line.',
    '# Regenerate after fixing sites: node packages/xhkit/src/gates/vendored/spawn-hide-lint.mts --write-baseline',
    ...sorted,
    '',
  ].join(LF);
}

export function parseArgs(argv) {
  const options = {
    repo: DEFAULT_REPO,
    baseline: DEFAULT_BASELINE,
    nodeScopes: [],
    rustScopes: [],
    psScopes: [],
    writeBaseline: false,
    json: false,
    help: false,
  };
  const pushScope = (target, value) => {
    if (!value) throw new GateError('E_BAD_ARGS', '--' + target + ' 需要目录');
    options[target].push(value);
  };
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === '--root') options.repo = path.resolve(argv[++index] ?? '');
    else if (arg === '--repo') options.repo = path.resolve(argv[++index] ?? '');
    else if (arg === '--baseline') options.baseline = path.resolve(argv[++index] ?? '');
    else if (arg === '--node-scope') pushScope('nodeScopes', argv[++index]);
    else if (arg === '--rust-scope') pushScope('rustScopes', argv[++index]);
    else if (arg === '--ps-scope') pushScope('psScopes', argv[++index]);
    else if (arg === '--write-baseline') options.writeBaseline = true;
    else if (arg === '--json') options.json = true;
    else if (arg === '--help' || arg === '-h') options.help = true;
    else throw new GateError('E_BAD_ARGS', '未知参数：' + arg);
  }
  if (options.nodeScopes.length === 0) options.nodeScopes = DEFAULT_NODE_SCOPES;
  if (options.rustScopes.length === 0) options.rustScopes = DEFAULT_RUST_SCOPES;
  if (options.psScopes.length === 0) options.psScopes = DEFAULT_PS_SCOPES;
  return options;
}

export function main(argv) {
  const options = parseArgs(argv);
  if (options.help) {
    console.log('usage: node packages/xhkit/src/gates/vendored/spawn-hide-lint.mts');
    console.log('       [--repo <A03-xihe>] [--baseline <file>] [--write-baseline] [--json]');
    console.log('       [--node-scope <dir>]... [--rust-scope <dir>]... [--ps-scope <dir>]...');
    return 0;
  }

  const node = collectNode(options.repo, options.nodeScopes);
  const rust = collectRust(options.repo, options.rustScopes);
  const ps = collectPs(options.repo, options.psScopes);

  // Materialise each finding with its language tag + baseline key.
  const findings = [
    ...node.findings.map((r) => ({
      rule: RULES.NODE_MISSING_WINDOWS_HIDE,
      file: r.file,
      line: r.line,
      command: r.api,
      detail: `role=${r.role} callee=${r.callee} options=${r.optionsVia}`,
    })),
    ...rust.findings.map((r) => ({
      rule: RULES.RUST_MISSING_CREATE_NO_WINDOW,
      file: r.file,
      line: r.line,
      command: r.program,
      detail: `item=${r.item} suppression=${r.suppression}`,
    })),
    ...ps.findings.map((r) => ({
      rule: RULES.PS_MISSING_WINDOW_STYLE_HIDDEN,
      file: r.file,
      line: r.line,
      command: r.command,
      detail: 'missing -WindowStyle Hidden',
    })),
  ];
  findings.sort((a, b) => (keyOf(a) < keyOf(b) ? -1 : keyOf(a) > keyOf(b) ? 1 : 0));

  const scanned = {
    nodeFiles: node.files,
    rustFiles: rust.files,
    psFiles: ps.files,
    total: node.files + rust.files + ps.files,
  };
  if (scanned.total === 0) {
    throw new GateError(
      'E_NO_SOURCE_FILES',
      '一个可扫描文件都没有（scopes: node=' + options.nodeScopes.join(',') +
        ' rust=' + options.rustScopes.join(',') + ' ps=' + options.psScopes.join(',') +
        '）——「什么也没扫到」不是安全',
    );
  }

  if (options.writeBaseline) {
    const content = renderBaseline(new Set(findings.map(keyOf)));
    fs.writeFileSync(options.baseline, content, 'utf8');
    if (options.json) {
      console.log(JSON.stringify({ ok: true, mode: 'write-baseline', path: options.baseline, total: findings.length, scanned }));
    } else {
      console.log('[spawn-hide-lint] wrote baseline: total=' + findings.length + ' -> ' + options.baseline);
    }
    return 0;
  }

  const baseline = loadBaseline(options.baseline);
  const current = new Set(findings.map(keyOf));
  const added = findings.filter((f) => !baseline.has(keyOf(f)));
  const stale = [...baseline].filter((key) => !current.has(key));
  const ok = added.length === 0;

  const summary =
    'scanned(node/rust/ps)=' + node.files + '/' + rust.files + '/' + ps.files +
    ' findings=' + findings.length +
    ' baseline=' + baseline.size +
    ' new=' + added.length +
    ' stale=' + stale.length;

  if (options.json) {
    console.log(JSON.stringify({ ok, mode: 'check', scanned, findings, added, stale }, null, 2));
  } else {
    console.log('[spawn-hide-lint] ' + summary);
    for (const hit of added) {
      console.log('  NEW   ' + keyOf(hit) + '  [' + hit.rule + '] ' + hit.detail);
    }
    for (const key of stale) {
      console.log('  STALE ' + key + '（已修复，跑 --write-baseline 收紧基线）');
    }
    if (!ok) {
      console.log(
        '[spawn-hide-lint] FAIL E_SPAWN_HIDE_NEW 未登记的子进程站点。' +
          'Node 补 `windowsHide: true`；Rust 补 `creation_flags(CREATE_NO_WINDOW)`；' +
          'PowerShell 补 `-WindowStyle Hidden`。不要靠调高基线放行。',
      );
    }
  }
  return ok ? 0 : 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url))) {
  try {
    process.exitCode = main(process.argv.slice(2));
  } catch (error) {
    if (error instanceof GateError) {
      console.error('[spawn-hide-lint] ' + error.code + ': ' + error.message);
    } else {
      console.error('[spawn-hide-lint] E_UNEXPECTED: ' + (error?.stack ?? error));
    }
    process.exitCode = 2;
  }
}
