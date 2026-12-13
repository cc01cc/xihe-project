#!/usr/bin/env node
import { spawnSync } from 'node:child_process'
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, resolve } from 'node:path'

const SECRET_FIELD = String.raw`(?:access[_-]?token|refresh[_-]?token|api[_-]?key|service[_-]?token|client[_-]?secret|token|secret|password|authorization|cookie|pkce|verifier)`

const PATTERNS = [
  { name: 'bearer-token', re: /Bearer\s+[A-Za-z0-9._~+/=-]{8,}/gi },
  { name: 'jwt', re: /eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+/g },
  { name: 'private-key', re: /-----BEGIN [A-Z ]*PRIVATE KEY-----/g },
  {
    name: 'quoted-secret-field',
    re: new RegExp(
      String.raw`['"]?${SECRET_FIELD}['"]?\s*(?::|=)\s*['"](?!\*\*\*redacted\*\*\*)[^'"\r\n]{4,}['"]`,
      'gi',
    ),
  },
  {
    name: 'bare-secret-field',
    re: new RegExp(
      String.raw`\b${SECRET_FIELD}\b\s*(?::|=)\s*(?!\*\*\*redacted\*\*\*)(?!['"])(?!${SECRET_FIELD}\b)[^\s,;}\]]{4,}`,
      'gi',
    ),
  },
]

const LOG_FILE_RE = /\.(log|jsonl|txt)$/

function collectFiles(path: string, out: string[]): void {
  let stat: ReturnType<typeof statSync>
  try {
    stat = statSync(path)
  } catch (error) {
    throw new Error(`cannot inspect ${path}`, { cause: error })
  }
  if (stat.isDirectory()) {
    let entries: string[]
    try {
      entries = readdirSync(path)
    } catch (error) {
      throw new Error(`cannot read directory ${path}`, { cause: error })
    }
    for (const entry of entries) {
      collectFiles(join(path, entry), out)
    }
    return
  }
  if (LOG_FILE_RE.test(path)) out.push(path)
}

function trackedFilesUnder(roots: string[], cwd: string): string[] | null {
  const result = spawnSync('git', ['ls-files', '-z', '--', ...roots], {
    cwd,
    maxBuffer: 64 * 1024 * 1024,
    windowsHide: true,
  })
  if (result.error || result.status !== 0) return null
  return result.stdout
    .toString('utf8')
    .split('\0')
    .filter(Boolean)
    .map((entry) => resolve(cwd, entry))
}

function scan(roots: string[], cwd = process.cwd()): void {
  const tracked = trackedFilesUnder(roots, cwd)
  if (tracked === null) {
    console.error(
      'scan-log-secrets: cannot answer (git ls-files failed or cwd is not a git repository); a gate that cannot run must not look green',
    )
    process.exit(2)
  }
  const trackedSet = new Set(tracked)
  const files: string[] = []
  try {
    for (const root of roots) collectFiles(resolve(cwd, root), files)
  } catch (error) {
    console.error(`scan-log-secrets: ${error instanceof Error ? error.message : String(error)}`)
    process.exit(1)
  }
  const kept = files.filter((file) => trackedSet.has(file))
  const skipped = files.length - kept.length
  let hits = 0
  for (const file of kept) {
    let content: string
    try {
      content = readFileSync(file, 'utf8')
    } catch (error) {
      hits += 1
      console.error(
        `ERROR unreadable ${file}: ${error instanceof Error ? error.message : String(error)}`,
      )
      continue
    }
    const lines = content.split('\n')
    lines.forEach((line, index) => {
      for (const { name, re } of PATTERNS) {
        re.lastIndex = 0
        if (re.test(line)) {
          hits += 1
          console.error(`HIT ${name} ${file}:${index + 1}`)
        }
      }
    })
  }
  if (skipped > 0) {
    console.log(
      `scan-log-secrets: skipped ${skipped} untracked file(s) — runtime logs are not the secrets surface (printer discipline, DEV-004)`,
    )
  }
  if (hits > 0) {
    console.error(`scan-log-secrets: ${hits} potential secret(s) found in ${kept.length} tracked file(s)`)
    process.exit(1)
  }
  console.log(`scan-log-secrets: clean (${kept.length} tracked file(s) scanned)`)
}

const args = process.argv.slice(2)
const roots = args.length > 0 ? args : ['logs']
scan(roots)
