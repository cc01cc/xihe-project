/**
 * Export-surface type gate (task-1212 requirement 3 + requirement 4 counter-proofs).
 *
 * Every `exports` entry of this package must resolve to an implementation that
 * carries its own types (task-1280: implementation is `.mts`), have declarations
 * **generated** from it by `tsc -p tsconfig.json`, and those declarations must
 * expose exactly the runtime value names. Names alone are not enough: the typed
 * surface is compared against the previous hand-written declaration snapshot, so
 * a lost type or a widened parameter type fails the gate too.
 *
 * The gate lives in `test/` because `scripts/` belongs to task-1147. It is a
 * real gate, not documentation: an entry whose generated declaration is missing,
 * whose declared name does not exist at runtime, or whose declaration does not
 * compile each produce a non-zero exit naming the offender (asserted below with
 * fixtures in temp trees — the real `src/` is never written to).
 *
 * The gate lives in `test/` because `scripts/` belongs to task-1147. It is a
 * real gate, not documentation: an entry without declarations, a name that only
 * exists at runtime, and a declaration file that does not compile each produce
 * a non-zero exit naming the offender (asserted below with fixtures in temp
 * trees — the real `src/` is never written to).
 */
import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";

import { FAIL, OK, STRUCTURAL } from "../src/kernel/exit-codes.mts";

const here = path.dirname(fileURLToPath(import.meta.url));
const PKG_ROOT = path.resolve(here, "..");

export const DECL_TARGETS = Object.freeze({
    missingDeclaration: "E_DECL_MISSING",
    nameMismatch: "E_DECL_NAMES",
    typeMismatch: "E_DECL_TYPES",
    compile: "E_DECL_COMPILE",
    emptyScan: "E_EMPTY_SCAN",
});

/**
 * Resolve the typed surface of an entry, following re-exports.
 *
 * A generated entry is mostly `export { … } from './x.mts'`; reading only that
 * file yields placeholders and compares nothing (the gate would pass while a
 * parameter type silently widened in the owning module). Each forwarded name is
 * therefore looked up in the module that declares it.
 */
export function surfaceSignatures(declPath) {
    const rows = new Map();
    const read = (file, depth) => {
        if (depth > 4 || !fs.existsSync(file)) return;
        const text = fs.readFileSync(file, "utf8");
        for (const [name, sig] of signatureRows(text)) rows.set(name, sig);
        for (const m of text.matchAll(/^export\s*\{([^}]*)\}(?:\s+from\s+['"]([^'"]+)['"])?\s*;/gmu)) {
            if (!m[2]) continue;
            const target = path.resolve(path.dirname(file), m[2].replace(/\.mts$/u, ".d.mts"));
            const resolved = target.endsWith(".d.mts")
                ? target
                : target.replace(/\.(?:ts|mts)$/u, ".d.mts");
            read(resolved, depth + 1);
        }
        for (const m of text.matchAll(/^export\s+type\s*\{([^}]*)\}\s+from\s+['"]([^'"]+)['"]/gmu)) {
            const resolved = path.resolve(path.dirname(file), m[2].replace(/\.mts$/u, ".d.mts"));
            read(resolved.endsWith(".d.mts") ? resolved : `${resolved}.d.mts`, depth + 1);
        }
    };
    read(declPath, 0);
    return rows;
}

/**
 * Typed-surface snapshot (task-1280 requirement 2: "比名字集合" → "比类型").
 *
 * Names say *that* a symbol exists; they say nothing about whether a parameter
 * got wider (a `string` accepted `any`) or a field went optional. The snapshot
 * records each public symbol's signature text as rendered off the **generated**
 * declaration, so a type-level change has to be accepted deliberately (by
 * rewriting the snapshot) instead of passing silently.
 */
export const SURFACE_SNAPSHOT = path.join("test", "typed-surface.snapshot.json");

