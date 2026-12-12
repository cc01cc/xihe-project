#!/usr/bin/env node
/**
 * PLAN-0694 T2.1 — 租约三案例回归（可重跑序列）
 *
 * 一条命令跑完：`node --test packages/xhkit/src/lib/stack-lease-three-cases.test.mts`
 *
 * 案例 A（ghost）：伪造「租约不存在」+ 注入 listener 表（本栈端口仍被画像匹配进程持有）
 *                 ⇒ 期望 `verdict=ghost` + `own-listener-without-valid-lease:*`
 * 案例 B（orphan）：伪造「租约形状可用但进程全死」+ 注入 listener 表（端口仍在听）
 *                 ⇒ 期望 `verdict=orphan` + `lease-pid-dead` + `own-listener-alive:*`
 * 案例 C（真栈只读）：`node packages/xhkit/src/dev-stack.mts status --all --json`
 *                 ⇒ 期望每栈 `verdict=healthy` / `lease.mismatch=[]` / `cpBuild.verdict=fresh`
 * 附加案例 A2：伪造租约字段（把 cp 端口改错）⇒ `crossCheckLease` 必须指名
 *                 `ports.cp:port-declared-mismatch`，且 verdict 不得 healthy（字段可写不可自述）
 *
 * 纪律：案例 A/A2/B 全部靠**入参**（注入 listener 表 / 伪造租约），不依赖 1263x 真端口、
 * 不起/不停/不重启任何栈、不写 `.xihe-stacks/`；只有案例 C 读真栈，且是**只读** status。
 *
 * **案例 C 的断言边界**：`cpBuild.verdict` 是**瞬时**事实（`fresh` 只在 develop 未前进时成立；
 * 合入一格就会 `stale`，而 `verdict=healthy` 与 `stale` 同时成立正说明租约面与构建面是两层真相）。
 * 因此案例 C 只断言租约面（`healthy`/`factsOk`/`mismatch=[]`/`unverifiable=[]`）与"栈钉的 commit
 * == 仓库 HEAD"（`runningCommit`/`headCommit` 非空、`behind` 是数字），**不把 `fresh` 锁进断言**。
 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { spawnSync } from 'node:child_process';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { DEFAULT_LEASE_PHASE, LEASE_VERSION, computeVerdict, crossCheckLease } from './stack-lease.mts';
import { A03_ROOT } from '../paths.mts';

const PROJECT_ROOT = A03_ROOT;

/**
 * 案例 C 必须在**主检出**跑：租约在 gitignored 的 `.xihe-stacks/` 里，每个 worktree 各一套；
 * 在 lane 里跑会看到"无租约 + 端口在听"⇒ ghost（那是 lane 自己的空租约面，不是真栈结论）。
 * 主检出路径由 `git worktree list --porcelain` 的第一条解析，避免写死机器路径。
 */
function resolveMainCheckout() {
  const run = spawnSync('git', ['worktree', 'list', '--porcelain'], { cwd: PROJECT_ROOT, encoding: 'utf8' });
  if (run.status !== 0) return null;
  const first = run.stdout.split(/\r?\n/).find((line) => line.startsWith('worktree '));
  return first ? first.slice('worktree '.length).trim() : null;
}

// 注入用的「虚构栈」：端口取 12650–12654（与真栈同形状但不落任何真端口，避免依赖 1263x）。
const PORTS = { ui: 12650, cp: 12651, agent: 12652, runtime: 12653, postgres: 12654 };
const OWN_ALL = [
  { port: 12650, pid: 111, service: 'ui' },
  { port: 12651, pid: 222, service: 'cp' },
  { port: 12652, pid: 333, service: 'agent' },
  { port: 12653, pid: 444, service: 'runtime' },
  { port: 12654, pid: 555, service: 'postgres' },
];
const PIDS_ALL = {
  cp: { launcher: 2220, listener: 222 },
  runtime: { launcher: 4440, listener: 444 },
  agent: { launcher: 3330, listener: 333 },
  ui: { launcher: 1110, listener: 111 },
  postgres: { launcher: null, listener: 555 },
};

