#!/usr/bin/env node
/**
 * Build the XH MVP Windows installer (NSIS) from already-built payloads.
 *
 * This is the one re-runnable command for the installer. It does NOT compile the four services:
 * CP, Agent, Runtime and UI each have their own build lane (Maven / PyInstaller / Cargo / Vite),
 * and re-running them from here would hide their failures behind a five-minute NSIS run. What it
 * does do is make the *packaging* step deterministic and self-checking:
 *
 *   1. render app/ports.json from packages/xhkit/src/lib/stack-ports.mts and re-parse it,
 *      unless --port-base or --ports-json supplies a packaged-install override;
 *   2. compile the Java launcher (packages/pkg/launcher) with the JDK that built the package;
 *   3. assemble <stage>/app + <stage>/payload from the four service artifacts + PG payload
 *      (zonky server-only .txz, with pinned pg_dump/pg_restore added for backup-v1)
 *      + the pgvector ABI artifacts + a jlink JRE (no GraalVM, so CP ships as a fat jar with a
 *      trimmed runtime);
 *   4. generate the NSIS script (finish-page text and NOT-INCLUDED.txt from capabilities.json);
 *   5. run makensis, then measure installer + installed-disk sizes and write dist/size-report.json.
 *
 * Every step fails loudly with the command that fixes it. Nothing is written outside
 * `<repo>/.tmp/pkg/` (gitignored), and the stage directory is rebuilt from scratch on each run.
 *
 * Usage:
 *   node packages/pkg/build-installer.mjs [options]
 *     --stage-only          stop after assembling/validating the stage (no makensis)
 *     --version <v>         installer version label (default: read from packages/ui/package.json)
 *     --cp-jar <path>       use a specific CP fat jar
 *     --allow-stale-cp-jar  ship the CP jar even if it predates the newest CP source (default: fail)
 *     --agent-dir <path>    use a specific agent onedir payload
 *     --runtime-exe <path>  use a specific runtime exe
 *     --ui-dist <path>      use a specific UI dist
 *     --pgvector <dir>      pgvector dist dir (vector.dll/vector.control/…)
 *     --pgvector-only       verify the four-file pgvector dist against the ship pin, then exit
 *     --port-base <n>       write five consecutive ports starting at n (ui, cp, agent, runtime, postgres)
 *     --ports-json <path>   use an existing ports.json document instead of rendering stack-1
 *     --work-root <dir>     stage/cache/work root (default: <repo>/.tmp/pkg; env XIHE_PKG_WORK_ROOT)
 *     --makensis <path>     makensis.exe (default: PATH or C:\Program Files (x86)\NSIS)
 *     --skip-jre            reuse the cached jlink JRE even if the module list changed
 *     --jobs <n>            reserved (reserved for future parallel file staging)
 */
import { fileURLToPath } from 'node:url';
import { join, relative, resolve, sep } from 'node:path';
import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import {
  JLINK_MODULES,
  PINS,
  PKG_DIR,
  REPO,
  copyMcpCatalogToStage,
  copyTree,
  dirStats,
  fail,
  gitShortSha,
  human,
  log,
  newestMatching,
  newestSourceMtime,
  parseArgs,
  renderFinishText,
  renderInstallerScript,
  renderNotIncluded,
  renderNotIncludedHtml,
  resolveMakensis,
  resolvePackageWorkRoot,
  resolvePortsDocument,
  run,
  sha256,
  versionFromUiPackage,
} from './installer-support.mjs';
import {
  ensurePgClientPayload,
  ensurePgPayload,
  ensurePgTxz,
  resolvePgvector,
  trimPgShareTxz,
} from './installer-pg-payload.mjs';

const IS_MAIN = process.argv[1] !== undefined && resolve(process.argv[1]) === fileURLToPath(import.meta.url);

const args = IS_MAIN ? parseArgs(process.argv.slice(2)) : {};
const TMP = resolvePackageWorkRoot({
  workRoot: args.workRoot ?? process.env.XIHE_PKG_WORK_ROOT,
  repo: REPO,
});
const STAGE = join(TMP, 'stage');
const CACHE = join(TMP, 'cache');
const DIST = join(TMP, 'dist');
const WORK = join(TMP, 'work');

/* ------------------------------------------------------------------ inputs */

