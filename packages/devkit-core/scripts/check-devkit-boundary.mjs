#!/usr/bin/env node
/**
 * DevKit two-layer boundary gate.
 *
 * Four checks in one file, each independently selectable with `--check=<id>`:
 *
 *   no-private-semantics  devkit-core/src must not mention private workflow
 *                         nouns (cards/receipt/evidence/dsd/handoff) or host
 *                         drive paths.
 *   no-reverse-dep        devkit-core/src imports must stay inside the package;
 *                         no `one/`, `internal/A03-xihe`, `A03-xihe/` targets.
 *   no-own-kernel         the private layer must not re-implement kernel
 *                         primitives (argv slicing / spawnSync / execSync).
 *   export-surface-frozen the package export names must match
 *                         scripts/export-surface.sha256.
 *
 * `--root <dir>` points every check at an isolated workspace root that mirrors
 * `A03-xihe/packages/devkit-core` and `internal/A03-xihe/devkit`. The default
 * root is the real workspace, resolved four levels above this script.
 *
 * Exit codes: 0 ok, 1 violation, 2 structural (tree/baseline missing, empty
 * scan set), 4 usage.
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

export const CHECK_IDS = Object.freeze([
    'no-private-semantics',
    'no-reverse-dep',
    'no-own-kernel',
    'export-surface-frozen',
]);

export const EXIT = Object.freeze({ OK: 0, FAIL: 1, STRUCTURAL: 2, USAGE: 4 });

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
export const DEFAULT_ROOT = path.resolve(SCRIPT_DIR, '../../../..');

const SURFACE_BASELINE = path.join('scripts', 'export-surface.sha256');

/**
 * Source discovery extensions.
 *
 * These two checks must see **every** module under src/, not just the files the
 * package `exports` map points at (that map lists entry points only, so an
 * exports-driven scan would silently stop covering internal modules). What we
 * can stop doing is guessing a single extension: `.mjs` and `.mts` are both
 * legal module sources here, and a rename must not shrink the scan set.
 * A scan set that ends up empty is still structural (exit 2), never green.
 */
export const SOURCE_EXTENSIONS = Object.freeze(['.mjs', '.mts']);

/** True for runtime module sources; declaration files (`.d.mts`) are not sources. */
export function isSourceModule(fileName) {
    if (fileName.endsWith('.d.mts')) return false;
    return SOURCE_EXTENSIONS.some((ext) => fileName.endsWith(ext));
}

/* ------------------------------------------------------------------ shared */

export function toPosix(value) {
    return value.replace(/\\/g, '/');
}

export function isWithin(root, target) {
    const r = toPosix(path.resolve(root)).toLowerCase();
    const t = toPosix(path.resolve(target)).toLowerCase();
    return t === r || t.startsWith(r.endsWith('/') ? r : r + '/');
}

export function walkMjs(dir) {
    const out = [];
    if (!fs.existsSync(dir)) return out;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) out.push(...walkMjs(full));
        else if (entry.isFile() && isSourceModule(entry.name)) out.push(full);
    }
    return out.sort();
}

/* --------------------------------------------------- no-private-semantics */

export const PRIVATE_SEMANTIC_RULES = Object.freeze([
    { id: 'internal-ticket-noun', re: /\bcards\b/i },
    { id: 'delivery-artifact-noun', re: /\breceipt\b/i },
    { id: 'archival-noun', re: /\bevidence\b/i },
    { id: 'decision-store-abbreviation', re: /\bdsd\b/i },
    { id: 'session-transfer-noun', re: /\bhandoff\b/i },
    { id: 'absolute-drive-path', re: /[A-Za-z]:[\\/]/ },
]);

export function scanPrivateSemantics(text) {
    const findings = [];
    const lines = text.split(/\r?\n/);
    for (let index = 0; index < lines.length; index += 1) {
        for (const rule of PRIVATE_SEMANTIC_RULES) {
            if (rule.re.test(lines[index])) findings.push({ line: index + 1, rule: rule.id });
        }
    }
    return findings;
}

/* -------------------------------------------------------- no-reverse-dep */

const SPECIFIER_RES = [
    /\bfrom\s*['"]([^'"]+)['"]/g,
    /\bimport\s*\(\s*['"]([^'"]+)['"]\s*\)/g,
    /\bimport\s+['"]([^'"]+)['"]/g,
    /\brequire\s*\(\s*['"]([^'"]+)['"]\s*\)/g,
];

export function extractSpecifiers(text) {
    const found = new Set();
    for (const re of SPECIFIER_RES) {
        re.lastIndex = 0;
        let match;
        while ((match = re.exec(text)) !== null) found.add(match[1]);
    }
    return [...found].sort();
}