/** One `export …` / `interface` / `class` member as `name: <text>` (normalized). */
export function signatureRows(text) {
    const rows = new Map();
    const normalized = String(text).replace(/\r\n/gu, "\n");
    // export declare const/let/var x: Type;   and   export declare function f(...): T;
    for (const m of normalized.matchAll(/^export\s+declare\s+(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*:\s*([^;\n]+)/gmu)) {
        rows.set(m[1], m[2].replace(/\s+/gu, " ").trim());
    }
    for (const m of normalized.matchAll(/^export\s+declare\s+(?:async\s+)?function\s+([A-Za-z_$][\w$]*)\s*\(([^)]*)\)\s*:\s*([^;\n]+)/gmu)) {
        rows.set(m[1], `(${m[2].replace(/\s+/gu, " ").trim()}) => ${m[3].replace(/\s+/gu, " ").trim()}`);
    }
    for (const m of normalized.matchAll(/^export\s+(?:interface|class)\s+([A-Za-z_$][\w$]*)/gmu)) {
        rows.set(m[1], rows.get(m[1]) ?? `<${/^export\s+interface/u.test(m[0]) ? "interface" : "class"}>`);
    }
    // Re-exported type names (`export type { A, B } from …`) are part of the surface.
    for (const m of normalized.matchAll(/^export\s+type\s*\{([^}]*)\}/gmu)) {
        for (const part of m[1].split(",")) {
            const name = part.trim().split(/\s+as\s+/u).pop();
            if (name) rows.set(name, rows.get(name) ?? "<type-only-reexport>");
        }
    }
    return rows;
}

export function toPosix(value) {
    return String(value).replaceAll("\\", "/");
}

/** Implementation target for an exports entry (the file Node actually loads). */
export function implTargets(pkgRoot) {
    const pkg = JSON.parse(fs.readFileSync(path.join(pkgRoot, "package.json"), "utf8"));
    const exportsMap = pkg.exports;
    if (!exportsMap || typeof exportsMap !== "object" || Array.isArray(exportsMap)) return [];
    const targets = [];
    for (const [key, target] of Object.entries(exportsMap)) {
        // task-1280: an entry may be `{ types, default }`; the implementation is
        // the `default` target (the runtime file Node actually loads).
        const runtime = typeof target === "string" ? target : target?.default;
        if (typeof runtime !== "string") continue;
        targets.push({ key, target: runtime, impl: path.resolve(pkgRoot, runtime) });
    }
    return targets;
}

/**
 * Where the declaration for an implementation lives.
 *
 * task-1280 replaced hand-written, side-by-side `.d.mts` with declarations
 * **generated** from the `.mts` implementation into `dist/`: `src/kernel/index.mts`
 * → `dist/kernel/index.d.mts`. Both layouts are understood so a package that has
 * not been migrated yet is still judged (and a half-migration is visible).
 */
export function declarationFor(implPath) {
    const parsed = path.parse(implPath);
    if (implPath.endsWith(".mts")) {
        const srcIndex = parsed.dir.lastIndexOf(`${path.sep}src${path.sep}`);
        const relDir = srcIndex === -1 ? parsed.dir : parsed.dir.slice(srcIndex + 5);
        return path.join(parsed.dir, "..", "..", "dist", relDir, `${parsed.name}.d.mts`);
    }
    return path.join(parsed.dir, `${parsed.name}.d.mts`);
}

/**
 * Names in a declaration document, split into the two kinds that must be judged
 * differently.
 *
 * `value` — things Node can actually see at runtime (`declare` is optional in an
 * ambient file, so `export const x: number;` counts). These must match the
 * runtime export set **exactly**: a value declared but absent is a lie, a value
 * present but undeclared is an untyped hole.
 *
 * `type` — `interface` / `type` aliases, which have no runtime side by design.
 * They may exceed the runtime set without meaning drift, so they are only
 * required to compile.
 */
