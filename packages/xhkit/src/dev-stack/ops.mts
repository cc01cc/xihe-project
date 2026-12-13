// [dev-stack] sweeps: read-only `gc`, `gc --orphans` and the `janitor` driver.

import { spawnSync } from 'node:child_process';
import { existsSync, statfsSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { DEFAULT_STALE_AFTER_MS, leasePath } from '../lib/stack-lease.mts';
import { classifyListener, stackListeners } from '../lib/stack-orphan.mts';
import { processTable } from '../lib/stack-identity.mts';
import { STACK_IDS, deriveStack } from '../lib/stack-ports.mts';
import { ctx } from './context.mts';
import { ENDPOINTS, SERVICES, scriptPath } from './context.mts';
import { collectJanitorFacts } from './janitor.mts';
import { leaseState } from './lease.mts';
import { httpStatus } from './probe.mts';

export async function gc() {
  const findings = [];
  const targets = [];
  const byPort = new Map();
  for (const stackId of STACK_IDS) {
    let d;
    try {
      d = deriveStack(stackId);
    } catch {
      continue;
    }
    if (ctx.args.explicitStack && d.stackId !== ctx.derived.stackId) continue;
    targets.push(d);
    for (const port of Object.values(d.ports)) byPort.set(port, d.stackId);
  }
  const listenersByStack = new Map(targets.map((d) => [d.stackId, { own: [], external: [] }]));
  for (const listener of stackListeners([...byPort.keys()])) {
    const stackId = byPort.get(listener.port);
    const d = targets.find((candidate) => candidate.stackId === stackId);
    if (!d) continue;
    const decision = classifyListener(listener, { ports: d.ports });
    if (decision.kind === 'unsupported') continue;
    const bucket = listenersByStack.get(stackId);
    const base = { port: listener.port, pid: listener.pid, name: listener.name ?? '', service: decision.service ?? null };
    if (decision.kind === 'kill') bucket.own.push(base);
    else bucket.external.push(base);
  }
  for (const d of targets) {
    const p = d.ports;
    const path = leasePath(ctx.projectRoot, d.stackId);
    const pidFileForStack = join(resolve(ctx.projectRoot, d.logDir), 'dev-stack-pids.json');
    const listeners = listenersByStack.get(d.stackId) ?? { own: [], external: [] };
    const hasTrace = existsSync(path) || existsSync(pidFileForStack) || listeners.own.length > 0;
    if (!hasTrace) continue;
    const state = leaseState({ d, p, listeners });
    const verdict = state.verdict.verdict;
    const candidate = verdict === 'orphan' || verdict === 'ghost';
    const served = {};
    for (const service of SERVICES) {
      if (!listeners.own.some((entry) => entry.port === p[service])) continue;
      served[service] = await httpStatus(`http://127.0.0.1:${p[service]}${ENDPOINTS[service]}`);
    }
    const serving = Object.entries(served)
      .filter(([, status]) => status !== null && status < 500)
      .map(([service]) => service);
    const ownTrace = state.lease !== null || state.corrupt || existsSync(pidFileForStack);
    const stackNumber = String(d.stackId).replace(/^stack-/, '');
    const suggestion = !candidate
      ? null
      : ownTrace || serving.length === 0
        ? `node packages/xhkit/src/dev-stack.mts stop --stack ${stackNumber} --cwd ${ctx.projectRoot}`
        : `端口上服务在响应（${serving.join(',')}），但本 checkout 没有它的租约/pid 记录 —— 可能是别的 checkout 起的栈：先到那个 checkout 执行 stop，或在此处 acquire --stack ${stackNumber} --cwd ${ctx.projectRoot} 认领`;
    findings.push({
      stackId: d.stackId,
      verdict,
      reasons: state.verdict.reasons,
      candidate,
      ownTrace,
      ownPorts: state.verdict.ownPorts,
      externalPorts: state.verdict.externalPorts,
      served,
      serving,
      leaseExists: state.lease !== null || state.corrupt,
      leasePath: path,
      pidFileExists: existsSync(pidFileForStack),
      mismatch: state.checks.mismatches,
      unverifiable: state.checks.unverifiable,
      suggestion,
    });
  }
  const candidates = findings.filter((entry) => entry.candidate);
  if (ctx.args.json) {
    console.log(JSON.stringify({ action: 'gc', projectRoot: ctx.projectRoot, dryRun: true, killed: 0, findings, candidates: candidates.length }, null, 2));
  } else {
    console.log(`[dev-stack] gc (dry-run, read-only, killed=0) cwd=${ctx.projectRoot}`);
    if (findings.length === 0) console.log('  (no stack has a lease, a pid file or a profile-matched listener)');
    for (const entry of findings) {
      const flag = entry.candidate ? 'COLLECT' : 'keep';
      console.log(`  ${entry.stackId.padEnd(8)} ${flag} verdict=${entry.verdict ?? '-'} ownPorts=${entry.ownPorts.join(',') || '-'}`);
      console.log(`    reasons  ${entry.reasons.join(' ') || '-'}`);
      if (entry.serving.length > 0) {
        console.log(`    serving  ${entry.serving.map((service) => `${service}:${entry.served[service]}`).join(' ')}` +
          `${entry.ownTrace ? '' : ' (本 checkout 无痕证)'}`);
      }
      if (entry.externalPorts.length > 0) {
        console.log(`    external ${entry.externalPorts.join(',')} (别人家的端口：不参与判定，也不会被建议清理)`);
      }
      for (const mismatch of entry.mismatch) {
        console.log(`    mismatch ${mismatch.code} ${mismatch.field} expected=${JSON.stringify(mismatch.expected)} actual=${JSON.stringify(mismatch.actual)}`);
      }
      if (entry.suggestion) console.log(`    suggestion ${entry.suggestion}`);
    }
    console.log(
      `[dev-stack] ${candidates.length === 0 ? 'nothing to collect' : `${candidates.length} candidate(s) — 建议命令已给出，gc 不会自己 kill`}`,
    );
  }
  if (candidates.length > 0) process.exitCode = 1;
}

export function gcOrphans() {
  const table = processTable();
  if (!table || table.size === 0) {
    if (ctx.args.json) console.log(JSON.stringify({ action: 'gc', mode: 'orphans', projectRoot: ctx.projectRoot, unknown: true, orphans: null }, null, 2));
    else console.log('[dev-stack] gc --orphans UNKNOWN：进程表探测失败（不当作「没有孤儿」）');
    process.exitCode = 2;
    return;
  }
  const FAMILIES = [
    { family: 'mvn', re: /\bmvn(\.cmd)?\b|maven/i },
    { family: 'cargo', re: /\bcargo\b|rustc/i },
    { family: 'node', re: /\bnode(\.exe)?\b/i },
    { family: 'java', re: /\bjava(w)?(\.exe)?\b/i },
  ];
  const families = { mvn: 0, cargo: 0, node: 0, java: 0 };
  const orphans = [];
  for (const [pid, info] of table) {
    if (pid === process.pid) continue;
    const cmd = String(info?.commandLine ?? '');
    if (cmd === '') continue;
    const match = FAMILIES.find((entry) => entry.re.test(cmd));
    if (!match) continue;
    families[match.family] += 1;
    const parentPid = Number(info?.parentPid) || 0;
    if (parentPid > 0 && table.has(parentPid)) continue;
    orphans.push({ pid, parentPid, family: match.family, command: cmd.slice(0, 160) });
  }
  if (ctx.args.json) {
    console.log(JSON.stringify({
      action: 'gc', mode: 'orphans', projectRoot: ctx.projectRoot, unknown: false,
      orphans: orphans.length, families, items: orphans,
    }, null, 2));
  } else {
    console.log(`[dev-stack] gc --orphans (report-only, 不杀任何进程) cwd=${ctx.projectRoot}`);
    console.log(`  scanned=${table.size} mvn=${families.mvn} cargo=${families.cargo} node=${families.node} java=${families.java}`);
    for (const entry of orphans) {
      console.log(`  ORPHAN ${entry.family.padEnd(5)} pid=${entry.pid} parent=${entry.parentPid} ${entry.command}`);
    }
    console.log(`[dev-stack] orphans=${orphans.length}`);
  }
}

export async function janitor() {
  const { findings, docker } = collectJanitorFacts();
  const stale = findings.filter((entry) => entry.decision === 'stale');
  const plannedContainers = stale
    .filter((entry) => entry.container !== null && entry.container.state === 'running' && entry.containerOwned)
    .map((entry) => entry.container);
  const mode = ctx.args.apply ? 'apply' : 'dry-run';
  const applied = [];
  const failures = [];

  if (ctx.args.apply) {
    for (const entry of stale) {
      const hasOwnedContainer = entry.container !== null && entry.containerOwned;
      const canCompose = hasOwnedContainer && existsSync(join(ctx.projectRoot, 'docker-compose.yml'));
      const stopArgs = [scriptPath, 'stop', '--stack', entry.index, '--cwd', ctx.projectRoot, ...(canCompose ? ['--with-pg'] : [])];
      console.log(`[dev-stack] janitor stop ${entry.stackId}: node packages/xhkit/src/dev-stack.mts ${stopArgs.slice(1).join(' ')}`);
      const result = spawnSync(process.execPath, stopArgs, { cwd: ctx.projectRoot, encoding: 'utf8', windowsHide: true });
      const output = `${result.stdout ?? ''}${result.stderr ?? ''}`.trim();
      for (const line of output.split(/\r?\n/).filter(Boolean)) console.log(`    ${line}`);
      if (result.status !== 0) {
        failures.push({ stackId: entry.stackId, stage: 'stop', exit: result.status, detail: output.slice(-400) });
      }
      applied.push({ stackId: entry.stackId, stage: 'stop', exit: result.status });
    }
    if (plannedContainers.length > 0) {
      const afterStop = listPgContainers();
      if (!afterStop.ok) failures.push({ stackId: '-', stage: 'docker-ps', detail: afterStop.error });
      const names = new Set(plannedContainers.map((entry) => entry.name));
      const removable = afterStop.ok ? afterStop.containers.filter((entry) => names.has(entry.name)) : [];
      console.log(`[dev-stack] pg containers to remove (${removable.length}):`);
      for (const entry of removable) {
        console.log(`  - ${entry.name} state=${entry.state} ports=${entry.ports || '(none)'} project=${entry.project || '(none)'}`);
      }
      console.log(`[dev-stack] volumes kept (not pruned): ${stale.map((entry) => `${entry.stackId}_pgdata`).join(', ') || '(none)'}`);
      for (const entry of removable) {
        const removed = spawnSync('docker', ['rm', '-f', entry.name], { encoding: 'utf8', windowsHide: true });
        const detail = `${removed.stdout ?? ''}${removed.stderr ?? ''}`.trim();
        if (removed.status !== 0) failures.push({ stackId: entry.name, stage: 'docker-rm', exit: removed.status, detail });
        applied.push({ stackId: entry.name, stage: 'docker-rm', exit: removed.status });
        console.log(`[dev-stack] docker rm -f ${entry.name} => exit ${removed.status}${detail ? ` ${detail}` : ''}`);
      }
    }
  }

  const after = ctx.args.apply ? collectJanitorFacts() : null;
  if (ctx.args.json) {
    console.log(JSON.stringify({
      action: 'janitor',
      projectRoot: ctx.projectRoot,
      dryRun: !ctx.args.apply,
      mode,
      dockerAvailable: docker.ok,
      dockerError: docker.error,
      findings,
      stale: stale.length,
      plannedContainers: plannedContainers.map((entry) => entry.name),
      applied,
      failures,
      after: after === null
        ? null
        : {
            stale: after.findings.filter((entry) => entry.decision === 'stale').length,
            findings: after.findings.filter((entry) => entry.decision !== 'skip-no-trace'),
          },
    }, null, 2));
  } else {
    console.log(`[dev-stack] janitor (${mode}${ctx.args.apply ? '' : ', pass --apply to act'}) cwd=${ctx.projectRoot} ttl=${formatDuration(DEFAULT_STALE_AFTER_MS)}`);
    if (!docker.ok) console.log(`  WARN docker ps unavailable: ${docker.error}（容器侧判不了，不当作没有容器）`);
    for (const entry of findings) {
      if (entry.decision === 'skip-no-trace') continue;
      console.log(`  ${entry.stackId.padEnd(8)} ${entry.decision.padEnd(16)} lease=${entry.leaseExists ? 'yes' : entry.leaseCorrupt ? 'corrupt' : 'no'}` +
        ` phase=${entry.phase} heartbeatAge=${formatDuration(entry.heartbeatAgeMs)} heartbeatFresh=${entry.heartbeatFresh}` +
        ` pidAlive=${entry.pidAlive}${entry.alivePids.length > 0 ? `(${entry.alivePids.join(',')})` : ''}` +
        `${entry.recycledPids.length > 0 ? ` recycledPids=${entry.recycledPids.join(',')}` : ''}` +
        ` ownPorts=${entry.ownPorts.join(',') || '-'}`);
      console.log(`    reasons  ${entry.reasons.join(' ')}`);
      if (entry.container) {
        console.log(`    pg       ${entry.container.name} state=${entry.container.state} ports=${entry.container.ports || '(none)'}` +
          ` project=${entry.container.project || '(none)'} owned=${entry.containerOwned}`);
      }
    }
    console.log(`[dev-stack] stale=${stale.length}${stale.length > 0 ? ` (${stale.map((entry) => entry.stackId).join(',')})` : ''}`);
    if (!ctx.args.apply && stale.length > 0) {
      console.log('[dev-stack] 处置：node packages/xhkit/src/dev-stack.mts janitor --apply');
    }
    if (ctx.args.apply && after !== null) {
      console.log(`[dev-stack] applied ${applied.length} step(s), failures=${failures.length}`);
      for (const failure of failures) console.log(`  FAIL ${failure.stackId} ${failure.stage} exit=${failure.exit ?? '?'} ${failure.detail ?? ''}`);
      const stillStale = after.findings.filter((entry) => entry.decision === 'stale');
      console.log(`[dev-stack] after: stale=${stillStale.length}${stillStale.length > 0 ? ` (${stillStale.map((entry) => entry.stackId).join(',')})` : ''}`);
      for (const entry of after.findings.filter((item) => item.decision !== 'skip-no-trace')) {
        console.log(`  ${entry.stackId.padEnd(8)} ${entry.decision.padEnd(16)} lease=${entry.leaseExists ? 'yes' : 'no'}` +
          ` pg=${entry.container ? `${entry.container.name}:${entry.container.state}` : '(none)'}`);
      }
    }
  }
  if (!ctx.args.apply && stale.length > 0) process.exitCode = 1;
  if (ctx.args.apply) {
    const remaining = (after?.findings ?? []).filter((entry) => entry.decision === 'stale').length;
    if (failures.length > 0 || remaining > 0) process.exitCode = 1;
  }
}

export function listPgContainers() {
  const result = spawnSync(
    'docker',
    ['ps', '-a', '--filter', 'name=xihe-stack', '--format', '{{.Names}}|{{.State}}|{{.Ports}}|{{.Label "com.docker.compose.project"}}'],
    { encoding: 'utf8', windowsHide: true },
  );
  if (result.error || result.status !== 0) {
    return { ok: false, error: (result.error?.message ?? result.stderr ?? '').trim() || `docker ps exit ${result.status}`, containers: [] };
  }
  const containers = result.stdout
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => {
      const [name, state, published, project] = line.split('|');
      const match = /:(\d+)->5432\/tcp/.exec(published ?? '');
      return {
        name: name ?? '',
        state: state ?? '',
        ports: published ?? '',
        project: project ?? '',
        hostPort: match ? Number(match[1]) : null,
      };
    });
  return { ok: true, error: null, containers };
}

