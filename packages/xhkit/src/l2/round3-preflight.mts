#!/usr/bin/env node
/**
 * L2 归档门 · 靶 SHA 发放前预检（一条命令替代"人肉记得跑 6 条门"）。
 *
 * 为什么存在（2026-11-05 事故）：Lead 合并 M5-C 后把 SHA 当靶发给 lane-e2e，round1 跑掉 13 分钟
 * 才发现 `check-event-keys --enforce` RED 1 —— 靶无效、整轮作废。机械门是秒级的，属于"便宜且必须早跑"。
 * 见 `.local/evidence/l2-archive-gate-2026-11-05.md` §12。
 *
 * 设计约束：
 *   - **零写操作**：只跑 git 读命令 / 只读校验脚本 / docker ps / netstat；不 commit、不 mvn、不重启栈。
 *   - 逐项打印 `[i/7] 名称 ... PASS/FAIL(原因)`，末尾 `PREFLIGHT OK <sha>` 或 `PREFLIGHT FAIL <原因清单>`。
 *   - `--json` 输出结构化结果（给 CI / 自动派活用）；失败退出码 1，用法错误 2。
 *
 * USAGE
 *   xhkit l2 round3-preflight --expect-sha <sha> [--root <repo>] [--target-root <dir>] [--json]
 *   xhkit l2 round3-preflight --expect-sha <sha> --snapshot-root <clean-checkout> [...]
 *   xhkit l2 round3-preflight --expect-sha <sha> --baseline-file <dirty-baseline.json> [...]
 *
 *   --expect-sha <sha>   必填。期望的靶 SHA（接受完整 40 位或短前缀，如 9726ef82）。
 *   --root <repo>        仓库根，默认取当前目录的 `git rev-parse --show-toplevel`。
 *   --target-root <dir>  L2 隔离构建根的建议值（仅打印提示），默认 H:/zeotmp。
 *   --json               机器可读输出（stdout 只有一个 JSON 对象）。
 *   --snapshot-root <dir> 已冻结的干净隔离检出。提供时 target-sha/clean-tree 都在该
 *                        checkout 上判定，而不是被其它 lane 正在编辑的主树。
 *   --snapshot-head <sha> 无 .git 的归档快照（例如 `git archive HEAD | tar -x`）必须显式
 *                        声明它来自哪个 commit；不能借主树 HEAD 作证。
 *   --baseline-file <f>  显式 dirty baseline（JSON: {head, entries[]}）。只在无干净
 *                        快照时使用；逐行精确匹配当前 `git status --short
 *                        --untracked-files=all`，少一行/多一行/改一行都失败。
 *
 * 7 项检查
 *   1 target-sha       HEAD == --expect-sha（在选定 root 上）
 *   2 clean-tree       默认要求 `git status --short --untracked-files=all` 为空；
 *                      `--snapshot-root` 仍必须干净；`--baseline-file` 只放行
 *                      名单内逐行一致的既有 WIP（并单独记录 baseline 身份）
 *   3 event-keys       `node packages/xhkit/src/gates/check-event-keys.mts --enforce` 解析 RED 计数 == 0（不看 exit code：YELLOW 时 exit 仍可能 0）
 *   4 openapi          `xhkit gate run check:openapi` 输出含 "OpenAPI contract passed"
 *   5 ports-parity     `xhkit gate run check:ports` 输出含 "OK (no drift)"
 *   6 e2e-clean        docker 容器名含 e2e 的计数 == 0，且端口段 27000–28511 无 listener（27339 为 Windows 保留段，豁免）
 *   7 cache-isolation  仅提示：主检出 target/ 是否在 HEAD 之后被写过 + 建议 --target-root（不阻断）
 */
import { spawnSync } from 'node:child_process';
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, resolve } from 'node:path';

const argv = process.argv.slice(2);
const flag = (name, fallback = null) => {
  const index = argv.indexOf(`--${name}`);
  return index >= 0 && index + 1 < argv.length ? argv[index + 1] : fallback;
};
const has = (name) => argv.includes(`--${name}`);

