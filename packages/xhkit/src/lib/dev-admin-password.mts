#!/usr/bin/env node
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { randomBytes } from "node:crypto";
import { dirname, resolve } from "node:path";
import { loadEnvFileChain } from "./env-file.mts";

export const ADMIN_PASSWORD_ENV = "XIHE_DEV_ADMIN_PASSWORD";

export const ADMIN_PASSWORD_FILE = [".local", "dev", "admin-password"];

export const ADMIN_PASSWORD_BYTES = 24;

export function devAdminPasswordFile(projectRoot) {
    return resolve(projectRoot, ...ADMIN_PASSWORD_FILE);
}

function normalize(value) {
    return typeof value === "string" ? value.trim() : "";
}

export function generateDevAdminPassword({ bytes = ADMIN_PASSWORD_BYTES, randomBytesImpl = randomBytes } = {}) {
    return randomBytesImpl(bytes).toString("base64url");
}

export function readDevAdminPasswordFile(file, { readFile = readFileSync } = {}) {
    if (!existsSync(file)) return null;
    return normalize(readFile(file, "utf8")) || null;
}

export function writeDevAdminPasswordFile(
    file,
    password,
    { mkdir = mkdirSync, write = writeFileSync } = {},
) {
    mkdir(dirname(file), { recursive: true, mode: 0o700 });
    write(file, `${password}\n`, { encoding: "utf8", mode: 0o600 });
    return file;
}

export function resolveDevAdminPassword({
    projectRoot,
    env = process.env,
    cwd = projectRoot,
    file,
    generate = generateDevAdminPassword,
    persist = true,
} = {}) {
    const target = file ?? devAdminPasswordFile(projectRoot);

    const explicit = normalize(env?.[ADMIN_PASSWORD_ENV]);
    if (explicit !== "") {
        return { password: explicit, source: "env", length: explicit.length, file: null, persisted: "none" };
    }

    const stored = readDevAdminPasswordFile(target);
    if (stored !== null) {
        return { password: stored, source: "file", length: stored.length, file: target, persisted: "reused" };
    }

    const configured = chainValue(ADMIN_PASSWORD_ENV, cwd);
    if (configured !== "") {
        return {
            password: configured,
            source: "env-file",
            length: configured.length,
            file: null,
            persisted: "none",
        };
    }

    if (!persist) {
        return { password: null, source: "missing", length: 0, file: target, persisted: "none" };
    }

    const password = generate();
    writeDevAdminPasswordFile(target, password);
    return { password, source: "generated", length: password.length, file: target, persisted: "created" };
}

function chainValue(name, cwd) {
    return chainOrigin(name, cwd).value;
}

function chainOrigin(name, cwd) {
    try {
        const fromFiles = {};
        const { origins } = loadEnvFileChain({ env: fromFiles, cwd });
        return { value: normalize(fromFiles[name]), file: origins?.get(name) ?? null };
    } catch {
        return { value: "", file: null };
    }
}

export function describeDevAdminSource({ checkoutRoot, env = process.env, relative = (p) => p } = {}) {
    const target = devAdminPasswordFile(checkoutRoot);
    const hasFile = readDevAdminPasswordFile(target) !== null;
    const resolved = resolveDevAdminPassword({ projectRoot: checkoutRoot, env, persist: false });
    const envOrigin = resolved.source === "env-file" ? chainOrigin(ADMIN_PASSWORD_ENV, checkoutRoot).file : null;
    return {
        user: devAdminEmail(env),
        source: resolved.source,
        envFile: envOrigin === null ? null : relative(envOrigin),
        persistedPath: hasFile ? relative(target) : null,
        hasFile,
        wouldGenerate: resolved.source === "missing",
    };
}

export function devAdminEmail(env = process.env) {
    const value = normalize(env?.XIHE_DEV_ADMIN_EMAIL);
    return value !== "" ? value : "admin@xihe.local";
}

export function assertPasswordString(value, label = "password") {
    if (typeof value !== "string") {
        const got = value === null ? "null" : Array.isArray(value) ? "array" : typeof value;
        throw new TypeError(
            `${label} 必须是 string，收到 ${got}` +
                (got === "object"
                    ? "（常见错因：把 resolveDevAdminPasswordSafe() 的结果对象当密码传出，应取 .password）"
                    : ""),
        );
    }
    if (value.trim() === "") {
        throw new TypeError(`${label} 不能为空串/纯空白（空输入会让 ResetAdmin 走随机生成分支，库与调用方都不知道密码）`);
    }
    if (/\[object .*\]/i.test(value)) {
        throw new TypeError(`${label} 含 "[object …]"：调用方把对象当值传进来了`);
    }
    return value;
}

export function devAdminPasswordFrom(result) {
    if (result == null || result.ok !== true) return null;
    return assertPasswordString(result.password, "resolveDevAdminPasswordSafe().password");
}

