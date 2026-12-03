import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
  LOCK_FILENAME,
  acquireTestLock,
  classifyForkConflict,
  findForeignMaven,
  lockPathFor,
  main,
  reportResidue,
  resolveTargetDir,
  runSelftest,
} from './cp-test-run.mts';

const tmpRoots = [];
function tmpTree(name) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), `cp-test-run-test-${name}-`));
  tmpRoots.push(root);
  return root;
}
process.on('exit', () => {
  for (const root of tmpRoots) {
    try {
      fs.rmSync(root, { recursive: true, force: true });
    } catch {
      // 临时目录清不掉不影响断言。
    }
  }
});

test('resolveTargetDir: 显式 -Dxihe.target.dir 优先于 -Dxihe.build.suffix', () => {
  const pkg = tmpTree('resolve');
  const explicit = path.join(pkg, 'elsewhere', 'target');
  const got = resolveTargetDir([`-Dxihe.target.dir=${explicit}`, '-Dxihe.build.suffix=-race'], pkg);
  assert.equal(got.targetDir, explicit);
  assert.equal(got.source, 'target-dir');
});

test('resolveTargetDir: 反斜杠与 POM guard 同口径；非法值拒绝而不是落成仓内相对树', () => {
  const pkg = tmpTree('resolve-guard');
  const absolute = 'H:/zeotmp/cp-build-a';
  const slashed = 'H:\\zeotmp\\cp-build-a';
  assert.equal(resolveTargetDir([`-Dxihe.target.dir=${slashed}`], pkg).targetDir, path.resolve(pkg, absolute));
  assert.throws(() => resolveTargetDir(['-Dxihe.target.dir=a/b'], pkg), /single relative segment/u);
  assert.throws(() => resolveTargetDir(['-Dxihe.target.dir=../x'], pkg), /single relative segment/u);
  assert.throws(() => resolveTargetDir(['-Dxihe.target.dir=http://evil/x'], pkg), /forward-slash absolute/u);
});

test('主流程转发：-Dxihe.target.dir 先归一化/校验，再交给 Maven 与锁', () => {
  const tree = tmpTree('forward-guard');
  const slashed = 'H:\\zeotmp\\cp-build-a';
  const calls = [];
  const deps = {
    fsImpl: fs,
    spawn: (command, args) => {
      calls.push([command, ...(args ?? [])]);
      return { status: 0, stdout: '', stderr: '' };
    },
    table: () => [],
    log: () => {},
    now: () => Date.now(),
    packageDir: tree,
    env: {},
    execPath: process.execPath,
    root: path.resolve('.'),
    platform: 'linux',
  };
  const code = main({ argv: ['--no-lock', `-Dxihe.target.dir=${slashed}`], deps });
  assert.equal(code, 0, JSON.stringify(calls));
  assert.ok(
    calls.some((call) => call.join(' ').includes('-Dxihe.target.dir=H:/zeotmp/cp-build-a')),
    JSON.stringify(calls),
  );

  const badCalls = [];
  const badDeps = { ...deps, spawn: (command, args) => { badCalls.push([command, ...(args ?? [])]); return { status: 0, stdout: '', stderr: '' }; } };
  assert.equal(main({ argv: ['--no-lock', '-Dxihe.target.dir=a/b'], deps: badDeps }), 2);
  assert.equal(badCalls.length, 0, '非法值不得启动 Maven');
});

test('锁元数据自证「锁的是哪棵树」：targetDir / pid / startedAt / argv0', () => {
  const tree = tmpTree('meta');
  const lock = acquireTestLock({
    targetDir: tree,
    argv0: 'node packages/xhkit/src/cp-test-run.mts',
    runId: 'run-1',
  });
  assert.equal(lock.kind, 'acquired');
  assert.equal(lock.path, path.join(tree, LOCK_FILENAME));
  const holder = JSON.parse(fs.readFileSync(lock.path, 'utf8'));
  assert.equal(holder.targetDir, path.resolve(tree));
  assert.equal(holder.pid, process.pid);
  assert.equal(holder.argv0, 'node packages/xhkit/src/cp-test-run.mts');
  assert.equal(holder.runId, 'run-1');
  assert.ok(Number.isFinite(Date.parse(holder.startedAt)), holder.startedAt);
  assert.equal(lock.release(), true);
  assert.equal(fs.existsSync(lock.path), false);
});

test('同树活持有者 ⇒ 拒绝，且不覆盖对方的锁', () => {
  const tree = tmpTree('held');
  const lockPath = lockPathFor(tree);
  fs.mkdirSync(tree, { recursive: true });
  const other = {
    pid: 4242,
    startedAt: new Date().toISOString(),
    targetDir: path.resolve(tree),
    argv0: 'other',
  };
  fs.writeFileSync(lockPath, JSON.stringify(other) + '\n', { flag: 'wx' });
  const got = acquireTestLock({ targetDir: tree, alive: () => true });
  assert.equal(got.kind, 'held');
  assert.equal(got.holder.pid, 4242);
  assert.equal(JSON.parse(fs.readFileSync(lockPath, 'utf8')).pid, 4242);
});

