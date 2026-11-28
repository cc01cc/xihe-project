#!/usr/bin/env node
/**
 * check-devkit-adoption.mjs —— 「新脚本必须复用 devkit」的制动器（task-1144 门 1）
 *
 * 为什么存在（[实测] 2026-11-25 task-1144 卡面 F1）：
 *   三个脚本根下 283 个非测试 .mjs 里，236 个自解析 process.argv、215 个直调子进程封装，
 *   而 `import '@xihe/devkit-core'` 全仓 0 命中 —— devkit-core 包建好了没人用，
 *   散装速度没有任何制动器。本门就是那个制动器：只拦新增，不改存量。
 *
 * 判据（三条同时满足才算违规）：
 *   1) 行数 > --max-lines（默认 120）；
 *   2) 源码出现 process.argv（手写参数解析）；
 *   3) 没有 import devkit-core（相对路径 `../packages/devkit-core/...` 或包名任一形态）。
 *
 * 扫描面（默认，可用 --root 覆盖）：
 *   A03-xihe/scripts/**、A03-xihe/packages/ui/scripts/**、internal/A03-xihe/scripts/**
 *   排除 *.test.mjs、任意层级的 lib/ 子目录、packages/devkit-core，
 *   以及 scripts/vendored/**（sync-vendored 生成物，上游才是维护点 —— task-1359）。
 *
 * 存量处置：一次性冻结在 scripts/devkit-adoption-legacy.txt，
 *   每行 `<sha256>  <workspace-relative-path>`，路径相对 one 工作区根（A03-xihe/…、internal/…）。
 *   门只判两类：
 *     A) 新增违规（路径不在 legacy）⇒ exit 1 并逐条点名；
 *     B) legacy 条目已修好（文件不再违规）⇒ WARN「可删除该行」，exit 0。
 *   清单**只减不增**：文件头 `# frozen=<N>` 是上限，条目数 > N ⇒ E_LEGACY_GROWTH exit 1。
 *   legacy 条目路径相同但 sha256 变了 ⇒ 打印 drifted 计数（提示重新冻结），不判红：
 *   本门判的是「新脚本散装」，不是「存量脚本被编辑」。
 *
 * 空集不能当绿：scanned === 0 ⇒ exit 2。
 *   扫描根不存在（独立 clone 没有 internal 面）⇒ 逐条 WARN 并计入 missingRoots 自报，不静默。
 *
 * 用法：
 *   node scripts/check-devkit-adoption.mjs
 *   node scripts/check-devkit-adoption.mjs --json
 *   node scripts/check-devkit-adoption.mjs --freeze --reason "初次冻结存量"
 *   node scripts/check-devkit-adoption.mjs --root <repo-root> [--internal-root <dir>]
 *
 * 退出码：0 通过｜1 新增违规或清单增长｜2 判不了（扫描集为空、legacy 不可读/格式坏、用法错误）
 */
import fs from "node:fs";
import path from "node:path";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";
import { EXIT_CODES, parse, toPosix } from "../packages/devkit-core/src/kernel/index.mts";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const DEFAULT_ROOT = path.resolve(HERE, "..");
const DEFAULT_MAX_LINES = 120;
const SCHEMA = "xh-devkit-adoption/v1";
const LEGACY_HEADER = "# devkit-adoption legacy freeze — <sha256>  <workspace-relative-path>; list only shrinks";

const SKIP_DIRS = new Set([
    "node_modules",
    ".git",
    ".venv",
    "venv",
    "dist",
    "target",
    "__pycache__",
    ".pytest_cache",
    "coverage",
    ".local",
    ".tmp",
    ".cache",
    ".turbo",
    ".staging",
]);

