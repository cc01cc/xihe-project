#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-atom-evaluated.mjs
// sha256: 1edada816e1ca0c953a894e9fa339fb4cb7d8039d2f2e1e9ff0a57bfd2d109da  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * task-968 / D-1940: every declared action atom must have an evaluation site.
 *
 * Context (measured, not inferred):
 *   - Audit of `ToolFaceRegistry`'s action-atom constants found five with zero non-declaration
 *     references before task-966. Four were false positives because they are evaluated through
 *     shapes this gate must accept (face mount / constant reference / bare-string call); the
 *     fifth, `ACTION_CLONE`, had no evaluation site at all and task-966 added one.
 *   - The root cause is the same family as D-1940: something was declared and nobody executed it.
 *     A gate that never runs and an atom that is never evaluated are both "equal to a comment".
 *   - After task-966 the tree is fully green. The value of this gate is regression prevention:
 *     a new atom without an evaluation site (or a removed one) must turn lint red.
 *
 * Criteria (any one of three forms counts as an evaluation site):
 *   1. face mount      — the constant appears as `new Face(<CONST>, …)` or as a value inside
 *                        `EXTRA_ACTION_CLASSES` (for example `List.of(ACTION_WRITE)`).
 *   2. constant ref    — `<CONST>` appears in `packages/control-plane/src/main/**` outside the
 *                        four declaration/translation files (catalog / labels / presets /
 *                        registry); comments and string/char literals are stripped first so a
 *                        Javadoc mention cannot fake an evaluation.
 *   3. bare evaluation — `holdsActionAtom('BARE')` / `holdsActionAtom("BARE")` (the literal may
 *                        be another argument) in the same scan face.
 *
 * The scan face is derived from the source itself: atoms come from the `public static final
 * String ACTION_X = "bare";` declarations in ToolFaceRegistry, files come from a recursive walk
 * of the control-plane main source tree. Nothing is hard-coded to 44 or to an atom-name list.
 *
 * Exemptions (`atom-evaluated-exemptions.json`): only-shrink, and "known with an owner", never
 * "pre-approved". Each entry needs `atom` / `reason` / `ownerCard` / `reviewBy`; an expired
 * reviewBy is red, an entry for an atom that is now evaluated is stale and red, and entries may
 * not exceed the pinned `maxEntries`.
 *
 * Usage:
 *   node internal/A03-xihe/scripts/check-atom-evaluated.mjs
 *   node internal/A03-xihe/scripts/check-atom-evaluated.mjs --root <repoRoot>
 *   node internal/A03-xihe/scripts/check-atom-evaluated.mjs --exemptions <file>
 *   node internal/A03-xihe/scripts/check-atom-evaluated.mjs --selftest
 *
 * Exit: 0 PASS / 1 finding / 2 usage or environment (nothing scanned is not green).
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, '../../../A03-xihe');
const DEFAULT_EXEMPTIONS = path.join(HERE, 'atom-evaluated-exemptions.json');

const MAIN = path.join('packages', 'control-plane', 'src', 'main');
const REGISTRY = path.join(
  'packages',
  'control-plane',
  'src',
  'main',
  'java',
  'com',
  'cc01cc',
  'p',
  'xihe',
  'cp',
  'policy',
  'ToolFaceRegistry.java',
);

/**
 * Files that declare, translate or seed atoms rather than evaluate them. Without this exclusion
 * every atom would pass through its own constant declaration (ToolFaceRegistry) or its label /
 * catalog / preset row.
 */
const DECLARATION_FILES = new Set([
  'ToolFaceRegistry.java', // registry: declarations + the built-in vocabulary set
  'PermissionAtomCatalog.java', // catalog: which atoms exist / are grantable
  'PermissionAtomLabels.java', // labels: zh/en display text
  'SystemGrantPresetCatalog.java', // presets: seeded grant rows
]);