const EXPECT_SHA = flag('expect-sha');
const JSON_MODE = has('json');
const TARGET_ROOT_HINT = flag('target-root', 'H:/zeotmp');
const SNAPSHOT_ROOT = flag('snapshot-root');
const SNAPSHOT_HEAD = flag('snapshot-head');
const BASELINE_FILE = flag('baseline-file');
const RESERVED_PORTS = new Set([27339]); // netsh excludedportrange 实测占用（PID 4）
// 2026-11-06 口径修正（Lead 裁定）：host E2E 的端口由 `27000 + hash(runId) % 1500` 派生，**永远落在
// 27000–28511 段内**，所以"该段必须为空"不可能成立。默认把 e2e 占用降为 **WARN**（列出占用 project 与
// 端口段）；只有当本次**自己要起 host E2E** 时才用 `--require-e2e-free` 升为阻断项。
const REQUIRE_E2E_FREE = has('require-e2e-free');
const E2E_PORT_MIN = 27000;
const E2E_PORT_MAX = 28511;

if (!EXPECT_SHA) {
  console.error('usage: xhkit l2 round3-preflight --expect-sha <sha> [--root <repo>] [--snapshot-root <dir> | --baseline-file <file>] [--target-root <dir>] [--json]');
  process.exit(2);
}

const ROOT = resolve(SNAPSHOT_ROOT ?? flag('root') ?? gitToplevel());
// 归档快照没有 .git 时，至少要求预期的 A03 顶层目录（与旧 `--root packages` 的
// 误指向区分开）；只靠 README 的空目录不能冒充 A03。
if (
  !existsSync(join(ROOT, '.git')) &&
  (!existsSync(join(ROOT, 'packages')) || !existsSync(join(ROOT, 'mise.toml')))
) {
  console.error(`round3-preflight: --root does not look like the repo: ${ROOT}`);
  process.exit(2);
}
// `git archive` 的快照没有 .git，无法证明自身 HEAD；此时必须由操作员给出
// --snapshot-head，不能拿主树的 HEAD 替它作证。

if (SNAPSHOT_HEAD && !SNAPSHOT_ROOT) {
  console.error('round3-preflight: --snapshot-head requires --snapshot-root');
  process.exit(2);
}

if (SNAPSHOT_ROOT && BASELINE_FILE) {
  console.error('round3-preflight: --snapshot-root and --baseline-file are mutually exclusive');
  process.exit(2);
}

function gitToplevel() {
  const res = spawnSync('git', ['rev-parse', '--show-toplevel'], { encoding: 'utf8', windowsHide: true });
  if (res.status === 0) return res.stdout.trim();
  return process.cwd();
}

function run(command, { cwd = ROOT, env = process.env, timeout = 120_000 } = {}) {
  const shell = process.platform === 'win32' ? (process.env.ComSpec || 'cmd.exe') : 'sh';
  const res = spawnSync(shell, ['/c', command], {
    cwd,
    env,
    encoding: 'utf8',
    windowsHide: true,
    timeout,
    maxBuffer: 64 * 1024 * 1024,
  });
  const out = `${res.stdout ?? ''}${res.stderr ?? ''}`;
  return { code: res.status ?? -1, out, timedOut: res.error?.code === 'ETIMEDOUT' };
}

// git 走 execFileSync（不经 shell）：`cmd /c git -C "H:\a\b"` 会把引号原样传下去，Windows 上炸成
// `cannot change to '"H:\a\b"'`（本脚本首轮自测就踩到了）。
function runGit(args, { timeout = 30_000 } = {}) {
  const res = spawnSync('git', ['-C', ROOT, ...args], { encoding: 'utf8', timeout, windowsHide: true, maxBuffer: 32 * 1024 * 1024 });
  const out = `${res.stdout ?? ''}${res.stderr ?? ''}`;
  return { code: res.status ?? -1, out };
}

const checks = [];
function record(id, name, ok, detail, { blocking = true } = {}) {
  checks.push({ id, name, ok, detail, blocking });
  return ok;
}

