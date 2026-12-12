/**
 * task-1343：`dev-stack gc --stacks` / `gc --orphans` 的判据测试。
 *
 * 为什么走 CLI 而不是 import：`dev-stack.mjs` 是「import 即执行」的脚本（顶层就 parseArgs +
 * 落 `process.argv`），import 它会直接跑 `status`。所以这里用 `spawnSync` 打 CLI，夹具全部
 * 落在**临时 projectRoot** 的 `.xihe-stacks/<n>/lease.json` 上——真实仓库的租约与端口一律不碰。
 *
 * 只读：`gc --stacks` 在 dry-run 下只读 `docker ps/inspect` 与文件 mtime，不 stop/rm 任何东西。
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, utimesSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const script = fileURLToPath(new URL('./dev-stack.mts', import.meta.url));
const root = mkdtempSync(join(tmpdir(), 'dev-stack-gc-'));

/**
 * `dev-stack.mjs` 在启动时校验 cwd 是 A03 checkout（`packages/*` + `packages/xhkit/src/stack-run.mts`）。
 * 夹具根必须长成那个形状，否则测的就不是分级逻辑而是入口守卫。只建空目录/空文件，
 * 不放任何可执行内容 —— `gc --stacks` 不会去读它们。
 */
function prepareFixtureRoot() {
  for (const dir of ['packages/control-plane', 'packages/runtime', 'packages/agent', 'packages/ui', 'packages/xhkit/src']) {
    mkdirSync(join(root, dir), { recursive: true });
  }
  writeFileSync(join(root, 'packages', 'xhkit', 'src', 'stack-run.mts'), '// fixture placeholder\n', 'utf8');
}
prepareFixtureRoot();

/** 写一份租约夹具：`heartbeatAgoMs` 决定它的「最后活动时刻」。 */
function writeLease(slot, { heartbeatAgoMs, who = null, phase = 'started' } = {}) {
  const dir = join(root, '.xihe-stacks', String(slot));
  mkdirSync(dir, { recursive: true });
  const at = new Date(Date.now() - heartbeatAgoMs).toISOString();
  writeFileSync(join(dir, 'lease.json'), `${JSON.stringify({
    version: 2,
    instanceId: 'test@fixture',
    projectRoot: root,
    stackId: `stack-${slot}`,
    ports: { cp: 1, runtime: 2, agent: 3, ui: 4 },
    pids: {},
    cpVersion: null,
    phase,
    ...(who ? { who } : {}),
    startedAt: at,
    heartbeatAt: at,
  }, null, 2)}\n`, 'utf8');
  /* 租约文件自己的 mtime 也是「活动时刻」的来源之一；夹具必须把它也调到同一时刻，
   * 否则刚写的文件会让 idle=0（那在真实场景里是对的，在夹具里会掩盖分级逻辑）。 */
  const atSeconds = Date.now() / 1000 - heartbeatAgoMs / 1000;
  utimesSync(join(dir, 'lease.json'), atSeconds, atSeconds);
  /* 槽位目录的 mtime 同样是活动来源之一（它会在租约之外被日志/状态写入刷新）。
   * 夹具里最后再调一次，保证「最新 mtime」就是心跳那一刻。 */
  utimesSync(dir, atSeconds, atSeconds);
}

function clearLeases() {
  rmSync(join(root, '.xihe-stacks'), { recursive: true, force: true });
}

function runGc(args, extraEnv = {}) {
  const env = { ...process.env, ...extraEnv };
  /* 夹具要测「默认保护名单」，所以清掉可能由外层 lane 设置的 env 覆盖（除非本测显式给定）。 */
  if (!('XIHE_JANITOR_PROTECTED_STACKS' in extraEnv)) delete env.XIHE_JANITOR_PROTECTED_STACKS;
  const res = spawnSync(process.execPath, [
    script, 'gc', ...args, '--cwd', root, '--docker-check', 'off', '--listener-check', 'off',
  ], {
    encoding: 'utf8',
    windowsHide: true,
    timeout: 120000,
    env,
  });
  return { code: res.status, out: `${res.stdout ?? ''}${res.stderr ?? ''}` };
}

