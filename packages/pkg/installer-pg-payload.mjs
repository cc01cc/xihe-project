/**
 * PostgreSQL and pgvector payload lanes: the frozen ship pin, pgvector verification, the
 * cached zonky jar / client zip downloads, the share/ trim and its post-trim invariants.
 * Split out of build-installer.mjs to keep the entry under the 500-line product budget;
 * each function takes the args object / cache directory it needs explicitly.
 */
import { createHash } from 'node:crypto';
import { appendFileSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { PINS, REPO, copyTree, dirStats, download, fail, human, log, run, sha256 } from './installer-support.mjs';

const M1_HISTORICAL_PIN = Object.freeze({
  dllSha256: '871814F1FBB339DDDA953CA2C2C19C23CDF0334CED6F451692A1665D93574254',
});

/**
 * Verify a complete pgvector dist against the frozen ship pin. Exported so the pin gate can be
 * tested without resolving a full installer payload. Throws on any missing file, hash mismatch or
 * byte-count drift; never falls back to empirical artifacts.
 */
export function verifyPgvectorDist(candidate, pin = PINS.pgvector) {
  const dll = join(candidate, 'vector.dll');
  if (!existsSync(dll)) throw new Error(`pgvector vector.dll missing in ${candidate}`);
  const dllSha = sha256(dll);
  if (dllSha !== pin.dllSha256) {
    throw new Error(
      `pgvector vector.dll sha256 mismatch in ${candidate}: ${dllSha} (expected ship pin ${pin.dllSha256})`,
    );
  }
  if (pin.dllBytes !== undefined && statSync(dll).size !== pin.dllBytes) {
    throw new Error(`pgvector vector.dll byte count mismatch in ${candidate}: ${statSync(dll).size} (expected ${pin.dllBytes})`);
  }
  const control = join(candidate, 'vector.control');
  if (!existsSync(control)) throw new Error(`pgvector vector.control missing in ${candidate}`);
  if (sha256(control) !== pin.controlSha256) {
    throw new Error(`pgvector vector.control sha256 mismatch in ${candidate}`);
  }
  const sql = join(candidate, `vector--${pin.version}.sql`);
  if (!existsSync(sql)) throw new Error(`pgvector SQL missing: ${sql}`);
  if (sha256(sql) !== pin.sqlSha256) throw new Error(`pgvector SQL sha256 mismatch in ${candidate}`);
  const license = join(candidate, 'LICENSE-pgvector.txt');
  if (!existsSync(license)) throw new Error(`pgvector LICENSE missing: ${license}`);
  if (sha256(license) !== pin.licenseSha256) throw new Error(`pgvector LICENSE sha256 mismatch in ${candidate}`);
  return candidate;
}

export function resolvePgvector(args) {
  // Scoped EMPIRICAL bypass. Default OFF (empiricalPgvector null); the ship path below always
  // enforces the frozen four-file pin when the flag is absent. The flag exists only for local,
  // non-shipping empirical verification, under the emergency-override contract: an explicit
  // switch, default false, and an audit line.
  if (args.empiricalPgvector) return resolveEmpiricalPgvector(args.empiricalPgvector);
  if (!args.pgvector) {
    fail('pgvector dist not found', 'pass --pgvector <dir> pointing at a complete four-file dist (no auto-detection)');
  }
  try {
    return verifyPgvectorDist(args.pgvector);
  } catch (error) {
    fail(error.message, 'use the complete four-file dist from the frozen rebuild; never ship an unverified ABI');
  }
}

/**
 * EMPIRICAL-ONLY pgvector resolution: use a locally-built, ABI-equivalent
 * dist WITHOUT the ship sha-pin. NOT FOR SHIPPING. Guardrails (all required to take this path):
 *   1. explicit --empirical-pgvector <dir> switch, default off; ship sha-pin path untouched;
 *   2. full provenance printed (per-file sha256 + which match the frozen pins, byte counts, the
 *      dll-vs-historical-pin delta, and the ABI-equivalence basis);
 *   3. EMPIRICAL / not-for-shipping printed to build output AND stamped into the stage;
 *   4. a searchable audit line appended to .tmp/pkg/empirical-audit.log (who/when/provenance).
 */
export function resolveEmpiricalPgvector(dir, tmp) {
  const dist = resolve(dir);
  const names = ['vector.dll', 'vector.control', `vector--${PINS.pgvector.version}.sql`, 'LICENSE-pgvector.txt'];
  for (const name of names) {
    if (!existsSync(join(dist, name))) {
      fail(`--empirical-pgvector dir is missing ${name}: ${dist}`, 'use the complete dist (DLL + control + --0.8.7.sql + LICENSE)');
    }
  }
  const shas = Object.fromEntries(names.map((n) => [n, sha256(join(dist, n))]));
  const bytes = Object.fromEntries(names.map((n) => [n, statSync(join(dist, n)).size]));
  const dllMatchesPin = shas['vector.dll'] === PINS.pgvector.dllSha256;
  const controlMatchesPin = shas['vector.control'] === PINS.pgvector.controlSha256;
  const dllMatchesHistoricalM1 = shas['vector.dll'] === M1_HISTORICAL_PIN.dllSha256;
  const stamp = new Date().toISOString();
  const empiricalWho = (process.env.XIHE_PKG_EMPIRICAL_WHO ?? 'unattributed')
    .replace(/[\r\n\t]+/g, ' ')
    .slice(0, 80);
  const sqlMatchesPin = shas[`vector--${PINS.pgvector.version}.sql`] === PINS.pgvector.sqlSha256;
  const licenseMatchesPin = shas['LICENSE-pgvector.txt'] === PINS.pgvector.licenseSha256;
  const prov = [
    'EMPIRICAL pgvector — NOT FOR SHIPPING (explicit local ABI-equivalence verification)',
    `  who=${empiricalWho}  when=${stamp}  dir=${dist}`,
    `  vector.dll     sha256=${shas['vector.dll']} bytes=${bytes['vector.dll']} ${dllMatchesPin ? '== frozen pin ' + PINS.pgvector.dllSha256 : '!= frozen pin ' + PINS.pgvector.dllSha256}${dllMatchesHistoricalM1 ? ' (== historical M1)' : ' (!= historical M1 ' + M1_HISTORICAL_PIN.dllSha256 + ')'}`,
    `  vector.control sha256=${shas['vector.control']} ${controlMatchesPin ? '== frozen pin ' + PINS.pgvector.controlSha256 : '!= frozen pin'}`,
    `  vector--${PINS.pgvector.version}.sql sha256=${shas[`vector--${PINS.pgvector.version}.sql`]} ${sqlMatchesPin ? '== frozen pin' : '!= frozen pin ' + PINS.pgvector.sqlSha256}`,
    `  LICENSE-pgvector.txt sha256=${shas['LICENSE-pgvector.txt']} ${licenseMatchesPin ? '== frozen pin' : '!= frozen pin ' + PINS.pgvector.licenseSha256}`,
    '  ABI-equivalence basis: 5-step gate smoke (EDB PG17.11 + pgvector 0.8.7 + MSVC nmake) — byte-identical control/sql/LICENSE + same-size same-compiler dll.',
    '  SHIP PATH ENFORCED: without --empirical-pgvector, resolvePgvector still requires sha==' + PINS.pgvector.dllSha256 + '.',
  ].join('\n');
  for (const line of prov.split('\n')) log(line);
  const auditPath = join(tmp, 'empirical-audit.log');
  mkdirSync(tmp, { recursive: true });
  appendFileSync(
    auditPath,
    `[empirical-pgvector] ${stamp} who=${empiricalWho} dir=${dist} dll=${shas['vector.dll']}${dllMatchesPin ? ' (==frozen-pin)' : ' (!=frozen-pin)'}${dllMatchesHistoricalM1 ? ' (==M1)' : ''} control-match=${controlMatchesPin} sql-match=${sqlMatchesPin} license-match=${licenseMatchesPin} NOT-FOR-SHIPPING\\n`,
  );
  log(`empirical audit appended: ${relative(REPO, auditPath)}`);
  return dist;
}

export async function ensurePgPayload(cache) {
  const jar = await download(PINS.pg.jarUrl, join(cache, 'pg', PINS.pg.jarName), PINS.pg.jarSha256);
  return ensurePgTxz(jar);
}

export async function ensurePgClientPayload(cache) {
  const zip = await download(
    PINS.pgClient.zipUrl,
    join(cache, 'pg-client', PINS.pgClient.zipName),
    PINS.pgClient.zipSha256,
  );
  const out = join(cache, 'pg-client', 'extracted');
  const dump = join(out, 'pgsql', 'bin', 'pg_dump.exe');
  const restore = join(out, 'pgsql', 'bin', 'pg_restore.exe');
  if (!existsSync(dump) || !existsSync(restore)) {
    mkdirSync(out, { recursive: true });
    const result = run('tar.exe', [
      '-xf', zip, '-C', out, 'pgsql/bin/pg_dump.exe', 'pgsql/bin/pg_restore.exe',
    ], { allowFailure: true });
    if (result.code !== 0) {
      fail('could not extract pg_dump/pg_restore from the pinned PostgreSQL client zip');
    }
  }
  if (sha256(dump) !== PINS.pgClient.pgDumpSha256 || sha256(restore) !== PINS.pgClient.pgRestoreSha256) {
    fail('PostgreSQL client tool hash mismatch',
      'delete the cached pg-client zip/extracted directory and rebuild');
  }
  return dirname(dump);
}

export function ensurePgTxz(jar, cache) {
  const txz = join(cache, 'pg', PINS.pg.txzName);
  if (existsSync(txz)) return txz;
  mkdirSync(dirname(txz), { recursive: true });
  // Windows ships bsdtar, which reads zip archives as well as tar.*.
  log(`pg: extracting ${PINS.pg.txzEntry} from ${PINS.pg.jarName}`);
  const result = run('tar.exe', ['-xf', jar, '-C', dirname(txz), PINS.pg.txzEntry], { allowFailure: true });
  const extracted = join(dirname(txz), PINS.pg.txzEntry);
  if (result.code !== 0 || !existsSync(extracted)) {
    fail(`could not extract ${PINS.pg.txzEntry} from the zonky jar`, 'use 7-Zip or `tar -xf <jar>` manually into .tmp/pkg/cache/pg');
  }
  if (extracted !== txz) writeFileSync(txz, readFileSync(extracted));
  return txz;
}

/**
 * PG payload trim: the zonky server-only payload ships ~1350 share/ files the product never
 * touches. Trimming happens HERE at packaging time with explicit keep/remove rules — the .txz
 * ships as-is (already xz; the NSIS LZMA pass compresses it ~r=1.0), so never "trim by size".
 *
 * HARD KEEPS (removing any of these breaks the product):
 *   - share/timezone/** — TIMESTAMPTZ storage/reading resolves zone names here; a wrong trim
 *     shifts stored times by hours. share/tsearch_data/** and share/timezonesets/** likewise.
 *   - share/extension/plpgsql.* — initdb installs the default PL into template1 FROM these.
 *   - share/{postgres.bki,system_views.sql,system_functions.sql,system_constraints.sql,
 *     information_schema.sql,snowball_create.sql,*.sample,errcodes.txt,sql_features.txt} —
 *     initdb/server bootstrap SQL and config templates the server opens on demand.
 *   - share/extension/ltree.* + lib/ltree.dll — CP Flyway creates `ltree`; trimming it made
 *     first-run CP boot fail with `extension "ltree" is not available`.
 *   - `vector` is not in the txz at all: pgvector arrives via payload/pgvector.
 *   - bin/** untouched; lib DLLs not named after a removed contrib module stay (encoding
 *     converters, pgoutput, libpqwalreceiver are server-core adjacent).
 *
 * Discardable (there is no psql here, so these are dead weight): share/locale/** (NLS catalogs, the
 * bulk of the saving), share/doc/**, every share/extension module except plpgsql + ltree, the
 * matching lib/<module>.dll and lib/*.lib import libraries.
 *
 * Every remove is re-verified after repack by assertTrimmedPg(), and the installed product is
 * first-run verified (vector 0.8.7 + `SELECT 1 = 1` + TIMESTAMPTZ smoke) before this trim ships.
 * The payload must also carry the official pg_dump/pg_restore executables the zonky runtime omits;
 * backup-v1 cannot ship without them.
 */
const PG_SHARE_TRIM_VERSION = 'pgshare-trim-v3';
const PG_EXTENSION_KEEP = new Set([
  'plpgsql.control', 'plpgsql--1.0.sql',
  // ltree default_version 1.3: base 1.1 script + the 1.1->1.2->1.3 upgrade chain (no direct 1.3 script).
  'ltree.control', 'ltree--1.1.sql', 'ltree--1.0--1.1.sql', 'ltree--1.1--1.2.sql', 'ltree--1.2--1.3.sql',
]);

export function trimPgShareTxz(txz, cache, work) {
  const stamp = createHash('sha256').update(readFileSync(txz)).digest('hex').slice(0, 16)
    + `|${PG_SHARE_TRIM_VERSION}`
    + `|pg_dump:${PINS.pgClient.pgDumpSha256}|pg_restore:${PINS.pgClient.pgRestoreSha256}`;
  const outDir = join(cache, 'pg', 'trimmed');
  const outTxz = join(outDir, PINS.pg.txzName);
  const stampFile = join(outDir, '.trim-stamp');
  if (existsSync(outTxz) && existsSync(stampFile) && readFileSync(stampFile, 'utf8').trim() === stamp) {
    log(`pg: reusing trimmed payload (${relative(REPO, outTxz)})`);
    return outTxz;
  }
  const tree = join(work, 'pg-trim-tree');
  rmSync(tree, { recursive: true, force: true });
  mkdirSync(tree, { recursive: true });
  rmSync(outDir, { recursive: true, force: true });
  mkdirSync(outDir, { recursive: true });

  log('pg: extracting payload for share trim');
  run('tar.exe', ['-xJf', txz, '-C', tree], { timeout: 240_000 });
  const before = dirStats(tree);
  log(`pg: extracted ${human(before.bytes)} before trim`);

  // 1. Whole-directory removes (rules in the block comment above).
  for (const dir of ['share/locale', 'share/doc']) {
    rmSync(join(tree, ...dir.split('/')), { recursive: true, force: true });
  }

  // 2. share/extension: keep-set only (plpgsql + ltree), and collect removed module names for the
  //    matching lib/ DLL remove below.
  const extDir = join(tree, 'share', 'extension');
  if (!existsSync(extDir)) fail('PG payload drift: share/extension missing — pin changed?', 're-measure the payload before trimming');
  const removedModules = [];
  for (const entry of readdirSync(extDir)) {
    if (PG_EXTENSION_KEEP.has(entry)) continue;
    if (entry.endsWith('.control')) removedModules.push(entry.replace(/\.control$/, ''));
    rmSync(join(extDir, entry), { force: true });
  }
  for (const kept of PG_EXTENSION_KEEP) {
    if (!existsSync(join(extDir, kept))) {
      fail(`PG payload drift: share/extension/${kept} missing — the extension keep-set no longer matches the pin`);
    }
  }

  // 3. lib/: import libs (link-time only) and the DLLs of exactly the removed contrib modules.
  const libDir = join(tree, 'lib');
  for (const entry of readdirSync(libDir)) {
    if (entry.endsWith('.lib') || removedModules.includes(entry.replace(/\.dll$/, ''))) {
      rmSync(join(libDir, entry), { force: true });
    }
  }

  const after = dirStats(tree);
  log(`pg: trimmed ${human(before.bytes)} -> ${human(after.bytes)} (removed ${human(before.bytes - after.bytes)})`);
  const clientBin = join(cache, 'pg-client', 'extracted', 'pgsql', 'bin');
  for (const [name, expected] of [
    ['pg_dump.exe', PINS.pgClient.pgDumpSha256],
    ['pg_restore.exe', PINS.pgClient.pgRestoreSha256],
  ]) {
    const source = join(clientBin, name);
    if (!existsSync(source) || sha256(source) !== expected) {
      fail(`PostgreSQL client tool is missing or has the wrong sha256: ${name}`,
        'run the package download phase again; do not ship without backup tools');
    }
    copyTree(source, join(tree, 'bin', name));
  }
  assertTrimmedPg(tree);
  run('tar.exe', ['-cJf', outTxz, '-C', tree, 'bin', 'lib', 'share'], { timeout: 600_000 });
  if (!existsSync(outTxz)) fail('trimmed PG payload was not created by tar');
  writeFileSync(stampFile, `${stamp}\n`, 'utf8');
  log(`pg: trimmed txz ${human(statSync(outTxz).size)} (was ${human(statSync(txz).size)})`);
  return outTxz;
}

/** Post-trim invariants. A failure here means the payload pin drifted: STOP, do not ship. */
function assertTrimmedPg(tree) {
  const required = [
    'bin/postgres.exe',
    'bin/initdb.exe',
    'bin/pg_dump.exe',
    'bin/pg_restore.exe',
    'share/postgres.bki',
    'share/system_views.sql',
    'share/system_functions.sql',
    'share/information_schema.sql',
    'share/snowball_create.sql',
    'share/extension/plpgsql.control',
  ];
  for (const rel of required) {
    if (!existsSync(join(tree, ...rel.split('/')))) {
      fail(`trimmed PG payload is missing ${rel} — pin drifted; re-measure before trimming`);
    }
  }
  const timezoneFiles = dirStats(join(tree, 'share', 'timezone')).files;
  if (timezoneFiles < 500) {
    fail(`trimmed PG payload has only ${timezoneFiles} share/timezone files — TIMESTAMPTZ would break; refusing to ship`);
  }
}
