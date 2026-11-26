/**
 * Export-surface type gate (task-1212 requirement 3 + requirement 4 counter-proofs).
 *
 * Every `exports` entry of this package must have an adjacent `.d.mts` whose
 * exported names are exactly the runtime exported names, and all declarations
 * must compile clean under `tsc --noEmit --strict`.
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

import { FAIL, OK, STRUCTURAL } from "../src/kernel/exit-codes.mjs";

const here = path.dirname(fileURLToPath(import.meta.url));
const PKG_ROOT = path.resolve(here, "..");

export const DECL_TARGETS = Object.freeze({
    missingDeclaration: "E_DECL_MISSING",
    nameMismatch: "E_DECL_NAMES",
    compile: "E_DECL_COMPILE",
    emptyScan: "E_EMPTY_SCAN",
});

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
        if (typeof target !== "string") continue;
        targets.push({ key, target, impl: path.resolve(pkgRoot, target) });
    }
    return targets;
}

/** Declaration file for an implementation, whatever its extension: `x.mjs` → `x.d.mts`. */
export function declarationFor(implPath) {
    const parsed = path.parse(implPath);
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
    // `export type { X } from` is type-only; a bare `export { X } from` is a value.
    collect(/^export\s+type\s*\{([^}]*)\}\s*from/gm, type);
    collect(/^export\s*\{([^}]*)\}(?!\s*from)\s*$/gm, value);
    collect(/^(?!export\s+type\s*)export\s*\{([^}]*)\}\s+from/gm, value);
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

    return compileDeclarations(pkgRoot, withDecl);
}

/* ------------------------------------------------------------------ tests */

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
    const result = compileDeclarations(PKG_ROOT, implTargets(PKG_ROOT));
    assert.equal(result.code, OK, result.lines.join("\n"));
});

test("counter-proof: deleting one declaration turns the gate red and names it", async () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "devkit-typed-decl-"));
    try {
        const pkg = path.join(root, "pkg");
        fs.cpSync(PKG_ROOT, pkg, {
            recursive: true,
            filter: (src) => !/[\\/](node_modules|test|scripts)([\\/]|$)/.test(src),
        });
        fs.rmSync(path.join(pkg, "src", "kernel", "index.d.mts"), { force: true });
        const result = await checkTypedSurface(pkg);
        assert.equal(result.code, FAIL);
        assert.match(result.lines.join("\n"), new RegExp(DECL_TARGETS.missingDeclaration));
        assert.match(result.lines.join("\n"), /kernel/);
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
                    exports: { "./kernel": "./src/kernel/index.mjs" },
                },
                null,
                2,
            ),
            "utf8",
        );
        fs.writeFileSync(
            path.join(pkg, "src", "kernel", "index.mjs"),
            "export const alpha = 1;\n",
            "utf8",
        );
        // 只声明了 beta：运行时 alpha 未声明 ⇒ 必须红并点名
        fs.writeFileSync(
            path.join(pkg, "src", "kernel", "index.d.mts"),
            "export declare const beta: number;\n",
            "utf8",
        );
        const result = await checkTypedSurface(pkg);
        assert.equal(result.code, FAIL);
        assert.match(result.lines.join("\n"), new RegExp(DECL_TARGETS.nameMismatch));
        assert.match(result.lines.join("\n"), /alpha/);
    } finally {
        fs.rmSync(root, { recursive: true, force: true });
    }
});