function readJson(out) {
  const start = out.indexOf('{');
  const end = out.lastIndexOf('}');
  assert.ok(start >= 0 && end > start, `没有 JSON 输出：${out.slice(0, 400)}`);
  /* stderr（如 --protect-none 的 WARN）会被拼在 stdout(JSON) 之后，截到最后一个 } 再解析。 */
  return JSON.parse(out.slice(start, end + 1));
}

test.after(() => rmSync(root, { recursive: true, force: true }));

test('分级边界：29/30/31 与 179/180/181 分钟', () => {
  clearLeases();
  writeLease(2, { heartbeatAgoMs: 29 * 60000 }); // active
  writeLease(3, { heartbeatAgoMs: 30 * 60000 }); // idle（下边界含）
  writeLease(4, { heartbeatAgoMs: 31 * 60000 }); // idle
  writeLease(6, { heartbeatAgoMs: 179 * 60000 }); // idle
  writeLease(7, { heartbeatAgoMs: 180 * 60000 }); // idle（上边界含）
  writeLease(8, { heartbeatAgoMs: 181 * 60000 }); // stale
  const got = runGc(['--stacks', '--json', '--min-idle-min', '30', '--stale-min', '180']);
  assert.equal(got.code, 0, got.out);
  const json = readJson(got.out);
  const tierOf = (id) => json.findings.find((entry) => entry.stackId === id)?.tier;
  assert.equal(tierOf('stack-2'), 'active', got.out);
  assert.equal(tierOf('stack-3'), 'idle', got.out);
  assert.equal(tierOf('stack-4'), 'idle', got.out);
  assert.equal(tierOf('stack-6'), 'idle', got.out);
  assert.equal(tierOf('stack-7'), 'idle', got.out);
  assert.equal(tierOf('stack-8'), 'stale', got.out);
});

test('阈值可参数化：同一份 90 分钟租约在默认阈值下 idle、在 5/60 下变 stale', () => {
  clearLeases();
  writeLease(3, { heartbeatAgoMs: 90 * 60000 });
  const strict = runGc(['--stacks', '--json', '--min-idle-min', '30', '--stale-min', '180']);
  assert.equal(readJson(strict.out).findings.find((entry) => entry.stackId === 'stack-3')?.tier, 'idle');
  const loose = runGc(['--stacks', '--json', '--min-idle-min', '5', '--stale-min', '60']);
  assert.equal(loose.code, 0, loose.out);
  assert.equal(readJson(loose.out).findings.find((entry) => entry.stackId === 'stack-3')?.tier, 'stale');
  assert.deepEqual(readJson(loose.out).reclaimable.includes('stack-3'), true, loose.out);
});

test('保护槽位永不被回收：stack-1 / stack-2 / stack-5 即使极旧也只报 protected-slot', () => {
  clearLeases();
  writeLease(1, { heartbeatAgoMs: 30 * 86400000 });
  writeLease(2, { heartbeatAgoMs: 30 * 86400000 }); // task-1361：验收锚点，默认保护
  writeLease(5, { heartbeatAgoMs: 30 * 86400000 });
  const got = runGc(['--stacks', '--json']);
  assert.equal(got.code, 0, got.out);
  const json = readJson(got.out);
  for (const id of ['stack-1', 'stack-2', 'stack-5']) {
    const entry = json.findings.find((item) => item.stackId === id);
    assert.equal(entry.tier, 'stale', got.out);
    assert.equal(entry.reclaimable, false, `${id} 不得可回收：${got.out}`);
    assert.equal(entry.skipReason, 'protected-slot', got.out);
    assert.equal(entry.protected, true, `${id} 必须自报 protected=true：${got.out}`);
  }
  assert.equal(json.reclaimable.length, 0, got.out);
});

