/**
 * Shared installer support: pinned inputs, the work-root resolver, CLI parsing, the process /
 * hash / directory helpers, the render helpers (ports JSON, finish text, NSIS source) and the
 * hash-verified download. Split out of build-installer.mjs to keep the entry under the
 * 500-line product budget; the entry re-exports the public helpers.
 */
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { cpSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs as parseNodeArgs } from 'node:util';
import { DEFAULT_STACK_ID } from '../../packages/xhkit/src/lib/stack-ports.mts';
import { PORTS_JSON_KEYS, parsePortsJson, renderPortsJson } from './ports-json.mjs';

export const PKG_DIR = resolve(dirname(fileURLToPath(import.meta.url)));
export const REPO = resolve(PKG_DIR, '..', '..');

/**
 * Keep the default shipping lane unchanged while letting an isolated E2E lane put the
 * multi-hundred-MiB stage/cache outside the checkout. The launcher contract only reads
 * `<work-root>/stage`, so this changes no packaged path.
 */
export function resolvePackageWorkRoot({ workRoot, repo = REPO } = {}) {
  return workRoot === undefined || workRoot === '' ? join(repo, '.tmp', 'pkg') : resolve(workRoot);
}

/**
 * Pinned inputs. Each one is a distribution artifact identifier, never a "latest": a build that
 * silently picks another PostgreSQL minor or another pgvector DLL is a different product.
 */
export const PINS = Object.freeze({
  pg: {
    jarUrl:
      'https://repo1.maven.org/maven2/io/zonky/test/postgres/embedded-postgres-binaries-windows-amd64/17.11.0/embedded-postgres-binaries-windows-amd64-17.11.0.jar',
    jarSha256: '98040FAE18DD9633FF95932125B0CECF0A45A1A9312E216E2A33AD03A31D4251',
    jarName: 'embedded-postgres-binaries-windows-amd64-17.11.0.jar',
    txzName: 'pgsql-17.11.0.txz',
    // The txz entry name inside the zonky jar; extracted with bsdtar (Windows tar.exe reads zip).
    txzEntry: 'postgres-windows-x86_64.txz',
  },
  pgClient: {
    zipUrl:
      'https://get.enterprisedb.com/postgresql/postgresql-17.11-1-windows-x64-binaries.zip',
    zipSha256: '6EABDF00D2893713B75DB4336A23C3FDF505F056E217EC6E2E95D901750CFEA3',
    zipName: 'postgresql-17.11-1-windows-x64-binaries.zip',
    pgDumpSha256: 'FF766351CC88B0EA2BC7B6E365777CB51F792B16000688A378F64124810FFA88',
    pgRestoreSha256: 'AE002028451E79240EAAD9838D9EB0B644436A05DECB3888468A529BF881AC6C',
  },
  pgvector: {
    // Frozen rebuild: vector.dll built from pgvector 0.8.7 source 7B3B8188 with
    // MSVC 14.44.35207 against EDB PostgreSQL 17.11; 281,088 bytes. The PE COFF timestamp is
    // 2026-10-21T06:33:39Z, and this hash is the only accepted ship value.
    dllSha256: 'BB2DC3EBE638E5C15FC278CF145F8C7C325414CB731B42ACB460413507CB05CB',
    controlSha256: '9F7D0FCADA5E68AA41ADF9D5B3AB3FD43C83F2EDD462C391A0F715D72A9941EC',
    sqlSha256: 'A4CECA5931CB614B40BEC09CE6994A57058513D9AF612C15B1458A338134609D',
    licenseSha256: '6BBA9EBEB73E27477463B05E5EF1BF303BCCBDDB3DB9BBC95905D351604D6A87',
    dllBytes: 281088,
    version: '0.8.7',
  },
});

/**
 * jlink module set. `java.desktop` is not optional: Spring Boot's environment preparation loads
 * `java.beans.PropertyEditorSupport` (measured 2026-11-03: without it the CP dies during
 * `environmentPrepared` with ClassNotFoundException, so the module is not optional). Kept
 * deliberately narrow (51.8 MiB
 * measured) — every module added here is paid for twice (installer + installed disk).
 */
export const JLINK_MODULES = [
  'java.base',
  'java.logging',
  'java.naming',
  'java.sql',
  'java.management',
  'java.instrument',
  'java.desktop',
  // Spring Data's AOT processors resolve `javax.lang.model.SourceVersion` at runtime; without
  // java.compiler the CP dies during context refresh with NoClassDefFoundError (measured).
  'java.compiler',
  'java.security.sasl',
  'java.security.jgss',
  'java.xml',
  'java.transaction.xa',
  'java.net.http',
  'jdk.crypto.ec',
  'jdk.unsupported',
  'jdk.zipfs',
  'jdk.charsets',
];

