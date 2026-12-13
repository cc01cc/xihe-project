import { spawnSync } from 'node:child_process';

const PROCESS_TABLE_TTL_MS = 2000;
let tableCache = { at: 0, table: null };

export function processTable() {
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
      // ignore malformed process output
    }
  }
  tableCache = { at: Date.now(), table };
  return table;
}