export function classifySpecifier(specifier, fileDir, packageRoot) {
    if (/[A-Za-z]:[\\/]/.test(specifier)) return 'absolute-drive-path';
    if (specifier.startsWith('/') || specifier.startsWith('\\')) return 'absolute-path';
    const posed = toPosix(specifier);
    if (
        posed === 'one' ||
        posed.startsWith('one/') ||
        posed.includes('internal/A03-xihe') ||
        posed.includes('A03-xihe/')
    ) {
        return 'crosses-into-private-tree';
    }
    if (specifier.startsWith('.')) {
        const resolved = path.resolve(fileDir, specifier);
        if (!isWithin(packageRoot, resolved)) return 'escapes-package-root';
    }
    return null;
}

/* --------------------------------------------------------- no-own-kernel */

export const KERNEL_MARKERS = Object.freeze([
    { id: 'argv-parsing', re: /process\.argv\.slice\s*\(/ },
    { id: 'spawn-wrapper', re: /\bspawnSync\s*\(/ },
    { id: 'exec-wrapper', re: /\bexecSync\s*\(/ },
]);

export function scanOwnKernel(text) {
    const findings = [];
    const lines = text.split(/\r?\n/);
    for (let index = 0; index < lines.length; index += 1) {
        for (const rule of KERNEL_MARKERS) {
            if (rule.re.test(lines[index])) findings.push({ line: index + 1, rule: rule.id });
        }
    }
    return findings;
}

/* ------------------------------------------------- export-surface-frozen */

export function surfaceEntries(exportKey, mod) {
    return Object.keys(mod)
        .sort()
        .map((name) => `${exportKey}:${name}`);
}

export function hashSurface(entries) {
    return crypto
        .createHash('sha256')
        .update(entries.join('\n') + '\n', 'utf8')
        .digest('hex');
}

export function renderSurfaceBaseline(entries) {
    return [
        `sha256=${hashSurface(entries)}`,
        `count=${entries.length}`,
        ...entries,
        '',
    ].join('\n');
}

export function parseSurfaceBaseline(text) {
    let sha256 = null;
    let count = null;
    const entries = [];
    for (const raw of text.split(/\r?\n/)) {
        const line = raw.trim();
        if (line === '') continue;
        if (line.startsWith('sha256=')) sha256 = line.slice('sha256='.length);
        else if (line.startsWith('count=')) count = Number(line.slice('count='.length));
        else entries.push(line);
    }
    return { sha256, count, entries };
}

/* -------------------------------------------------------------- plumbing */

export function parseArgv(argv) {
    const options = { root: null, checks: null, updateSurface: false, help: false };
    for (let index = 0; index < argv.length; index += 1) {
        const arg = argv[index];
        if (arg === '--help' || arg === '-h') options.help = true;
        else if (arg === '--update-surface') options.updateSurface = true;
        else if (arg === '--root') {
            options.root = argv[index + 1];
            index += 1;
        } else if (arg.startsWith('--root=')) options.root = arg.slice('--root='.length);
        else if (arg === '--check') {
            options.checks = splitChecks(argv[index + 1]);
            index += 1;
        } else if (arg.startsWith('--check=')) options.checks = splitChecks(arg.slice('--check='.length));
        else return { error: `unknown argument: ${arg}` };
    }
    if (options.checks) {
        const unknown = options.checks.filter((id) => !CHECK_IDS.includes(id));
        if (unknown.length > 0) return { error: `unknown check id: ${unknown.join(', ')}` };
    }
    return options;
}

function splitChecks(value) {
    if (!value) return [...CHECK_IDS];
    return value
        .split(',')
        .map((id) => id.trim())
        .filter(Boolean);
}

function usage() {
    return [
        'usage: node scripts/check-devkit-boundary.mjs [--root <workspace>] [--check=<id>[,<id>]] [--update-surface]',
        `checks: ${CHECK_IDS.join(', ')}`,
    ].join('\n');
}

function fail(results, id, code, lines) {
    results.push({ id, code, lines });
}

export async function runChecks(options) {
    const root = path.resolve(options.root ?? DEFAULT_ROOT);
    const packageRoot = path.join(root, 'A03-xihe', 'packages', 'devkit-core');
    const privateRoot = path.join(root, 'internal', 'A03-xihe', 'devkit');
    const checks = options.checks ?? [...CHECK_IDS];
    const results = [];

    if (!fs.existsSync(packageRoot)) {
        fail(results, 'package', EXIT.STRUCTURAL, [
            `E_PACKAGE_MISSING 找不到 ${toPosix(packageRoot)}`,
            '  提示：--root 必须是包含 A03-xihe/packages/devkit-core 的工作区根',
        ]);
        return results;
    }

    const srcRoot = path.join(packageRoot, 'src');
    const srcFiles = walkMjs(srcRoot);

    if (checks.includes('no-private-semantics')) {
        if (srcFiles.length === 0) {
            fail(results, 'no-private-semantics', EXIT.STRUCTURAL, [
                'E_EMPTY_SCAN 扫描集为空（不是“零命中”）',
                `  ${toPosix(srcRoot)}/*.{mjs,mts} = 0`,
            ]);
        } else {
            const lines = [];
            for (const file of srcFiles) {
                const text = fs.readFileSync(file, 'utf8');
                for (const finding of scanPrivateSemantics(text)) {
                    lines.push(
                        `  ${toPosix(path.relative(packageRoot, file))}:${finding.line} ${finding.rule}`,
                    );
                }
            }
            if (lines.length > 0) {
                fail(results, 'no-private-semantics', EXIT.FAIL, [
                    `FAIL scanned=${srcFiles.length} findings=${lines.length}`,
                    ...lines,
                ]);
            } else results.push({ id: 'no-private-semantics', code: 0, lines: [`ok scanned=${srcFiles.length}`] });
        }
    }

    if (checks.includes('no-reverse-dep')) {
        if (srcFiles.length === 0) {
            fail(results, 'no-reverse-dep', EXIT.STRUCTURAL, [
                'E_EMPTY_SCAN 扫描集为空（不是“零命中”）',
                `  ${toPosix(srcRoot)}/*.{mjs,mts} = 0`,
            ]);
        } else {
            const lines = [];
            let imports = 0;
            for (const file of srcFiles) {
                const text = fs.readFileSync(file, 'utf8');
                for (const specifier of extractSpecifiers(text)) {
                    imports += 1;
                    const violation = classifySpecifier(specifier, path.dirname(file), packageRoot);
                    if (violation) {
                        lines.push(
                            `  ${toPosix(path.relative(packageRoot, file))} ${violation} → ${specifier}`,
                        );
                    }
                }
            }
            if (imports === 0) {
                fail(results, 'no-reverse-dep', EXIT.STRUCTURAL, [
                    'E_EMPTY_SCAN 扫到 0 条 import（不是“零违规”）',
                ]);
            } else if (lines.length > 0) {
                fail(results, 'no-reverse-dep', EXIT.FAIL, [
                    `FAIL scanned=${srcFiles.length} imports=${imports} findings=${lines.length}`,
                    ...lines,
                ]);
            } else {
                results.push({
                    id: 'no-reverse-dep',
                    code: 0,
                    lines: [`ok scanned=${srcFiles.length} imports=${imports}`],
                });
            }
        }
    }

    if (checks.includes('no-own-kernel')) {
        if (!fs.existsSync(privateRoot) || !fs.statSync(privateRoot).isDirectory()) {
            fail(results, 'no-own-kernel', EXIT.STRUCTURAL, [
                `E_PRIVATE_LAYER_MISSING 找不到 ${toPosix(privateRoot)}`,
                '  私有层未建立属于结构失败，不是 skip（避免“还没建 ⇒ 自动绿”）',
            ]);
        } else {
            const privateFiles = walkMjs(path.join(privateRoot, 'src'));
            if (privateFiles.length === 0) {
                fail(results, 'no-own-kernel', EXIT.STRUCTURAL, [
                    'E_EMPTY_SCAN 私有层 src 下 0 个 .mjs/.mts（不是“零命中”）',
                    `  ${toPosix(path.join(privateRoot, 'src'))}`,
                ]);
            } else {
                const lines = [];
                for (const file of privateFiles) {
                    const text = fs.readFileSync(file, 'utf8');
                    for (const finding of scanOwnKernel(text)) {
                        lines.push(
                            `  ${toPosix(path.relative(privateRoot, file))}:${finding.line} ${finding.rule}`,
                        );
                    }
                }
                if (lines.length > 0) {
                    fail(results, 'no-own-kernel', EXIT.FAIL, [
                        `FAIL scanned=${privateFiles.length} findings=${lines.length}`,
                        ...lines,
                    ]);
                } else {
                    results.push({
                        id: 'no-own-kernel',
                        code: 0,
                        lines: [`ok scanned=${privateFiles.length}`],
                    });
                }
            }
        }
    }

    if (checks.includes('export-surface-frozen')) {
        const baselinePath = path.join(packageRoot, SURFACE_BASELINE);
        let pkg;
        try {
            pkg = JSON.parse(fs.readFileSync(path.join(packageRoot, 'package.json'), 'utf8'));
        } catch (error) {
            fail(results, 'export-surface-frozen', EXIT.STRUCTURAL, [
                `E_PACKAGE_JSON ${error.message}`,
            ]);
            return results;
        }
        const exportMap = pkg.exports;
        if (!exportMap || typeof exportMap !== 'object' || Array.isArray(exportMap)) {
            fail(results, 'export-surface-frozen', EXIT.STRUCTURAL, [
                'E_EXPORTS_MISSING package.json 没有 exports 映射',
            ]);
            return results;
        }
        const entries = [];
        for (const [key, target] of Object.entries(exportMap)) {
            if (typeof target !== 'string') {
                fail(results, 'export-surface-frozen', EXIT.STRUCTURAL, [
                    `E_EXPORTS_CONDITIONAL ${key} 不是字符串目标，不做隐式判定`,
                ]);
                return results;
            }
            const absolute = path.resolve(packageRoot, target);
            let mod;
            try {
                mod = await import(pathToFileURL(absolute).href);
            } catch (error) {
                fail(results, 'export-surface-frozen', EXIT.STRUCTURAL, [
                    `E_EXPORT_IMPORT ${key} → ${target}: ${error.message}`,
                ]);
                return results;
            }
            entries.push(...surfaceEntries(key, mod));
        }
        entries.sort();
        if (entries.length === 0) {
            fail(results, 'export-surface-frozen', EXIT.STRUCTURAL, [
                'E_EMPTY_SCAN 导出名集合为空（不是“零差异”）',
            ]);
            return results;
        }
        if (options.updateSurface) {
            fs.mkdirSync(path.dirname(baselinePath), { recursive: true });
            fs.writeFileSync(baselinePath, renderSurfaceBaseline(entries), { encoding: 'utf8' });
            results.push({
                id: 'export-surface-frozen',
                code: 0,
                lines: [`updated ${toPosix(SURFACE_BASELINE)} count=${entries.length}`],
            });
            return results;
        }
        if (!fs.existsSync(baselinePath)) {
            fail(results, 'export-surface-frozen', EXIT.STRUCTURAL, [
                `E_SURFACE_BASELINE_MISSING 缺 ${toPosix(SURFACE_BASELINE)}`,
                '  提示：确认改动后跑 --update-surface，并同批改私有层 README',
            ]);
            return results;
        }
        const baseline = parseSurfaceBaseline(fs.readFileSync(baselinePath, 'utf8'));
        const recorded = new Set(baseline.entries);
        const current = new Set(entries);
        const added = entries.filter((name) => !recorded.has(name));
        const removed = baseline.entries.filter((name) => !current.has(name));
        if (added.length === 0 && removed.length === 0) {
            if (baseline.sha256 !== hashSurface(entries)) {
                fail(results, 'export-surface-frozen', EXIT.FAIL, [
                    'FAIL 导出名集合相同但基线哈希不一致（基线被手改？）',
                    `  recorded=${baseline.sha256}`,
                    `  current=${hashSurface(entries)}`,
                ]);
            } else {
                results.push({
                    id: 'export-surface-frozen',
                    code: 0,
                    lines: [`ok entries=${entries.length} sha256=${baseline.sha256.slice(0, 12)}`],
                });
            }
        } else {
            fail(results, 'export-surface-frozen', EXIT.FAIL, [
                `FAIL entries=${entries.length} added=${added.length} removed=${removed.length}`,
                ...added.map((name) => `  + ${name}`),
                ...removed.map((name) => `  - ${name}`),
                '  提示：--update-surface 才重写基线，且必须同批改私有层 README',
            ]);
        }
    }

    return results;
}

export function aggregateExit(results) {
    if (results.some((r) => r.code === EXIT.STRUCTURAL)) return EXIT.STRUCTURAL;
    if (results.some((r) => r.code === EXIT.FAIL)) return EXIT.FAIL;
    if (results.length === 0) return EXIT.USAGE;
    return EXIT.OK;
}

async function main(argv) {
    const options = parseArgv(argv);
    if (options.error) {
        console.error(options.error);
        console.error(usage());
        return EXIT.USAGE;
    }
    if (options.help) {
        console.log(usage());
        return EXIT.OK;
    }
    const results = await runChecks(options);
    for (const result of results) {
        for (const line of result.lines) console.log(`[${result.id}] ${line}`);
    }
    const summary = results.map((r) => `${r.id}=${r.code === 0 ? 'ok' : r.code === 1 ? 'fail' : 'structural'}`);
    console.log(`devkit-boundary: ${summary.join(' ')}`);
    return aggregateExit(results);
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    const code = await main(process.argv.slice(2));
    process.exit(code);
}
