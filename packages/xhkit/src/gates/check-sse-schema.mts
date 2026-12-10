#!/usr/bin/env node
/**
 * Single-source SSE contract generator & parity gate for spec/protocol/event-stream.schema.json.
 * Generates & verifies:
 *   - packages/ui/src/types/generated/sseEvents.d.ts
 *   - packages/agent/src/xihe_agent/interfaces/sse_events.py
 */
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const REPO_ROOT = fileURLToPath(new URL('../../../../', import.meta.url))
const SCHEMA_FILE = path.join(REPO_ROOT, 'spec/protocol/event-stream.schema.json')
const TS_OUT = path.join(REPO_ROOT, 'packages/ui/src/types/generated/sseEvents.d.ts')
const PY_OUT = path.join(REPO_ROOT, 'packages/agent/src/xihe_agent/interfaces/sse_events.py')

function pascalCase(snake) {
  return snake
    .split('_')
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
    .join('')
}

function jsonTypeToTs(propSchema) {
  if (!propSchema || typeof propSchema !== 'object') return 'unknown'
  if (propSchema.const !== undefined) return JSON.stringify(propSchema.const)
  if (Array.isArray(propSchema.enum)) {
    return propSchema.enum.map((v) => (v === null ? 'null' : JSON.stringify(v))).join(' | ')
  }
  const mapSingle = (t) => {
    switch (t) {
      case 'string':
        return 'string'
      case 'integer':
      case 'number':
        return 'number'
      case 'boolean':
        return 'boolean'
      case 'null':
        return 'null'
      case 'object':
        return 'Record<string, unknown>'
      case 'array':
        return 'unknown[]'
      default:
        return 'unknown'
    }
  }
  if (Array.isArray(propSchema.type)) {
    return propSchema.type.map(mapSingle).join(' | ')
  }
  if (typeof propSchema.type === 'string') {
    return mapSingle(propSchema.type)
  }
  return 'unknown'
}

function jsonTypeToPy(propSchema) {
  if (!propSchema || typeof propSchema !== 'object') return 'Any'
  if (propSchema.const !== undefined) return `Literal[${JSON.stringify(propSchema.const)}]`
  if (Array.isArray(propSchema.enum)) {
    const nonNull = propSchema.enum.filter((v) => v !== null)
    const hasNull = propSchema.enum.includes(null)
    const lit = `Literal[${nonNull.map((v) => JSON.stringify(v)).join(', ')}]`
    return hasNull ? `${lit} | None` : lit
  }
  const mapSingle = (t) => {
    switch (t) {
      case 'string':
        return 'str'
      case 'integer':
        return 'int'
      case 'number':
        return 'float'
      case 'boolean':
        return 'bool'
      case 'null':
        return 'None'
      case 'object':
        return 'dict[str, Any]'
      case 'array':
        return 'list[Any]'
      default:
        return 'Any'
    }
  }
  if (Array.isArray(propSchema.type)) {
    const parts = []
    for (const t of propSchema.type) {
      const mapped = mapSingle(t)
      if (!parts.includes(mapped)) parts.push(mapped)
    }
    return parts.join(' | ')
  }
  if (typeof propSchema.type === 'string') {
    return mapSingle(propSchema.type)
  }
  return 'Any'
}

function renderTs(schema) {
  const defs = schema.$defs || {}
  const lines = [
    '// GENERATED FILE — DO NOT EDIT DIRECTLY.',
    '// Source: spec/protocol/event-stream.schema.json',
    '// Regenerate: node packages/xhkit/src/gates/check-sse-schema.mts --generate',
    '',
  ]
  const mapEntries = []
  for (const [key, def] of Object.entries(defs)) {
    const iface = `${pascalCase(key)}Payload`
    const required = new Set(Array.isArray(def.required) ? def.required : [])
    lines.push(`export interface ${iface} {`)
    for (const [prop, propSchema] of Object.entries(def.properties || {})) {
      const opt = required.has(prop) ? '' : '?'
      lines.push(`    ${prop}${opt}: ${jsonTypeToTs(propSchema)};`)
    }
    lines.push('    [extra: string]: unknown;')
    lines.push('}')
    lines.push('')
    mapEntries.push(`    ${key}: ${iface};`)
  }
  lines.push('export interface SseEventPayloadMap {')
  lines.push(...mapEntries)
  lines.push('}')
  lines.push('')
  lines.push('export type SseEventName = keyof SseEventPayloadMap;')
  lines.push('export type SessionSsePayload = SseEventPayloadMap[SseEventName];')
  lines.push('')
  return lines.join('\n')
}

