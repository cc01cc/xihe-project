
export const DEFAULT_TIMEOUTS = Object.freeze({
  pgMs: 45_000,
  cpMs: 240_000,
  agentMs: 90_000,
  runtimeMs: 60_000,
  uiMs: 60_000,
  pollMs: 500,
});

export const PHASE_ORDER = Object.freeze(['pg', 'cp', 'agent', 'runtime', 'ui']);

const stamp = (now) => new Date(now()).toISOString();

export async function waitForPhase({
  phase,
  service,
  spec,
  probe,
  now,
  sleep,
  logProbe,
  alive,
  pollMs = DEFAULT_TIMEOUTS.pollMs,
}) {
  const startedAt = now();
  const deadline = startedAt + phase.timeoutMs;
  let attempts = 0;
  let lastState = null;
  for (;;) {
    attempts += 1;
    let result;
    try {
      result = await probe(service, spec);
    } catch (error) {
      result = {
        ready: false,
        state: `probe threw: ${error instanceof Error ? error.message : String(error)}`,
      };
    }
    logProbe({
      at: stamp(now),
      phase: phase.name,
      service,
      attempt: attempts,
      url: result.url ?? spec?.url ?? null,
      httpStatus: result.httpStatus ?? null,
      listening: result.listening ?? null,
      state: result.state ?? (result.ready ? 'ready' : 'not-ready'),
      elapsedMs: now() - startedAt,
    });
    if (result.ready) {
      return { ready: true, attempts, elapsedMs: now() - startedAt, lastProbe: result };
    }
    if (typeof alive === 'function' && !alive()) {
      logProbe.console?.(
        `[supervisor] step=${phase.name} process exited before becoming ready (${attempts} probes, ` +
          `${((now() - startedAt) / 1000).toFixed(2)}s)`,
      );
      logProbe({
        at: stamp(now),
        phase: phase.name,
        service,
        attempt: attempts,
        url: result.url ?? spec?.url ?? null,
        httpStatus: null,
        listening: false,
        state: 'process exited',
        elapsedMs: now() - startedAt,
      });
      return { ready: false, exited: true, attempts, elapsedMs: now() - startedAt, lastProbe: result };
    }
    if (lastState !== result.state) {
      lastState = result.state;
      logProbe.console?.(
        `[supervisor] step=${phase.name} waiting (attempt ${attempts}): ${result.state}` +
          ` (${((deadline - now()) / 1000).toFixed(1)}s left)`,
      );
    }
    if (now() >= deadline) {
      return { ready: false, attempts, elapsedMs: now() - startedAt, lastProbe: result };
    }
    await sleep(pollMs);
  }
}

export async function runPhases({ phases, services, deps }) {
  const { spawnService, probe, now, sleep, log, logProbe, isServiceRunning } = deps;
  const events = [];
  const started = [];

  if (typeof spawnService !== 'function' || typeof probe !== 'function') {
    throw new Error('runPhases requires deps.spawnService and deps.probe');
  }

  for (const phase of phases) {
    const phaseStart = now();
    const phaseServices = phase.services ?? [phase.name];

    for (const name of phaseServices) {
      const spec = services?.[name];
      if (!spec) {
        return {
          ok: false,
          events,
          started,
          failed: {
            phase: phase.name,
            service: name,
            reason: `no manifest entry for service ${JSON.stringify(name)}`,
            elapsedMs: 0,
            hint: `manifest 缺少 ${name}：用 --exe ${name}=<path> 覆盖，或检查 --install 目录布局`,
          },
        };
      }
      if (spec.spawn === false) {
        log(`[supervisor] step=${phase.name} ${name} is not launch-owned (spawn=false); gating only`);
        events.push({ event: 'external', phase: phase.name, service: name, at: stamp(now) });
        continue;
      }
      if (typeof isServiceRunning === 'function' && isServiceRunning(name, spec)) {
        log(`[supervisor] step=${phase.name} ${name} already running; gating on readiness instead of respawning`);
        events.push({ event: 'already-running', phase: phase.name, service: name, at: stamp(now) });
        continue;
      }
      let spawned;
      try {
        spawned = await spawnService(name, spec);
      } catch (error) {
        return {
          ok: false,
          events,
          started,
          failed: {
            phase: phase.name,
            service: name,
            reason: `spawn failed: ${error instanceof Error ? error.message : String(error)}`,
            elapsedMs: now() - phaseStart,
            hint: (phase.failureHint ?? defaultHint)({ phase, service: name, spawned: null, error }),
            logs: spec.logPaths ?? null,
          },
        };
      }
      const record = {
        service: name,
        pid: spawned?.pid ?? null,
        port: spec.port ?? null,
        exe: spec.exe ?? null,
        args: spec.args ?? [],
        cwd: spec.cwd ?? null,
        startedAt: stamp(now),
        logPaths: spec.logPaths ?? null,
      };
      started.push(record);
      spec.pid = record.pid;
      events.push({ event: 'spawn', phase: phase.name, service: name, pid: record.pid, at: stamp(now) });
      log(`[supervisor] step=${phase.name} spawned ${name} pid=${record.pid} port=${record.port ?? '-'} log=${spec.logPaths?.out ?? '-'}`);
    }

    const gatedService = phaseServices[phaseServices.length - 1];
    const gatedSpec = services?.[gatedService];
    const gate = await waitForPhase({
      phase,
      service: gatedService,
      spec: gatedSpec,
      probe,
      now,
      sleep,
      logProbe,
      alive:
        typeof isServiceRunning === 'function'
          ? () => !gatedSpec?.pid || isServiceRunning(gatedService, gatedSpec)
          : undefined,
      pollMs: phase.pollMs ?? DEFAULT_TIMEOUTS.pollMs,
    });
    events.push({
      event: gate.ready ? 'ready' : gate.exited ? 'exited' : 'timeout',
      phase: phase.name,
      service: gatedService,
      attempts: gate.attempts,
      elapsedMs: gate.elapsedMs,
      at: stamp(now),
    });
    if (!gate.ready) {
      const hintBase = (phase.failureHint ?? defaultHint)({
        phase,
        service: gatedService,
        lastProbe: gate.lastProbe,
        attempts: gate.attempts,
      });
      return {
        ok: false,
        events,
        started,
        failed: {
          phase: phase.name,
          service: gatedService,
          reason: gate.exited ? 'process exited before becoming ready' : 'readiness timeout',
          attempts: gate.attempts,
          elapsedMs: gate.elapsedMs,
          lastProbe: gate.lastProbe,
          logs: gatedSpec?.logPaths ?? null,
          hint: gate.exited
            ? `进程已退出（不是超时）：先看 ${gatedSpec?.logPaths?.err ?? '<service>.err.log'} 的最后一段；${hintBase}`
            : hintBase,
        },
      };
    }
    log(
      `[supervisor] step=${phase.name} ready in ${(gate.elapsedMs / 1000).toFixed(2)}s (${gate.attempts} probes)`,
    );
  }

  return { ok: true, events, started };
}

