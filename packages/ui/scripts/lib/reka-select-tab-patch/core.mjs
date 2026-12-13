/**
 * reka Select Tab 补丁的退出码/判定常量、dist 与缓存/registry 探针。
 *
 * <p>由 `check-reka-select-tab-patch.mjs` 拆分而来。
 */
import { existsSync, mkdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const EXIT = { OK: 0, CONTRADICT: 1, BAD_INPUT: 2 };

export const HERE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "..");
export const DEFAULT_UI_ROOT = path.resolve(HERE, "..");

export const VERDICT = Object.freeze({
    REQUIRED: "PATCH_REQUIRED",
    OBSOLETE: "PATCH_OBSOLETE",
    EFFECT_INSTALLED: "PATCH_EFFECT_INSTALLED",
    NOT_APPLIED: "PATCH_DECLARED_NOT_APPLIED",
    INCONCLUSIVE_CACHE: "INCONCLUSIVE_CACHE_STALE",
    INCONCLUSIVE_STATE: "INCONCLUSIVE_UNKNOWN_DIST",
});

/** 修复后被上游/我们的 patch 都会写进去的标记：v2 patch 用 tabFocusedOut，v3 上游用 focus-outside。 */
export const FIX_MARKERS = [/tabFocusedOut/, /focus-outside/];

/** v2 / v3 两种落点。上游把 Tab 处理从 SelectContentImpl 搬到了 useSelect（PR #3168）。 */
export const TAB_LANDING_FILES = [
    "Select/SelectContentImpl.js",
    "Select/SelectContentImpl.cjs",
    "Select/useSelect.js",
    "Select/useSelect.cjs",
];

