import { spawnSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { launcherAlive } from './stack-identity.mts';

function resolvePowerShell() {
  const root = process.env.SystemRoot ?? process.env.windir ?? 'C:\\Windows';
  const absolute = join(root, 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
  return existsSync(absolute) ? absolute : 'powershell.exe';
}

const POWERSHELL = resolvePowerShell();

export const SERVICE_OWNER = {
  runtime: /xihe-runtime/i,
  cp: /spring-boot:run|control-plane|xihe-cp|xihe\.cp|CpApplication/i,
  agent: /xihe_agent|xihe-agent/i,
  ui: /dev-ui-host|vite\b|xihe-ui/i,
};

export function stackListeners(portList, { isWindows = process.platform === 'win32' } = {}) {
  if (!isWindows || portList.length === 0) return [];
  const ps =
    `$ports=@(${portList.join(',')});` +
    'Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |' +
    ' Where-Object { $ports -contains $_.LocalPort } |' +
    ' ForEach-Object { $proc = Get-Process -Id $_.OwningProcess -ErrorAction SilentlyContinue;' +
    ' if ($proc) { $c = (Get-CimInstance Win32_Process -Filter "ProcessId=$($_.OwningProcess)").CommandLine;' +
    " $st = ''; try { $st = $proc.StartTime.ToUniversalTime().ToString('o') } catch { $st = '' };" +
    ' [pscustomobject]@{ port=[int]$_.LocalPort; pid=[int]$_.OwningProcess; name=[string]$proc.ProcessName; cmdline=[string]$c; startedAt=[string]$st } } }' +
    ' | ConvertTo-Json -Compress';
  const result = spawnSync(POWERSHELL, ['-NoProfile', '-Command', ps], { encoding: 'utf8', windowsHide: true });
  if (result.status !== 0) return [];
  const text = String(result.stdout || '').trim();
  if (text === '') return [];
  try {
    const parsed = JSON.parse(text);
    return Array.isArray(parsed) ? parsed : [parsed];
  } catch {
    return [];
  }
}

export function serviceForPort(ports, port) {
  return Object.keys(ports).find((service) => ports[service] === port);
}

export function classifyListener(listener, { ports, services, isWindows = process.platform === 'win32' } = {}) {
  if (!isWindows) return { kind: 'unsupported' };
  const service = serviceForPort(ports, listener.port);
  if (services !== undefined && (service === undefined || !services.includes(service))) {
    return { kind: 'ignored', service: service ?? null };
  }
  const profile = service ? SERVICE_OWNER[service] : undefined;
  const identity = `${listener.name ?? ''} ${listener.cmdline ?? ''}`;
  if (service && profile && profile.test(identity)) return { kind: 'kill', service };
  return { kind: 'foreign', service: service ?? null };
}

export function sweepOrphanProcesses({ derived, reason, services, quietWhenIdle = false } = {}) {
  const ports = derived.ports;
  const killed = [];
  const foreign = [];
  for (const listener of stackListeners(Object.values(ports))) {
    const decision = classifyListener(listener, { ports, services });
    if (decision.kind === 'unsupported') break;
    if (decision.kind === 'ignored') continue;
    if (decision.kind === 'kill') {
      console.log(
        `[dev-stack] ${reason}: orphan ${decision.service} pid=${listener.pid} name=${listener.name} ` +
          `port=${listener.port} (${derived.stackId}) — killing (stack port + service profile)`,
      );
      const result = spawnSync('taskkill', ['/PID', String(listener.pid), '/T', '/F'], { windowsHide: true });
      if (result.status === 0) {
        killed.push(listener);
      } else {
        console.error(`[dev-stack] ${reason}: taskkill pid=${listener.pid} failed (exit ${result.status})`);
      }
    } else {
      console.warn(
        `[dev-stack] ${reason}: WARN port ${listener.port} held by a FOREIGN process ` +
          `(pid=${listener.pid} name=${listener.name}) — not ours to kill; stop it manually if the port stays busy`,
      );
      foreign.push(listener);
    }
  }
  if (!quietWhenIdle && killed.length === 0 && foreign.length === 0) {
    console.log(`[dev-stack] ${reason}: no orphan listeners on ${derived.stackId} ports`);
  }
  return { killed, foreign };
}

export function readStackPidRecord(projectRoot, derived) {
  try {
    return JSON.parse(readFileSync(join(projectRoot, derived.logDir, 'dev-stack-pids.json'), 'utf8'));
  } catch {
    return null;
  }
}

export function recordedServiceAlive(projectRoot, derived, service) {
  const record = readStackPidRecord(projectRoot, derived);
  return launcherAlive(record?.services?.[service], (pid) => {
    try {
      process.kill(pid, 0);
      return true;
    } catch {
      return false;
    }
  });
}