export function parseArgs(argv) {
  const parsed = { stageOnly: false, skipJre: false, allowStaleCpJar: false, empiricalPgvector: null };
  let values;
  try {
    ({ values } = parseNodeArgs({
      args: argv,
      options: {
        'version': { type: 'string' },
        'cp-jar': { type: 'string' },
        'agent-dir': { type: 'string' },
        'runtime-exe': { type: 'string' },
        'ui-dist': { type: 'string' },
        'pgvector': { type: 'string' },
        'empirical-pgvector': { type: 'string' },
        'makensis': { type: 'string' },
        'jobs': { type: 'string' },
        'port-base': { type: 'string' },
        'ports-json': { type: 'string' },
        'work-root': { type: 'string' },
        'stage-only': { type: 'boolean' },
        'pgvector-only': { type: 'boolean' },
        'skip-jre': { type: 'boolean' },
        'allow-stale-cp-jar': { type: 'boolean' },
        'help': { type: 'boolean', short: 'h' },
      },
      strict: true,
      allowPositionals: true,
    }));
  } catch (error) {
    throw new Error(`unknown argument ${JSON.stringify(error.flag ?? error.message)}`);
  }
  if (values['stage-only'] === true) parsed.stageOnly = true;
  if (values['pgvector-only'] === true) parsed.pgvectorOnly = true;
  if (values['skip-jre'] === true) parsed.skipJre = true;
  if (values['allow-stale-cp-jar'] === true) parsed.allowStaleCpJar = true;
  if (values.help === true) parsed.help = true;
  for (const key of ['version', 'cp-jar', 'agent-dir', 'runtime-exe', 'ui-dist', 'pgvector', 'empirical-pgvector', 'makensis', 'ports-json', 'work-root']) {
    if (values[key] !== undefined) parsed[key.replace(/-([a-z])/g, (_, c) => c.toUpperCase())] = String(values[key]);
  }
  if (values.jobs !== undefined) parsed.jobs = Number(values.jobs);
  if (values['port-base'] !== undefined) parsed.portBase = Number(values['port-base']);
  return parsed;
}

export const log = (message) => console.log(`[pkg] ${message}`);

export function fail(message, hint) {
  console.error(`[pkg] ERROR: ${message}`);
  if (hint) console.error(`[pkg] next: ${hint}`);
  process.exit(2);
}

export function run(command, commandArgs, { cwd = REPO, timeout = 20 * 60_000, allowFailure = false } = {}) {
  const result = spawnSync(command, commandArgs, {
    cwd,
    encoding: 'utf8',
    timeout,
    windowsHide: true,
    maxBuffer: 64 * 1024 * 1024,
  });
  if (result.error) {
    if (!allowFailure) fail(`${command} failed to start: ${result.error.message}`);
    return { code: -1, stdout: '', stderr: String(result.error.message) };
  }
  if (result.status !== 0 && !allowFailure) {
    console.error(result.stdout?.slice(-4000) ?? '');
    console.error(result.stderr?.slice(-4000) ?? '');
    fail(`${command} exited ${result.status}`);
  }
  return { code: result.status ?? -1, stdout: result.stdout ?? '', stderr: result.stderr ?? '' };
}

export const sha256 = (path) => createHash('sha256').update(readFileSync(path)).digest('hex').toUpperCase();

export function human(bytes) {
  const mib = bytes / (1024 * 1024);
  return `${mib.toFixed(2)} MiB`;
}

export function dirStats(dir) {
  let bytes = 0;
  let files = 0;
  const walk = (current) => {
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const full = join(current, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (entry.isFile()) {
        bytes += statSync(full).size;
        files += 1;
      }
    }
  };
  if (existsSync(dir)) walk(dir);
  return { bytes, files };
}

export function newestMatching(dir, pattern) {
  if (!existsSync(dir)) return null;
  const matches = readdirSync(dir)
    .filter((name) => pattern.test(name))
    .map((name) => join(dir, name))
    .map((path) => ({ path, mtimeMs: statSync(path).mtimeMs }))
    .sort((a, b) => b.mtimeMs - a.mtimeMs);
  return matches[0]?.path ?? null;
}

export function newestSourceMtime(dir, extensions) {
  let newest = 0;
  const walk = (current) => {
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const full = join(current, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (extensions.some((ext) => entry.name.endsWith(ext))) {
        newest = Math.max(newest, statSync(full).mtimeMs);
      }
    }
  };
  if (existsSync(dir)) walk(dir);
  return newest;
}

export function copyTree(from, to) {
  mkdirSync(dirname(to), { recursive: true });
  cpSync(from, to, { recursive: true });
}

export const MCP_CATALOG_SOURCE = join(REPO, 'config', 'mcp-catalog.json');

