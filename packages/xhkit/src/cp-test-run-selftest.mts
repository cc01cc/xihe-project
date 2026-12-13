/**
 * `--selftest` lane: exercises the build-target lock, the foreign-Maven probe, the
 * fork-conflict classification and the main() branch table without a real Maven build.
 * Split out of cp-test-run.mts to keep both files under the 500-line product budget.
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { releaseLock } from './lib/file-lock.mts';
import {
  LOCK_FILENAME,
  ROOT,
  acquireTestLock,
  classifyBaseline,
  classifyForkConflict,
  findForeignMaven,
  lockPathFor,
  resolveTargetDir,
  selfProcessIds,
} from './cp-test-run-guards.mts';

export function runSelftestImpl({ deps = {}, mainImpl }: any = {}) {
  const log = deps.log ?? ((...args) => console.log(...args));
  const fsImpl = deps.fsImpl ?? fs;
  const now = 1_700_000_000_000;
  const tmpRoot = fsImpl.mkdtempSync(path.join(os.tmpdir(), 'cp-test-run-selftest-'));
  const pkg = path.join(tmpRoot, 'packages', 'control-plane');
  fsImpl.mkdirSync(pkg, { recursive: true });
  const cases = [];
  const check = (name, fn) => {
    try {
      fn();
      cases.push({ name, ok: true });
    } catch (error) {
      cases.push({ name, ok: false, error: error?.message ?? String(error) });
    }
  };
  const assert = (condition, message) => {
    if (!condition) throw new Error(message);
  };
  const silent = () => {};

  check('resolveTargetDir: 默认 -> <pkg>/target', () => {
    const got = resolveTargetDir([], pkg);
    assert(
      got.targetDir === path.join(pkg, 'target') && got.source === 'default',
      JSON.stringify(got),
    );
  });
  check('resolveTargetDir: -Dxihe.build.suffix 生效', () => {
    const got = resolveTargetDir(['-Dxihe.build.suffix=-race'], pkg);
    assert(
      got.targetDir === path.join(pkg, 'target-race') && got.source === 'suffix',
      JSON.stringify(got),
    );
  });
  check('resolveTargetDir: 显式绝对 -Dxihe.target.dir 优先', () => {
    const abs = path.join(tmpRoot, 'elsewhere', 'target');
    const got = resolveTargetDir([`-Dxihe.target.dir=${abs}`, '-Dxihe.build.suffix=-race'], pkg);
    assert(got.targetDir === abs && got.source === 'target-dir', JSON.stringify(got));
  });
  check('resolveTargetDir: 相对 -Dxihe.target.dir 按 pkg 解析', () => {
    const got = resolveTargetDir(['-Dxihe.target.dir=target-lane'], pkg);
    assert(got.targetDir === path.join(pkg, 'target-lane'), JSON.stringify(got));
  });

  const dirA = path.join(tmpRoot, 'tree-a');
  const dirB = path.join(tmpRoot, 'tree-b');
  fsImpl.mkdirSync(dirA, { recursive: true });
  fsImpl.mkdirSync(dirB, { recursive: true });
  check('锁：元数据含 targetDir/pid/startedAt/argv0，且落在该树的 target 目录内', () => {
    const lock = acquireTestLock({
      targetDir: dirA,
      argv0: 'node cp-test-run.mts',
      runId: 'r1',
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(lock.kind === 'acquired', `expected acquired, got ${lock.kind}`);
    const body = JSON.parse(fsImpl.readFileSync(lock.path, 'utf8'));
    assert(path.basename(lock.path) === LOCK_FILENAME, 'lock filename');
    assert(path.dirname(lock.path) === dirA, 'lock must live inside the tree it locks');
    assert(body.pid === process.pid, 'pid');
    assert(typeof body.startedAt === 'string' && body.startedAt.endsWith('Z'), 'startedAt');
    assert(body.targetDir === path.resolve(dirA), 'targetDir');
    assert(body.argv0 === 'node cp-test-run.mts', 'argv0');
    assert(lock.release() === true, 'release returns true');
    assert(!fsImpl.existsSync(lock.path), 'release removes the lock');
  });
  check('锁：活持有者 ⇒ 拒绝（exit 3 路径），不覆盖对方锁', () => {
    const lock = acquireTestLock({
      targetDir: dirA,
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(lock.kind === 'acquired', 'first acquire');
    const second = acquireTestLock({
      targetDir: dirA,
      now: () => now + 1000,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(second.kind === 'held', `expected held, got ${second.kind}`);
    assert(second.holder?.pid === process.pid, 'holder pid visible');
    lock.release();
  });
  check('锁：持有者 pid 已死 ⇒ 判过期并接管（改名留现场）', () => {
    const deadDir = path.join(tmpRoot, 'tree-dead');
    fsImpl.mkdirSync(deadDir, { recursive: true });
    const stalePath = lockPathFor(deadDir);
    fsImpl.writeFileSync(
      stalePath,
      `${JSON.stringify({ pid: 999999, startedAt: new Date(now).toISOString(), targetDir: deadDir })}\n`,
    );
    const acquired = acquireTestLock({
      targetDir: deadDir,
      now: () => now + 5000,
      fsImpl,
      alive: () => false,
      log: silent,
    });
    assert(acquired.kind === 'acquired', `expected acquired after sweep, got ${acquired.kind}`);
    const parked = fsImpl.readdirSync(deadDir).filter((name) => name.includes('.stale-'));
    assert(parked.length === 1, `expected one parked stale lock, got ${parked.length}`);
    acquired.release();
  });
  check('锁：不同 targetDir ⇒ 各自取锁、互不干扰（必须放行）', () => {
    const a = acquireTestLock({
      targetDir: dirA,
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    const b = acquireTestLock({
      targetDir: dirB,
      now: () => now,
      fsImpl,
      alive: () => true,
      log: silent,
    });
    assert(a.kind === 'acquired', `tree-a: ${a.kind}`);
    assert(b.kind === 'acquired', `tree-b: ${b.kind}`);
    a.release();
    b.release();
  });
  check('锁：非本进程写入的锁不会被 release 删掉（pid 守卫）', () => {
    const guardDir = path.join(tmpRoot, 'tree-guard');
    fsImpl.mkdirSync(guardDir, { recursive: true });
    const p = lockPathFor(guardDir);
    fsImpl.writeFileSync(p, `${JSON.stringify({ pid: 424242 })}\n`);
    assert(releaseLock(p, { fsImpl }) === false, 'must not delete a foreign lock');
    assert(fsImpl.existsSync(p), 'foreign lock still there');
  });

  const baseCmd = 'mvn.cmd test -Dxihe.target.dir=';
  check('探测：同显式 targetDir ⇒ 拦', () => {
    const entries = [
      { pid: 111, parentPid: 1, commandLine: `${baseCmd}${path.join(pkg, 'target')}` },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 1 && !hits[0].advisory, JSON.stringify(hits));
  });
  check('探测：stack 的 per-sha targetDir ⇒ 放行（不得拦住起栈）', () => {
    const entries = [
      {
        pid: 222,
        parentPid: 1,
        commandLine: `${baseCmd}C:\\xihe-build\\cp\\stack-2\\1fc5d4b57eb1`,
      },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 0, JSON.stringify(hits));
  });
  check('探测：裸 mvn（无 -D，事故那一路）且本树是默认 target ⇒ 拦', () => {
    const entries = [{ pid: 333, parentPid: 1, commandLine: 'mvn.cmd -B -o clean test-compile' }];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 1 && hits[0].reason === 'unknown-bare', JSON.stringify(hits));
  });
  check('探测：提到别的模块（packages/runtime）的 mvn ⇒ 放行', () => {
    const entries = [
      { pid: 334, parentPid: 1, commandLine: 'mvn.cmd -f packages/runtime/pom.xml test' },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 0, JSON.stringify(hits));
  });
  check('探测：无 -D 但本树是隔离目录 ⇒ 只告警不拦', () => {
    const entries = [{ pid: 444, parentPid: 1, commandLine: 'mvn.cmd -B -o clean test-compile' }];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target-lane'),
      packageDir: pkg,
    });
    assert(hits.length === 1 && hits[0].advisory === true, JSON.stringify(hits));
  });
  check('探测：surefire fork 的 classpath 也能还原 target 目录', () => {
    const cls = path.join(pkg, 'target', 'test-classes');
    const entries = [
      { pid: 555, parentPid: 1, commandLine: `java.exe -cp ${cls};x surefirebooter.jar` },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
    });
    assert(hits.length === 1, JSON.stringify(hits));
  });
  check('探测：自己的 pid 与祖先链豁免', () => {
    const entries = [
      {
        pid: process.pid,
        parentPid: 1,
        commandLine: `mvn.cmd test -Dxihe.target.dir=${path.join(pkg, 'target')}`,
      },
      { pid: 777, parentPid: process.pid, commandLine: 'node cp-test-run.mjs' },
    ];
    const hits = findForeignMaven(entries, {
      targetDir: path.join(pkg, 'target'),
      packageDir: pkg,
      selfPids: selfProcessIds(entries),
    });
    assert(hits.length === 0, JSON.stringify(hits));
  });

  const raceDir = path.join(tmpRoot, 'tree-race');
  const reports = path.join(raceDir, 'surefire-reports');
  fsImpl.mkdirSync(path.join(raceDir, 'test-classes', 'com', 'x'), { recursive: true });
  fsImpl.mkdirSync(reports, { recursive: true });
  fsImpl.writeFileSync(
    path.join(reports, '2026-11-21T13-04-37_523.dumpstream'),
    "Boot Manifest-JAR contains absolute paths in classpath 'C:\\p\\target\\test-classes'\n'other' has different root\n",
  );
  check('分类：本轮 dumpstream 命中 ⇒ conflict（exit 4 路径）', () => {
    const verdict = classifyForkConflict({
      targetDir: raceDir,
      since: now - 60_000,
      fsImpl,
      packageDir: pkg,
    });
    assert(verdict.conflict === true, JSON.stringify(verdict));
    assert(verdict.evidence[0].reason.includes('dumpstream'), verdict.evidence[0].reason);
  });
  check('分类：上一轮 dumpstream（mtime 早于 since）不算本轮证据', () => {
    const verdict = classifyForkConflict({
      targetDir: raceDir,
      since: Date.now() + 3_600_000,
      fsImpl,
      packageDir: pkg,
    });
    assert(verdict.conflict === false, JSON.stringify(verdict));
  });
  check('分类：缺类但 .class 在盘 ⇒ conflict；.class 不在盘 ⇒ 不误判', () => {
    fsImpl.writeFileSync(
      path.join(reports, 'com.x.RealT.txt'),
      'java.lang.NoClassDefFoundError: com/x/RealT\n',
    );
    fsImpl.writeFileSync(path.join(raceDir, 'test-classes', 'com', 'x', 'RealT.class'), 'x');
    fsImpl.writeFileSync(
      path.join(reports, 'com.x.MissingT.txt'),
      'java.lang.NoClassDefFoundError: com/x/MissingT\n',
    );
    const verdict = classifyForkConflict({
      targetDir: raceDir,
      since: now - 60_000,
      fsImpl,
      packageDir: pkg,
    });
    const reasons = verdict.evidence.map((item) => item.detail).join('|');
    assert(reasons.includes('RealT'), reasons);
    assert(!reasons.includes('MissingT'), reasons);
  });

  const spawnCalls = [];
  const fakeSpawn = (command, args) => {
    spawnCalls.push([command, ...(args ?? [])]);
    return { status: 0, stdout: '', stderr: '' };
  };
  const mainDeps = {
    fsImpl,
    spawn: fakeSpawn,
    table: () => [],
    log: silent,
    now: () => now,
    packageDir: pkg,
    env: {},
    platform: 'linux',
    root: tmpRoot,
    execPath: process.execPath,
  };
  check('主流程：--dry-run 不启动 mvn 且 exit 0', () => {
    spawnCalls.length = 0;
    const code = mainImpl({ argv: ['--dry-run'], deps: mainDeps });
    assert(code === 0, `exit ${code}`);
    assert(spawnCalls.length === 0, `spawned: ${JSON.stringify(spawnCalls)}`);
  });
  check('主流程：隔离树的 check-test-executed 收到该树的 --reports（否则真跑被误判零执行）', () => {
    const tree = path.join(tmpRoot, 'tree-reports');
    fsImpl.mkdirSync(tree, { recursive: true });
    const spawnCalls = [];
    const deps = {
      ...mainDeps,
      spawn: (cmd, args) => {
        spawnCalls.push([cmd, ...args].join(' '));
        return { status: 0, stdout: '', stderr: '' };
      },
    };
    const code = mainImpl({ argv: ['--no-lock', `-Dxihe.target.dir=${tree}`], deps });
    assert(code === 0, `exit ${code}`);
    const guardCall = spawnCalls.find((call) => call.includes('check-test-executed.mts'));
    assert(guardCall, JSON.stringify(spawnCalls));
    assert(
      guardCall.includes(path.join(tree, 'surefire-reports')),
      `guard 没拿到隔离树的 reports：${guardCall}`,
    );
  });

  check('主流程：--no-lock 不写锁文件且照常启动（替身）', () => {
    spawnCalls.length = 0;
    const tree = path.join(tmpRoot, 'tree-nolock');
    fsImpl.mkdirSync(tree, { recursive: true });
    const code = mainImpl({ argv: ['--no-lock', `-Dxihe.target.dir=${tree}`], deps: mainDeps });
    assert(code === 0, `exit ${code}`);
    assert(
      spawnCalls.some((call) => call.includes('test')),
      JSON.stringify(spawnCalls),
    );
    assert(!fsImpl.existsSync(lockPathFor(tree)), 'no-lock must not leave a lock');
  });
  const blTree = path.join(tmpRoot, 'tree-exitcode');
  fsImpl.mkdirSync(path.join(blTree, 'surefire-reports'), { recursive: true });
  const blTreeArg = `-Dxihe.target.dir=${blTree}`;
  check('主流程：mvn 因用例红而失败 ⇒ 退出码仍是 mvn 的，且分类器已被调用', () => {
    spawnCalls.length = 0;
    const deps = {
      ...mainDeps,
      spawn: (cmd, args) => {
        spawnCalls.push([cmd, ...(args ?? [])].join(' '));
        return cmd === 'mvn' || /mvn(\.cmd)?$/i.test(cmd)
          ? { status: 1, stdout: '', stderr: '' }
          : { status: 0, stdout: '', stderr: '' };
      },
    };
    const code = mainImpl({ argv: ['--no-lock', blTreeArg], deps });
    assert(code === 1, `期望 mvn 的退出码 1（分类器 exit 不得覆盖），实得 ${code}`);
    assert(
      spawnCalls.some((call) => call.includes('check-cp-baseline.mts')),
      `失败路径必须分类：${JSON.stringify(spawnCalls)}`,
    );
  });
  check('主流程：fork 期冲突 ⇒ 仍 exit 4，但分类照跑（分开记账，不静默跳过）', () => {
    const raceTree = path.join(tmpRoot, 'tree-exit4');
    const raceReports = path.join(raceTree, 'surefire-reports');
    fsImpl.mkdirSync(raceReports, { recursive: true });
    fsImpl.writeFileSync(
      path.join(raceReports, '2026-11-22T00-46-51_042.dumpstream'),
      "Boot Manifest-JAR contains absolute paths in classpath 'H:\\p\\target\\test-classes'\n'other' has different root\n",
    );
    spawnCalls.length = 0;
    const deps = {
      ...mainDeps,
      spawn: (cmd, args) => {
        spawnCalls.push([cmd, ...(args ?? [])].join(' '));
        return { status: 1, stdout: '', stderr: '' };
      },
    };
    const code = mainImpl({ argv: ['--no-lock', `-Dxihe.target.dir=${raceTree}`], deps });
    assert(code === 4, `期望 exit 4（判定不变），实得 ${code}`);
    assert(
      spawnCalls.some((call) => call.includes('check-cp-baseline.mts')),
      `exit 4 也要出「基线 / 新红」读数：${JSON.stringify(spawnCalls)}`,
    );
  });

  const blPkg = path.join(tmpRoot, 'bl-tree');
  const blReports = path.join(blPkg, 'surefire-reports');
  fsImpl.mkdirSync(blReports, { recursive: true });
  const blBaseline = path.join(tmpRoot, 'bl-baseline.json');
  const blOpts = { root: ROOT, targetDir: blPkg, baselineFile: blBaseline, headTime: 1, fsImpl, log: silent };
  const writeBlReport = (lines) => {
    fsImpl.writeFileSync(
      path.join(blReports, 'com.acme.BlFixtureTest.txt'),
      ['Test set: com.acme.BlFixtureTest', ...lines, ''].join('\n'),
    );
  };
  const redLine = (name, kind) => `com.acme.BlFixtureTest.${name} -- Time elapsed: 0.01 s <<< ${kind}!`;
  check('基线分类：1 条已知基线红 ⇒「基线 1 / 新红 0」', () => {
    writeBlReport([
      'Tests run: 2, Failures: 1, Errors: 0, Skipped: 0',
      redLine('known', 'FAILURE'),
      'org.opentest4j.AssertionFailedError: boom',
    ]);
    fsImpl.writeFileSync(
      blBaseline,
      JSON.stringify({
        reviewedAt: '2026-11-22',
        entries: [
          { test: 'com.acme.BlFixtureTest.known', kind: 'fail', reason: 'fixture', reviewBy: '2999-01-01' },
        ],
      }),
    );
    const got = classifyBaseline(blOpts);
    assert(got.state === 'ok', JSON.stringify(got));
    assert(
      got.failures === 1 && got.baseline === 1 && got.fresh === 0,
      `期望 基线 1 / 新红 0，实得 ${JSON.stringify(got)}`,
    );
  });
  check('基线分类：1 条不在基线的红 ⇒「基线 0 / 新红 1」', () => {
    writeBlReport([
      'Tests run: 1, Failures: 1, Errors: 0, Skipped: 0',
      redLine('brandNew', 'FAILURE'),
      'org.opentest4j.AssertionFailedError: boom',
    ]);
    fsImpl.writeFileSync(blBaseline, JSON.stringify({ reviewedAt: '2026-11-22', entries: [] }));
    const got = classifyBaseline(blOpts);
    assert(got.state === 'ok', JSON.stringify(got));
    assert(
      got.failures === 1 && got.baseline === 0 && got.fresh === 1,
      `期望 基线 0 / 新红 1，实得 ${JSON.stringify(got)}`,
    );
  });
  check('基线分类：全绿 ⇒「基线 0 / 新红 0」', () => {
    writeBlReport(['Tests run: 3, Failures: 0, Errors: 0, Skipped: 0']);
    const got = classifyBaseline(blOpts);
    assert(got.state === 'ok', JSON.stringify(got));
    assert(
      got.failures === 0 && got.baseline === 0 && got.fresh === 0,
      `期望 基线 0 / 新红 0，实得 ${JSON.stringify(got)}`,
    );
  });
  check('基线分类：报告缺失 ⇒ 判「不可判定」且不改退出码（不冒充 0/0）', () => {
    const got = classifyBaseline({ ...blOpts, targetDir: path.join(tmpRoot, 'no-such-tree') });
    assert(got.state === 'indeterminate', JSON.stringify(got));
    assert(got.code === 2, `期望分类器 exit 2（缺证据），实得 ${got.code}`);
  });

  const failed = cases.filter((item) => !item.ok);
  for (const item of cases)
    log(`  ${item.ok ? 'PASS' : 'FAIL'} ${item.name}${item.ok ? '' : `：${item.error}`}`);
  log(`[selftest] ${cases.length - failed.length}/${cases.length} cases as expected`);
  try {
    fsImpl.rmSync(tmpRoot, { recursive: true, force: true });
  } catch {
  }
  if (failed.length > 0) {
    log('[selftest] FAIL：上面标 FAIL 的判据必须修；不许靠放宽断言变绿');
    return 1;
  }
  log('[selftest] OK：锁（含不同 targetDir 放行）/ 探测 / 分类 / 主流程分支都按设计判定');
  return 0;
}