/* ------------------------------- 1. target sha ------------------------------- */
{
  let head;
  let detail;
  let ok;
  if (SNAPSHOT_ROOT && !existsSync(join(ROOT, '.git'))) {
    // 无 .git 的归档快照不能自证 HEAD，只能核对操作员声明的 --snapshot-head。
    head = (SNAPSHOT_HEAD ?? '').trim();
    ok = /^[0-9a-f]{7,40}$/iu.test(head) && (head === EXPECT_SHA || head.startsWith(EXPECT_SHA) || EXPECT_SHA.startsWith(head));
    detail = ok
      ? `snapshot-head=${head.slice(0, 12)}`
      : `snapshot 无 .git，需 --snapshot-head（收到 ${head || '(空)'}）!= expect=${EXPECT_SHA}`;
  } else {
    const res = runGit(['rev-parse', 'HEAD']);
    head = res.out.trim().split(/\s+/u).pop() ?? '';
    ok = res.code === 0 && (head === EXPECT_SHA || head.startsWith(EXPECT_SHA) || EXPECT_SHA.startsWith(head));
    detail = ok ? `HEAD=${head.slice(0, 12)}` : `HEAD=${head.slice(0, 12)} != expect=${EXPECT_SHA}`;
  }
  record('target-sha', 'target-sha', ok, detail);
}

/* ------------------------------- 2. clean tree ------------------------------- */
{
  const hasGit = existsSync(join(ROOT, '.git'));
  const res = hasGit
    ? runGit(['status', '--short', '--untracked-files=all'])
    : { code: 0, out: '' };
  const lines = res.out.split('\n').map((line) => line.trim()).filter(Boolean);
  if (res.code !== 0) {
    record('clean-tree', 'clean-tree', false, `git status 不可用（exit=${res.code}）`);
  } else if (!hasGit) {
    // 归档快照没有 .git，无法运行 git status；只在其 HEAD 已由 --snapshot-head 对齐时放行。
    const declaredOk = /^[0-9a-f]{7,40}$/iu.test((SNAPSHOT_HEAD ?? '').trim());
    record(
      'clean-tree',
      'clean-tree',
      declaredOk && lines.length === 0,
      declaredOk
        ? `immutable snapshot (no .git): ${ROOT}`
        : `snapshot 无 .git 且未声明 --snapshot-head ⇒ 无法证明冻结`,
    );
  } else if (SNAPSHOT_ROOT) {
    record(
      'clean-tree',
      'clean-tree',
      lines.length === 0,
      lines.length === 0
        ? `snapshot working tree clean (${ROOT})`
        : `SNAPSHOT DIRTY ${lines.length} entr${lines.length === 1 ? 'y' : 'ies'}: ${lines.slice(0, 4).join(' | ')}`,
    );
  } else if (BASELINE_FILE) {
    let baseline;
    try {
      baseline = JSON.parse(readFileSync(resolve(BASELINE_FILE), 'utf8'));
    } catch (error) {
      record('clean-tree', 'clean-tree', false, `baseline 读取失败：${error instanceof Error ? error.message : String(error)}`);
      baseline = null;
    }
    if (baseline) {
      const problems = [];
      const baselineHead = typeof baseline.head === 'string' ? baseline.head.trim() : '';
      if (!/^[0-9a-f]{7,40}$/iu.test(baselineHead)) {
        problems.push('baseline 缺 head（或格式非法）');
      } else {
        const head = runGit(['rev-parse', 'HEAD']).out.trim();
        if (!head.startsWith(baselineHead)) {
          problems.push(`baseline head=${baselineHead.slice(0, 12)} != HEAD=${head.slice(0, 12)}`);
        }
      }
      const expected = Array.isArray(baseline.entries)
        ? baseline.entries.map((entry) => String(entry).trim()).filter(Boolean)
        : null;
      if (expected === null) {
        problems.push('baseline 缺 entries[]');
      } else {
        // 只去掉行首尾空白，不在路径内部折叠空格：baseline 是逐行精确比对，
        // 路径里的连续空格也属于身份的一部分。
        const actual = lines.map((line) => line.trim());
        const normalizedExpected = expected.map((entry) => entry.trim());
        const missing = normalizedExpected.filter((entry) => !actual.includes(entry));
        const extra = actual.filter((line) => !normalizedExpected.includes(line));
        if (missing.length) problems.push(`baseline 中 ${missing.length} 行已消失：${missing.slice(0, 3).join(' | ')}`);
        if (extra.length) problems.push(`出现 ${extra.length} 行未登记 WIP：${extra.slice(0, 3).join(' | ')}`);
      }
      record(
        'clean-tree',
        'clean-tree',
        problems.length === 0,
        problems.length === 0
          ? `dirty baseline matched exactly (${expected.length} entries, head=${baselineHead.slice(0, 12)})`
          : `DIRTY（未通过显式 baseline）：${problems.join('; ')}`,
      );
    }
  } else {
    const ok = lines.length === 0;
    record('clean-tree', 'clean-tree', ok, ok ? 'working tree clean' : `DIRTY ${lines.length} entr${lines.length === 1 ? 'y' : 'ies'}: ${lines.slice(0, 4).join(' | ')}`);
  }
}