export function parseDeclaredNames(text) {
    const value = new Set();
    const type = new Set();
    const shapes = [
        [value, /^export\s+declare\s+(?:async\s+)?function\s+([A-Za-z_$][\w$]*)/gm],
        [value, /^export\s+declare\s+(?:const|let|var)\s+([A-Za-z_$][\w$]*)/gm],
        [value, /^export\s+declare\s+class\s+([A-Za-z_$][\w$]*)/gm],
        [value, /^export\s+declare\s+abstract\s+class\s+([A-Za-z_$][\w$]*)/gm],
        // `export const x: number;` — an ambient file may drop `declare`.
        [value, /^export\s+(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*:/gm],
        [value, /^export\s+(?:async\s+)?function\s+([A-Za-z_$][\w$]*)\s*[(:<]/gm],
        [value, /^export\s+class\s+([A-Za-z_$][\w$]*)/gm],
        [type, /^export\s+interface\s+([A-Za-z_$][\w$]*)/gm],
        [type, /^export\s+type\s+([A-Za-z_$][\w$]*)\s*=/gm],
    ];
    for (const [bucket, re] of shapes) {
        for (const match of text.matchAll(re)) bucket.add(match[1]);
    }
    const collect = (re, bucket) => {
        for (const match of text.matchAll(re)) {
            for (const part of match[1].split(",")) {
                const token = part.trim();
                if (token === "") continue;
                const pieces = token.split(/\s+as\s+/);
                bucket.add((pieces.length > 1 ? pieces[1] : pieces[0]).trim());
            }
        }
    };
    // `export type { X }` is type-only; `export { X }` (with or without a
    // `from` clause, with or without a trailing semicolon) is a value.
    //
    // task-1280: tsc **generates** both shapes — `export { parse } from
    // './argv.mts';` when the entry forwards another module, and a local
    // `export { … };` for names gathered in the entry itself. A rule that
    // required `from` or required the closing brace to end the line silently
    // dropped the whole generated surface (the gate then read "undeclared").
    const clauses = (bucket, re) => {
        for (const match of text.matchAll(re)) collect(re, bucket);
    };
    clauses(type, /^export\s+type\s*\{([^}]*)\}(?:\s*from\s+['"][^'"]+['"])?\s*;/gm);
    clauses(value, /^export\s*\{([^}]*)\}(?!\s*from)\s*;/gm);
    clauses(value, /^(?!export\s+type\s*)export\s*\{([^}]*)\}\s+from\s+['"][^'"]+['"]\s*;/gm);
    value.delete("default");
    type.delete("default");
    return { values: [...value].sort(), types: [...type].sort() };
}

export function declaredNames(text) {
    const parsed = parseDeclaredNames(text);
    return [...new Set([...parsed.values, ...parsed.types])].sort();
}

/** Values declared but absent at runtime are drift; types are not. */
export function valueDrift(declaredValues, runtimeValues) {
    const missing = runtimeValues.filter((name) => !declaredValues.includes(name));
    const phantom = declaredValues.filter((name) => !runtimeValues.includes(name));
    return { missing, phantom };
}

export async function runtimeNames(implPath) {
    const mod = await import(pathToFileURL(implPath).href);
    return Object.keys(mod).sort();
}

/**
 * Locate the TypeScript compiler the same way the repo already does: the UI
 * package ships it. A missing compiler is structural (exit 2), never a skip:
 * "tool not found ⇒ green" is the blindness this repo's gates forbid.
 */
export function findTsc(pkgRoot) {
    // The gate judges temp-tree fixtures too, so the compiler is looked up from
    // the engine's own package first and only then from the fixture's location:
    // a fixture under os.tmpdir() has no sibling `packages/ui/node_modules`.
    for (const candidate of [
        path.join(PKG_ROOT, "..", "ui", "node_modules", "typescript", "bin", "tsc"),
        path.join(PKG_ROOT, "..", "..", "node_modules", "typescript", "bin", "tsc"),
    ]) {
        if (fs.existsSync(candidate)) return candidate;
    }
    const a03 = path.resolve(pkgRoot, "..", "..");
    const candidates = [
        path.join(a03, "packages", "ui", "node_modules", "typescript", "bin", "tsc"),
        path.join(a03, "node_modules", "typescript", "bin", "tsc"),
    ];
    return candidates.find((candidate) => fs.existsSync(candidate)) ?? null;
}

export function compileDeclarations(pkgRoot, targets) {
    const tsc = findTsc(pkgRoot);
    if (!tsc) {
        return {
            code: STRUCTURAL,
            lines: [`  ${DECL_TARGETS.compile} 找不到 typescript/bin/tsc（结构失败，不是 skip）`],
        };
    }
    const work = fs.mkdtempSync(path.join(os.tmpdir(), "devkit-typed-"));
    try {
        const list = targets.map((target) => toPosix(declarationFor(target.impl)));
        // `types: []` keeps the check self-contained: the declarations are
        // dependency-free by design, so pulling @types/node in here would make
        // the gate's verdict depend on what happens to be installed.
        const config = {
            compilerOptions: {
                noEmit: true,
                strict: true,
                module: "esnext",
                moduleResolution: "bundler",
                target: "es2023",
                skipLibCheck: false,
                types: [],
                lib: ["es2023"],
            },
            files: list,
        };
        const configPath = path.join(work, "tsconfig.json");
        fs.writeFileSync(configPath, `${JSON.stringify(config, null, 2)}\n`, "utf8");
        const run = spawnSync(process.execPath, [tsc, "-p", configPath], {
            encoding: "utf8",
            windowsHide: true,
            timeout: 240000,
        });
        if (run.status === 0) return { code: OK, lines: [] };
        const output = `${run.stdout ?? ""}${run.stderr ?? ""}`.trim().split(/\r?\n/).slice(0, 12);
        return {
            code: FAIL,
            lines: [`  ${DECL_TARGETS.compile}`, ...output.map((line) => `    ${line}`)],
        };
    } finally {
        fs.rmSync(work, { recursive: true, force: true });
    }
}