test('持有者 pid 已死 ⇒ 判过期并接管（旧锁改名留现场）', () => {
  const tree = tmpTree('stale');
  const lockPath = lockPathFor(tree);
  fs.mkdirSync(tree, { recursive: true });
  fs.writeFileSync(
    lockPath,
    JSON.stringify({
      pid: 999_999,
      startedAt: new Date().toISOString(),
      targetDir: path.resolve(tree),
      argv0: 'dead',
    }) + '\n',
    { flag: 'wx' },
  );
  const got = acquireTestLock({ targetDir: tree, alive: () => false, log: () => {} });
  assert.equal(got.kind, 'acquired');
  assert.equal(JSON.parse(fs.readFileSync(got.path, 'utf8')).pid, process.pid);
  const parked = fs.readdirSync(tree).filter((name) => name.includes('.stale-'));
  assert.equal(parked.length, 1, JSON.stringify(fs.readdirSync(tree)));
  got.release();
});

test('不同 targetDir ⇒ 必须放行（stack lane 用 per-sha 目录，误拦症状是起栈失败）', () => {
  const pkg = tmpTree('pkg');
  const me = path.join(pkg, 'target');
  const stackLane = path.join(path.parse(pkg).root, 'xihe-build', 'cp', 'stack-2', '1fc5d4b57eb1');
  const entries = [
    {
      pid: 5001,
      parentPid: 1,
      commandLine: `mvn.cmd -B -o -Dxihe.target.dir=${stackLane} test`,
    },
  ];
  assert.deepEqual(findForeignMaven(entries, { targetDir: me, packageDir: pkg }), []);
});

test('同显式 targetDir 的外来 mvn ⇒ 拦；裸 mvn 在默认树 ⇒ 拦', () => {
  const pkg = tmpTree('pkg2');
  const me = path.join(pkg, 'target');
  const same = findForeignMaven(
    [{ pid: 5002, parentPid: 1, commandLine: `mvn.cmd -B -o -Dxihe.target.dir=${me} test` }],
    { targetDir: me, packageDir: pkg },
  );
  assert.equal(same.length, 1);
  const bare = findForeignMaven(
    [{ pid: 5003, parentPid: 1, commandLine: 'mvn.cmd -B -o clean test-compile' }],
    {
      targetDir: me,
      packageDir: pkg,
    },
  );
  assert.equal(bare.length, 1);
  assert.equal(bare[0].reason, 'unknown-bare');
});

test('classifyForkConflict: 本轮（mtime >= since）的 dumpstream 才是并发证据', () => {
  const pkg = tmpTree('classify');
  const tree = path.join(pkg, 'target');
  const reports = path.join(tree, 'surefire-reports');
  fs.mkdirSync(reports, { recursive: true });
  const dump = path.join(reports, '2026-11-21T13-04-37_523.dumpstream');
  fs.writeFileSync(
    dump,
    "Boot Manifest-JAR contains absolute paths in classpath 'X:\\p\\target\\test-classes'\n",
    { flag: 'wx' },
  );
  const fresh = classifyForkConflict({
    targetDir: tree,
    since: Date.now() - 60_000,
    packageDir: pkg,
  });
  assert.equal(fresh.conflict, true);
  const stale = classifyForkConflict({
    targetDir: tree,
    since: Date.now() + 3_600_000,
    packageDir: pkg,
  });
  assert.equal(stale.conflict, false);
});

test('残留清理只按本轮精确 label 查询，并在删除后用同一 label 复核', () => {
  const calls = [];
  const removed = new Set();
  const fakeSpawn = (command, args) => {
    calls.push([command, ...args]);
    if (args[0] === 'ps') {
      const filter = args[3];
      if (filter === 'label=xihe.cp.test.run-id=run-1' && !removed.has('cp-owned')) {
        return {
          status: 0,
          stdout: 'cp-owned\tpostgres:17\tUp 1 minute\txihe.cp.test.run-id=run-1\n',
          stderr: '',
        };
      }
      return { status: 0, stdout: '', stderr: '' };
    }
    if (args[0] === 'rm') {
      removed.add(args[2]);
      return { status: 0, stdout: args[2] + '\n', stderr: '' };
    }
    return { status: 2, stdout: '', stderr: 'unexpected' };
  };

  const got = reportResidue('run-1', false, {
    clean: true,
    spawn: fakeSpawn,
    platform: 'linux',
    env: {},
    log: () => {},
  });

  assert.equal(got.count, 0);
  assert.equal(got.cleaned, 1);
  assert.equal(got.cleanupFailure, null);
  assert.ok(
    calls.some((call) => call.join(' ') === 'docker rm -f cp-owned'),
    JSON.stringify(calls),
  );
  assert.equal(
    calls.filter((call) => call.join(' ') === 'docker ps -a --filter label=xihe.cp.test.run-id=run-1 --format {{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Labels}}')
      .length,
    2,
    '删除前后各查一次，证明没有按名字模糊清理',
  );
  assert.ok(
    calls.every((call) => !call.join(' ').includes('name=')),
    '只允许 label 精确查询，不允许 name 过滤',
  );
});

