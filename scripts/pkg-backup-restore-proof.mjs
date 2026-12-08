#!/usr/bin/env node
/**
 * task-2126: isolated, real-PostgreSQL proof for per-instance backup/restore.
 *
 * What this proves:
 * - the launcher (this HEAD's compiled classes) creates a backup-v1 directory containing a real
 *   `pg_dump` archive, config, workspaces and every storage root;
 * - the manifest hashes match every byte in the archive;
 * - after the DB row is mutated and blob/config/workspace files are changed, the same-instance
 *   restore returns 0 and both the DB row and files become readable again;
 * - restoring the same backup into a different instanceId returns exit 2 before touching B.
 *
 * Isolation:
 * - ports come from the dev-stack `deriveStack()` contract;
 * - dataRoot lives under this checkout's `.xihe-stacks/<n>/pkg-2126-proof/<run>/`;
 * - the script refuses if any of the five stack ports is already listening;
 * - it never starts or stops a dev-stack service, never writes HKCU, and never runs an installer.
 *
 * The PostgreSQL/binaries/JRE come from an explicit packaged stage. This dependency is deliberate:
 * a CI checkout has no installer payload, so this stays a lane verification script rather than a
 * skipped unit test that could report a false green.
 *
 * Usage:
 *   node scripts/pkg-backup-restore-proof.mjs --stage <packaged-stage>
 *       [--stack 8] [--work-root <dir>] [--instance proofa] [--help]
 */
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  cpSync,
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs';
import net from 'node:net';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

import { renderPortsJson } from '../packages/pkg/ports-json.mjs';
import { deriveStack, normalizeStackArg } from '../packages/xhkit/src/lib/stack-ports.mts';

const REPO = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const PKG_DIR = join(REPO, 'packages', 'pkg');
const LAUNCHER_SOURCES = [
  'Launcher.java',
  'RuntimeCache.java',
  'InstanceJson.java',
  'InstanceSchema.java',
  'ManagerState.java',
  'BackupArchive.java',
].map((name) => join(PKG_DIR, 'launcher', 'src', 'com', 'cc01cc', 'xihe', 'pkg', name));
const MAIN_CLASS = 'com.cc01cc.xihe.pkg.Launcher';

function fail(message) {
  throw new Error(message);
}

function valueAfter(argv, flag) {
  const index = argv.indexOf(flag);
  if (index < 0) return undefined;
  if (!argv[index + 1] || argv[index + 1].startsWith('--')) fail(`${flag} requires a value`);
  return argv[index + 1];
}

function defaultWorkRoot() {
  const stamp = new Date().toISOString().replaceAll(':', '').replaceAll('.', '').replace('T', '-');
  const base = existsSync('G:\\') ? 'G:\\zeotmp' : tmpdir();
  return join(base, `task-2126-backup-${stamp}`);
}

function findTool(name) {
  if (process.env.JAVA_HOME) {
    const candidate = join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? `${name}.exe` : name);
    if (existsSync(candidate)) return candidate;
  }
  const probe = spawnSync(process.platform === 'win32' ? 'where.exe' : 'which', [name], {
    encoding: 'utf8',
    windowsHide: true,
  });
  const found = (probe.stdout ?? '')
    .split(/\r?\n/)
    .map((line) => line.trim())
    .find((candidate) => candidate && existsSync(candidate));
  if (!found) fail(`${name} not found (JAVA_HOME or PATH)`);
  return found;
}

function run(command, args, { cwd, env, timeout = 120_000, allowFailure = false } = {}) {
  const result = spawnSync(command, args, {
    cwd,
    env: { ...process.env, ...env },
    encoding: 'utf8',
    timeout,
    windowsHide: true,
    maxBuffer: 32 * 1024 * 1024,
  });
  if (result.error) fail(`${command} failed to start: ${result.error.message}`);
  const code = result.status ?? -1;
  if (code !== 0 && !allowFailure) {
    fail(`${command} exited ${code}\nstdout:\n${result.stdout ?? ''}\nstderr:\n${result.stderr ?? ''}`);
  }
  return { code, stdout: result.stdout ?? '', stderr: result.stderr ?? '' };
}

function sha256File(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

function gitHead() {
  const result = spawnSync('git', ['-C', REPO, 'rev-parse', 'HEAD'], {
    encoding: 'utf8',
    windowsHide: true,
  });
  return result.status === 0 ? result.stdout.trim() : null;
}

function dirStats(directory) {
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
  walk(directory);
  return { bytes, files };
}

function parseProperties(file) {
  const values = {};
  for (const raw of readFileSync(file, 'utf8').split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith('#') || line.startsWith('!')) continue;
    const match = /^([^=:]+)[=:](.*)$/.exec(line);
    if (match) values[match[1].trim()] = match[2].trim();
  }
  return values;
}