const CONST_RE = /public\s+static\s+final\s+String\s+(ACTION_[A-Z0-9_]+)\s*=\s*"((?:[^"\\]|\\.)*)"\s*;/g;

/**
 * Remove `//` and `/* … *​/` comments while preserving everything else (newlines kept so line
 * numbers stay meaningful). `blankStrings` additionally blanks string / char literal contents,
 * used for identifier scans so a log message or Javadoc text cannot fake a reference.
 */
export function stripJava(text, { blankStrings = false } = {}) {
  let out = '';
  let i = 0;
  const n = text.length;
  const blank = (ch) => (ch === '\n' || ch === '\r' ? ch : ' ');
  while (i < n) {
    const ch = text[i];
    const next = text[i + 1];
    if (ch === '/' && next === '/') {
      while (i < n && text[i] !== '\n') {
        out += blank(text[i]);
        i += 1;
      }
      continue;
    }
    if (ch === '/' && next === '*') {
      out += '  ';
      i += 2;
      while (i < n && !(text[i] === '*' && text[i + 1] === '/')) {
        out += blank(text[i]);
        i += 1;
      }
      if (i < n) {
        out += '  ';
        i += 2;
      }
      continue;
    }
    if (ch === '"' && text.startsWith('"""', i)) {
      out += '"""';
      i += 3;
      while (i < n && !text.startsWith('"""', i)) {
        out += blankStrings ? blank(text[i]) : text[i];
        i += 1;
      }
      if (i < n) {
        out += '"""';
        i += 3;
      }
      continue;
    }
    if (ch === '"' || ch === "'") {
      const quote = ch;
      out += ch;
      i += 1;
      while (i < n) {
        const c = text[i];
        if (c === '\\') {
          out += blankStrings ? blank(c) + blank(text[i + 1] ?? '') : c + (text[i + 1] ?? '');
          i += 2;
          continue;
        }
        out += blankStrings ? blank(c) : c;
        i += 1;
        if (c === quote) break;
      }
      continue;
    }
    out += ch;
    i += 1;
  }
  return out;
}

/** Delete / blank string contents but keep quotes for the identifier scan. */
export function stripToCode(text) {
  return stripJava(text, { blankStrings: true });
}

function walkJavaFiles(dir) {
  const files = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) files.push(...walkJavaFiles(full));
    else if (entry.isFile() && entry.name.endsWith('.java')) files.push(full);
  }
  return files;
}

