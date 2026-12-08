/**
 * Host E2E shard plan (task-2106).
 *
 * The host lane used to derive one port block, one data root and one
 * PostgreSQL project from one process-wide run id. Four shards therefore
 * either had to run serially or collide on ports, volumes and artifacts.
 *
 * This module is the single deterministic source for:
 * - the four fixed port blocks (the 27339 OS-reserved port is never used);
 * - the per-shard data/artifact roots and PostgreSQL project prefix;
 * - spec assignment and the overlap assertions a merged report depends on.
 *
 * It does not spawn anything and does not read env. The runner feeds it the
 * CLI values; tests feed it explicit probes.
 */
import { basename, isAbsolute, join, resolve, sep } from 'node:path'

export const HOST_SHARD_COUNT = 4

/** Offsets used by e2e-host: ui/cp/agent/runtime/pg + fake oauth/mcp/llm. */
export const HOST_PORT_OFFSETS = Object.freeze([0, 1, 2, 3, 4, 10, 11, 12])
export const HOST_PORT_MIN = 27000
export const HOST_PORT_MAX = 29112
export const HOST_OS_EXCLUDED_PORTS = Object.freeze([27339])

/**
 * Fixed bases, one per shard. 27100/27200/27350/27450 all sit inside the
 * runner's 27000-29112 block and none of their offsets includes 27339.
 */
export const HOST_SHARD_PORT_BASES = Object.freeze([27100, 27200, 27350, 27450])

export type HostShardErrorCode =
  | 'E_SHARD_SELECTION'
  | 'E_SHARD_PORT_BASE'
  | 'E_SHARD_PORTS_BUSY'
  | 'E_SHARD_SPECS_EMPTY'
  | 'E_SHARD_REPORT'

export class HostShardError extends Error {
  code: HostShardErrorCode

  constructor(code: HostShardErrorCode, message: string) {
    super(message)
    this.name = 'HostShardError'
    this.code = code
  }
}

export interface HostShardSelection {
  index: number
  count: number
}

export interface HostShardPorts {
  ui: number
  cp: number
  agent: number
  runtime: number
  pg: number
  fakeOAuth: number
  fakeMcp: number
  fakeLlm: number
}

export interface HostShardPlan {
  index: number
  count: number
  runId: string
  runIdPrefix: string
  portBase: number
  ports: HostShardPorts
  dataRoot: string
  hostRoot: string
  artifactDir: string
  pgProjectName: string
}

export interface PortBindVerdict {
  state: 'free' | 'in-use' | 'unknown'
  port?: number
  reason?: string
}

/** `--shard=3/4`; absent/empty means "not a shard". */
export function parseShardSelection(raw: string | null | undefined): HostShardSelection | null {
  if (raw === null || raw === undefined || String(raw).trim() === '') return null
  const match = /^\s*(\d+)\s*\/\s*(\d+)\s*$/.exec(String(raw))
  if (!match) {
    throw new HostShardError('E_SHARD_SELECTION', `--shard must look like <index>/<count>; got ${JSON.stringify(raw)}`)
  }
  const index = Number(match[1])
  const count = Number(match[2])
  if (!Number.isInteger(count) || count < 1 || count > HOST_SHARD_COUNT) {
    throw new HostShardError('E_SHARD_SELECTION', `--shard count must be 1..${HOST_SHARD_COUNT}; got ${count}`)
  }
  if (!Number.isInteger(index) || index < 1 || index > count) {
    throw new HostShardError('E_SHARD_SELECTION', `--shard index must be 1..${count}; got ${index}`)
  }
  return { index, count }
}

/** Safe token for run ids / compose names (lowercase letters, digits, dash). */
export function sanitizeShardToken(value: string): string {
  const token = String(value).trim().toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '')
  if (token === '') throw new HostShardError('E_SHARD_SELECTION', 'shard group must contain at least one letter or digit')
  return token
}

export function hostPortsForBase(portBase: number): HostShardPorts {
  return {
    ui: portBase,
    cp: portBase + 1,
    agent: portBase + 2,
    runtime: portBase + 3,
    pg: portBase + 4,
    fakeOAuth: portBase + 10,
    fakeMcp: portBase + 11,
    fakeLlm: portBase + 12,
  }
}

/** The eight ports a shard owns; `--allow-ports` consumes this list. */
export function hostPortList(ports: HostShardPorts): number[] {
  return [ports.ui, ports.cp, ports.agent, ports.runtime, ports.pg, ports.fakeOAuth, ports.fakeMcp, ports.fakeLlm]
}