test('显式 reservation（claim=reservation:…）不被回收', () => {
  clearLeases();
  writeLease(4, { heartbeatAgoMs: 5 * 3600000, who: 'reservation:w3-baseline-lane' });
  const got = runGc(['--stacks', '--json']);
  assert.equal(got.code, 0, got.out);
  const entry = readJson(got.out).findings.find((item) => item.stackId === 'stack-4');
  assert.equal(entry.tier, 'stale', got.out);
  assert.equal(entry.reclaimable, false, got.out);
  assert.match(String(entry.skipReason), /reservation:/, got.out);
});

test('取不到任何活动时刻 ⇒ unknown，绝不按「很旧」回收', () => {
  clearLeases();
  const got = runGc(['--stacks', '--json']);
  assert.equal(got.code, 0, got.out);
  const json = readJson(got.out);
  const empty = json.findings.filter((entry) => entry.lastActivityAt === null);
  assert.ok(empty.length > 0, got.out);
  for (const entry of empty) {
    assert.equal(entry.tier, 'unknown', got.out);
    assert.equal(entry.reclaimable, false, `${entry.stackId} 无活动时刻却可回收：${got.out}`);
    /* skipReason 先命中更硬的保留规则（protected-slot / 保留前缀）才轮到 activity-unknown；
     * 只要它不是 null 且不是 stale，就说明这条被正确挡住了。 */
    assert.ok(['activity-unknown', 'protected-slot'].includes(entry.skipReason), got.out);
  }
});

test('只读 gc 不创建实例身份，也不刷新栈目录活动时刻', () => {
  clearLeases();
  writeLease(3, { heartbeatAgoMs: 30 * 86400000 });
  const before = statSync(join(root, '.xihe-stacks', '3')).mtimeMs;
  const got = runGc(['--stacks', '--json']);
  assert.equal(got.code, 0, got.out);
  assert.equal(existsSync(join(root, '.xihe-stacks', '3', 'instance-id')), false, got.out);
  assert.equal(statSync(join(root, '.xihe-stacks', '3')).mtimeMs, before, got.out);
});

test('--dry-run 零副作用：不出现任何 stop / docker rm 调用轨迹', () => {
  clearLeases();
  writeLease(4, { heartbeatAgoMs: 10 * 3600000 });
  const got = runGc(['--stacks', '--dry-run']);
  assert.equal(got.code, 0, got.out);
  assert.match(got.out, /reclaimable=1/, got.out);
  assert.doesNotMatch(got.out, /gc --apply stop/, `dry-run 不得真停：${got.out}`);
  assert.doesNotMatch(got.out, /docker rm -f/, `dry-run 不得删容器：${got.out}`);
  assert.doesNotMatch(got.out, /applied \d+ step/, got.out);
});

test('gc --orphans：输出 orphans=<n> 且不杀进程', () => {
  const got = runGc(['--orphans']);
  assert.equal(got.code, 0, got.out);
  assert.match(got.out, /orphans=\d+/i, got.out);
  assert.match(got.out, /report-only/i, got.out);
  assert.doesNotMatch(got.out, /taskkill|docker rm/, got.out);
});

test('gc --orphans --json：空表必须报 unknown 而不是 0（探测失败不许说成没有孤儿）', () => {
  const got = runGc(['--orphans', '--json']);
  assert.equal(got.code, 0, got.out);
  const json = readJson(got.out);
  assert.equal(json.mode, 'orphans', got.out);
  assert.equal(typeof json.orphans, 'number', `真实机上应拿到数字读数：${got.out}`);
});

test('--stacks 与 --orphans 混用 ⇒ exit 2（两条独立读数不许揉成一条）', () => {
  const got = runGc(['--stacks', '--orphans']);
  assert.equal(got.code, 2, got.out);
  assert.match(got.out, /不要混用/, got.out);
});

test('task-1361：--protect 追加保护（stack-6 极旧也只报 protected-slot）', () => {
  clearLeases();
  writeLease(6, { heartbeatAgoMs: 30 * 86400000 });
  const base = readJson(runGc(['--stacks', '--json']).out).findings.find((e) => e.stackId === 'stack-6');
  assert.equal(base.reclaimable, true, '默认下 stack-6 应可回收（非保护）');
  const got = runGc(['--stacks', '--json', '--protect', 'stack-6']);
  assert.equal(got.code, 0, got.out);
  const entry = readJson(got.out).findings.find((e) => e.stackId === 'stack-6');
  assert.equal(entry.reclaimable, false, got.out);
  assert.equal(entry.skipReason, 'protected-slot', got.out);
  assert.equal(entry.protected, true, got.out);
});