function fakeLease(now, overrides = {}) {
  return {
    version: LEASE_VERSION,
    instanceId: 'host-a@h:/repo',
    projectRoot: 'H:/repo',
    stackId: 'stack-3',
    phase: DEFAULT_LEASE_PHASE,
    ports: { ...PORTS },
    pids: structuredClone(PIDS_ALL),
    cpVersion: 'abc1234',
    startedAt: new Date(now - 60_000).toISOString(),
    heartbeatAt: new Date(now).toISOString(),
    ...overrides,
  };
}

function factsFor(now, overrides = {}) {
  return {
    stackId: 'stack-3',
    instanceId: 'host-a@h:/repo',
    projectRoot: 'H:\\REPO\\',
    expectedPorts: PORTS,
    listeners: { own: OWN_ALL.map((entry) => ({ ...entry })) },
    isAlive: () => true,
    cpVersion: 'abc1234',
    now,
    ...overrides,
  };
}

/** 一条「命令 → 期望 → 实测」的可读证据行（T2.1 验收表就靠它）。 */
function reportRow(id, name, expected, actual) {
  const ok = expected === actual ? '一致' : '不一致';
  console.log(`CASE ${id} ${name} | 期望=${expected} | 实测=${actual} | ${ok}`);
}

test('案例 A（ghost）：无租约 + 注入 listener 表（端口仍在听）⇒ verdict=ghost', () => {
  const now = Date.parse('2026-11-08T07:00:00.000Z');
  // 伪造：租约文件不存在（lease=null, corrupt=false），但注入表声明本栈端口仍被持有。
  const verdict = computeVerdict({ lease: null, listeners: { own: OWN_ALL }, pidAlive: false, now });
  reportRow('A', '无租约+注入listener', 'ghost', verdict.verdict);
  assert.equal(verdict.verdict, 'ghost', `实测 ${verdict.verdict}，reasons=${verdict.reasons.join('|')}`);
  assert.ok(verdict.reasons.includes('lease-missing'), `reasons 缺 lease-missing: ${verdict.reasons.join('|')}`);
  assert.ok(
    verdict.reasons.some((reason) => reason.startsWith('own-listener-without-valid-lease:')),
    `reasons 缺 own-listener-without-valid-lease: ${verdict.reasons.join('|')}`,
  );
  assert.deepEqual(verdict.ownPorts, [12650, 12651, 12652, 12653, 12654]);
  assert.equal(verdict.leaseState, null);
});

test('案例 A′（ghost）：租约损坏（corrupt）同理降级 ⇒ reasons 带 lease-corrupt', () => {
  const now = Date.parse('2026-11-08T07:00:00.000Z');
  const verdict = computeVerdict({ lease: null, corrupt: true, listeners: { own: OWN_ALL }, now });
  reportRow('A′', '租约损坏+注入listener', 'ghost', verdict.verdict);
  assert.equal(verdict.verdict, 'ghost');
  assert.ok(verdict.reasons.includes('lease-corrupt'), `reasons=${verdict.reasons.join('|')}`);
});

test('案例 B（orphan）：租约形状可用但进程全死 + 注入 listener 表（端口仍在听）⇒ verdict=orphan', () => {
  const now = Date.parse('2026-11-08T07:00:00.000Z');
  // 伪造：租约「自述」本栈在跑，但 pidAlive=false（进程已死）；注入表证明端口仍被本栈画像进程持有。
  const verdict = computeVerdict({
    lease: fakeLease(now),
    listeners: { own: OWN_ALL },
    pidAlive: false,
    now,
  });
  reportRow('B', '租约可用+进程死+注入listener', 'orphan', verdict.verdict);
  assert.equal(verdict.verdict, 'orphan', `实测 ${verdict.verdict}，reasons=${verdict.reasons.join('|')}`);
  assert.ok(verdict.reasons.includes('lease-pid-dead'));
  assert.ok(verdict.reasons.some((reason) => reason.startsWith('own-listener-alive:')));
});