function renderPy(schema) {
  const defs = schema.$defs || {}
  const lines = [
    '# GENERATED FILE — DO NOT EDIT DIRECTLY.',
    '# Source: spec/protocol/event-stream.schema.json',
    '# Regenerate: node packages/xhkit/src/gates/check-sse-schema.mts --generate',
    '# ruff: noqa: N815',
    'from __future__ import annotations',
    '',
    'from typing import Any, Literal',
    '',
    'from pydantic import BaseModel, ConfigDict',
    '',
    '',
  ]
  const modelEntries = []
  for (const [key, def] of Object.entries(defs)) {
    const cls = `${pascalCase(key)}Payload`
    const required = new Set(Array.isArray(def.required) ? def.required : [])
    lines.push(`class ${cls}(BaseModel):`)
    lines.push('    model_config = ConfigDict(extra="allow")')
    lines.push('')
    const props = Object.entries(def.properties || {})
    // Emit required fields first so Python class annotations never hit default/non-default ordering pitfalls
    const sorted = [
      ...props.filter(([p]) => required.has(p)),
      ...props.filter(([p]) => !required.has(p)),
    ]
    for (const [prop, propSchema] of sorted) {
      const pyType = jsonTypeToPy(propSchema)
      if (required.has(prop)) {
        lines.push(`    ${prop}: ${pyType}`)
      } else {
        const finalType = pyType.includes('None') ? pyType : `${pyType} | None`
        lines.push(`    ${prop}: ${finalType} = None`)
      }
    }
    lines.push('')
    lines.push('')
    modelEntries.push(`    ${JSON.stringify(key)}: ${cls},`)
  }
  lines.push('SSE_EVENT_MODELS: dict[str, type[BaseModel]] = {')
  lines.push(...modelEntries)
  lines.push('}')
  lines.push('')
  return lines.join('\n')
}

const schema = JSON.parse(fs.readFileSync(SCHEMA_FILE, 'utf8'))
if (!schema.$defs || Object.keys(schema.$defs).length === 0) {
  console.error('✗ event-stream.schema.json must define $defs')
  process.exit(1)
}

const tsContent = renderTs(schema)
const pyContent = renderPy(schema)
const generate = process.argv.includes('--generate')

if (generate) {
  fs.mkdirSync(path.dirname(TS_OUT), { recursive: true })
  fs.mkdirSync(path.dirname(PY_OUT), { recursive: true })
  fs.writeFileSync(TS_OUT, tsContent, 'utf8')
  fs.writeFileSync(PY_OUT, pyContent, 'utf8')
  console.log(`✓ Generated ${path.relative(REPO_ROOT, TS_OUT)} & ${path.relative(REPO_ROOT, PY_OUT)} (${Object.keys(schema.$defs).length} events)`)
  process.exit(0)
}

const mismatches = []
for (const [file, expected] of [
  [TS_OUT, tsContent],
  [PY_OUT, pyContent],
]) {
  const rel = path.relative(REPO_ROOT, file)
  if (!fs.existsSync(file)) {
    mismatches.push(`missing generated file: ${rel}`)
    continue
  }
  const actual = fs.readFileSync(file, 'utf8').replace(/\r\n/g, '\n')
  if (actual !== expected.replace(/\r\n/g, '\n')) {
    mismatches.push(`drift detected in ${rel}`)
  }
}

if (mismatches.length > 0) {
  console.error(`✗ SSE schema parity failed:\n  - ${mismatches.join('\n  - ')}`)
  console.error('  fix: node packages/xhkit/src/gates/check-sse-schema.mts --generate')
  process.exit(1)
}

console.log(`✓ SSE event-stream schema parity passed (${Object.keys(schema.$defs).length} events across TS + Python)`)