export const KEY_TAB = /(?:event|ev)\.key\s*===\s*(["'])Tab\1/g;

export function lineOf(text, index) {
    let line = 1;
    for (let i = 0; i < index && i < text.length; i++) if (text[i] === "\n") line++;
    return line;
}

/** 从 if 关键字位置找到配对右括号，返回 { condStart, condEnd }（索引均指向括号本身）。 */
export function findIfCondition(text, ifIndex) {
    const head = /^if\s*\(/.exec(text.slice(ifIndex, ifIndex + 16));
    if (!head) return null;
    const open = ifIndex + head[0].length - 1;
    let depth = 0;
    for (let i = open; i < text.length; i++) {
        const ch = text[i];
        if (ch === "(") depth++;
        else if (ch === ")") {
            depth--;
            if (depth === 0) return { condStart: open, condEnd: i };
        }
    }
    return null;
}

/** 取 if 体：花括号块（平衡计数）或单条语句（到分号）。 */
export function ifBody(text, condEnd) {
    let i = condEnd + 1;
    while (i < text.length && /\s/.test(text[i])) i++;
    if (text[i] === "{") {
        let depth = 0;
        for (let j = i; j < text.length; j++) {
            if (text[j] === "{") depth++;
            else if (text[j] === "}") {
                depth--;
                if (depth === 0) return text.slice(i + 1, j);
            }
        }
        return text.slice(i + 1);
    }
    const semi = text.indexOf(";", i);
    return text.slice(i, semi === -1 ? undefined : semi + 1);
}

/**
 * 判定一个 Tab 分支：
 *   ADVANCE = 关层并前移（preventDefault + 关层（onOpenChange / focus-outside）+ focusOut 调用）
 *   SWALLOW = 无条件吞掉（体里只有 event.preventDefault()，没有任何后续）
 *   OTHER   = 别的 Tab 语义（如 FocusScope 的 modal Tab 循环），不计入 Select 判据
 */
export function classifyTabBranch(condText, bodyText) {
    const body = bodyText.replace(/\s+/g, " ").trim();
    if (!/preventDefault/.test(body)) return "OTHER";
    // FocusScope 的 modal Tab 循环也形如「单句 preventDefault」，靠条件区分，不靠文件路径。
    if (/modal/.test(condText)) return "OTHER";
    const closesLayer = /onOpenChange\(/.test(body) || /focus-outside/.test(body);
    const movesFocus = /tabFocusOut\(/.test(body) || /\bfocusOut\(/.test(body);
    if (closesLayer && movesFocus) return "ADVANCE";
    if (/^event\.preventDefault\(\);?$/i.test(body)) return "SWALLOW";
    return "OTHER";
}

/** 扫描一段源码里所有 Tab 分支。 */
export function scanTabBranches(text) {
    const out = [];
    KEY_TAB.lastIndex = 0;
    let match;
    while ((match = KEY_TAB.exec(text)) !== null) {
        const ifIndex = text.lastIndexOf("if", match.index);
        if (ifIndex === -1) continue;
        const cond = findIfCondition(text, ifIndex);
        if (!cond || cond.condEnd < match.index) continue;
        const condText = text.slice(cond.condStart, cond.condEnd + 1);
        const body = ifBody(text, cond.condEnd);
        out.push({
            kind: classifyTabBranch(condText, body),
            line: lineOf(text, ifIndex),
            cond: condText.replace(/\s+/g, " ").trim(),
            body: body.replace(/\s+/g, " ").trim().slice(0, 160),
        });
    }
    return out;
}

/** 对 dist 目录做落点扫描：返回 { files, fixed, swallow, handlers }。 */
export function classifyDist(distDir) {
    const files = [];
    const handlers = [];
    for (const rel of TAB_LANDING_FILES) {
        const abs = path.join(distDir, ...rel.split("/"));
        if (!existsSync(abs)) continue;
        const text = readFileSync(abs, "utf8");
        const found = scanTabBranches(text);
        files.push({ file: rel, bytes: statSync(abs).size, handlers: found.length });
        for (const f of found) handlers.push({ file: rel, ...f });
    }
    const fixed = handlers.filter((h) => h.kind === "ADVANCE").length;
    const swallow = handlers.filter((h) => h.kind === "SWALLOW").length;
    return { files, handlers, fixed, swallow };
}

/** dist 状态 → FIXED / SWALLOW / NO_TAB_HANDLER。 */
export function distState(classified) {
    if (classified.fixed > 0) return "FIXED";
    if (classified.swallow > 0) return "SWALLOW";
    return "NO_TAB_HANDLER";
}

/** 预打包副本状态：missing / fixed / swallow（用修复标记判，因为在 bundle 里做括号解析不可靠）。 */
export function cacheState(cacheFile) {
    if (!existsSync(cacheFile)) return { state: "missing", markers: [] };
    const text = readFileSync(cacheFile, "utf8");
    const markers = FIX_MARKERS.filter((re) => re.test(text)).map(String);
    return {
        state: markers.length > 0 ? "fixed" : "swallow",
        markers,
        bytes: statSync(cacheFile).size,
    };
}

export function readInstalledVersion(pkgRoot) {
    const pj = path.join(pkgRoot, "package.json");
    if (!existsSync(pj)) return null;
    try {
        return JSON.parse(readFileSync(pj, "utf8")).version ?? null;
    } catch {
        return null;
    }
}

/** lock 里 reka-ui 的 patch_hash；workspace yaml 里的 patchedDependencies 声明。 */
export function readPatchWiring(uiRoot) {
    const lock = path.join(uiRoot, "pnpm-lock.yaml");
    const ws = path.join(uiRoot, "pnpm-workspace.yaml");
    const out = {
        lockHash: null,
        lockVersion: null,
        declared: null,
        patchFile: null,
        patchExists: false,
    };
    if (existsSync(lock)) {
        const text = readFileSync(lock, "utf8");
        // 只有 snapshots 的解析行带 patch_hash —— patchedDependencies 段那行「命中也无 hash」，
        // 早先的正则先匹配到它，导致 patch_hash 读成空。锚到「(vue@」解析行。
        const resolved = /reka-ui@([0-9][^\s()]*)(?:\(patch_hash=([0-9a-f]{64})\))?\(vue@/.exec(
            text,
        );
        if (resolved) {
            out.lockVersion = resolved[1];
            out.lockHash = resolved[2] ?? null;
        }
    }
    if (existsSync(ws)) {
        const text = readFileSync(ws, "utf8");
        const m = /reka-ui@([0-9][^:\s]*):\s*([^\s]+)/.exec(text);
        if (m) {
            out.declared = m[1];
            out.patchFile = m[2];
            out.patchExists = existsSync(path.join(uiRoot, m[2]));
        }
    }
    return out;
}

/**
 * 汇总结论。缓存不一致 ⇒ 拒绝给结论（exit 2），宁可红也不给假绿。
 *
 * 本卡最容易被误判的一处：dist 现在是「关层前移」，但这**可能是我们自己的 patch 打上去的**，
 * 与「上游发版了」是两件事。所以离线模式只能判「patch 是否在起作用」= PATCH_EFFECT_INSTALLED，
 * 不许判退役。退役必须拿**同版本上游 tarball** 对照（`--upstream`）：
 *   上游 SWALLOW + 本地 FIXED ⇒ 是 patch 在承担修复 ⇒ PATCH_REQUIRED
 *   上游 FIXED              ⇒ 上游自带 ⇒ PATCH_OBSOLETE <版本>
 *   声明了 patch 却仍是 SWALLOW ⇒ patch 没打上 ⇒ PATCH_DECLARED_NOT_APPLIED
 * @returns {{verdict: string, version: string|null, reason: string}}
 */
export function decide({ dist, cache, version, wiring, upstream }) {
    const state = distState(dist);
    if (state === "NO_TAB_HANDLER") {
        const scanned = dist.files.map((f) => f.file).join(", ") || "无";
        return {
            verdict: VERDICT.INCONCLUSIVE_STATE,
            version,
            reason: `dist 里既没有「吞掉」也没有「关层前移」的 Tab 分支，落点可能再次搬迁（已扫 ${scanned}）`,
        };
    }
    const localInEffect = state === "FIXED" ? "fixed" : "swallow";
    if (cache && cache.state !== "missing" && cache.state !== localInEffect) {
        return {
            verdict: VERDICT.INCONCLUSIVE_CACHE,
            version,
            reason: `dist=${state} 但 .vite 预打包副本=${cache.state}：第二个代码来源与 dist 不一致，行为验证会假绿/假红（E1/E3）`,
        };
    }

    const declared = !!wiring?.declared;
    if (upstream) {
        const upstreamState = upstream.state;
        if (upstreamState === "FIXED" && state === "FIXED") {
            return {
                verdict: VERDICT.OBSOLETE,
                version,
                reason: `上游 ${version} 的 tarball 自带「关层并前移」，patch 可退役`,
            };
        }
        if (upstreamState === "SWALLOW" && state === "FIXED") {
            return {
                verdict: VERDICT.REQUIRED,
                version,
                reason: `上游 ${version} tarball 仍无条件吞 Tab，是本地 patch 在承担修复`,
            };
        }
        if (upstreamState === "SWALLOW" && state === "SWALLOW") {
            return {
                verdict: declared ? VERDICT.NOT_APPLIED : VERDICT.REQUIRED,
                version,
                reason: declared
                    ? "声明了 patch 但 dist 里看不到修复 ⇒ patch 没真正打上（E1/E3 同族）"
                    : "上游仍吞 Tab 且未声明 patch ⇒ 键盘可达性缺口",
            };
        }
        return {
            verdict: VERDICT.INCONCLUSIVE_STATE,
            version,
            reason: `上游=${upstreamState} 与本地=${state} 的组合无法解释`,
        };
    }

    if (state === "SWALLOW") {
        return {
            verdict: declared ? VERDICT.NOT_APPLIED : VERDICT.REQUIRED,
            version,
            reason: declared
                ? "声明了 patch 但 dist 仍是吞掉语义 ⇒ patch 没真正打上（E1/E3 同族）"
                : "dist 仍是「无条件吞掉」，patch 仍在承担键盘可达性",
        };
    }
    return {
        verdict: VERDICT.EFFECT_INSTALLED,
        version,
        reason: "dist 已是「关层并前移」，但离线无法区分「我们 patch 打的」与「上游自带」⇒ 退役需 --upstream 对照",
    };
}

export async function fetchJson(url) {
    const res = await fetch(url, { signal: AbortSignal.timeout(30_000) });
    if (!res.ok) throw new Error(`${url} ⇒ HTTP ${res.status}`);
    return res.json();
}

export function extractTarball(tgz, destDir) {
    const r = spawnSync("tar", ["-xzf", tgz, "-C", destDir], { encoding: "utf8" });
    if (r.status !== 0) {
        throw new Error(`tar 解包失败（status=${r.status}）：${(r.stderr || "").trim()}`);
    }
}

/** 查已发布版本是否已含该修复（退役判据的机器可验形态）。 */
export async function probeRegistry({ tmpDir, prerelease }) {
    const meta = await fetchJson("https://registry.npmjs.org/reka-ui");
    const tags = meta["dist-tags"] ?? {};
    const targets = new Set();
    for (const v of Object.values(tags)) {
        // 退役判据只看「已发布」：带 - 的 prerelease 默认不探、也不参与结论。
        // 早先写成 `&& name !== "alpha"`，等于把 alpha tag 放进了默认清单 ⇒ 与文档口径相反。
        if (!prerelease && /-/.test(v)) continue;
        targets.add(v);
    }
    for (const v of Object.keys(meta.versions ?? {})) if (v === tags.latest) targets.add(v);

    const rows = [];
    rmSync(tmpDir, { recursive: true, force: true });
    let cleaned = false;
    try {
        for (const version of targets) {
            const dir = path.join(tmpDir, version);
            const tgz = path.join(tmpDir, `${version}.tgz`);
            const res = await fetch(meta.versions[version].dist.tarball, {
                signal: AbortSignal.timeout(120_000),
            });
            if (!res.ok) throw new Error(`tarball HTTP ${res.status}`);
            mkdirSync(dir, { recursive: true });
            writeFileSync(tgz, Buffer.from(await res.arrayBuffer()));
            extractTarball(tgz, dir);
            const dist = path.join(dir, "package", "dist");
            const classified = classifyDist(dist);
            rows.push({
                version,
                published: meta.time?.[version] ?? null,
                prerelease: /-/.test(version),
                state: distState(classified),
                handlers: classified.handlers.map((h) => `${h.file}:${h.line} ${h.kind}`),
            });
        }
    } finally {
        rmSync(tmpDir, { recursive: true, force: true });
        cleaned = true;
    }
    const stableFixed = rows.find((r) => !r.prerelease && r.state === "FIXED");
    return { rows, stableFixed: stableFixed?.version ?? null, cleaned };
}

/** 内存夹具自检：脱仓可跑，不依赖 node_modules。 */