function resolveInputs() {
  const cpJar =
    args.cpJar ??
    newestMatching(join(REPO, 'packages', 'control-plane', 'target'), /^control-plane-.*\.jar$/);
  if (!cpJar || !existsSync(cpJar)) {
    fail('CP fat jar not found', 'run `mvn -o -q -DskipTests package` in packages/control-plane (or pass --cp-jar)');
  }
  const cpNewestSource = newestSourceMtime(join(REPO, 'packages', 'control-plane', 'src'), ['.java', '.properties', '.sql']);
  if (cpNewestSource > statSync(cpJar).mtimeMs) {
    // A bare WARN would let a stale jar ship silently. Packaging claims to be deterministic and
    // self-checking (see the file header), and "the UI filter may be stale" only shows up after
    // the installer is already built. Judgeable by default; the escape hatch is explicit and off
    // by default.
    const stale = `${relative(REPO, cpJar)} is older than the newest CP source — the packaged UI filter would be stale`;
    if (!args.allowStaleCpJar) {
      fail(
        stale,
        'rebuild it with `mvn -o -q -DskipTests package` in packages/control-plane; pass --allow-stale-cp-jar only if shipping the stale jar is intended',
      );
    }
    log(`WARN: ${stale} (allowed by --allow-stale-cp-jar)`);
  }

  const agentDir = args.agentDir ?? join(TMP, 'payload', 'agent');
  if (!existsSync(join(agentDir, 'xihe-agent-onedir.exe'))) {
    fail(`agent onedir payload not found: ${agentDir}`, 'run `node packages/pkg/build-agent-payload.mjs` first (or pass --agent-dir)');
  }

  const runtimeExe =
    args.runtimeExe ??
    join(CACHE, 'cargo-target', 'release', 'xihe-runtime.exe');
  // No silent fallback to packages/runtime/target/release: that is a build cache and may belong to
  // a different target or HEAD. A caller that wants it must name it explicitly with --runtime-exe.
  if (!existsSync(runtimeExe)) {
    const staleFallback = join(REPO, 'packages', 'runtime', 'target', 'release', 'xihe-runtime.exe');
    const staleHint = existsSync(staleFallback)
      ? `; found ${relative(REPO, staleFallback)} but refusing to use it silently — pass --runtime-exe if that build is intended`
      : '';
    fail(
      `runtime exe not found: ${runtimeExe}`,
      `run \`cargo build --release --bin xihe-runtime\` in packages/runtime (or pass --runtime-exe)${staleHint}`,
    );
  }
  const runtimePath = runtimeExe;

  const uiDist = args.uiDist ?? join(REPO, 'packages', 'ui', 'dist');
  if (!existsSync(join(uiDist, 'index.html'))) {
    fail(`UI dist not found: ${uiDist}`, 'run `pnpm build` in packages/ui (or pass --ui-dist)');
  }

  return { cpJar, agentDir, runtimePath, uiDist };
}

/**
 * pgvector artifacts are a *distribution* artifact with a pinned sha256 because the DLL is
 * MSVC-built against exactly the bundled PostgreSQL version: a different DLL is a different ABI,
 * and the failure mode (missing symbol at CREATE EXTENSION) is far away from the cause.
 *
 * The pin below is the reproduced build, frozen after verifying: same 281,088 bytes, same compiler
 * 14.44.35207, same pgvector source 7B3B8188, and byte-identical vector.control / --0.8.7.sql /
 * LICENSE. The empirical bypass still prints the delta and remains NOT FOR SHIPPING.
 *
 * M1_HISTORICAL_PIN keeps the earlier pin only as provenance for the empirical audit and is never
 * accepted by the ship path.
 */

/* ------------------------------------------------------------------- steps */