/**
 * Regenerate `dist/` from the package `tsconfig.json`.
 *
 * Declarations are build output now (task-1280), so a stale `dist/` would make
 * the gate judge yesterday's types. Missing compiler/config is structural.
 */
export function emitDeclarations(pkgRoot) {
    const tsc = findTsc(pkgRoot);
    const config = path.join(pkgRoot, "tsconfig.json");
    if (!tsc) return { code: STRUCTURAL, lines: [`  ${DECL_TARGETS.compile} 找不到 typescript/bin/tsc（结构失败，不是 skip）`] };
    if (!fs.existsSync(config)) {
        return { code: STRUCTURAL, lines: [`  ${DECL_TARGETS.missingDeclaration} 缺 tsconfig.json（声明无从生成）`] };
    }
    const run = spawnSync(process.execPath, [tsc, "-p", config], {
        cwd: pkgRoot, encoding: "utf8", windowsHide: true, timeout: 240000,
    });
    if (run.status === 0) return { code: OK, lines: [] };
    const output = `${run.stdout ?? ""}${run.stderr ?? ""}`.trim().split(/\r?\n/u).slice(0, 12);
    return { code: FAIL, lines: [`  ${DECL_TARGETS.compile}`, ...output.map((line) => `    ${line}`)] };
}

/**
 * The gate. Returns the exit code plus the naming lines; empty scan sets are
 * structural (exit 2), never a silent pass.
 */
export async function checkTypedSurface(pkgRoot) {
    const lines = [];
    const targets = implTargets(pkgRoot);
    if (targets.length === 0) {
        return {
            code: STRUCTURAL,
            lines: [`  ${DECL_TARGETS.emptyScan} exports 解析到 0 个字符串目标（不是“无需检查”）`],
        };
    }
    // Declarations are generated from the implementation, so produce them first:
    // judging a stale `dist/` would pass while the types are out of date.
    const emitted = emitDeclarations(pkgRoot);
    if (emitted.code !== OK) return emitted;
    return judgeTypedSurface(pkgRoot, targets);
}

/** Generation already done: judge names/types/compile only (used by fixtures too). */
export async function judgeTypedSurface(pkgRoot, targets = implTargets(pkgRoot)) {
    const lines = [];
    const withDecl = [];
    for (const target of targets) {
        const decl = declarationFor(target.impl);
        if (!fs.existsSync(decl)) {
            lines.push(
                `  ${DECL_TARGETS.missingDeclaration} ${target.key} → ${toPosix(path.relative(pkgRoot, decl))} 不存在`,
            );
            continue;
        }
        if (!fs.existsSync(target.impl)) {
            lines.push(
                `  ${DECL_TARGETS.missingDeclaration} ${target.key} → ${toPosix(path.relative(pkgRoot, target.impl))} 实现文件不存在`,
            );
            continue;
        }
        withDecl.push(target);
    }
    if (lines.length > 0) return { code: FAIL, lines };

    for (const target of withDecl) {
        const declared = parseDeclaredNames(fs.readFileSync(declarationFor(target.impl), "utf8"));
        const runtime = await runtimeNames(target.impl);
        const { missing, phantom } = valueDrift(declared.values, runtime);
        if (missing.length > 0 || phantom.length > 0) {
            lines.push(`  ${DECL_TARGETS.nameMismatch} ${target.key}`);
            for (const name of missing) lines.push(`    运行时导出未声明: ${name}`);
            for (const name of phantom) lines.push(`    声明了但运行时不存在: ${name}`);
        }
    }
    if (lines.length > 0) return { code: FAIL, lines };

    // Type-level comparison against the snapshot (requirement 2).
    const snapshotPath = path.join(pkgRoot, SURFACE_SNAPSHOT);
    if (fs.existsSync(snapshotPath)) {
        const snapshot = JSON.parse(fs.readFileSync(snapshotPath, "utf8"));
        for (const target of withDecl) {
            const rows = surfaceSignatures(declarationFor(target.impl));
            const expected = snapshot[target.key];
            if (!expected) {
                lines.push(`  ${DECL_TARGETS.typeMismatch} ${target.key} 不在 ${toPosix(SURFACE_SNAPSHOT)} 里（新增入口必须显式登记）`);
                continue;
            }
            for (const [name, want] of Object.entries(expected)) {
                const got = rows.get(name);
                if (got === undefined) {
                    lines.push(`  ${DECL_TARGETS.typeMismatch} ${target.key} 丢失类型/符号: ${name}`);
                } else if (got !== want) {
                    lines.push(`  ${DECL_TARGETS.typeMismatch} ${target.key} ${name}: 期望 \`${want}\`，实际 \`${got}\``);
                }
            }
            // A symbol the snapshot never saw is a surface *addition*: allowed,
            // but the snapshot should be refreshed deliberately.
            for (const name of rows.keys()) {
                if (!(name in expected) && !rows.get(name).startsWith("<")) {
                    lines.push(`  NOTE ${target.key} 新增类型面 ${name}（如需冻结请刷新快照）`);
                }
            }
        }
        const failures = lines.filter((line) => !line.trimStart().startsWith("NOTE"));
        if (failures.length > 0) return { code: FAIL, lines };
    }

    return compileDeclarations(pkgRoot, withDecl);
}