/**
 * The packaged CP runs with payload/cp as cwd. McpCatalogService falls back to
 * config/mcp-catalog.json relative to that cwd, so the curated catalog must be copied into the
 * payload rather than left behind in the repository root.
 */
export function copyMcpCatalogToStage(stageRoot) {
  if (!existsSync(MCP_CATALOG_SOURCE)) {
    throw new Error(`MCP catalog not found: ${MCP_CATALOG_SOURCE}`);
  }
  const destination = join(stageRoot, 'payload', 'cp', 'config', 'mcp-catalog.json');
  mkdirSync(dirname(destination), { recursive: true });
  copyTree(MCP_CATALOG_SOURCE, destination);
  return destination;
}

/** Render the five packaged ports from an explicit base. */
export function renderPortsJsonForBase(portBase) {
  if (!Number.isInteger(portBase) || portBase < 1 || portBase + PORTS_JSON_KEYS.length - 1 > 65535) {
    throw new Error(
      `--port-base must be an integer such that ${PORTS_JSON_KEYS.length} consecutive ports stay in 1..65535, got ${JSON.stringify(portBase)}`,
    );
  }
  const ports = Object.fromEntries(PORTS_JSON_KEYS.map((key, index) => [key, portBase + index]));
  return (
    JSON.stringify(
      {
        $comment:
          'GENERATED by packages/pkg/build-installer.mjs --port-base. Do not edit by hand.',
        stackId: `port-base-${portBase}`,
        ports,
      },
      null,
      2,
    ) + '\n'
  );
}

/**
 * Resolve the document written to app/ports.json. Default behavior is unchanged; explicit
 * overrides are validated with the same parser the packaged launcher contract uses.
 */
export function resolvePortsDocument({ portBase, portsJson } = {}) {
  if (portBase !== undefined && portsJson !== undefined) {
    throw new Error('--port-base and --ports-json are mutually exclusive');
  }

  if (portBase !== undefined) {
    const text = renderPortsJsonForBase(portBase);
    return { ...parsePortsJson(text), text, source: `--port-base ${portBase}` };
  }

  if (portsJson !== undefined) {
    const path = resolve(portsJson);
    if (!existsSync(path)) throw new Error(`--ports-json file not found: ${path}`);
    const text = readFileSync(path, 'utf8');
    return { ...parsePortsJson(text), text, source: `--ports-json ${relative(REPO, path) || path}` };
  }

  const text = renderPortsJson(DEFAULT_STACK_ID);
  return { ...parsePortsJson(text), text, source: `stack ${DEFAULT_STACK_ID}` };
}

export async function download(url, destination, expectedSha256) {
  if (existsSync(destination)) {
    const actual = sha256(destination);
    if (!expectedSha256 || actual === expectedSha256) return destination;
    log(`cached ${relative(REPO, destination)} has sha ${actual}, expected ${expectedSha256}; re-downloading`);
    rmSync(destination, { force: true });
  }
  mkdirSync(dirname(destination), { recursive: true });
  log(`downloading ${url}`);
  const started = Date.now();
  const response = await fetch(url, { redirect: 'follow' });
  if (!response.ok) fail(`download failed: HTTP ${response.status} ${url}`);
  const buffer = Buffer.from(await response.arrayBuffer());
  const seconds = Math.max(0.001, (Date.now() - started) / 1000);
  const mib = buffer.length / (1024 * 1024);
  log(`downloaded ${mib.toFixed(2)} MiB in ${seconds.toFixed(1)}s (${(mib / seconds).toFixed(2)} MiB/s)`);
  if (mib / seconds < 1) {
    log(`WARN: download speed below 1 MiB/s — network looks abnormal (${(mib / seconds).toFixed(2)} MiB/s)`);
  }
  writeFileSync(destination, buffer);
  if (expectedSha256) {
    const actual = sha256(destination);
    if (actual !== expectedSha256) {
      rmSync(destination, { force: true });
      fail(`sha256 mismatch for ${url}: got ${actual}, expected ${expectedSha256}`);
    }
  }
  return destination;
}

export function renderFinishText(capabilities) {
  const items = capabilities.items;
  const bullets = items.slice(0, 6).map((item) => `• ${item.capability}`);
  return [
    '安装完成。开始菜单 / 桌面的「启动 XH」会依次启动 数据库 → 控制平面 → Agent → Runtime，然后自动打开浏览器。',
    '',
    '本版本未包含（最小可用版）：',
    ...bullets,
    `……共 ${items.length} 项。完整的「为什么这次不做 / 用户会看到什么 / 何时补」：`,
    '开始菜单 →「本版本未包含的能力」，或安装目录 app\\NOT-INCLUDED.html / NOT-INCLUDED.txt。',
  ].join('$\\r$\\n');
}