/* ------------------------------- 3. event keys ------------------------------- */
{
  const res = run('node packages/xhkit/src/gates/check-event-keys.mts --enforce', {
    cwd: ROOT,
    env: { ...process.env, XIHE_A03_ROOT: ROOT },
    timeout: 120_000,
  });
  const redMatch = /^RED\s+(\d+)/mu.exec(res.out);
  const red = redMatch ? Number(redMatch[1]) : null;
  const ok = red === 0;
  let detail;
  if (red === null) detail = `无法解析 RED 计数（exit=${res.code}）—— 视为失败`;
  else if (ok && res.code !== 0) detail = `RED 0，但 exit=${res.code}（YELLOW 非零，不阻断）`;
  else detail = `RED ${red}（exit=${res.code}）`;
  record('event-keys', 'event-keys', ok, detail);
}

/* --------------------------------- 4. openapi -------------------------------- */
{
  const res = run('node packages/xhkit/src/cli.mts gate run check:openapi', {
    cwd: ROOT,
    timeout: 180_000,
  });
  const ok = res.code === 0 && res.out.includes('OpenAPI contract passed');
  const line = res.out.split('\n').find((item) => item.includes('OpenAPI contract passed'))?.trim();
  record('openapi', 'openapi', ok, ok ? line ?? 'OpenAPI contract passed' : `未看到 "OpenAPI contract passed"（exit=${res.code}）`);
}

/* ------------------------------- 5. ports parity ----------------------------- */
{
  const res = run('node packages/xhkit/src/cli.mts gate run check:ports', {
    cwd: ROOT,
    timeout: 180_000,
  });
  const ok = res.code === 0 && res.out.includes('OK (no drift)');
  const line = res.out.split('\n').find((item) => item.includes('OK (no drift)'))?.trim();
  record('ports-parity', 'ports-parity', ok, ok ? line ?? 'OK (no drift)' : `未看到 "OK (no drift)"（exit=${res.code}）`);
}

/* --------------------------------- 6. e2e clean ------------------------------ */
{
  const problems = [];
  const docker = run('docker ps -a --format "{{.Names}}"', { timeout: 30_000 });
  if (docker.code !== 0) {
    problems.push(`docker ps 不可用（exit=${docker.code}）`);
  } else {
    const e2eContainers = docker.out.split('\n').map((line) => line.trim()).filter((name) => /e2e/iu.test(name));
    if (e2eContainers.length > 0) problems.push(`${e2eContainers.length} 个 e2e 容器：${e2eContainers.slice(0, 3).join(', ')}`);
  }
  const portScan = process.platform === 'win32'
    ? run('netstat -ano -p tcp', { timeout: 30_000 })
    : run('ss -ltn', { timeout: 30_000 });
  if (portScan.code !== 0) {
    problems.push(`端口扫描不可用（${process.platform === 'win32' ? 'netstat' : 'ss'} exit=${portScan.code}）`);
  } else {
    const taken = [];
    for (const line of portScan.out.split('\n')) {
      const listen = process.platform === 'win32' ? /LISTENING/u.test(line) : /\bLISTEN\b/u.test(line);
      if (!listen) continue;
      const ports = [...line.matchAll(/:(\d{2,5})\b/gu)].map((match) => Number(match[1]));
      for (const port of ports) {
        if (port >= E2E_PORT_MIN && port <= E2E_PORT_MAX && !RESERVED_PORTS.has(port)) taken.push(port);
      }
    }
    const unique = [...new Set(taken)].sort((a, b) => a - b);
    if (unique.length > 0) problems.push(`e2e 端口段被占：${unique.join(', ')}`);
  }
  const detail = problems.length === 0
    ? `docker e2e=0，端口段 ${E2E_PORT_MIN}-${E2E_PORT_MAX} 干净`
    : `${REQUIRE_E2E_FREE ? 'FAIL(--require-e2e-free)' : 'WARN(不影响 CP shard；只有自己要起 host E2E 时才需换 runId)'}: ${problems.join('; ')}`;
  record('e2e-clean', 'e2e-clean', problems.length === 0, detail, { blocking: REQUIRE_E2E_FREE });
}