function buildJre() {
  const jre = join(CACHE, 'jre');
  const stamp = join(jre, '.modules');
  const wanted = JLINK_MODULES.join(',') + '|zip-6|strip';
  if (args.skipJre && existsSync(join(jre, 'bin', 'java.exe'))) {
    log('jre: reusing cached jlink runtime (--skip-jre)');
    return jre;
  }
  if (existsSync(join(jre, 'bin', 'java.exe')) && existsSync(stamp) && readFileSync(stamp, 'utf8').trim() === wanted) {
    log('jre: cached jlink runtime matches the module list');
    return jre;
  }
  const jlink = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'jlink.exe') : 'jlink';
  rmSync(jre, { recursive: true, force: true });
  log(`jre: jlink ${JLINK_MODULES.length} modules -> ${relative(REPO, jre)}`);
  run(jlink, [
    '--add-modules', JLINK_MODULES.join(','),
    '--strip-debug',
    '--no-header-files',
    '--no-man-pages',
    '--compress=zip-6',
    '--output', jre,
  ], { timeout: 240_000 });
  writeFileSync(stamp, `${wanted}\n`, 'utf8');
  return jre;
}

function compileLauncher() {
  const sources = ['Launcher.java', 'RuntimeCache.java', 'InstanceJson.java', 'InstanceSchema.java',
    'ManagerState.java', 'BackupArchive.java']
    .map((name) => join(PKG_DIR, 'launcher', 'src', 'com', 'cc01cc', 'xihe', 'pkg', name));
  const classes = join(WORK, 'launcher-classes');
  const jar = join(WORK, 'xihe-launcher.jar');
  rmSync(classes, { recursive: true, force: true });
  mkdirSync(classes, { recursive: true });
  const javac = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'javac.exe') : 'javac';
  const jarTool = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'jar.exe') : 'jar';
  log('launcher: javac');
  run(javac, ['-encoding', 'UTF-8', '-d', classes, ...sources], { timeout: 120_000 });
  run(jarTool, ['--create', '--file', jar, '--main-class', 'com.cc01cc.xihe.pkg.Launcher', '-C', classes, '.'], {
    timeout: 120_000,
  });
  return jar;
}

/**
 * First-run database bootstrap: a tiny JDBC program + the driver the CP already uses.
 *
 * Why this is packaged instead of being left to the CP's Flyway: Flyway only runs after the CP can
 * connect, and the CP cannot connect until role/database exist. The zonky payload has no psql or
 * createdb, and `postgres --single` exits 0 on SQL errors, so the only honest
 * first-run path is a real TCP connection with a SELECT after every step (DbBootstrap does that).
 *
 * The driver is extracted from the CP fat jar's BOOT-INF/lib rather than taken from a local Maven
 * repository: shipping the exact bytes the CP was built against is one less version to get wrong.
 */