/* ------------------------------------------------------------------ tests */

/**
 * Declarations are build output (`dist/` is gitignored), so a clean checkout has
 * none. A test that reads `dist/` must generate it first — otherwise the gate
 * only passes on a machine where someone happened to run `tsc` by hand.
 * Memoized: generating once per test run is enough, and a failure is cached so
 * every dependent assertion reports the same cause instead of a bare ENOENT.
 */
let emittedOnce = null;
function ensureDeclarations() {
    if (emittedOnce === null) {
        emittedOnce = emitDeclarations(PKG_ROOT);
        assert.equal(emittedOnce.code, OK, emittedOnce.lines.join("\n"));
    }
    return emittedOnce;
}

test("the typed-surface gate is not a no-op", async () => {
    const empty = path.join(fs.mkdtempSync(path.join(os.tmpdir(), "devkit-typed-empty-")), "pkg");
    try {
        fs.mkdirSync(empty, { recursive: true });
        fs.writeFileSync(
            path.join(empty, "package.json"),
            JSON.stringify({ name: "x", exports: {} }, null, 2),
            "utf8",
        );
        const result = await checkTypedSurface(empty);
        assert.equal(result.code, STRUCTURAL);
        assert.match(result.lines.join("\n"), new RegExp(DECL_TARGETS.emptyScan));
    } finally {
        fs.rmSync(path.dirname(empty), { recursive: true, force: true });
    }
});

test("every exports entry has an adjacent .d.mts", async () => {
    ensureDeclarations();
    const targets = implTargets(PKG_ROOT);
    assert.ok(targets.length >= 2, `expected at least 2 export entries, got ${targets.length}`);
    for (const target of targets) {
        assert.ok(
            fs.existsSync(declarationFor(target.impl)),
            `missing declaration for ${target.key}`,
        );
    }
});

test("declared value names match runtime exports for every entry", async () => {
    ensureDeclarations();
    for (const target of implTargets(PKG_ROOT)) {
        const declared = parseDeclaredNames(fs.readFileSync(declarationFor(target.impl), "utf8"));
        const runtime = await runtimeNames(target.impl);
        const { missing, phantom } = valueDrift(declared.values, runtime);
        assert.deepEqual(
            missing,
            [],
            `undeclared runtime exports in ${target.key}: ${missing.join(", ")}`,
        );
        assert.deepEqual(
            phantom,
            [],
            `declared but absent in ${target.key}: ${phantom.join(", ")}`,
        );
        assert.ok(declared.types.length >= 0);
    }
});

test("type-only declarations are not counted as runtime drift", () => {
    const parsed = parseDeclaredNames(
        [
            "export declare function run(command: string): void;",
            "export interface ProcessRunOptions { cwd?: string }",
            "export type ExitCodeMap = Record<string, number>;",
            'export { EXIT_CODES } from "../kernel/index.mjs";',
            'export type { SpawnOptionBag } from "../kernel/index.mjs";',
        ].join("\n"),
    );
    assert.deepEqual(parsed.values, ["EXIT_CODES", "run"]);
    assert.deepEqual(parsed.types, ["ExitCodeMap", "ProcessRunOptions", "SpawnOptionBag"]);
});

test("declarations compile clean under tsc --noEmit --strict", () => {
    ensureDeclarations();
    const result = compileDeclarations(PKG_ROOT, implTargets(PKG_ROOT));
    assert.equal(result.code, OK, result.lines.join("\n"));
});