export function assertPortBaseUsable(portBase: number): void {
  if (!Number.isInteger(portBase)) {
    throw new HostShardError('E_SHARD_PORT_BASE', `port base must be an integer; got ${portBase}`)
  }
  const last = portBase + Math.max(...HOST_PORT_OFFSETS)
  if (portBase < HOST_PORT_MIN || last > HOST_PORT_MAX) {
    throw new HostShardError(
      'E_SHARD_PORT_BASE',
      `port block ${portBase}-${last} is outside the host E2E range ${HOST_PORT_MIN}-${HOST_PORT_MAX}`,
    )
  }
  for (const excluded of HOST_OS_EXCLUDED_PORTS) {
    if (portBase <= excluded && excluded <= last) {
      throw new HostShardError(
        'E_SHARD_PORT_BASE',
        `port block ${portBase}-${last} includes OS-excluded port ${excluded}; pick another base`,
      )
    }
  }
}

/**
 * Probe a whole block before any child starts. A fixed shard base must NOT
 * silently shift: two shards with the same derived block would be a plan bug,
 * and a busy fixed block has to be named.
 */
export async function checkPortBlock({
  portBase,
  probe,
  offsets = HOST_PORT_OFFSETS,
}: {
  portBase: number
  probe: (port: number) => Promise<PortBindVerdict>
  offsets?: readonly number[]
}): Promise<{ ok: boolean; busy: number[]; unknown: Array<{ port: number; reason: string }> }> {
  assertPortBaseUsable(portBase)
  const busy: number[] = []
  const unknown: Array<{ port: number; reason: string }> = []
  for (const offset of offsets) {
    const port = portBase + offset
    const verdict = await probe(port)
    if (verdict.state === 'in-use') busy.push(port)
    else if (verdict.state === 'unknown') unknown.push({ port, reason: verdict.reason ?? 'unknown' })
  }
  return { ok: busy.length === 0 && unknown.length === 0, busy, unknown }
}

export function shardPortBase({ index, requestedBase }: { index: number; requestedBase?: number | null }): number {
  if (requestedBase !== undefined && requestedBase !== null) {
    assertPortBaseUsable(requestedBase)
    return requestedBase
  }
  const base = HOST_SHARD_PORT_BASES[index - 1]
  if (base === undefined) {
    throw new HostShardError('E_SHARD_SELECTION', `no default port base for shard ${index}`)
  }
  return base
}

/**
 * Build one shard's identity. `runStamp` is the caller's uniqueness token
 * (timestamp + random), so a rerun of the same shard has the same slot/ports
 * but a new host root and compose project — it cannot inherit last run's data.
 */
export function planHostShard({
  selection,
  group,
  baseDataRoot,
  baseArtifactDir,
  runStamp,
  requestedBase,
}: {
  selection: HostShardSelection
  group: string
  baseDataRoot: string
  baseArtifactDir: string
  runStamp: string
  requestedBase?: number | null
}): HostShardPlan {
  const token = sanitizeShardToken(group)
  const portBase = shardPortBase({ index: selection.index, requestedBase })
  const runIdPrefix = `${token}-${runStamp}`
  const runId = `${runIdPrefix}-s${selection.index}of${selection.count}`
  const dataRoot = isAbsolute(baseDataRoot)
    ? join(baseDataRoot, token, `s${selection.index}`)
    : join(resolve(baseDataRoot), token, `s${selection.index}`)
  const artifactDir = isAbsolute(baseArtifactDir)
    ? join(baseArtifactDir, 'shards', token, `s${selection.index}`)
    : join(resolve(baseArtifactDir), 'shards', token, `s${selection.index}`)
  return {
    index: selection.index,
    count: selection.count,
    runId,
    runIdPrefix,
    portBase,
    ports: hostPortsForBase(portBase),
    dataRoot,
    hostRoot: join(dataRoot, runId),
    artifactDir,
    pgProjectName: `xihe-e2e-host-${runId.replace(/[^a-z0-9]/gi, '')}`,
  }
}

/** Stable shard assignment: sorted specs, round-robin, no duplicates. */
export function assignSpecsToShards(specs: readonly string[], count = HOST_SHARD_COUNT): string[][] {
  if (!Array.isArray(specs) || specs.length === 0) {
    throw new HostShardError('E_SHARD_SPECS_EMPTY', 'cannot assign an empty spec list to shards')
  }
  if (!Number.isInteger(count) || count < 1 || count > HOST_SHARD_COUNT) {
    throw new HostShardError('E_SHARD_SELECTION', `shard count must be 1..${HOST_SHARD_COUNT}; got ${count}`)
  }
  const unique = [...new Set(specs.map((spec) => String(spec).replaceAll('\\', '/').trim()).filter(Boolean))].sort()
  if (unique.length === 0) {
    throw new HostShardError('E_SHARD_SPECS_EMPTY', 'spec list contained no usable paths')
  }
  const shards = Array.from({ length: count }, () => [] as string[])
  unique.forEach((spec, position) => {
    shards[position % count].push(spec)
  })
  return shards
}