function assertPortsFree(ports) {
  return Promise.all(Object.entries(ports).map(([name, port]) => new Promise((resolvePort, rejectPort) => {
    const server = net.createServer();
    server.unref();
    server.once('error', (error) => {
      rejectPort(new Error(`stack port ${name}=${port} is already in use: ${error.code}`));
    });
    server.listen({ host: '127.0.0.1', port }, () => {
      server.close(() => resolvePort({ name, port }));
    });
  })));
}

function launcherEnv({ localAppData, managerDb, runtimeCache }) {
  return {
    LOCALAPPDATA: localAppData,
    XIHE_MANAGER_DB: managerDb,
    XIHE_RUNTIME_CACHE_ROOT: runtimeCache,
    XIHE_CP_EGRESS_ALLOWED_HOSTS:
      process.env.XIHE_CP_EGRESS_ALLOWED_HOSTS ?? 'https://api.example.com',
  };
}

function launcher(java, classes, env, args) {
  return run(java, ['-cp', classes, MAIN_CLASS, ...args, '--quiet'], {
    env,
    timeout: 180_000,
    allowFailure: true,
  });
}

function writeProbeSource(file) {
  writeFileSync(file, String.raw`
import java.sql.*;

public final class PgProbe {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        String port = args[1];
        String database = args[2];
        String password = System.getenv("PGPROBE_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("PGPROBE_PASSWORD missing");
        }
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
        try (Connection connection = DriverManager.getConnection(url, "xihe_bootstrap", password)) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                if ("seed".equals(mode)) {
                    statement.execute("CREATE TABLE IF NOT EXISTS public.pkg_restore_probe "
                            + "(id integer PRIMARY KEY, value text NOT NULL)");
                    statement.execute("DELETE FROM public.pkg_restore_probe");
                    statement.execute("INSERT INTO public.pkg_restore_probe VALUES (1, 'alpha'), (2, 'beta')");
                    requireRows(statement, "seed", 2);
                } else if ("mutate".equals(mode)) {
                    statement.execute("UPDATE public.pkg_restore_probe SET value = 'mutated' WHERE id = 1");
                    statement.execute("DELETE FROM public.pkg_restore_probe WHERE id = 2");
                    statement.execute("INSERT INTO public.pkg_restore_probe VALUES (3, 'extra')");
                    requireRows(statement, "mutate", 2);
                } else if ("read".equals(mode)) {
                    try (ResultSet rows = statement.executeQuery(
                            "SELECT id, value FROM public.pkg_restore_probe ORDER BY id")) {
                        while (rows.next()) {
                            System.out.println("ROW\t" + rows.getInt(1) + "\t" + rows.getString(2));
                        }
                    }
                } else {
                    throw new IllegalArgumentException("unknown mode " + mode);
                }
            }
        }
    }

    private static void requireRows(Statement statement, String label, int expected) throws SQLException {
        try (ResultSet rows = statement.executeQuery("SELECT count(*) FROM public.pkg_restore_probe")) {
            if (!rows.next() || rows.getInt(1) != expected) {
                throw new SQLException(label + " row count mismatch");
            }
        }
    }
}
`, 'utf8');
}

function parseProbeRows(stdout) {
  return stdout
    .split(/\r?\n/)
    .filter((line) => line.startsWith('ROW\t'))
    .map((line) => {
      const [, id, value] = line.split('\t');
      return { id: Number(id), value };
    });
}

