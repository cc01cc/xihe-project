#!/usr/bin/env node

import fs from "node:fs";
import path from "node:path";

function findRepoRoot(startDir) {
    let dir = path.resolve(startDir);
    for (;;) {
        if (fs.existsSync(path.join(dir, ".git"))) return dir;
        const parent = path.dirname(dir);
        if (parent === dir) return null;
        dir = parent;
    }
}

function parseEnvFile(text, lookup, origins, file) {
    const out = new Map();
    for (const rawLine of text.split(/\r?\n/)) {
        const line = rawLine.trim();
        if (!line || line.startsWith("#")) continue;
        const eq = line.indexOf("=");
        if (eq <= 0) continue;
        const key = line.slice(0, eq).trim();
        if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) continue;
        if (lookup.has(key)) continue; // first occurrence wins
        let value = line.slice(eq + 1).trim();
        if (value.length >= 2 && ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'")))) {
            value = value.slice(1, -1);
        }
        out.set(key, value);
        lookup.set(key, value);
        if (origins) origins.set(key, file);
    }
    return out;
}

export function loadEnvFileChain({ env = process.env, cwd = process.cwd() } = {}) {
    const root = findRepoRoot(cwd);
    if (!root) return { count: 0, files: [], origins: new Map() };
    const envName = env.XIHE_ENV || "dev";
    const files = [
        path.join(root, ".env"),
        path.join(root, `.env.${envName}`),
        path.join(root, ".env.local"),
    ];
    const lookup = new Map();
    for (const [k, v] of Object.entries(env)) {
        if (v !== undefined && v !== "") lookup.set(k, v);
    }
    let count = 0;
    const loaded = [];
    const origins = new Map();
    for (const file of files) {
        if (!fs.existsSync(file)) continue;
        loaded.push(file);
        const filled = parseEnvFile(fs.readFileSync(file, "utf8"), lookup, origins, file);
        for (const [k, v] of filled) {
            const current = env[k];
            if (current === undefined || current === "") {
                env[k] = v;
                count += 1;
            }
        }
    }
    return { count, files: loaded, origins };
}

function main() {
    const argIndex = process.argv.indexOf("--print");
    if (argIndex === -1 || !process.argv[argIndex + 1]) {
        process.stderr.write("usage: node env-file.mjs --print KEY\n");
        process.exit(2);
    }
    const key = process.argv[argIndex + 1];
    const bag = {};
    loadEnvFileChain({ env: bag });
    process.stdout.write((bag[key] ?? "") + "\n");
}

function isMainModule() {
    try {
        const self = path.resolve(decodeURIComponent(new URL(import.meta.url).pathname).replace(/^\/([A-Za-z]:)/, "$1"));
        const invoked = path.resolve(process.argv[1] ?? "");
        return self.toLowerCase() === invoked.toLowerCase();
    } catch {
        return false;
    }
}

if (isMainModule()) {
    main();
}