export interface HostShardReport {
  shard: number
  tests: number
  passed: number
  failed: number
  skipped: number
  durationMs: number
  specs?: string[]
}

export interface MergedHostShardReport {
  complete: boolean
  shardCount: number
  tests: number
  passed: number
  failed: number
  skipped: number
  durationMs: number
  duplicateSpecs: string[]
  missingShards: number[]
  duplicateShards: number[]
}

/**
 * Merge per-shard reports only when every shard appears exactly once and no
 * spec ran in two shards. A partial set stays `complete: false` — it must
 * never be printed as a full-suite pass.
 */
export function mergeHostShardReports(
  reports: readonly HostShardReport[],
  shardCount = HOST_SHARD_COUNT,
): MergedHostShardReport {
  if (!Array.isArray(reports) || reports.length === 0) {
    throw new HostShardError('E_SHARD_REPORT', 'no shard reports to merge')
  }
  const seenShards = new Map<number, number>()
  const seenSpecs = new Map<string, number>()
  const duplicateSpecs = new Set<string>()
  let tests = 0
  let passed = 0
  let failed = 0
  let skipped = 0
  let durationMs = 0
  for (const report of reports) {
    seenShards.set(report.shard, (seenShards.get(report.shard) ?? 0) + 1)
    tests += report.tests
    passed += report.passed
    failed += report.failed
    skipped += report.skipped
    durationMs += report.durationMs
    for (const spec of report.specs ?? []) {
      const normalized = spec.replaceAll('\\', '/')
      if (seenSpecs.has(normalized)) duplicateSpecs.add(normalized)
      seenSpecs.set(normalized, report.shard)
    }
  }
  const duplicateShards = [...seenShards.entries()].filter(([, seen]) => seen > 1).map(([shard]) => shard)
  const missingShards: number[] = []
  for (let shard = 1; shard <= shardCount; shard += 1) {
    if (!seenShards.has(shard)) missingShards.push(shard)
  }
  return {
    complete: missingShards.length === 0 && duplicateShards.length === 0 && duplicateSpecs.size === 0,
    shardCount,
    tests,
    passed,
    failed,
    skipped,
    durationMs,
    duplicateSpecs: [...duplicateSpecs].sort(),
    missingShards,
    duplicateShards,
  }
}

/** All eight-port blocks across the four shards, for preflight `--allow-ports`. */
export function allShardPortLists(count = HOST_SHARD_COUNT): number[][] {
  if (!Number.isInteger(count) || count < 1 || count > HOST_SHARD_COUNT) {
    throw new HostShardError('E_SHARD_SELECTION', `shard count must be 1..${HOST_SHARD_COUNT}; got ${count}`)
  }
  return Array.from({ length: count }, (_, index) => hostPortList(hostPortsForBase(shardPortBase({ index: index + 1 }))))
}

/**
 * Rewrite a relative Playwright `--output` into this shard's artifact dir.
 * `test-results/lane` lands under `<artifactDir>/test-results/lane`; an
 * absolute or escaping path is kept isolated rather than allowed to collide
 * with another shard.
 */
export function isolateShardOutputArgs(
  args: readonly string[],
  { artifactDir, enabled = true }: { artifactDir: string; enabled?: boolean },
): string[] {
  if (!enabled) return [...args]
  const result: string[] = []
  const inside = (value: string): string => {
    const resolved = resolve(artifactDir, value)
    const root = resolve(artifactDir) + sep
    return resolved.startsWith(root) ? resolved : join(artifactDir, 'test-results', basename(value))
  }
  for (let index = 0; index < args.length; index += 1) {
    const arg = args[index]
    if (arg === '--output') {
      const value = args[index + 1]
      if (value !== undefined) {
        result.push('--output', isAbsolute(value) ? value : inside(value))
        index += 1
      } else {
        result.push(arg)
      }
      continue
    }
    if (arg.startsWith('--output=')) {
      const value = arg.slice('--output='.length)
      result.push(`--output=${isAbsolute(value) ? value : inside(value)}`)
      continue
    }
    result.push(arg)
  }
  return result
}