function defaultHint({ phase, service, lastProbe }) {
  return (
    `step ${phase.name} did not become ready: ${lastProbe?.state ?? 'unknown'}; ` +
    `inspect the ${service} logs, then re-run \`status\` (the process is left running for inspection)`
  );
}

export async function stopServices({ started, deps, verifyPorts, residualDeadlineMs = 15_000 }) {
  const { killTree, now, sleep, log, isServiceRunning } = deps;
  const killed = [];
  for (const record of [...started].reverse()) {
    const alive = typeof isServiceRunning === 'function' ? isServiceRunning(record.service, record) : true;
    if (!alive) {
      log(`[supervisor] stop ${record.service} pid=${record.pid} already gone`);
      killed.push({ ...record, alreadyGone: true });
      continue;
    }
    const result = await killTree(record);
    killed.push({ ...record, killed: result?.ok !== false, exitCode: result?.exitCode ?? null });
    log(`[supervisor] stop ${record.service} pid=${record.pid} tree exit=${result?.exitCode ?? '-'}`);
  }

  const deadline = now() + residualDeadlineMs;
  let residual = [];
  for (;;) {
    residual = await verifyPorts();
    if (residual.length === 0 || now() >= deadline) break;
    await sleep(500);
  }
  return { killed, residual, ok: residual.length === 0 };
}

export function formatFailure({ failed, started, logDir }) {
  const lines = [];
  lines.push(
    `[launcher] FAILED at step=${failed.phase}${failed.service && failed.service !== failed.phase ? ` (service=${failed.service})` : ''}` +
      ` after ${((failed.elapsedMs ?? 0) / 1000).toFixed(1)}s${failed.attempts ? ` / ${failed.attempts} probes` : ''}`,
  );
  if (failed.reason) lines.push(`[launcher] reason: ${failed.reason}`);
  if (failed.lastProbe) {
    lines.push(
      `[launcher] last probe: ${failed.lastProbe.state ?? 'ready'}${failed.lastProbe.url ? ` url=${failed.lastProbe.url}` : ''}`,
    );
  }
  const stillUp = started.filter((s) => s.pid);
  lines.push(
    `[launcher] services started before the failure: ${stillUp.length ? stillUp.map((s) => `${s.service}(pid=${s.pid})`).join(', ') : 'none'}`,
  );
  if (failed.logs) lines.push(`[launcher] logs: ${failed.logs.out} | ${failed.logs.err}`);
  if (logDir) lines.push(`[launcher] launcher log: ${logDir}`);
  if (failed.hint) lines.push(`[launcher] next: ${failed.hint}`);
  return lines.join('\n');
}

export function sanitizeNoProxyEnv(env) {
  const cleaned = { ...env };
  for (const key of ['NO_PROXY', 'no_proxy']) {
    const value = cleaned[key];
    if (typeof value !== 'string' || !/[[\]]/.test(value)) continue;
    cleaned[key] = value
      .split(',')
      .map((entry) => entry.trim())
      .filter((entry) => entry && !/[[\]]/.test(entry))
      .join(',');
  }
  return cleaned;
}