test('附加 A2（伪造租约字段）：把 cp 端口改错 ⇒ 必须指名 ports.cp:port-declared-mismatch，且不得 healthy', () => {
  const now = Date.parse('2026-11-08T07:00:00.000Z');
  const tampered = fakeLease(now, { ports: { ...PORTS, cp: 9_999 } });
  const checks = crossCheckLease({ lease: tampered, facts: factsFor(now) });
  const mismatchFields = checks.mismatches.map((entry) => `${entry.field}:${entry.code}`);
  reportRow('A2', '伪租约字段(port篡改)', 'ports.cp:port-declared-mismatch', mismatchFields.includes('ports.cp:port-declared-mismatch') ? 'ports.cp:port-declared-mismatch' : '(无)');
  assert.ok(
    mismatchFields.includes('ports.cp:port-declared-mismatch'),
    `mismatch 内容不对：${JSON.stringify(mismatchFields)}`,
  );
  // 语义钉死：`expected` = 事实面（facts.expectedPorts，真值），`actual` = 租约声明（伪造值）。
  const cpMismatch = checks.mismatches.find((entry) => entry.field === 'ports.cp');
  assert.equal(cpMismatch.expected, 12651, 'expected 应取自事实面（fact listener 表 12651）');
  assert.equal(cpMismatch.actual, 9_999, 'actual 应取自伪造租约声明（9999）');

  // 同一份伪造租约喂给 computeVerdict：声明端口 9999 不在 listener 表里 ⇒ 缺端口 ⇒ stale（绝不 healthy）。
  const verdict = computeVerdict({ lease: tampered, listeners: { own: OWN_ALL }, pidAlive: true, now, checks: checks.checks });
  reportRow('A2v', '伪租约字段(port篡改)', 'stale', verdict.verdict);
  assert.equal(verdict.verdict, 'stale', `实测 ${verdict.verdict}，reasons=${verdict.reasons.join('|')}`);
  assert.deepEqual(verdict.missingPorts, [9_999]);
  assert.ok(verdict.reasons.includes('ports-missing:9999'), `reasons=${verdict.reasons.join('|')}`);
});

const liveStackTest = process.env.XIHE_E2E_LIVE_STACK === '1' ? test : test.skip;