/* ----------------------------- 7. cache isolation ---------------------------- */
{
  const hints = [
    `建议 --target-root ${TARGET_ROOT_HINT}（L2 runner 会自建 l2-<tag>-<shard>）`,
  ];
  const headTime = (() => {
    const res = runGit(['log', '-1', '--format=%ct']);
    const seconds = Number(res.out.trim());
    return Number.isFinite(seconds) ? seconds * 1000 : null;
  })();
  const targetDirs = ['packages/control-plane/target', 'target'].map((rel) => join(ROOT, rel)).filter((dir) => existsSync(dir));
  const targetRoot = SNAPSHOT_ROOT ?? ROOT;
  if (headTime !== null && targetDirs.length > 0) {
    for (const dir of targetDirs) {
      try {
        const newest = Math.max(...readdirSync(dir).map((entry) => statSync(join(dir, entry)).mtimeMs));
        if (newest > headTime + 60_000) {
          hints.push(`⚠ ${dir.replace(targetRoot, '.').replaceAll('\\', '/')} 在 HEAD 之后被写过（mtime 新于 commit）⇒ 该目录不可用于验证，L2 必须用 --target-root`);
        }
      } catch {
        // 读不到就忽略：这是提示项，不是门
      }
    }
  } else if (targetDirs.length === 0) {
    hints.push(`${SNAPSHOT_ROOT ? '快照' : '主检出'} target/ 不存在（干净）`);
  }
  record('cache-isolation', 'cache-isolation', true, hints.join('; '), { blocking: false });
}

/* ---------------------------------- 输出 ---------------------------------- */
const blockingFailures = checks.filter((check) => check.blocking && !check.ok);
const ok = blockingFailures.length === 0;

if (JSON_MODE) {
  console.log(JSON.stringify({
    ok,
    expectSha: EXPECT_SHA,
    root: ROOT,
    mode: SNAPSHOT_ROOT ? 'snapshot' : BASELINE_FILE ? 'dirty-baseline' : 'main-tree',
    snapshotRoot: SNAPSHOT_ROOT ?? null,
    snapshotHead: SNAPSHOT_HEAD ?? null,
    baselineFile: BASELINE_FILE ? resolve(BASELINE_FILE) : null,
    targetRootHint: TARGET_ROOT_HINT,
    generatedAt: new Date().toISOString(),
    checks,
    failures: blockingFailures.map((check) => `${check.name}: ${check.detail}`),
  }, null, 2));
} else {
  const width = Math.max(...checks.map((check) => check.name.length));
  checks.forEach((check, index) => {
    const status = check.ok ? 'PASS' : check.blocking ? 'FAIL' : 'INFO';
    console.log(`[${index + 1}/${checks.length}] ${check.name.padEnd(width)} ... ${status}  ${check.detail}`);
  });
  console.log('');
  if (ok) {
    console.log(`PREFLIGHT OK ${EXPECT_SHA}`);
  } else {
    console.log(`PREFLIGHT FAIL ${blockingFailures.map((check) => `${check.name}(${check.detail})`).join('; ')}`);
  }
}

process.exit(ok ? 0 : 1);