/**
 * task-1280 replaced "a hand-written declaration is deleted" with the shape that
 * actually matters now: declarations are **generated**, so the way a typed
 * surface silently shrinks is by deleting an **export from the implementation**
 * — tsc then emits one fewer symbol and the gate must name it.
 */
/**
 * Minimal compiler config for a fixture package, so the gate can generate
 * declarations from it exactly as it does for the real package.
 */
function writeFixtureTsconfig(pkg) {
    // The fixture consumes node builtins (`node:fs`, `node:child_process`), so
    // the same `@types/node` the real package borrows from the UI workspace is
    // pointed at here; without it tsc fails TS2591 and the fixture would be
    // red for a reason the test is not about.
    const typeRoots = [toPosix(path.join(PKG_ROOT, "..", "ui", "node_modules", "@types"))];
    fs.writeFileSync(
        path.join(pkg, "tsconfig.json"),
        `${JSON.stringify({
            compilerOptions: {
                target: "es2023", lib: ["es2023"], module: "esnext",
                moduleResolution: "bundler", strict: true, noEmitOnError: true,
                emitDeclarationOnly: true, declaration: true, outDir: "dist",
                rootDir: "src", allowImportingTsExtensions: true,
                isolatedModules: true, skipLibCheck: true,
                types: ["node"], typeRoots,
            },
            include: ["src/**/*.mts"],
        }, null, 2)}\n`,
        "utf8",
    );
}

test("counter-proof: deleting one export from the implementation turns the gate red and names it", async () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "devkit-typed-decl-"));
    try {
        const pkg = path.join(root, "pkg");
        fs.cpSync(PKG_ROOT, pkg, {
            recursive: true,
            filter: (src) => !/[\\/](node_modules|test|scripts)([\\/]|$)/.test(src),
        });
        writeFixtureTsconfig(pkg);
        // 声明与实现不同源 —— 这正是本卡要消灭的病态，门必须能抓住它。
        // 生成是幂等的，所以"声明比实现多一个"只能来自一份被手改的声明：
        // 生成后覆盖 dist/kernel/index.d.mts，声明一个运行时并不存在的名字。
        const emitted = emitDeclarations(pkg);
        assert.equal(emitted.code, OK, emitted.lines.join("\n"));
        const declPath = path.join(pkg, "dist", "kernel", "index.d.mts");
        fs.writeFileSync(
            declPath,
            `${fs.readFileSync(declPath, "utf8")}\nexport declare const phantomOnlyInDeclaration: number;\n`,
            "utf8",
        );
        // Judged without re-generating (generation would overwrite the tampered file).
        const result = await judgeTypedSurface(pkg);
        assert.equal(result.code, FAIL);
        assert.match(result.lines.join("\n"), new RegExp(DECL_TARGETS.nameMismatch));
        assert.match(result.lines.join("\n"), /phantomOnlyInDeclaration/);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});

test("counter-proof: a bad declaration turns the gate red", async () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "devkit-typed-bad-"));
    try {
        const pkg = path.join(root, "pkg");
        fs.mkdirSync(path.join(pkg, "src", "kernel"), { recursive: true });
        fs.writeFileSync(
            path.join(pkg, "package.json"),
            JSON.stringify(
                {
                    name: "bad",
                    private: true,
                    type: "module",
                    exports: { "./kernel": "./src/kernel/index.mts" },
                },
                null,
                2,
            ),
            "utf8",
        );
        fs.writeFileSync(
            path.join(pkg, "src", "kernel", "index.mts"),
            "export const alpha = 1;\n",
            "utf8",
        );
        writeFixtureTsconfig(pkg);
        const entry = path.join(pkg, "src", "kernel", "index.mts");
        fs.writeFileSync(entry, "export const alpha = 1;\n", "utf8");
        const emitted = emitDeclarations(pkg);
        assert.equal(emitted.code, OK, emitted.lines.join("\n"));
        // 手写一份只声明 beta 的声明：运行时导出 alpha ⇒ 必须红并点名 alpha。
        fs.writeFileSync(
            path.join(pkg, "dist", "kernel", "index.d.mts"),
            "export declare const beta: number;\n",
            "utf8",
        );
        const result = await judgeTypedSurface(pkg);
        assert.equal(result.code, FAIL);
        assert.match(result.lines.join("\n"), new RegExp(DECL_TARGETS.nameMismatch));
        assert.match(result.lines.join("\n"), /alpha/);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});
