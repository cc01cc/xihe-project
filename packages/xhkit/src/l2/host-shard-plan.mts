#!/usr/bin/env node
/**
 * Print the reproducible 4-shard plan for the W3 keypath (task-2106).
 *
 * Read-only: no process, port or directory is created. The runner consumes
 * the same `planHostShard` / `assignSpecsToShards` functions, so this output
 * is the plan, not a second implementation.
 *
 * Usage:
 *   node packages/xhkit/src/l2/host-shard-plan.mts --keypath=config/w3-keypath.txt
 *   ... [--group=w3-nightly] [--data-root=<dir>] [--artifact-dir=<dir>]
 *       [--llm-mode=mock] [--port-base=<n>] [--json]
 *   node ... --merge <report1.json,report2.json,...>
 */
import { existsSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'

import {
  HOST_SHARD_COUNT,
  allShardPortLists,
  assignSpecsToShards,
  mergeHostShardReports,
  planHostShard,
  type HostShardReport,
} from './host-shard.mts'
import { loadW3Keypath } from './w3-keypath.mts'

const argv = process.argv.slice(2)
const flag = (name: string, fallback = ''): string => {
  const index = argv.indexOf(`--${name}`)
  if (index >= 0) return argv[index + 1] ?? ''
  const prefixed = argv.find((arg) => arg.startsWith(`--${name}=`))
  return prefixed ? prefixed.slice(name.length + 3) : fallback
}
const projectDir = process.cwd()

function mergeMode(files: string[]): number {
  if (files.length === 0) {
    console.error('--merge needs at least one report json file')
    return 2
  }
  const reports: HostShardReport[] = files.map((file) => {
    const absolute = resolve(projectDir, file)
    if (!existsSync(absolute)) throw new Error(`report not found: ${absolute}`)
    return JSON.parse(readFileSync(absolute, 'utf8')) as HostShardReport
  })
  const merged = mergeHostShardReports(reports, Math.max(HOST_SHARD_COUNT, ...reports.map((report) => report.shard)))
  console.log(JSON.stringify(merged, null, 2))
  return merged.complete ? 0 : 1
}

const mergeFiles = flag('merge', '')
if (mergeFiles !== '') {
  process.exitCode = mergeMode(mergeFiles.split(',').map((file) => file.trim()).filter(Boolean))
} else {
  const keypath = flag('keypath', join('config', 'w3-keypath.txt'))
  const group = flag('group', `w3-${HOST_SHARD_COUNT}`)
  const dataRoot = resolve(projectDir, flag('data-root', join('.tmp', 'e2e-host')))
  const artifactDir = resolve(projectDir, flag('artifact-dir', join('.local', 'dev')))
  const llmMode = flag('llm-mode', 'mock')
  const requestedBase = flag('port-base', '') === '' ? null : Number(flag('port-base'))
  if (requestedBase !== null && (!Number.isInteger(requestedBase) || requestedBase <= 0)) {
    console.error(`invalid --port-base=${flag('port-base')}`)
    process.exit(2)
  }
  const summary = loadW3Keypath(resolve(projectDir, keypath))
  const assignments = assignSpecsToShards(summary.specs, HOST_SHARD_COUNT)
  const runStamp = 'plan'
  const plans = Array.from({ length: HOST_SHARD_COUNT }, (_, offset) => {
    const index = offset + 1
    return planHostShard({
      selection: { index, count: HOST_SHARD_COUNT },
      group,
      baseDataRoot: dataRoot,
      baseArtifactDir: artifactDir,
      runStamp,
      requestedBase,
    })
  })
  const payload = {
    keypath: summary.file,
    cases: summary.cases,
    uniqueSpecs: summary.specs.length,
    llmMode,
    shards: plans.map((plan, offset) => ({
      index: plan.index,
      count: plan.count,
      portBase: plan.portBase,
      ports: plan.ports,
      dataRoot: plan.dataRoot,
      artifactDir: plan.artifactDir,
      pgProjectPattern: plan.pgProjectName.replace(`-${runStamp}`, '-<runStamp>'),
      specs: assignments[offset],
      command:
        `node packages/xhkit/src/e2e-host.mts --shard=${plan.index}/${plan.count}`
        + ` --shard-group=${group} --run-stamp=${runStamp} --keypath=${keypath} --llm-mode=${llmMode}`,
    })),
    allowPorts: allShardPortLists(HOST_SHARD_COUNT).flat(),
  }
  if (argv.includes('--json')) {
    console.log(JSON.stringify(payload, null, 2))
  } else {
    console.log(`W3 keypath: ${payload.keypath} cases=${payload.cases} uniqueSpecs=${payload.uniqueSpecs}`)
    for (const shard of payload.shards) {
      console.log('')
      console.log(`shard ${shard.index}/${shard.count}: portBase=${shard.portBase} dataRoot=${shard.dataRoot}`)
      console.log(`  artifactDir=${shard.artifactDir}`)
      console.log(`  pgProject=${shard.pgProjectPattern}`)
      console.log(`  specs=${shard.specs.length}`)
      for (const spec of shard.specs) console.log(`    ${spec}`)
      console.log(`  run: ${shard.command}`)
    }
  }
}