export function renderNotIncluded(capabilities) {
  const lines = [];
  lines.push('XH（本版本安装包未包含的能力）');
  lines.push('='.repeat(60));
  lines.push('');
  lines.push('说明：以下清单专指「这个安装包没有提供的能力」，不是产品功能缺口清单。');
  lines.push(`范围：最小可用版（只求双击能跑）+ 记录缺少的能力。共 ${capabilities.items.length} 项。`);
  lines.push('');
  for (const item of capabilities.items) {
    lines.push(`## ${item.capability}`);
    lines.push(`   为什么这次不做：${item.whyNot}`);
    lines.push(`   用户会看到什么：${item.impact}`);
    lines.push(`   何时需要补：${item.whenNeeded}`);
    lines.push('');
  }
  lines.push('排查提示：启动/运行问题的第一现场是安装目录 logs\\launcher.log（每次探针的时间、URL、HTTP 状态与失败原因）。');
  return lines.join('\r\n') + '\r\n';
}

export function renderNotIncludedHtml(capabilities) {
  const items = capabilities.items
    .map(
      (item) => `      <li>
        <h2>${escapeHtml(item.capability)}</h2>
        <dl>
          <dt>为什么这次不做</dt><dd>${escapeHtml(item.whyNot)}</dd>
          <dt>用户会看到什么</dt><dd>${escapeHtml(item.impact)}</dd>
          <dt>何时需要补</dt><dd>${escapeHtml(item.whenNeeded)}</dd>
        </dl>
      </li>`,
    )
    .join('\n');
  return `<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>XH — 本版本安装包未包含的能力</title>
<style>
  :root { color-scheme: light dark; }
  body { font: 16px/1.6 system-ui, "Segoe UI", sans-serif; max-width: 860px; margin: 40px auto; padding: 0 20px; }
  h1 { font-size: 1.6rem; }
  li { margin: 20px 0; }
  h2 { font-size: 1.05rem; margin: 0 0 6px; }
  dl { margin: 0; }
  dt { font-weight: 600; margin-top: 6px; }
  dd { margin: 0 0 0 1rem; }
  code { font-family: ui-monospace, Consolas, monospace; }
  .meta { color: #666; font-size: .9rem; }
</style>
</head>
<body data-product="Xihe" data-capability-count="${capabilities.items.length}">
<h1>本版本安装包未包含的能力</h1>
<p class="meta">这是「最小可用版」安装包的边界说明。共 ${capabilities.items.length} 项；每条都写清「为什么这次不做 / 你会看到什么 / 何时补」。这不是产品功能缺口清单。</p>
<ol>
${items}
</ol>
<p class="meta">排查：安装目录 <code>logs\\launcher.log</code> 记录每次启动的五个阶段与探针结果。本页由 <code>packages/pkg/capabilities.json</code> 在构建时生成，不手工维护。</p>
</body>
</html>
`;
}

function escapeHtml(value) {
  return String(value)
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;')
    .replaceAll('"', '&quot;');
}

export function versionFromUiPackage() {
  try {
    const parsed = JSON.parse(readFileSync(join(REPO, 'packages', 'ui', 'package.json'), 'utf8'));
    return String(parsed.version ?? '0.1.0');
  } catch {
    return '0.1.0';
  }
}

export function gitShortSha() {
  const result = run('git', ['-C', REPO, 'rev-parse', '--short', 'HEAD'], { allowFailure: true });
  return (result.stdout || 'unknown').trim() || 'unknown';
}

export function resolveMakensis(args) {
  if (args.makensis) {
    if (!existsSync(args.makensis)) fail(`makensis not found: ${args.makensis}`);
    return args.makensis;
  }
  const fromPath = run('where.exe', ['makensis'], { allowFailure: true });
  const candidate = (fromPath.stdout || '').split(/\r?\n/).map((line) => line.trim()).find(Boolean);
  if (candidate && existsSync(candidate)) return candidate;
  const standard = 'C:\\Program Files (x86)\\NSIS\\makensis.exe';
  if (existsSync(standard)) return standard;
  fail('makensis not found', 'install NSIS (`winget install -e --id NSIS.NSIS`) or pass --makensis <path>');
}

/**
 * Pure renderer for the generated NSIS source. Kept exported so the installer dry-run lane can
 * compile the exact production template without rebuilding the multi-hundred-MiB payload stage.
 */
export function renderInstallerScript({ template, version, installerPath, finishText, estimatedKb }) {
  return template
    .replaceAll('__APP_VERSION__', version)
    .replaceAll('__OUTFILE__', installerPath)
    .replaceAll('__FINISH_TEXT__', finishText)
    .replaceAll('__ESTIMATED_KB__', String(estimatedKb));
}