test('Docker 不可读时报告 unverifiable，enforce 不把未知读成干净', () => {
  const got = reportResidue('run-2', true, {
    clean: true,
    spawn: () => ({ status: 1, stdout: '', stderr: 'Cannot connect to the Docker daemon' }),
    platform: 'linux',
    env: {},
    log: () => {},
  });

  assert.equal(got.count, 0);
  assert.match(got.unverifiable, /Cannot connect/);
  assert.equal(got.cleaned, 0);
});

test('--no-clean-residue 只报告，不执行 docker rm', () => {
  const calls = [];
  const got = reportResidue('run-3', false, {
    clean: false,
    spawn: (command, args) => {
      calls.push([command, ...args]);
      if (args[0] === 'ps') {
        return {
          status: 0,
          stdout: 'still-here\tpostgres:17\tUp\n',
          stderr: '',
        };
      }
      throw new Error('docker rm must not run in report-only mode');
    },
    platform: 'linux',
    env: {},
    log: () => {},
  });

  assert.equal(got.count, 2, '两个标签族各报一个');
  assert.equal(got.cleaned, 0);
  assert.ok(calls.every((call) => call[1] !== 'rm'), JSON.stringify(calls));
});

test('主流程成功与失败退出都清理本轮自有容器', () => {
  for (const mvnStatus of [0, 1]) {
    const tree = tmpTree(`main-clean-${mvnStatus}`);
    const removed = new Set();
    const calls = [];
    const deps = {
      fsImpl: fs,
      spawn: (command, args) => {
        calls.push([command, ...(args ?? [])]);
        if (/mvn(\.cmd)?$/i.test(command)) return { status: mvnStatus, stdout: '', stderr: '' };
        if (args?.[0] === 'ps') {
          const filter = args[3];
          if (filter === 'label=xihe.cp.test.run-id=run-main' && !removed.has('main-owned')) {
            return {
              status: 0,
              stdout: 'main-owned\tbusybox\tUp\txihe.cp.test.run-id=run-main\n',
              stderr: '',
            };
          }
          return { status: 0, stdout: '', stderr: '' };
        }
        if (args?.[0] === 'rm') {
          removed.add(args[2]);
          return { status: 0, stdout: '', stderr: '' };
        }
        if (args?.includes('--json')) {
          return { status: 0, stdout: '{"failures":[],"newFailures":[]}', stderr: '' };
        }
        return { status: 0, stdout: '', stderr: '' };
      },
      table: () => [],
      log: () => {},
      now: () => Date.now(),
      packageDir: tree,
      env: { XIHE_E2E_RUN_ID: 'run-main' },
      execPath: process.execPath,
      root: path.resolve('.'),
      platform: 'linux',
    };
    const code = main({
      argv: ['--no-lock', `-Dxihe.target.dir=${tree}`, '--enforce-residue'],
      deps,
    });
    assert.equal(code, mvnStatus, JSON.stringify(calls));
    assert.equal(removed.has('main-owned'), true, JSON.stringify(calls));
    assert.ok(
      calls.some((call) => call.join(' ') === 'docker ps -a --filter label=xihe.cp.test.run-id=run-main --format {{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Labels}}'),
      JSON.stringify(calls),
    );
  }
});

test('同一容器出现两个不同 run 标签时拒绝清理', () => {
  const calls = [];
  const got = reportResidue('run-conflict', true, {
    clean: true,
    spawn: (command, args) => {
      calls.push([command, ...args]);
      if (args[0] === 'ps') {
        const filter = args[3];
        if (filter !== 'label=xihe.cp.test.run-id=run-conflict') {
          return { status: 0, stdout: '', stderr: '' };
        }
        return {
          status: 0,
          stdout:
            'conflict-owned\tbusybox\tUp\txihe.cp.test.run-id=run-conflict,xihe.e2e.run-id=other-run\n',
          stderr: '',
        };
      }
      throw new Error('conflicting container must not be removed');
    },
    platform: 'linux',
    env: {},
    log: () => {},
  });

  assert.match(got.cleanupFailure, /标签冲突/);
  assert.equal(got.cleaned, 0);
  assert.ok(calls.every((call) => call[1] !== 'rm'), JSON.stringify(calls));
});

test('runSelftest（注入替身，不起真 mvn）全绿', () => {
  const quiet = [];
  const code = runSelftest({ deps: { log: (...args) => quiet.push(args.join(' ')) } });
  assert.equal(code, 0, quiet.join('\n'));
  assert.ok(
    quiet.some((line) => line.includes('cases as expected')),
    quiet.join('\n'),
  );
});