async function main(argv) {
  if (argv.includes('--help') || argv.includes('-h')) {
    process.stdout.write(
      'usage: node scripts/pkg-backup-restore-proof.mjs --stage <packaged-stage> '
      + '[--stack 8] [--work-root <dir>] [--instance proofa]\n',
    );
    return;
  }
  const stage = resolve(valueAfter(argv, '--stage') ?? process.env.XIHE_PKG_STAGE
    ?? fail('--stage <packaged-stage> is required (or set XIHE_PKG_STAGE)'));
  const stack = deriveStack(normalizeStackArg(valueAfter(argv, '--stack') ?? '8'));
  const workRoot = resolve(valueAfter(argv, '--work-root') ?? defaultWorkRoot());
  const slug = valueAfter(argv, '--instance') ?? 'proofa';
  if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/.test(slug)) fail(`invalid --instance ${slug}`);
  const runId = new Date().toISOString().replaceAll(':', '').replaceAll('.', '').replace('T', '-');
  const stackRoot = join(REPO, '.xihe-stacks', String(stack.index), 'pkg-2126-proof', runId);
  const runRoot = join(workRoot, runId);
  const dataRoot = join(stackRoot, 'instances', slug);
  const otherSlug = `${slug}b`;
  const otherDataRoot = join(stackRoot, 'instances', otherSlug);
  const localAppData = join(runRoot, 'localappdata');
  const managerDb = join(runRoot, 'manager', 'manager.db');
  const runtimeCache = join(runRoot, 'runtimes');
  const install = join(runRoot, 'install');
  const backupA = join(runRoot, 'backup-a');
  mkdirSync(runRoot, { recursive: true });
  mkdirSync(join(install, 'app'), { recursive: true });
  mkdirSync(join(runRoot, 'manager'), { recursive: true });
  mkdirSync(localAppData, { recursive: true });
  mkdirSync(stackRoot, { recursive: true });

  for (const required of [
    'payload/pgsql/bin/initdb.exe',
    'payload/pgsql/bin/pg_ctl.exe',
    'payload/pgsql/bin/pg_dump.exe',
    'payload/pgsql/bin/pg_restore.exe',
    'payload/bootstrap/db-bootstrap.jar',
    'payload/bootstrap/postgresql.jar',
    'payload/jre/bin/java.exe',
    'payload/pgvector/lib/vector.dll',
  ]) {
    if (!existsSync(join(stage, ...required.split('/')))) fail(`stage missing ${required}: ${stage}`);
  }
  await assertPortsFree(stack.ports);

  writeFileSync(join(install, 'app', 'ports.json'), renderPortsJson(stack.stackId), 'utf8');
  const linkedPayload = join(install, 'payload');
  if (existsSync(linkedPayload)) fail(`refusing to reuse existing install payload: ${linkedPayload}`);
  spawnSync('cmd.exe', ['/d', '/c', 'mklink', '/J', linkedPayload, join(stage, 'payload')], {
    encoding: 'utf8',
    windowsHide: true,
  });
  if (!existsSync(join(linkedPayload, 'pgsql', 'bin', 'initdb.exe'))) {
    cpSync(join(stage, 'payload'), linkedPayload, { recursive: true });
  }

  const javac = findTool('javac');
  const java = findTool('java');
  const classes = join(runRoot, 'launcher-classes');
  mkdirSync(classes, { recursive: true });
  run(javac, ['-encoding', 'UTF-8', '-d', classes, ...LAUNCHER_SOURCES], { timeout: 180_000 });
  const env = launcherEnv({ localAppData, managerDb, runtimeCache });
  const common = ['--install', install, '--instance', slug, '--data-root', dataRoot, '--no-browser'];
  const stackPortArgs = ['--port-base', String(stack.ports.ui)];
  const guardedCommon = [...common, ...stackPortArgs];
  const otherCommon = [
    '--install', install, '--instance', otherSlug, '--data-root', otherDataRoot, '--no-browser',
  ];
  const created = launcher(java, classes, env, [
    'status', ...guardedCommon, '--app-version', '1.0.0', '--purpose', 'test',
  ]);
  if (created.code !== 1) {
    fail(`status should create an unstarted instance and return 1, got ${created.code}: ${created.stderr}`);
  }
  const selfChecked = launcher(java, classes, env, ['self-check', ...guardedCommon]);
  if (selfChecked.code !== 0) fail(`self-check failed: ${selfChecked.stderr}`);
  const manifest = JSON.parse(readFileSync(join(dataRoot, 'instance.json'), 'utf8'));
  for (const [name, port] of Object.entries(stack.ports)) {
    const manifestKey = name === 'postgres' ? 'pg' : name;
    if (manifest.ports[manifestKey] !== port) {
      fail(`instance port ${manifestKey}=${manifest.ports[manifestKey]} does not match stack ${stack.stackId}`
        + ` (${port})`);
    }
  }
  const secrets = parseProperties(join(dataRoot, 'secrets', 'launcher.properties'));
  for (const key of ['pg.bootstrap.password', 'pg.migrator.password', 'pg.cp.password', 'pg.backup.password']) {
    if (!secrets[key]) fail(`secrets file missing ${key}`);
  }
  const database = `xihe_${slug.toLowerCase().replaceAll(/[^a-z0-9_]/g, '_')}`;
  const pgPort = String(manifest.ports.pg);
  const pgBin = join(stage, 'payload', 'pgsql', 'bin');
  const pgData = join(dataRoot, 'data', 'pg');
  const pgLog = join(runRoot, 'pg.log');
  let pgRunning = false;

  const stopPg = () => {
    if (!pgRunning) return;
    run(join(pgBin, 'pg_ctl.exe'), [
      'stop', '-D', pgData, '-m', 'fast', '-w', '-t', '60',
    ], { allowFailure: true });
    pgRunning = false;
  };
  const startPg = () => {
    // pg_ctl forks postgres; with piped stdio the pipe stays open after pg_ctl exits and
    // spawnSync waits forever. The launcher uses the same redirect-to-file discipline.
    const result = spawnSync(join(pgBin, 'pg_ctl.exe'), [
      'start', '-D', pgData, '-l', pgLog, '-o',
      `-p ${pgPort} -c listen_addresses=127.0.0.1`, '-w', '-t', '60',
    ], {
      cwd: pgBin,
      stdio: 'ignore',
      timeout: 120_000,
      windowsHide: true,
    });
    if (result.error) fail(`pg_ctl start failed: ${result.error.message}`);
    if (result.status !== 0) fail(`pg_ctl start exited ${result.status}; log=${pgLog}`);
    pgRunning = true;
  };
  try {
    mkdirSync(pgData, { recursive: true });
    if (!existsSync(join(pgData, 'PG_VERSION'))) {
      const passwordFile = join(dataRoot, 'secrets', 'pg-password.initdb');
      writeFileSync(passwordFile, secrets['pg.bootstrap.password'], 'utf8');
      try {
        run(join(pgBin, 'initdb.exe'), [
          '-D', pgData,
          '-U', 'xihe_bootstrap',
          '--auth-local=trust',
          '--auth-host=scram-sha-256',
          `--pwfile=${passwordFile}`,
          '--encoding=UTF8',
          '--locale=C',
        ], { cwd: pgBin, timeout: 180_000 });
      } finally {
        rmSync(passwordFile, { force: true });
      }
    }
    startPg();

    run(java, [
      '-cp',
      `${join(stage, 'payload', 'bootstrap', 'db-bootstrap.jar')};`
        + join(stage, 'payload', 'bootstrap', 'postgresql.jar'),
      'DbBootstrap',
      '--host', '127.0.0.1',
      '--port', pgPort,
      '--bootstrap-user', 'xihe_bootstrap',
      '--database', database,
    ], {
      cwd: join(stage, 'payload', 'bootstrap'),
      env: {
        XIHE_BOOTSTRAP_PG_PASSWORD: secrets['pg.bootstrap.password'],
        XIHE_MIGRATOR_PG_PASSWORD: secrets['pg.migrator.password'],
        XIHE_CP_APP_PG_PASSWORD: secrets['pg.cp.password'],
        XIHE_BACKUP_PG_PASSWORD: secrets['pg.backup.password'],
      },
      timeout: 120_000,
    });

    const probeSource = join(runRoot, 'PgProbe.java');
    const probeClasses = join(runRoot, 'probe-classes');
    mkdirSync(probeClasses, { recursive: true });
    writeProbeSource(probeSource);
    const driver = join(stage, 'payload', 'bootstrap', 'postgresql.jar');
    run(javac, ['-encoding', 'UTF-8', '-cp', driver, '-d', probeClasses, probeSource]);
    const probe = (mode) => run(java, [
      '-cp', `${probeClasses};${driver}`, 'PgProbe', mode, pgPort, database,
    ], {
      env: { PGPROBE_PASSWORD: secrets['pg.bootstrap.password'] },
      timeout: 60_000,
    });
    probe('seed');

    mkdirSync(join(dataRoot, 'config'), { recursive: true });
    mkdirSync(join(dataRoot, 'data', 'blobs'), { recursive: true });
    mkdirSync(join(dataRoot, 'data', 'workspaces', 'proof-ws'), { recursive: true });
    writeFileSync(join(dataRoot, 'config', 'proof.txt'), 'config-before\n', 'utf8');
    writeFileSync(join(dataRoot, 'data', 'blobs', 'proof.txt'), 'blob-before\n', 'utf8');
    writeFileSync(join(dataRoot, 'data', 'workspaces', 'proof-ws', 'proof.txt'), 'workspace-before\n', 'utf8');

    const backup = launcher(java, classes, env, [
      'backup', ...guardedCommon, '--backup', backupA,
    ]);
    if (backup.code !== 0) fail(`full backup failed: ${backup.stderr}`);
    const metadata = JSON.parse(readFileSync(join(backupA, 'manifest.json'), 'utf8'));
    if (metadata.backupVersion !== 'backup-v1' || metadata.includesDatabase !== true) {
      fail('backup manifest is not a full backup-v1');
    }
    const hashFailures = metadata.items
      .filter((item) => sha256File(join(backupA, ...item.path.split('/'))) !== item.sha256)
      .map((item) => item.path);
    if (hashFailures.length > 0) fail(`backup item hashes mismatch: ${hashFailures.join(', ')}`);
    const dumpMagic = readFileSync(join(backupA, 'db.dump')).subarray(0, 5).toString('ascii');
    if (dumpMagic !== 'PGDMP') fail(`db.dump magic is ${JSON.stringify(dumpMagic)}, expected PGDMP`);

    probe('mutate');
    writeFileSync(join(dataRoot, 'config', 'proof.txt'), 'config-after\n', 'utf8');
    writeFileSync(join(dataRoot, 'data', 'blobs', 'proof.txt'), 'blob-after\n', 'utf8');
    writeFileSync(join(dataRoot, 'data', 'workspaces', 'proof-ws', 'proof.txt'), 'workspace-after\n', 'utf8');
    stopPg();
    const restore = launcher(java, classes, env, [
      'restore', ...guardedCommon, '--backup', backupA,
    ]);
    if (restore.code !== 0) fail(`same-instance restore failed: ${restore.stderr}`);
    if (readFileSync(join(dataRoot, 'config', 'proof.txt'), 'utf8') !== 'config-before\n'
        || readFileSync(join(dataRoot, 'data', 'blobs', 'proof.txt'), 'utf8') !== 'blob-before\n'
        || readFileSync(join(dataRoot, 'data', 'workspaces', 'proof-ws', 'proof.txt'), 'utf8')
          !== 'workspace-before\n') {
      fail('restored files do not match the backup');
    }

    startPg();
    const rows = parseProbeRows(probe('read').stdout);
    if (rows.length !== 2 || rows[0].value !== 'alpha' || rows[1].value !== 'beta') {
      fail(`restored DB rows do not match the seed: ${JSON.stringify(rows)}`);
    }
    stopPg();

    const otherCreated = launcher(java, classes, env, [
      'status', ...otherCommon, '--app-version', '1.0.0', '--purpose', 'test',
    ]);
    if (otherCreated.code !== 1) fail(`other instance status failed: ${otherCreated.stderr}`);
    const otherChecked = launcher(java, classes, env, ['self-check', ...otherCommon]);
    if (otherChecked.code !== 0) fail(`other instance self-check failed: ${otherChecked.stderr}`);
    mkdirSync(join(otherDataRoot, 'config'), { recursive: true });
    writeFileSync(join(otherDataRoot, 'config', 'proof.txt'), 'other-before\n', 'utf8');
    const cross = launcher(java, classes, env, [
      'restore', ...otherCommon, '--backup', backupA,
    ]);
    if (cross.code !== 2 || !/其他实例/.test(cross.stderr)) {
      fail(`cross-instance restore must fail with 其他实例, got ${cross.code}: ${cross.stderr}`);
    }
    if (readFileSync(join(otherDataRoot, 'config', 'proof.txt'), 'utf8') !== 'other-before\n') {
      fail('cross-instance refusal changed the other instance');
    }

    const report = {
      ok: true,
      task: 'task-2126',
      gitHead: gitHead(),
      launcherSources: Object.fromEntries(
        LAUNCHER_SOURCES.map((file) => [file.slice(PKG_DIR.length + 1), sha256File(file)]),
      ),
      stage,
      stackId: stack.stackId,
      ports: stack.ports,
      runId,
      workRoot: runRoot,
      dataRoot,
      backupDir: backupA,
      backup: {
        bytes: dirStats(backupA).bytes,
        files: dirStats(backupA).files,
        items: metadata.items.length,
        dbDumpBytes: statSync(join(backupA, 'db.dump')).size,
        dbDumpMagic: dumpMagic,
        hashMismatches: hashFailures.length,
      },
      restore: {
        exit: restore.code,
        databaseRows: rows,
        filesRestored: true,
      },
      crossInstance: {
        exit: cross.code,
        rejected: true,
        otherInstanceUnchanged: true,
      },
      realInstallerExecuted: false,
      note: 'Cross-instance restore is rejected; only explicit export/import is allowed across instances.',
    };
    const reportPath = join(runRoot, 'report.json');
    writeFileSync(reportPath, `${JSON.stringify(report, null, 2)}\n`, 'utf8');
    console.log(JSON.stringify({ ...report, reportPath }, null, 2));
  } finally {
    stopPg();
  }
}

main(process.argv.slice(2)).catch((error) => {
  console.error(`[pkg-backup-restore-proof] ERROR: ${error.message}`);
  process.exitCode = 2;
});
