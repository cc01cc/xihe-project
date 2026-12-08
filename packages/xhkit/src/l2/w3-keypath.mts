/**
 * W3 P0 keypath list (task-2106 / D-2035).
 *
 * The regular W3 gate runs 30-50 P0 cases instead of all 326 host tests.
 * The file format is deliberately small and reviewable:
 *
 *   # comment
 *   e2e/real/<spec>.spec.ts<TAB>@host <case title>
 *
 * A missing file, an empty file, fewer than 30 or more than 50 entries all
 * fail closed. Duplicate spec+title pairs are rejected; the same spec may
 * appear for several distinct cases.
 */
import { existsSync, readFileSync } from 'node:fs'
import { isAbsolute, resolve } from 'node:path'

export const W3_KEYPATH_MIN = 30
export const W3_KEYPATH_MAX = 50

export type W3KeypathErrorCode =
  | 'missing'
  | 'empty'
  | 'too-few'
  | 'too-many'
  | 'invalid-line'
  | 'duplicate'

export class W3KeypathError extends Error {
  code: W3KeypathErrorCode

  constructor(code: W3KeypathErrorCode, message: string) {
    super(message)
    this.name = 'W3KeypathError'
    this.code = code
  }
}

export interface W3KeypathEntry {
  spec: string
  title: string
  line: number
}

export interface W3KeypathSummary {
  file: string
  entries: W3KeypathEntry[]
  specs: string[]
  cases: number
}

const SPEC_PATTERN = /^e2e\/real\/[^/\\]+\.spec\.ts$/

export function parseW3Keypath(text: string, { min = W3_KEYPATH_MIN, max = W3_KEYPATH_MAX } = {}): W3KeypathEntry[] {
  const entries: W3KeypathEntry[] = []
  const seen = new Set<string>()
  const lines = String(text).split(/\r?\n/)
  for (let index = 0; index < lines.length; index += 1) {
    const lineNumber = index + 1
    const raw = lines[index]
    const trimmed = raw.trim()
    if (trimmed === '' || trimmed.startsWith('#')) continue
    const [specRaw, ...titleParts] = raw.split('\t')
    const spec = specRaw.replaceAll('\\', '/').trim()
    const title = titleParts.join('\t').trim()
    if (!SPEC_PATTERN.test(spec)) {
      throw new W3KeypathError(
        'invalid-line',
        `line ${lineNumber}: expected e2e/real/<name>.spec.ts, got ${JSON.stringify(specRaw)}`,
      )
    }
    if (spec.includes('..')) {
      throw new W3KeypathError('invalid-line', `line ${lineNumber}: spec path must not contain ..`)
    }
    const key = `${spec}\t${title}`
    if (seen.has(key)) {
      throw new W3KeypathError('duplicate', `line ${lineNumber}: duplicate entry ${JSON.stringify(key)}`)
    }
    seen.add(key)
    entries.push({ spec, title, line: lineNumber })
  }
  if (entries.length === 0) {
    throw new W3KeypathError('empty', 'keypath has no entries (comments and blank lines do not count)')
  }
  if (entries.length < min) {
    throw new W3KeypathError('too-few', `keypath has ${entries.length} entries; W3 requires at least ${min}`)
  }
  if (entries.length > max) {
    throw new W3KeypathError('too-many', `keypath has ${entries.length} entries; W3 allows at most ${max}`)
  }
  return entries
}

export function loadW3Keypath(
  file: string,
  io: { exists?: (path: string) => boolean; read?: (path: string) => string } = {},
): W3KeypathSummary {
  const absolute = isAbsolute(file) ? file : resolve(file)
  const exists = io.exists ?? existsSync
  const read = io.read ?? ((path: string) => readFileSync(path, 'utf8'))
  if (!exists(absolute)) {
    throw new W3KeypathError('missing', `keypath file not found: ${absolute}`)
  }
  const entries = parseW3Keypath(read(absolute))
  const specs = [...new Set(entries.map((entry) => entry.spec))]
  return { file: absolute, entries, specs, cases: entries.length }
}