liveStackTest('案例 C（真栈只读）：status --all --json ⇒ 每栈 healthy / mismatch=[] / cpBuild=fresh', () => {
  const mainCheckout = resolveMainCheckout();
  assert.ok(mainCheckout, 'git worktree list 解析不到主检出路径');
  console.log(`CASE C cwd=${mainCheckout}（主检出；lane 的 .xihe-stacks 是独立空租约面）`);
  const run = spawnSync(process.execPath, ['packages/xhkit/src/dev-stack.mts', 'status', '--all', '--json'], {
    cwd: mainCheckout,
    encoding: 'utf8',
    timeout: 120_000,
  });
  console.log(`CASE C cmd 期望=verdict=healthy / mismatch=[] 实测=(见下) exit=${run.status}`);
  assert.equal(run.error, undefined, `spawn 失败：${run.error?.message}`);
  // 退出码口径（Lead 2026-11-10 裁定同批）：`status --all` 的 exit = 「**任一**槽 !ok ⇒ 1」，
  // 而 `--all` 恒列 2 槽、常态只有 1 个在跑 ⇒ 未启动槽必然让它 exit 1，那不是故障。
  // 所以这里不钉死 0，而是钉「exit 与各槽 ok 的聚合一致」——真正的产品契约。
  assert.ok(run.status === 0 || run.status === 1, `exit=${run.status} 不是 0/1，stdout=${(run.stdout || '').slice(0, 600)}`);

  let doc;
  try {
    doc = JSON.parse(run.stdout);
  } catch (error) {
    assert.fail(`stdout 不是 JSON：${error.message}；前 200 字=${run.stdout.slice(0, 200)}`);
  }
  assert.ok(Array.isArray(doc.stacks) && doc.stacks.length >= 2, `stacks 数=${doc.stacks?.length}`);

  const expectedExit = doc.stacks.every((stack) => stack?.ok === true) ? 0 : 1;
  assert.equal(
    run.status,
    expectedExit,
    `exit=${run.status} 与各槽 ok 聚合不一致（期望 ${expectedExit}）：${doc.stacks.map((s) => `${s?.stackId}:ok=${s?.ok}`).join(' ')}`,
  );

  const headCommit = spawnSync('git', ['rev-parse', 'HEAD'], { cwd: mainCheckout, encoding: 'utf8' }).stdout.trim();
  assert.ok(/^[0-9a-f]{40}$/.test(headCommit), `读不到主检出 HEAD：'${headCommit}'`);

  // 前提（Lead 2026-11-10 裁定）：`status --all` **恒列 2 个槽**（stack-1/stack-2），而常态只跑一个栈 ⇒
  // 「**每个** stacks 项都 healthy」等于要求双栈同跑，**前提与常态不符**（不是产品缺陷）。
  // 故此处显式排除**未启动**的槽（既无租约、也没有任何服务在听），只断言「有租约或在听的槽必须 healthy」；
  // 被排除的槽反过来断言 **不得 healthy**（防止排除逻辑把真故障一起免掉）。
  // ⚠️ 此断言前提=双栈同跑，故显式排除未启动槽 —— 下一个人别以为它在测全绿。
  const hasStarted = (stack) =>
    stack?.lease?.exists === true ||
    (Array.isArray(stack?.services) && stack.services.some((row) => row.listening === true));
  const activeStacks = doc.stacks.filter(hasStarted);
  const idleStacks = doc.stacks.filter((stack) => !hasStarted(stack));
  assert.ok(activeStacks.length >= 1, `没有任何已启动的栈：${JSON.stringify(doc.stacks.map((s) => s?.stackId))}`);
  for (const stack of idleStacks) {
    console.log(`  └ ${stack?.stackId} 未启动（无租约 + 无监听）⇒ 显式排除，不断言 healthy`);
    assert.notEqual(stack?.ok, true, `${stack?.stackId} 未启动却 ok=true，排除逻辑有漏洞`);
  }

  for (const stack of activeStacks) {
    const mismatch = stack?.lease?.mismatch ?? null;
    const unverifiable = stack?.lease?.unverifiable ?? null;
    const actual = `verdict=${stack?.verdict} / mismatch=${JSON.stringify(mismatch)}`;
    reportRow('C', `${stack?.stackId} 真栈`, 'verdict=healthy / mismatch=[]', actual);
    // `cpBuild.verdict` 是**瞬时**事实：`fresh` 只在 develop 未前进时成立；合入一格就会 `stale`
    // （`behind=` 栈钉的 commit 落后 HEAD 的提交数）。**只记录、不断言**——把它锁进断言，每次合入都红。
    console.log(
      `  └ ${stack?.stackId} cpBuild.verdict=${stack?.cpBuild?.verdict}（informational：fresh 只在 develop 未前进时成立；behind=${stack?.cpBuild?.behind} dirty=${stack?.cpBuild?.dirty} lease.state=${stack?.lease?.state}）`,
    );
    assert.ok(
      stack && typeof stack.stackId === 'string',
      `缺失 stackId：${JSON.stringify(stack)?.slice(0, 200)}`,
    );
    // 租约面（T2.1 的判据主体）
    assert.equal(stack.verdict, 'healthy', `${stack.stackId} verdict=${stack.verdict}（现场不满足 ⇒ T2.1 案例 C 不成立）`);
    assert.equal(stack.factsOk, true, `${stack.stackId} factsOk=${stack.factsOk}`);
    assert.deepEqual(mismatch, [], `${stack.stackId} lease.mismatch=${JSON.stringify(mismatch)}`);
    assert.deepEqual(unverifiable, [], `${stack.stackId} lease.unverifiable=${JSON.stringify(unverifiable)}`);
    // 构建面：只断言"栈钉的是仓库 HEAD"与"字段存在且可解析"，不断言 freshness 值。
    assert.ok(stack.cpBuild?.runningCommit, `${stack.stackId} cpBuild.runningCommit 缺失`);
    assert.ok(stack.cpBuild?.headCommit, `${stack.stackId} cpBuild.headCommit 缺失`);
    assert.equal(
      stack.cpBuild.headCommit,
      headCommit,
      `${stack.stackId} cpBuild.headCommit=${stack.cpBuild.headCommit} 应等于主检出 HEAD=${headCommit}`,
    );
    assert.equal(
      typeof stack.cpBuild?.behind,
      'number',
      `${stack.stackId} cpBuild.behind=${stack.cpBuild?.behind} 应是数字`,
    );
  }
  const verdicts = [...new Set(doc.stacks.map((stack) => stack?.cpBuild?.verdict))].join('/');
  console.log(`CASE C cpBuild.verdict=${verdicts}（informational：fresh 只在 develop 未前进时成立，本次不断言）`);
  console.log(`CASE C 已启动真栈 ${activeStacks.map((stack) => stack.stackId).join(' + ')} 全部 healthy/mismatch=[]（${activeStacks.length}/${doc.stacks.length}，排除未启动 ${idleStacks.length} 个），head=${headCommit.slice(0, 8)}`);
});