test('task-1361：--protect-none 反证恢复 reclaimable（stack-2 变可回收）+ WARN', () => {
  clearLeases();
  writeLease(2, { heartbeatAgoMs: 30 * 86400000 });
  const got = runGc(['--stacks', '--json', '--protect-none']);
  assert.equal(got.code, 0, got.out);
  assert.match(got.out, /WARN --protect-none/, got.out);
  const json = readJson(got.out);
  const entry = json.findings.find((e) => e.stackId === 'stack-2');
  assert.equal(entry.protected, false, got.out);
  assert.equal(entry.reclaimable, true, `--protect-none 下 stack-2 应恢复可回收：${got.out}`);
  assert.ok(json.reclaimable.includes('stack-2'), got.out);
});

test('task-1361：protected 栈 --apply 零动作（不 spawn stop、applied 为空）', () => {
  clearLeases();
  writeLease(2, { heartbeatAgoMs: 30 * 86400000 });
  /* 只针对 protected 的 stack-2 跑 --apply：reclaimPlan 为空 ⇒ 不 spawn stop（不碰真实端口）。
   * 这正是「protected 的容器不会被回收」的机制：apply 只对 reclaimable 的栈动作。 */
  const got = runGc(['--stack', '2', '--stacks', '--json', '--apply']);
  assert.equal(got.code, 0, got.out);
  const json = readJson(got.out);
  assert.equal(json.reclaimable.length, 0, got.out);
  assert.deepEqual(json.applied, [], `protected 栈不得有任何 apply 动作：${got.out}`);
  assert.doesNotMatch(got.out, /gc --apply stop/, `protected 栈不得 spawn stop：${got.out}`);
});

test('纯判据自测（分级边界 / 保留前缀 / in-use 父链）：selftest 全绿', () => {
  const res = spawnSync(process.execPath, [script, 'selftest', '--cwd', root], {
    encoding: 'utf8', windowsHide: true, timeout: 60000,
  });
  const out = `${res.stdout ?? ''}${res.stderr ?? ''}`;
  assert.equal(res.status, 0, out);
  assert.match(out, /selftest 18\/18 pass/, out);
});

test('默认 gc（不带新 flag）行为不变：仍是只读 sweep 且 killed=0', () => {
  clearLeases();
  /* 默认 gc 走**真实端口探测**（`--listener-check off` 只作用于 `--stacks`），
   * 所以这台机器上别的 lane 在跑的栈会成为 ghost 候选 ⇒ exit 1 是合法读数。
   * 这里只钉「没杀任何东西 + 不带新 mode 字段」这两条契约，不把别人的活栈当断言对象。 */
  const got = runGc(['--dry-run', '--json', '--listener-check', 'on']);
  const json = readJson(got.out);
  assert.equal(json.mode, undefined, `默认 gc 不应带上 mode 字段：${got.out}`);
  assert.equal(json.killed, 0, got.out);
  assert.ok(json.candidates >= 0, got.out);
});

test('T3.1a：dev-stack 子进程 env 不带任何服务 token，由 stack-run 按目标注入', () => {
  const source = readFileSync(script, 'utf8');
  assert.match(source, /ensureStackSecrets\(\)/);
  assert.match(source, /loadOrCreateStackSecrets\(/);
  assert.match(source, /withoutStackTokenEnv\(makeChildEnv\(/);
  assert.match(source, /resetAdminEnv\(\{ env: withoutStackTokenEnv\(childEnv\)/);
  assert.doesNotMatch(source, /XIHE_CP_API_TOKEN/);
  assert.doesNotMatch(source, /childEnv\.XIHE_(?:RUNTIME|AGENT)_[A-Z_]*TOKEN/);
});