export function containerActivity(names) {
  if (names.length === 0) return { ok: true, error: null, byName: {} };
  const result = spawnSync(
    'docker',
    ['inspect', '--format', '{{.Name}}|{{.State.Status}}|{{.State.StartedAt}}|{{.State.FinishedAt}}', ...names],
    { encoding: 'utf8', windowsHide: true },
  );
  if (result.error || result.status !== 0) {
    const error = (result.stderr ?? result.error?.message ?? '').trim() || `docker inspect exit ${result.status}`;
    return { ok: false, error, byName: {} };
  }
  const byName = {};
  for (const line of String(result.stdout ?? '').split(/\r?\n/)) {
    const trimmed = line.trim().replace(/^\//, '');
    if (!trimmed) continue;
    const [name, status, startedAt, finishedAt] = trimmed.split('|');
    if (!name) continue;
    const startedMs = Date.parse(startedAt ?? '');
    const finishedMs = Date.parse(finishedAt ?? '');
    const candidates = [startedMs, finishedMs].filter((value) => Number.isFinite(value));
    byName[name] = {
      status: status ?? '',
      startedAt: Number.isFinite(startedMs) ? startedAt : null,
      finishedAt: Number.isFinite(finishedMs) ? finishedAt : null,
      lastMs: candidates.length > 0 ? Math.max(...candidates) : null,
    };
  }
  return { ok: true, error: null, byName };
}

export function freeBytesOf(path) {
  try {
    const stats = statfsSync(path);
    return Number(stats?.bavail ?? stats?.bfree ?? 0) * Number(stats?.bsize ?? 0);
  } catch {
    return null;
  }
}

export function formatBytes(bytes) {
  if (bytes === null || bytes === undefined) return 'unknown';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let value = Number(bytes);
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${value.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`;
}

export function formatDuration(ms) {
  if (ms === null || ms === undefined) return '?';
  const seconds = Math.round(ms / 1000);
  if (seconds < 120) return `${seconds}s`;
  const minutes = Math.round(seconds / 60);
  if (minutes < 120) return `${minutes}m`;
  const hours = Math.round(minutes / 60);
  if (hours < 72) return `${hours}h`;
  return `${Math.round(hours / 24)}d`;
}
