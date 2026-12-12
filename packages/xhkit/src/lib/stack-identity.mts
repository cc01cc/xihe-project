
import { spawnSync } from 'node:child_process';

const isPid = (value) => Number.isInteger(value) && value > 0;

export function launcherPidOf(entry) {
  if (!entry) return null;
  if (isPid(entry.launcherPid)) return entry.launcherPid;
  return isPid(entry.pid) ? entry.pid : null;
}

export function listenerPidOf(entry) {
  if (!entry) return null;
  return isPid(entry.listenerPid) ? entry.listenerPid : null;
}

export function recordAlive(entry, isAlive) {
  return [launcherPidOf(entry), listenerPidOf(entry)].some((pid) => pid !== null && isAlive(pid));
}

export function launcherAlive(entry, isAlive) {
  const pid = launcherPidOf(entry);
  return pid !== null && isAlive(pid);
}

export function makeRecordEntry({ launcherPid, listenerPid = null, port, startedAt, now = new Date() }) {
  return {
    pid: launcherPid,
    launcherPid,
    listenerPid,
    port,
    startedAt: startedAt ?? now.toISOString(),
  };
}

export const IDENTITY_SOURCE = {
  record: 'record',
  ancestorOfListener: 'ancestor-of-listener',
  unverified: 'unverified',
};

export function resolveServiceIdentity({
  entry = null,
  listenerPid = null,
  isAlive,
  isWrapper,
  findLauncherAncestor = () => null,
} = {}) {
  const recordedLauncher = launcherPidOf(entry);
  const recordedListener = listenerPidOf(entry);
  const effectiveListener = isPid(listenerPid) ? listenerPid : recordedListener;

  if (recordedLauncher !== null && isAlive(recordedLauncher) && isWrapper(recordedLauncher)) {
    return {
      launcherPid: recordedLauncher,
      listenerPid: effectiveListener,
      alive: true,
      identitySource: IDENTITY_SOURCE.record,
    };
  }

  if (isPid(listenerPid)) {
    const found = findLauncherAncestor(listenerPid);
    if (isPid(found)) {
      return {
        launcherPid: found,
        listenerPid,
        alive: true,
        identitySource: IDENTITY_SOURCE.ancestorOfListener,
      };
    }
  }

  return {
    launcherPid: recordedLauncher,
    listenerPid: effectiveListener,
    alive: recordAlive(entry, isAlive),
    identitySource: IDENTITY_SOURCE.unverified,
  };
}

const PROCESS_TABLE_TTL_MS = 3000;
let tableCache = { at: 0, table: null };
let processFacts = null;

export function __setProcessFacts(facts) {
  processFacts = facts;
  tableCache = { at: 0, table: null };
}

export function resetProcessTableCache() {
  tableCache = { at: 0, table: null };
}

function loadProcessTable() {
  if (processFacts?.table) return processFacts.table();
  if (process.platform !== 'win32') return new Map();
  if (tableCache.table && Date.now() - tableCache.at < PROCESS_TABLE_TTL_MS) return tableCache.table;
  const table = new Map();
  const result = spawnSync(
    'powershell.exe',
    [
      '-NoProfile',
      '-Command',
      'Get-CimInstance Win32_Process | Select-Object ProcessId,ParentProcessId,CommandLine | ConvertTo-Json -Compress',
    ],
    { encoding: 'utf8', windowsHide: true, maxBuffer: 32 * 1024 * 1024 },
  );
  if (result.status === 0) {
    try {
      const parsed = JSON.parse(String(result.stdout || '').trim() || 'null');
      const list = Array.isArray(parsed) ? parsed : parsed ? [parsed] : [];
      for (const row of list) {
        const pid = Number(row?.ProcessId);
        if (!Number.isInteger(pid) || pid <= 0) continue;
        table.set(pid, {
          parentPid: Number(row?.ParentProcessId) || 0,
          commandLine: String(row?.CommandLine ?? ''),
        });
      }
    } catch {
    }
  }
  tableCache = { at: Date.now(), table };
  return table;
}

export function processInfo(pid) {
  if (processFacts?.info) return processFacts.info(pid);
  return loadProcessTable().get(Number(pid)) ?? null;
}

export function commandLineOf(pid) {
  return processInfo(pid)?.commandLine ?? '';
}

export function processTable() {
  return loadProcessTable();
}

export function isOurWrapper(pid) {
  if (process.platform !== 'win32' && !processFacts?.info) return true; // 非 Windows 保持旧语义（无命令行可查）
  return /stack-run\.mts/i.test(commandLineOf(pid));
}

export function findLauncherAncestorPid(startPid, maxDepth = 6) {
  let current = Number(startPid);
  let found = null;
  for (let depth = 0; depth < maxDepth && current > 0; depth += 1) {
    const info = processInfo(current);
    if (!info) break;
    if (/stack-run\.mts/i.test(info.commandLine)) found = current;
    current = info.parentPid;
  }
  return found;
}