const DEVKIT_IMPORT = /\bfrom\s+["'][^"']*devkit-core[^"']*["']|\brequire\(\s*["'][^"']*devkit-core[^"']*["']/;

/**
 * 结构性排除：`scripts/vendored/**` 不参与「散装脚本」判据（task-1359）。
 *
 * 这些文件是 `sync-vendored` 从 one 侧上游逐字节拷进来的**生成物**（带 sha256 provenance），
 * 维护点是上游脚本 + 同步流程；要求它们 `import devkit-core` 等于要求「生成物与上游分叉」。
 * 若把它们冻进 legacy，冻结清单只会永久变长 —— task-1348 收口时剩下的 20 条 NEW 全落在这里。
 * 排除是**按路径**判的，不按文件名：任何位于 scripts/vendored/ 下的 .mjs 都不计入扫描集。
 */
const VENDORED_PATH = /(^|\/)scripts\/vendored\//;

export function countLines(text) {
    if (text.length === 0) return 0;
    const newlines = (text.match(/\n/g) ?? []).length;
    return text.endsWith("\n") ? newlines : newlines + 1;
}

export function isViolation(text, maxLines = DEFAULT_MAX_LINES) {
    return countLines(text) > maxLines && text.includes("process.argv") && !DEVKIT_IMPORT.test(text);
}

function walkFiles(dir, out) {
    if (!fs.existsSync(dir)) return out;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
            if (!SKIP_DIRS.has(entry.name)) walkFiles(full, out);
            continue;
        }
        if (!entry.name.endsWith(".mjs") || entry.name.endsWith(".test.mjs")) continue;
        out.push(full);
    }
    return out;
}

export function scanRoots(root, internalRoot) {
    return [
        { label: "A03-xihe/scripts", dir: path.join(root, "scripts") },
        { label: "A03-xihe/packages/ui/scripts", dir: path.join(root, "packages", "ui", "scripts") },
        {
            label: "internal/A03-xihe/scripts",
            dir: internalRoot ?? path.resolve(root, "..", "internal", "A03-xihe", "scripts"),
        },
    ];
}

function sha256(buf) {
    return createHash("sha256").update(buf).digest("hex");
}

function readLegacy(file) {
    if (!fs.existsSync(file)) {
        return { ok: false, reason: `legacy 清单不存在：${file}（先 --freeze 生成存量）`, entries: new Map(), frozen: 0 };
    }
    const entries = new Map();
    let frozen = null;
    for (const raw of fs.readFileSync(file, "utf8").split(/\r?\n/)) {
        const line = raw.trim();
        if (line === "") continue;
        const frozenMatch = /^#\s*frozen=(\d+)\s*$/.exec(line);
        if (frozenMatch) {
            frozen = Number(frozenMatch[1]);
            continue;
        }
        if (line.startsWith("#")) continue;
        const match = /^([0-9a-f]{64})\s{1,}(\S.*)$/.exec(line);
        if (!match) return { ok: false, reason: `legacy 行格式坏：${line}`, entries, frozen: 0 };
        entries.set(toPosix(match[2]), match[1]);
    }
    if (frozen === null) return { ok: false, reason: "legacy 清单缺 `# frozen=<N>` 上限行", entries, frozen: 0 };
    return { ok: true, entries, frozen };
}