function escapeRe(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function parseAtoms(registryText) {
  const atoms = [];
  for (const m of registryText.matchAll(CONST_RE)) {
    atoms.push({ constant: m[1], bare: m[2] });
  }
  return atoms;
}

export function hasFaceMount(registryCode, constant) {
  const face = new RegExp(`new\\s+Face\\s*\\(\\s*${escapeRe(constant)}\\b`);
  if (face.test(registryCode)) return true;
  const idx = registryCode.indexOf('EXTRA_ACTION_CLASSES');
  if (idx === -1) return false;
  const eq = registryCode.indexOf('=', idx);
  if (eq === -1) return false;
  const end = registryCode.indexOf(');', eq);
  const region = registryCode.slice(eq, end === -1 ? undefined : end);
  return new RegExp(`\\b${escapeRe(constant)}\\b`).test(region);
}

export function hasConstantRef(codeFiles, constant) {
  const re = new RegExp(`\\b${escapeRe(constant)}\\b`);
  return codeFiles.some((text) => re.test(text));
}

export function hasBareEvaluation(rawFiles, bare) {
  const re = new RegExp(
    `holdsActionAtom\\s*\\(\\s*['"]${escapeRe(bare)}['"]|holdsActionAtom\\s*\\([^)]*['"]${escapeRe(bare)}['"]`,
  );
  return rawFiles.some((text) => re.test(text));
}

function loadExemptions(file) {
  const text = fs.readFileSync(file, 'utf8');
  let data;
  try {
    data = JSON.parse(text);
  } catch (error) {
    throw new Error(`invalid JSON in ${file}: ${error.message}`);
  }
  if (!data || typeof data !== 'object' || !Array.isArray(data.entries)) {
    throw new Error(`${file}: missing "entries" array`);
  }
  const maxEntries = data.maxEntries;
  if (!Number.isInteger(maxEntries) || maxEntries < 0) {
    throw new Error(`${file}: "maxEntries" must be a non-negative integer`);
  }
  return { entries: data.entries, maxEntries };
}

function isValidDate(value) {
  return typeof value === 'string' && /^\d{4}-\d{2}-\d{2}$/.test(value) && !Number.isNaN(Date.parse(value));
}

function todayUtc() {
  return new Date().toISOString().slice(0, 10);
}

/**
 * Pure evaluation over an A03-like root. Returns measurements + findings so both the CLI and the
 * selftest/tests can use the same logic.
 */
export function evaluate({ repoRoot = REPO, exemptions = { entries: [], maxEntries: 0 } } = {}) {
  const registryPath = path.join(repoRoot, REGISTRY);
  if (!fs.existsSync(registryPath)) throw new Error(`missing registry: ${registryPath}`);
  const mainRoot = path.join(repoRoot, MAIN);
  if (!fs.existsSync(mainRoot)) throw new Error(`missing main tree: ${mainRoot}`);

  const registryText = fs.readFileSync(registryPath, 'utf8');
  const atoms = parseAtoms(registryText);
  if (atoms.length === 0) throw new Error(`no action-atom declarations found in ${registryPath}`);

  const javaFiles = walkJavaFiles(mainRoot);
  if (javaFiles.length === 0) throw new Error(`no *.java files under ${mainRoot}`);

  const refCodeFiles = [];
  const rawFiles = [];
  for (const file of javaFiles) {
    if (DECLARATION_FILES.has(path.basename(file))) continue;
    const text = fs.readFileSync(file, 'utf8');
    refCodeFiles.push(stripToCode(text));
    rawFiles.push(stripJava(text));
  }

  const registryCode = stripToCode(registryText);
  const findings = [];
  const evaluated = [];

  for (const atom of atoms) {
    const face = hasFaceMount(registryCode, atom.constant);
    const reference = face ? false : hasConstantRef(refCodeFiles, atom.constant);
    const bare = reference ? false : hasBareEvaluation(rawFiles, atom.bare);
    const forms = { face, reference, bare };
    if (face || reference || bare) {
      evaluated.push(atom.constant);
    } else {
      findings.push({
        code: 'E_ATOM_UNEVALUATED',
        atom: atom.constant,
        bare: atom.bare,
        forms,
        message: 'atom has no evaluation site in any of the three accepted forms',
      });
    }
  }

  const today = todayUtc();
  if (exemptions.entries.length > exemptions.maxEntries) {
    findings.push({
      code: 'E_EXEMPTIONS_GREW',
      declared: exemptions.entries.length,
      maxEntries: exemptions.maxEntries,
      message: 'exemption list grew past maxEntries (only-shrink)',
    });
  }
  const exempted = new Set();
  for (const entry of exemptions.entries) {
    const missing = ['atom', 'reason', 'ownerCard', 'reviewBy'].filter(
      (key) => typeof entry[key] !== 'string' || entry[key].trim() === '',
    );
    if (missing.length > 0) {
      throw new Error(`exemption entry ${entry.atom ?? '<no atom>'} missing: ${missing.join(', ')}`);
    }
    if (!isValidDate(entry.reviewBy)) {
      throw new Error(`exemption entry ${entry.atom}: reviewBy must be YYYY-MM-DD`);
    }
    if (!atoms.some((atom) => atom.constant === entry.atom)) {
      throw new Error(`exemption entry ${entry.atom}: unknown action atom`);
    }
    if (entry.reviewBy < today) {
      findings.push({
        code: 'E_EXEMPTION_EXPIRED',
        atom: entry.atom,
        reviewBy: entry.reviewBy,
        message: 'exemption review date has passed; re-review or remove the entry',
      });
    }
    if (evaluated.includes(entry.atom)) {
      findings.push({
        code: 'E_EXEMPTION_STALE',
        atom: entry.atom,
        message: 'atom now has an evaluation site; delete the exemption (only-shrink)',
      });
    }
    exempted.add(entry.atom);
  }

  // An exemption only masks an atom that is still unevaluated; a stale one is already reported.
  const unevaluated = findings.filter((f) => f.code === 'E_ATOM_UNEVALUATED');
  for (const finding of unevaluated) {
    if (exempted.has(finding.atom)) finding.exempted = true;
  }

  return { atoms, evaluated, findings, scannedFiles: javaFiles.length };
}

function main(argv, { repoRoot = REPO, exemptionsFile = DEFAULT_EXEMPTIONS } = {}) {
  let exemptions;
  try {
    exemptions = loadExemptions(exemptionsFile);
  } catch (error) {
    console.error('E_ENV: ' + error.message);
    return 2;
  }
  let result;
  try {
    result = evaluate({ repoRoot, exemptions });
  } catch (error) {
    console.error('E_ENV: ' + error.message);
    return 2;
  }

  const blocking = result.findings.filter((f) => !f.exempted);
  console.log(
    `atoms=${result.atoms.length} evaluated=${result.evaluated.length} ` +
      `exemptions=${exemptions.entries.length}/${exemptions.maxEntries} ` +
      `scannedFiles=${result.scannedFiles}`,
  );
  if (blocking.length === 0) {
    console.log('atom-evaluated OK');
    return 0;
  }
  for (const finding of blocking) {
    if (finding.code === 'E_ATOM_UNEVALUATED') {
      console.error(
        `${finding.atom} | ${finding.bare} | ` +
          `face=${finding.forms.face ? 'present' : 'absent'} ` +
          `const=${finding.forms.reference ? 'present' : 'absent'} ` +
          `bare=${finding.forms.bare ? 'present' : 'absent'} ` +
          `[${finding.code}] ${finding.message}`,
      );
    } else {
      console.error(`[${finding.code}] ${finding.message}` + (finding.atom ? ` | ${finding.atom}` : ''));
    }
  }
  return 1;
}

function writeFixture(root, files) {
  for (const [rel, text] of Object.entries(files)) {
    const full = path.join(root, rel);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, text, 'utf8');
  }
}