function compileBootstrap(cpJar) {
  const javaHome = process.env.JAVA_HOME;
  const javac = javaHome ? join(javaHome, 'bin', 'javac.exe') : 'javac';
  const jarTool = javaHome ? join(javaHome, 'bin', 'jar.exe') : 'jar';
  const classes = join(WORK, 'bootstrap-classes');
  const outDir = join(STAGE, 'payload', 'bootstrap');
  rmSync(classes, { recursive: true, force: true });
  mkdirSync(classes, { recursive: true });
  mkdirSync(outDir, { recursive: true });
  run(javac, ['-encoding', 'UTF-8', '-d', classes, join(PKG_DIR, 'java', 'DbBootstrap.java')], {
    timeout: 120_000,
  });
  const jar = join(outDir, 'db-bootstrap.jar');
  run(jarTool, ['--create', '--file', jar, '--main-class', 'DbBootstrap', '-C', classes, '.'], {
    timeout: 120_000,
  });

  const listing = run('tar.exe', ['-tf', cpJar], { allowFailure: true });
  const entry = (listing.stdout ?? '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .find((line) => /^BOOT-INF\/lib\/postgresql-[\d.]+\.jar$/.test(line));
  if (!entry) fail(`no postgresql driver inside ${cpJar}`, 'the CP fat jar should bundle BOOT-INF/lib/postgresql-<ver>.jar');
  const extract = join(WORK, 'pg-driver-extract');
  rmSync(extract, { recursive: true, force: true });
  mkdirSync(extract, { recursive: true });
  const extracted = run('tar.exe', ['-xf', cpJar, '-C', extract, entry], { allowFailure: true });
  if (extracted.code !== 0) fail(`could not extract ${entry} from ${cpJar}`);
  copyTree(join(extract, entry.replaceAll('/', '\\')), join(outDir, 'postgresql.jar'));
  log(`bootstrap: ${human(statSync(jar).size)} db-bootstrap.jar + ${human(statSync(join(outDir, 'postgresql.jar')).size)} ${entry}`);
  return jar;
}

/**
 * The finish-page text is a user-facing deliverable: a user who installs and reads nothing else must
 * still see that this is a minimal build. Generated from the same capabilities.json as
 * app/NOT-INCLUDED.txt, so the two can never disagree.
 */
function stage(inputs, capabilities) {
  rmSync(STAGE, { recursive: true, force: true });
  mkdirSync(join(STAGE, 'app'), { recursive: true });
  mkdirSync(join(STAGE, 'payload'), { recursive: true });
  mkdirSync(DIST, { recursive: true });

  // 1. ports.json from the single source of truth, re-parsed immediately: a stage that
  //    cannot be parsed by the launcher's own contract must not reach makensis.
  const portsDocument = resolvePortsDocument(args);
  writeFileSync(join(STAGE, 'app', 'ports.json'), portsDocument.text, 'utf8');
  log(`app/ports.json: ${JSON.stringify(portsDocument.ports)} (stack ${portsDocument.stackId}; ${portsDocument.source})`);

  // 2. launcher
  const launcherJar = compileLauncher();
  copyTree(launcherJar, join(STAGE, 'app', 'xihe-launcher.jar'));
  copyTree(join(PKG_DIR, 'launcher', 'instance.schema.json'), join(STAGE, 'app', 'instance.schema.json'));

  // 2b. first-run JDBC bootstrap (role/database/vector over a real TCP connection)
  compileBootstrap(inputs.cpJar);

  // 3. capability notice: shipped next to the launcher, linked from the Start Menu.
  writeFileSync(join(STAGE, 'app', 'capabilities.json'), `${JSON.stringify(capabilities, null, 2)}\n`, 'utf8');
  writeFileSync(join(STAGE, 'app', 'NOT-INCLUDED.txt'), renderNotIncluded(capabilities), 'utf8');
  writeFileSync(join(STAGE, 'app', 'NOT-INCLUDED.html'), renderNotIncludedHtml(capabilities), 'utf8');

  // 4. CP: fat jar + the jlink runtime built above (no GraalVM, so a trimmed runtime is shipped).
  const jre = buildJre();
  mkdirSync(join(STAGE, 'payload', 'cp'), { recursive: true });
  copyTree(inputs.cpJar, join(STAGE, 'payload', 'cp', 'xihe-control-plane.jar'));
  log(`payload/cp/xihe-control-plane.jar: ${human(statSync(inputs.cpJar).size)}`);
  const mcpCatalog = copyMcpCatalogToStage(STAGE);
  log(`payload/cp/config/mcp-catalog.json: ${human(statSync(mcpCatalog).size)}`);
  log(`payload/jre: ${human(dirStats(jre).bytes)} (${dirStats(jre).files} files)`);
  copyTree(jre, join(STAGE, 'payload', 'jre'));

  // 5. Agent (onedir), Runtime, UI.
  copyTree(inputs.agentDir, join(STAGE, 'payload', 'agent'));
  const agentStats = dirStats(join(STAGE, 'payload', 'agent'));
  log(`payload/agent: ${human(agentStats.bytes)} (${agentStats.files} files)`);
  mkdirSync(join(STAGE, 'payload', 'runtime'), { recursive: true });
  copyTree(inputs.runtimePath, join(STAGE, 'payload', 'runtime', 'xihe-runtime.exe'));
  log(`payload/runtime: ${human(statSync(inputs.runtimePath).size)}`);
  copyTree(inputs.uiDist, join(STAGE, 'payload', 'ui'));
  const uiStats = dirStats(join(STAGE, 'payload', 'ui'));
  log(`payload/ui: ${human(uiStats.bytes)} (${uiStats.files} files)`);

  // 6. PostgreSQL: ship the already-xz .txz (r=1.0 under LZMA) + pgvector ABIs.
  const pgJar = join(CACHE, 'pg', PINS.pg.jarName);
  const matches = existsSync(pgJar) && sha256(pgJar) === PINS.pg.jarSha256;
  if (!matches) {
    // download() is async; this function is called from the async main, see ensurePgPayload().
    throw new Error('PostgreSQL jar cache is missing or has the wrong sha256 (should have been ensured before staging)');
  }
  const txz = trimPgShareTxz(ensurePgTxz(pgJar, CACHE), CACHE, WORK);
  copyTree(txz, join(STAGE, 'payload', 'pgsql.txz'));
  log(`payload/pgsql.txz: ${human(statSync(txz).size)} (share-trimmed, extracts to ~75 MiB on first run)`);

  const pgvector = resolvePgvector(args);
  mkdirSync(join(STAGE, 'payload', 'pgvector', 'lib'), { recursive: true });
  mkdirSync(join(STAGE, 'payload', 'pgvector', 'share', 'extension'), { recursive: true });
  copyTree(join(pgvector, 'vector.dll'), join(STAGE, 'payload', 'pgvector', 'lib', 'vector.dll'));
  copyTree(join(pgvector, 'vector.control'), join(STAGE, 'payload', 'pgvector', 'share', 'extension', 'vector.control'));
  copyTree(
    join(pgvector, `vector--${PINS.pgvector.version}.sql`),
    join(STAGE, 'payload', 'pgvector', 'share', 'extension', `vector--${PINS.pgvector.version}.sql`),
  );
  copyTree(join(pgvector, 'LICENSE-pgvector.txt'), join(STAGE, 'payload', 'pgvector', 'LICENSE-pgvector.txt'));
}

function writeNsisScript({ version, installerPath, finishText, estimatedKb }) {
  const template = readFileSync(join(PKG_DIR, 'installer.nsi.template'), 'utf8');
  const generated = renderInstallerScript({
    template,
    version,
    installerPath,
    finishText,
    estimatedKb,
  });
  const output = join(STAGE, 'installer.generated.nsi');
  // makensis (3.x, Unicode) reads UTF-8 scripts; the BOM makes the Chinese strings unambiguous.
  writeFileSync(output, `\ufeff${generated}`, 'utf8');
  return output;
}

function makeInstaller({ stageStats, version }) {
  const installerName = `XH-Setup-${version}-x64.exe`;
  const installerPath = join(DIST, installerName);
  rmSync(installerPath, { force: true });
  const nsi = writeNsisScript({
    version,
    installerPath,
    finishText: renderFinishText(capabilities),
    estimatedKb: Math.round(stageStats.bytes / 1024),
  });
  const makensis = resolveMakensis(args);
  log(`makensis ${makensis}`);
  const started = Date.now();
  const result = run(makensis, ['/V2', nsi], { cwd: STAGE, timeout: 45 * 60_000, allowFailure: true });
  if (result.code !== 0) {
    console.error(result.stdout?.split(/\r?\n/).slice(-40).join('\n') ?? '');
    console.error(result.stdout?.toLowerCase().includes('error') ? '' : result.stderr?.slice(-2000) ?? '');
    fail(`makensis exited ${result.code}`);
  }
  if (!existsSync(installerPath)) fail(`makensis reported success but ${installerPath} is missing`);
  return { installerPath, installerName, buildMs: Date.now() - started };
}

function report({ stageStats, installer, version }) {
  const installerBytes = statSync(installer.installerPath).size;
  const installedBytes = stageStats.bytes;
  const payload = {};
  for (const entry of readdirSync(join(STAGE, 'payload'))) {
    const full = join(STAGE, 'payload', entry);
    payload[entry] = statSync(full).isDirectory() ? dirStats(full).bytes : statSync(full).size;
  }
  const document = {
    generatedAt: new Date().toISOString(),
    version,
    gitSha: gitShortSha(),
    installer: {
      path: relative(REPO, installer.installerPath).split(sep).join('/'),
      bytes: installerBytes,
      mib: Number((installerBytes / (1024 * 1024)).toFixed(2)),
      sha256: sha256(installer.installerPath),
      buildSeconds: Number((installer.buildMs / 1000).toFixed(1)),
    },
    installedDisk: {
      bytes: installedBytes,
      mib: Number((installedBytes / (1024 * 1024)).toFixed(2)),
      files: stageStats.files,
    },
    compressionRatio: Number((installerBytes / installedBytes).toFixed(4)),
    payloadMib: Object.fromEntries(
      Object.entries(payload).map(([key, bytes]) => [key, Number((bytes / (1024 * 1024)).toFixed(2))]),
    ),
    budget: {
      d32_02_installer_target_mib: [160, 190],
      verdict: installerBytes / (1024 * 1024) <= 190 ? 'within 160-190 MiB' : 'OVER 190 MiB (see installer-scope.md §体积)',
    },
  };
  const reportPath = join(DIST, 'size-report.json');
  writeFileSync(reportPath, `${JSON.stringify(document, null, 2)}\n`, 'utf8');
  console.log('');
  log(`installer  : ${relative(REPO, installer.installerPath)}  ${human(installerBytes)}  sha256=${document.installer.sha256}`);
  log(`installed  : ${human(installedBytes)} in ${stageStats.files} files (compression ratio ${document.compressionRatio})`);
  log(`payload MiB: ${Object.entries(document.payloadMib).map(([key, value]) => `${key}=${value}`).join(' ')}`);
  log(`budget     : ${document.budget.verdict} (target: installer 160-190 MiB)`);
  log(`report     : ${relative(REPO, reportPath)}`);
}

/* -------------------------------------------------------------------- main */

let capabilities;

async function main() {
  if (args.help) {
    console.log('usage: node packages/pkg/build-installer.mjs [--stage-only] [--version v] [--cp-jar p] [--agent-dir p] [--runtime-exe p] [--ui-dist p] [--pgvector d] [--empirical-pgvector d] [--port-base n | --ports-json p] [--work-root d] [--makensis p] [--skip-jre] [--allow-stale-cp-jar]');
    console.log('  --pgvector-only             verify the four-file pgvector dist against the ship pin, then exit');
    console.log('  --empirical-pgvector <dir>  EMPIRICAL ONLY (default off): use a locally-built ABI-equivalent pgvector WITHOUT the ship sha-pin. NOT FOR SHIPPING. Ship sha gate unchanged when absent.');
    return;
  }
  if (args.pgvectorOnly) {
    if (args.empiricalPgvector) {
      fail('--pgvector-only cannot be combined with --empirical-pgvector', 'empirical artifacts never enter the ship gate');
    }
    const pgvector = resolvePgvector(args);
    log(`pgvector ship pin OK: ${pgvector} (dll ${PINS.pgvector.dllSha256})`);
    return;
  }
  capabilities = JSON.parse(readFileSync(join(PKG_DIR, 'capabilities.json'), 'utf8'));
  const version = args.version ?? versionFromUiPackage();
  log(`XH installer build — version ${version}, git ${gitShortSha()}, stage ${relative(REPO, STAGE)}`);

  const inputs = resolveInputs();
  await ensurePgPayload(CACHE);
  await ensurePgClientPayload(CACHE);
  stage(inputs, capabilities);
  const stageStats = dirStats(STAGE);
  log(`stage: ${human(stageStats.bytes)} in ${stageStats.files} files`);

  if (args.stageOnly) {
    log('stage-only: stopping before makensis');
    return;
  }
  const installer = makeInstaller({ stageStats, version });
  report({ stageStats, installer, version });

  // A last, cheap consistency check: the shipped notice must contain every capability the finish
  // page claims to summarize. A build that drifts the two apart must not produce an installer.
  const notice = readFileSync(join(STAGE, 'app', 'NOT-INCLUDED.txt'), 'utf8');
  for (const item of capabilities.items) {
    if (!notice.includes(item.capability)) {
      fail(`app/NOT-INCLUDED.txt is missing capability ${JSON.stringify(item.capability)}`, 'capabilities.json and the generated notice disagree');
    }
  }
  log(`NOT-INCLUDED.txt: ${capabilities.items.length} capabilities listed (M2-4)`);
}

if (IS_MAIN) {
  main().catch((error) => {
    console.error(`[pkg] ERROR: ${error instanceof Error ? error.stack ?? error.message : String(error)}`);
    process.exitCode = 2;
  });
}

// Shared support and the pg/pgvector payload lane live in installer-support.mjs /
// installer-pg-payload.mjs; re-exported here so `./build-installer.mjs` stays the single import
// surface for the tests and the installer dry-run lane.
export {
  MCP_CATALOG_SOURCE,
  copyMcpCatalogToStage,
  renderFinishText,
  renderInstallerScript,
  renderPortsJsonForBase,
  resolvePackageWorkRoot,
  resolvePortsDocument,
} from './installer-support.mjs';
export { verifyPgvectorDist } from './installer-pg-payload.mjs';