function collect(root, internalRoot, maxLines) {
    const violations = new Map();
    const missingRoots = [];
    let scanned = 0;
    for (const { label, dir } of scanRoots(root, internalRoot)) {
        if (!fs.existsSync(dir)) {
            missingRoots.push(label);
            continue;
        }
        for (const file of walkFiles(dir, [])) {
            const rel = toPosix(path.relative(path.resolve(root, ".."), file));
            if (/(^|\/)lib\//.test(rel)) continue;
            if (/(^|\/)packages\/devkit-core\//.test(rel)) continue;
            if (VENDORED_PATH.test(rel)) continue;
            const text = fs.readFileSync(file, "utf8");
            scanned += 1;
            if (!isViolation(text, maxLines)) continue;
            violations.set(rel, { sha: sha256(fs.readFileSync(file)), lines: countLines(text) });
        }
    }
    return { violations, scanned, missingRoots };
}

function freeze(file, violations) {
    const lines = [LEGACY_HEADER, `# frozen=${violations.size}`];
    for (const rel of [...violations.keys()].sort()) lines.push(`${violations.get(rel).sha}  ${rel}`);
    fs.writeFileSync(file, `${lines.join("\n")}\n`, "utf8");
    return violations.size;
}

function main(argv) {
    const { values } = parse(argv, {
        strings: ["root", "internal-root", "legacy", "max-lines", "reason"],
        booleans: ["json", "freeze", "help"],
    });
    if (values.help) {
        console.log("node scripts/check-devkit-adoption.mjs [--root <dir>] [--internal-root <dir>] [--json] [--freeze --reason <text>]");
        return EXIT_CODES.OK;
    }
    const root = path.resolve(values.root ?? DEFAULT_ROOT);
    const legacyFile = path.resolve(values.legacy ?? path.join(root, "scripts", "devkit-adoption-legacy.txt"));
    const maxLines = values["max-lines"] === undefined ? DEFAULT_MAX_LINES : Number(values["max-lines"]);
    if (!Number.isFinite(maxLines) || maxLines <= 0) {
        console.error("E_USAGE --max-lines 必须是正整数");
        return EXIT_CODES.USAGE;
    }

    const { violations, scanned, missingRoots } = collect(root, values["internal-root"], maxLines);
    for (const label of missingRoots) console.error(`WARN 扫描根不存在，未纳入本面：${label}`);
    if (scanned === 0) {
        console.error("E_EMPTY_SCAN 一个脚本都没扫到 ⇒ 按判不了处理（exit 2），不当绿");
        return EXIT_CODES.STRUCTURAL;
    }

    if (values.freeze) {
        if (!values.reason) {
            console.error("E_USAGE --freeze 必须配 --reason <文本>");
            return EXIT_CODES.USAGE;
        }
        const written = freeze(legacyFile, violations);
        console.log(`frozen=${written} 写入 ${toPosix(path.relative(path.resolve(root, ".."), legacyFile))}（reason: ${values.reason}）`);
        return EXIT_CODES.OK;
    }

    const legacy = readLegacy(legacyFile);
    if (!legacy.ok) {
        console.error(`E_LEGACY ${legacy.reason}`);
        return EXIT_CODES.STRUCTURAL;
    }
    const fresh = [...violations.entries()].filter(([rel]) => !legacy.entries.has(rel));
    const stale = [...legacy.entries.keys()].filter((rel) => !violations.has(rel));
    const drifted = [...violations.entries()].filter(
        ([rel, info]) => legacy.entries.has(rel) && legacy.entries.get(rel) !== info.sha,
    );

    const report = {
        schema: SCHEMA,
        maxLines,
        scanned,
        flagged: violations.size,
        legacy: legacy.entries.size,
        new: fresh.length,
        stale: stale.length,
        drifted: drifted.length,
        frozen: legacy.frozen,
        missingRoots,
        newItems: fresh.map(([rel, info]) => ({ path: rel, lines: info.lines })),
        staleItems: stale,
    };

    if (values.json) console.log(JSON.stringify(report, null, 2));
    else {
        console.log(`adoption: scanned=${scanned} flagged=${violations.size} legacy=${legacy.entries.size} new=${fresh.length} stale=${stale.length} drifted=${drifted.length} missingRoots=${missingRoots.length}`);
        for (const [rel, info] of fresh) console.log(`  NEW ${rel}  (${info.lines} 行)`);
        for (const rel of stale) console.log(`  STALE ${rel} 已不再违规 ⇒ 删除 legacy 该行`);
        for (const [rel] of drifted) console.log(`  DRIFT ${rel} 内容已变（sha 不再匹配冻结值）⇒ 复核后重新冻结或修复`);
    }

    if (legacy.entries.size > legacy.frozen) {
        console.error(
            `E_LEGACY_GROWTH legacy 条目 ${legacy.entries.size} > frozen=${legacy.frozen}：清单只许收缩，不许把新违规冻进存量`,
        );
        return EXIT_CODES.FAIL;
    }
    if (fresh.length > 0) {
        console.error(`FAIL 新增 ${fresh.length} 个散装脚本（>${maxLines} 行 + process.argv + 不 import devkit-core）`);
        return EXIT_CODES.FAIL;
    }
    if (values.json) console.error(`PASS adoption（存量 ${legacy.entries.size} 条冻结，新增 0）`);
    else console.log(`PASS adoption（存量 ${legacy.entries.size} 条冻结，新增 0）`);
    return EXIT_CODES.OK;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
    process.exit(main(process.argv.slice(2)));
}