function runSelftest() {
  let failures = 0;
  const check = (ok, label, detail) => {
    console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  [' + detail + ']' : ''));
    if (!ok) failures += 1;
  };

  const registry = [
    'public final class ToolFaceRegistry {',
    '    public static final String ACTION_FACE = "face";',
    '    public static final String ACTION_REF = "ref";',
    '    public static final String ACTION_BARE = "bare";',
    '    public static final String ACTION_NONE = "none";',
    '    public static final String ACTION_EXTRA = "extra";',
    '    private static final Map<String, List<String>> EXTRA_ACTION_CLASSES = Map.of(',
    '            "move_file", List.of(ACTION_EXTRA));',
    '    ToolFaceRegistry() {',
    '        builder.put("x", new Face(ACTION_FACE, ToolShape.STRUCTURED));',
    '    }',
    '}',
  ].join('\n');
  const policyDir = 'packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/policy';
  const baseFiles = {
    [path.join(policyDir, 'ToolFaceRegistry.java')]: registry,
    [path.join(policyDir, 'Users.java')]: [
      'class Users {',
      '    boolean ref(Authority a) { return a.holdsActionAtom(subject, ToolFaceRegistry.ACTION_REF, null); }',
      '    boolean bare(Authority a) { return a.holdsActionAtom(\'bare\'); }',
      '    // ACTION_NONE is mentioned only in a comment and must not count.',
      '    String message = "ACTION_NONE";',
      '}',
    ].join('\n'),
    [path.join(policyDir, 'PermissionAtomLabels.java')]: 'class L { String x = ToolFaceRegistry.ACTION_NONE; }',
  };

  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'atom-evaluated-selftest-'));
  try {
    writeFixture(root, baseFiles);
    const green = evaluate({ repoRoot: root });
    const byAtom = Object.fromEntries(green.findings.map((f) => [f.atom, f.code]));
    check(byAtom.ACTION_FACE === undefined, '形态① face mount 通过');
    check(byAtom.ACTION_REF === undefined, '形态② 常量引用通过');
    check(byAtom.ACTION_BARE === undefined, '形态③ 裸串求值通过');
    check(byAtom.ACTION_EXTRA === undefined, '形态① EXTRA_ACTION_CLASSES 值通过');
    check(byAtom.ACTION_NONE === 'E_ATOM_UNEVALUATED', '三者皆无 ⇒ 红（注释/字符串不算）');
    check(green.atoms.length === 5, '原子清单来自源码，不写死 44', 'atoms=' + green.atoms.length);
    check(green.evaluated.length === 4, '求值计数如实', 'evaluated=' + green.evaluated.length);

    const exemptOk = evaluate({
      repoRoot: root,
      exemptions: {
        maxEntries: 1,
        entries: [{ atom: 'ACTION_NONE', reason: 'selftest', ownerCard: 'task-968', reviewBy: '2099-12-31' }],
      },
    });
    check(
      exemptOk.findings.find((f) => f.atom === 'ACTION_NONE')?.exempted === true,
      '未求值 + 已豁免 ⇒ 不阻断',
    );

    const grew = evaluate({
      repoRoot: root,
      exemptions: {
        maxEntries: 0,
        entries: [{ atom: 'ACTION_NONE', reason: 'selftest', ownerCard: 'task-968', reviewBy: '2099-12-31' }],
      },
    });
    check(grew.findings.some((f) => f.code === 'E_EXEMPTIONS_GREW'), '豁免新增超出 maxEntries ⇒ 红');

    const stale = evaluate({
      repoRoot: root,
      exemptions: {
        maxEntries: 1,
        entries: [{ atom: 'ACTION_REF', reason: 'selftest', ownerCard: 'task-968', reviewBy: '2099-12-31' }],
      },
    });
    check(stale.findings.some((f) => f.code === 'E_EXEMPTION_STALE'), '豁免对应原子已求值 ⇒ 陈旧红');

    const expired = evaluate({
      repoRoot: root,
      exemptions: {
        maxEntries: 1,
        entries: [{ atom: 'ACTION_NONE', reason: 'selftest', ownerCard: 'task-968', reviewBy: '2000-01-01' }],
      },
    });
    check(expired.findings.some((f) => f.code === 'E_EXEMPTION_EXPIRED'), 'reviewBy 过期 ⇒ 红');
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }

  console.log(failures === 0 ? 'selftest: ALL PASS' : 'selftest: ' + failures + ' FAIL');
  return failures === 0 ? 0 : 1;
}

function parseArgs(argv) {
  const options = { repoRoot: REPO, exemptionsFile: DEFAULT_EXEMPTIONS };
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (arg === '--root') options.repoRoot = path.resolve(argv[++i]);
    else if (arg === '--exemptions') options.exemptionsFile = path.resolve(argv[++i]);
    else throw new Error('unknown argument: ' + arg);
  }
  return options;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const argv = process.argv.slice(2);
  if (argv.includes('--selftest')) process.exit(runSelftest());
  let options;
  try {
    options = parseArgs(argv);
  } catch (error) {
    console.error('E_USAGE: ' + error.message);
    process.exit(2);
  }
  process.exit(main(argv, options));
}