export function resolveDevAdminPasswordSafe(options = {}) {
    try {
        return { ok: true, ...resolveDevAdminPassword(options) };
    } catch (error) {
        const code = error?.code ?? "ERROR";
        const message = error?.message ?? String(error);
        return { ok: false, reason: `${code}: ${message}` };
    }
}

export const RESET_ADMIN_WRAPPER = ["packages", "xhkit", "src", "reset-admin.ps1"];

export function resetAdminWrapperPath(projectRoot) {
    return resolve(projectRoot, ...RESET_ADMIN_WRAPPER);
}

function psLiteral(value) {
    return `'${String(value).replace(/'/g, "''")}'`;
}

export const RESET_ADMIN_PASSWORD_ENV = "XIHE_RESET_ADMIN_PASSWORD";

export function buildResetAdminCommand({ wrapperPath, stackId }) {
    const command = `& ${psLiteral(wrapperPath)} -StackId ${psLiteral(stackId)}`;
    return { args: ["-NoProfile", "-Command", command] };
}

export function resetAdminEnv({ env = process.env, password }) {
    const checked = assertPasswordString(password, "resetAdminEnv.password");
    return { ...env, [RESET_ADMIN_PASSWORD_ENV]: checked };
}

export function formatDevAdminPassword(result) {
    const parts = [`source=${result.source}`, "value=not-logged"];
    if (result.file) parts.push(`file=${result.file}`, `persisted=${result.persisted}`);
    return `[dev-stack] dev admin password: ${parts.join(" ")}`;
}

export function formatDevAdminUpsertLine({ outcome, source, persisted, stackId, elapsedMs, exitStatus, errorCode, reason }) {
    const meta = ` source=${source} persisted=${persisted}`;
    if (outcome === 'skipped') {
        if (reason === 'non-windows') {
            return '[dev-stack] dev admin upsert: skipped (packages/xhkit/src/reset-admin.ps1 is Windows-only); run `mise run reset-admin` manually' + meta;
        }
        if (reason === 'no-password') {
            return `[dev-stack] dev admin upsert: skipped (no injected password; see the WARN above)${meta}`;
        }
        return `[dev-stack] dev admin upsert: skipped (stack is not ready)${meta}`;
    }
    if (outcome === 'ok') {
        return `[dev-stack] dev admin upsert: ok stack=${stackId}${meta} (value not logged, ${elapsedMs}ms)`;
    }
    const userMissing = exitStatus === 3;
    return `[dev-stack] dev admin upsert: FAILED${meta} (exit ${exitStatus ?? 'spawn-error'}${errorCode ? `, ${errorCode}` : ''}, ${elapsedMs}ms) — `
        + (userMissing
            ? 'the admin user row does not exist in this database; run `mise run dev:reset` or restart the stack so CP DataSeeder creates it, then re-run `start`.'
            : 'the stack is up, but the injected password may not match this database yet; run `mise run reset-admin` (or re-run `start`) to repair.');
}

function readStdinValue() {
    try {
        const text = readFileSync(0, "utf8");
        return normalize(text);
    } catch {
        return "";
    }
}

function main(argv = process.argv.slice(2)) {
    const checkoutRoot = process.env.XIHE_CHECKOUT_ROOT || process.cwd();
    const arg = argv[0] ?? "";
    if (arg === "--ensure") {
        const resolved = resolveDevAdminPassword({ projectRoot: checkoutRoot, env: process.env });
        if (!resolved.password) {
            process.stderr.write("[dev-admin] 无法解析 dev 管理员密码（生成失败）\n");
            process.exit(1);
        }
        process.stderr.write(`[dev-admin] resolved source=${resolved.source} (not materialized)\n`);
        process.stdout.write(`${resolved.password}\n`);
        process.exit(0);
    }
    if (arg === "--write-stdin") {
        const value = readStdinValue();
        if (value === "") {
            process.stderr.write("[dev-admin] stdin 为空，不写文件\n");
            process.exit(1);
        }
        assertPasswordString(value, "dev-admin --write-stdin");
        const file = writeDevAdminPasswordFile(devAdminPasswordFile(checkoutRoot), value);
        process.stdout.write(`${file}\n`);
        process.exit(0);
    }
    if (arg === "--describe") {
        const described = describeDevAdminSource({ checkoutRoot, env: process.env });
        process.stdout.write(`${JSON.stringify(described, null, 2)}\n`);
        process.exit(0);
    }
    process.stderr.write("usage: node dev-admin-password.mjs --ensure | --write-stdin | --describe\n");
    process.exit(2);
}

function isMainModule() {
    try {
        const self = resolve(decodeURIComponent(new URL(import.meta.url).pathname).replace(/^\/([A-Za-z]:)/, "$1"));
        const invoked = resolve(process.argv[1] ?? "");
        return self.toLowerCase() === invoked.toLowerCase();
    } catch {
        return false;
    }
}

if (isMainModule()) {
    main();
}
