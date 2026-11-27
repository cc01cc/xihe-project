#!/usr/bin/env node
// vendored: internal/A03-xihe/scripts/check-deps-cooldown.mjs
// copied-by: task-1333 (standalone wiring; body unchanged, no --root override)
// why: A03 单 clone 下 ../internal 不存在，mise/registry 改指本副本
/**
 * task-1344 · 供应链冷却期检查门（pnpm / uv / cargo / maven 统一 48h）。
 *
 * <p>为什么要分两种机制：pnpm 的 `minimumReleaseAge` 与 uv 的 `exclude-newer` 是**原生支持**，
 * 改配置/写回时间戳就生效；cargo 与 maven **没有原生冷却开关**（cargo 无「只解析 N 天前发布」的
 * 配置项，`versions-maven-plugin` 也只列候选、不控制解析）⇒ 它们的 48h 只能靠本门在
 * 「升级候选」这一层判，不是安装器自动降级。</p>
 *
 * <p>本门默认 **report-only**：只要仓里还存在可升级项，天天红会立刻失去信号价值；
 * 发布前用 `--enforce` 真判。</p>
 *
 * 用法：
 *   node check-deps-cooldown.mjs                       # 报告四生态
 *   node check-deps-cooldown.mjs --enforce             # 有 <48h 候选 ⇒ exit 1
 *   node check-deps-cooldown.mjs --ecosystem cargo
 *   node check-deps-cooldown.mjs --roll                # 把 uv.toml 的 exclude-newer 写成 now-48h
 *   node check-deps-cooldown.mjs --fixture <json>      # 用夹具候选（反证用，不触网）
 *   node check-deps-cooldown.mjs --live --enforce      # 真实查 crates.io / Maven Central 的发布日期
 *   node check-deps-cooldown.mjs --now <iso>           # 固定「现在」（测试/复现用）
 *
 * <p>`--live` 未开时**不触网**：默认行为与既有证据一致，可离线复跑。
 * 开 `--live` 但没有 `cargo outdated` / `mvn versions:*` 时，cargo/maven 的候选回退为
 * 「仓里当前声明的版本」——判据从「升级候选是否够老」变成「已声明版本是否够老」，
 * 后者同样能抓住「有人在冷却窗内把新版本落进清单」。</p>
 */
import { existsSync, readFileSync, readdirSync, statSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { spawnSync } from "node:child_process";
import { request as httpRequest } from "node:http";
import { request as httpsRequest } from "node:https";
import { fileURLToPath, pathToFileURL } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
/** 脚本在 `internal/A03-xihe/scripts/` ⇒ 上跳三级是 one 根。 */
export const ONE_ROOT = resolve(HERE, "../../..");
export const CONFIG_PATH = join(HERE, "deps-cooldown.json");
export const UV_TOML_REL = "A03-xihe/packages/agent/uv.toml";
export const PNPM_YAML_REL = "A03-xihe/packages/ui/pnpm-workspace.yaml";
export const RUNTIME_DIR_REL = "A03-xihe/packages/runtime";
export const CP_POM_REL = "A03-xihe/packages/control-plane/pom.xml";

export const ECOSYSTEMS = ["pnpm", "uv", "cargo", "maven"];
const HOUR_MS = 3600 * 1000;
/** 写回容差：同一分钟内重复运行视为「已滚到位」，不产生文件改动（幂等）。 */
export const ROLL_TOLERANCE_MS = 60 * 1000;
/**
 * 陈旧判据的宽限：滚动写回的是 `now-48h`，之后时间自然前进。
 * 若按瞬时精确比，滚动后几秒就会被判「早于 now-48h」——那不是真陈旧，是 checkpoint 的本性。
 * 宽限 = 滚动应发生的间隔（至少每小时一次，或每次安装前滚），因此有效窗口上限 49h。
 * 取 1h：既能抓住「挂几天没滚」，又不会对正常节奏假红。
 */
export const UV_STALE_GRACE_MS = 60 * 60 * 1000;

export function loadWindows(configPath = CONFIG_PATH) {
    const parsed = JSON.parse(readFileSync(configPath, "utf8"));
    const out = {};
    for (const key of ECOSYSTEMS) {
        const hours = Number(parsed?.[key]?.windowHours);
        if (!Number.isFinite(hours) || hours <= 0) {
            throw new Error(`deps-cooldown.json 缺 ${key}.windowHours（正整数）`);
        }
        out[key] = hours;
    }
    return out;
}

/** ISO 秒级时间（去掉毫秒），与 uv.toml 既有的写法一致。 */
export function isoSecond(date) {
    return date.toISOString().replace(/\.\d{3}Z$/, "Z");
}

export function parseIso(value) {
    const ms = Date.parse(String(value));
    return Number.isFinite(ms) ? ms : null;
}

/** 从 uv.toml 文本里取 exclude-newer；取不到返回 null（不猜默认值）。 */
export function readUvExcludeNewer(text) {
    const match = text.match(/^\s*exclude-newer\s*=\s*"([^"]+)"\s*$/m);
    return match ? match[1] : null;
}

/**
 * 计算应当写回的 `exclude-newer`：`now - windowHours`。
 * 幂等判据只看「是否已落在容差内」，不看字符串相等 —— 秒级时间戳天然每次不同。
 */
export function computeUvRoll({ now, windowHours, current }) {
    const targetMs = now - windowHours * HOUR_MS;
    const target = isoSecond(new Date(targetMs));
    const currentMs = current ? parseIso(current) : null;
    const upToDate = currentMs !== null && Math.abs(currentMs - targetMs) <= ROLL_TOLERANCE_MS;
    return { target, targetMs, current, currentMs, upToDate, changed: !upToDate };
}

/** 把 uv.toml 的 exclude-newer 换成 target，其余字节原样（含注释与行尾）。 */
export function rewriteUvToml(text, target) {
    if (!readUvExcludeNewer(text)) {
        throw new Error("uv.toml 里没有 exclude-newer 行，拒绝盲插（先人工确认格式）");
    }
    return text.replace(/^(\s*exclude-newer\s*=\s*")([^"]+)("\s*)$/m, `$1${target}$3`);
}

/** pnpm：minimumReleaseAge 的单位是分钟。 */
export function readPnpmMinimumReleaseAge(text) {
    const match = text.match(/^\s*minimumReleaseAge\s*:\s*(\d+)\s*$/m);
    return match ? Number(match[1]) : null;
}

export function judgeCandidates({ candidates, windows, now }) {
    const violations = [];
    const checked = [];
    for (const item of candidates) {
        const windowHours = windows[item.ecosystem];
        if (!Number.isFinite(windowHours)) continue;
        const publishedMs = item.publishedAt ? parseIso(item.publishedAt) : null;
        if (publishedMs === null) {
            violations.push({
                ecosystem: item.ecosystem,
                name: item.name,
                version: item.version,
                reason: "E_NO_PUBLISHED_AT 候选缺 publishedAt，无法判定冷却（不猜）",
            });
            continue;
        }
        const ageHours = (now - publishedMs) / HOUR_MS;
        checked.push({ ...item, ageHours });
        if (ageHours < windowHours) {
            violations.push({
                ecosystem: item.ecosystem,
                name: item.name,
                version: item.version,
                ageHours,
                reason: `E_COOLDOWN 发布 ${ageHours.toFixed(1)}h < 窗口 ${windowHours}h`,
            });
        }
    }
    return { checked, violations };
}

/** 递归找同名文件，跳过 node_modules/target/dist 这类产物目录。 */
export function findFiles(root, fileName, maxDepth = 4) {
    const found = [];
    const skip = new Set(["node_modules", "target", "dist", ".git", "__pycache__"]);
    const walk = (dir, depth) => {
        if (depth > maxDepth || !existsSync(dir)) return;
        let entries;
        try {
            entries = readdirSync(dir, { withFileTypes: true });
        } catch {
            return;
        }
        for (const entry of entries) {
            if (entry.isDirectory()) {
                if (!skip.has(entry.name)) walk(join(dir, entry.name), depth + 1);
                continue;
            }
            if (entry.name === fileName) found.push(join(dir, entry.name));
        }
    };
    walk(root, 0);
    return found;
}

/* ---------------------------------------------------------------------------------------------
 * 四个生态的「源文件」与「候选」适配器。
 *
 * 源文件 = 该生态在本仓真实存在的清单文件（判据要求每个生态 sourceFiles>0，防「什么都没扫到」）。
 * 候选 = 可升级版本；有原生工具就调用，没有就如实报「候选源不可用」，不编造候选。
 * ------------------------------------------------------------------------------------------- */
export function collectPnpm(root, windows, candidates) {
    const file = join(root, PNPM_YAML_REL);
    if (!existsSync(file)) return { sourceFiles: 0, candidates };
    const minutes = readPnpmMinimumReleaseAge(readFileSync(file, "utf8"));
    const expected = windows.pnpm * 60;
    const problems = [];
    if (minutes === null) problems.push("E_PNPM_CONFIG pnpm-workspace.yaml 无 minimumReleaseAge");
    else if (minutes !== expected) {
        problems.push(`E_PNPM_WINDOW minimumReleaseAge=${minutes}min，期望 ${expected}min（${windows.pnpm}h）`);
    }
    return { sourceFiles: 1, candidates, problems, readings: { minimumReleaseAge: minutes } };
}

export function collectUv(root, windows, candidates, now) {
    const file = join(root, UV_TOML_REL);
    if (!existsSync(file)) return { sourceFiles: 0, candidates };
    const value = readUvExcludeNewer(readFileSync(file, "utf8"));
    const problems = [];
    const currentMs = value ? parseIso(value) : null;
    if (currentMs === null) {
        problems.push("E_UV_CONFIG uv.toml 无合法 exclude-newer");
    } else {
        const staleMs = now - windows.uv * HOUR_MS - currentMs;
        /* 早于 now-window 超过宽限 ⇒ 窗口比声明宽，等于放行了更晚的包（滚动没跟上）。 */
        if (staleMs > UV_STALE_GRACE_MS) {
            problems.push(
                `E_UV_WINDOW_STALE exclude-newer=${value} 早于 now-${windows.uv}h=` +
                    `${isoSecond(new Date(now - windows.uv * HOUR_MS))}（差 ${(staleMs / HOUR_MS).toFixed(1)}h）`,
            );
        }
    }
    return { sourceFiles: 1, candidates, problems, readings: { excludeNewer: value } };
}

export function collectCargo(root, candidates) {
    const manifests = findFiles(join(root, RUNTIME_DIR_REL), "Cargo.toml");
    const problems = [];
    let available = false;
    try {
        const probe = spawnSyncSafe("cargo", ["outdated", "--version"]);
        available = probe.status === 0;
    } catch {
        available = false;
    }
    if (!available) {
        /* 既有限制：`cargo outdated` 未安装（安装属 task-1345），不为升级装全局工具。 */
        problems.push("NOTE_CARGO_OUTDATED_UNAVAILABLE cargo outdated 未安装（task-1345 承接）");
    }
    return {
        sourceFiles: manifests.length,
        candidates,
        problems,
        readings: { manifests: manifests.length, cargoOutdatedAvailable: available },
    };
}

export function collectMaven(root, candidates) {
    const pom = join(root, CP_POM_REL);
    if (!existsSync(pom)) return { sourceFiles: 0, candidates };
    return {
        sourceFiles: 1,
        candidates,
        problems: [],
        readings: { pom: CP_POM_REL },
    };
}

export function spawnSyncSafe(file, args, options = {}) {
    return spawnSync(file, args, {
        encoding: "utf8",
        windowsHide: true,
        timeout: 60_000,
        ...options,
    });
}

/* ---------------------------------------------------------------------------------------------
 * 真实取数：crates.io 的 version.created_at / Maven Central 的 Last-Modified。
 *
 * 两个生态都没有「只解析 N 天前发布」的原生配置，所以只能对**候选版本**查发布日期。
 * 拿不到就返回 `null`，由判据报 `E_NO_PUBLISHED_AT`——绝不猜、绝不用本地时间兜底。
 * ------------------------------------------------------------------------------------------- */
export function httpFetch(url, { method = "GET", headers = {}, timeoutMs = 20_000, retries = 1 } = {}) {
    return new Promise((resolvePromise, reject) => {
        let attempt = 0;
        const run = () => {
            attempt += 1;
            const client = url.startsWith("https:") ? httpsRequest : httpRequest;
            const req = client(
                url,
                {
                    method,
                    headers: {
                        /* crates.io 对无 UA 的请求直接 403。 */
                        "user-agent": "xh-deps-cooldown/1.0 (A03-xihe)",
                        accept: "application/json, text/plain, */*",
                        ...headers,
                    },
                },
                (res) => {
                    const chunks = [];
                    res.on("data", (chunk) => chunks.push(chunk));
                    res.on("end", () => {
                        const status = res.statusCode ?? 0;
                        if (status >= 500 && attempt <= retries) {
                            setTimeout(run, 500 * attempt);
                            return;
                        }
                        resolvePromise({
                            status,
                            headers: res.headers ?? {},
                            body: Buffer.concat(chunks).toString("utf8"),
                        });
                    });
                },
            );
            req.setTimeout(timeoutMs, () => req.destroy(new Error(`timeout ${timeoutMs}ms ${url}`)));
            req.on("error", (err) => {
                if (attempt <= retries) {
                    setTimeout(run, 500 * attempt);
                    return;
                }
                reject(err);
            });
            req.end();
        };
        run();
    });
}

/** crates.io：`version.created_at` 是发布时刻（UTC）。404/网络失败 ⇒ null + 原因。 */
export async function fetchCratesPublishedAt(name, version, options = {}) {
    const url = `https://crates.io/api/v1/crates/${encodeURIComponent(name)}/${encodeURIComponent(version)}`;
    let res;
    try {
        res = await httpFetch(url, options);
    } catch (err) {
        return { publishedAt: null, error: `E_FETCH ${err.message}` };
    }
    if (res.status !== 200) return { publishedAt: null, error: `HTTP ${res.status}` };
    let parsed;
    try {
        parsed = JSON.parse(res.body);
    } catch (err) {
        return { publishedAt: null, error: `JSON 解析失败: ${err.message}` };
    }
    const created = parsed?.version?.created_at;
    const ms = created ? parseIso(created) : null;
    if (ms === null) return { publishedAt: null, error: "缺 version.created_at" };
    return { publishedAt: new Date(ms).toISOString(), error: null };
}

/** Maven Central：HEAD 该版本的 `.pom`，用 `Last-Modified` 当发布时间。 */
export async function fetchMavenPublishedAt(groupId, artifactId, version, options = {}) {
    if (!groupId) return { publishedAt: null, error: "缺 groupId，无法定位 Maven 构件" };
    const rel = `${groupId.replace(/\./g, "/")}/${artifactId}/${version}/${artifactId}-${version}.pom`;
    /* repo.maven.apache.org 优先；repo1 只做兜底（曾出现 socket hang up）。 */
    const bases = ["https://repo.maven.apache.org/maven2", "https://repo1.maven.org/maven2"];
    let lastError = null;
    for (const base of bases) {
        try {
            const res = await httpFetch(`${base}/${rel}`, { method: "HEAD", ...options });
            const lastModified = res.headers?.["last-modified"];
            if (res.status === 200 && lastModified) {
                const ms = Date.parse(lastModified);
                if (Number.isFinite(ms)) {
                    return { publishedAt: new Date(ms).toISOString(), error: null, source: base };
                }
                lastError = `Last-Modified 无法解析: ${lastModified}`;
            } else {
                lastError = `HTTP ${res.status}${lastModified ? ` Last-Modified=${lastModified}` : ""}`;
            }
        } catch (err) {
            lastError = `E_FETCH ${err.message}`;
        }
    }
    return { publishedAt: null, error: lastError };
}

/**
 * 从 Cargo.toml 取 crates.io 依赖的当前声明版本。
 * 跳过 `path` / `git` / `workspace = true`（本地或非注册表来源没有 crates.io 发布日期）。
 */
export function parseCargoDependencyVersions(text) {
    const out = [];
    const seen = new Set();
    const depSections = new Set(["dependencies", "dev-dependencies", "build-dependencies"]);
    let section = null;
    for (const rawLine of String(text).split(/\r?\n/)) {
        const line = rawLine.replace(/#.*$/, "").trim();
        if (!line) continue;
        const header = line.match(/^\[([^\]]+)\]$/);
        if (header) {
            section = header[1].trim();
            continue;
        }
        if (!section) continue;
        const inDepSection =
            depSections.has(section) ||
            /^(?:target\..+\.)?(?:dependencies|dev-dependencies|build-dependencies)$/.test(section);
        if (!inDepSection) continue;

        const tableEntry = line.match(/^([A-Za-z0-9_-]+)\s*=\s*\{([^}]*)\}/);
        const stringEntry = line.match(/^([A-Za-z0-9_-]+)\s*=\s*"([^"]+)"/);
        let name = null;
        let version = null;
        let body = "";
        if (tableEntry) {
            name = tableEntry[1];
            body = tableEntry[2];
        } else if (stringEntry) {
            name = stringEntry[1];
            version = stringEntry[2];
        } else {
            continue;
        }
        if (!version) {
            if (/\bpath\s*=/.test(body) || /\bgit\s*=/.test(body) || /\bworkspace\s*=\s*true/.test(body)) {
                continue;
            }
            const match = body.match(/\bversion\s*=\s*"([^"]+)"/);
            if (!match) continue;
            version = match[1];
        }
        const cleaned = version.split(",")[0].trim().replace(/^[~^=><=\s]+/, "");
        if (!/^\d/.test(cleaned)) continue;
        const key = `${name}@${cleaned}`;
        if (seen.has(key)) continue;
        seen.add(key);
        out.push({ name, version: cleaned });
    }
    return out;
}

/**
 * 从 pom.xml 取直接依赖的版本（解析 `<properties>` 占位符；解析不了的跳过，不猜）。
 * `<scope>test|provided|system</scope>` 也收：它们同样从中央仓下载。
 */
export function parseMavenDependencyVersions(text) {
    const source = String(text);
    const props = {};
    const propsBlock = source.match(/<properties>([\s\S]*?)<\/properties>/);
    if (propsBlock) {
        for (const match of propsBlock[1].matchAll(/<([A-Za-z0-9_.-]+)>([^<]*)<\/\1>/g)) {
            props[match[1]] = match[2].trim();
        }
    }
    const resolveVersion = (raw) => {
        let value = String(raw ?? "").trim();
        for (let i = 0; i < 5 && /\$\{[^}]+\}/.test(value); i += 1) {
            value = value.replace(/\$\{([^}]+)\}/g, (whole, key) => props[key] ?? whole);
        }
        return /\$\{/.test(value) ? null : value;
    };
    const out = [];
    const seen = new Set();
    for (const block of source.match(/<dependencies>([\s\S]*?)<\/dependencies>/g) ?? []) {
        const inner = block.replace(/^<dependencies>/, "").replace(/<\/dependencies>$/, "");
        for (const dep of inner.matchAll(/<dependency>([\s\S]*?)<\/dependency>/g)) {
            const body = dep[1];
            const groupId = body.match(/<groupId>\s*([^<]+?)\s*<\/groupId>/)?.[1];
            const artifactId = body.match(/<artifactId>\s*([^<]+?)\s*<\/artifactId>/)?.[1];
            const rawVersion = body.match(/<version>\s*([^<]+?)\s*<\/version>/)?.[1];
            if (!groupId || !artifactId || !rawVersion) continue;
            if (/\$\{project\./.test(groupId) || /\$\{project\./.test(rawVersion)) continue;
            const version = resolveVersion(rawVersion);
            if (!version) continue;
            const key = `${groupId}:${artifactId}:${version}`;
            if (seen.has(key)) continue;
            seen.add(key);
            out.push({ groupId: groupId.trim(), name: artifactId.trim(), version });
        }
    }
    return out;
}

/** cargo 候选：有 `cargo outdated` 就用它，没有就回退到清单里的当前声明版本。 */
export function discoverCargoCandidates(root, { outdatedJson = null } = {}) {
    if (Array.isArray(outdatedJson)) {
        return outdatedJson
            .filter((item) => item?.name && (item.latest ?? item.version))
            .map((item) => ({
                ecosystem: "cargo",
                name: item.name,
                version: String(item.latest ?? item.version),
            }));
    }
    const manifests = findFiles(join(root, RUNTIME_DIR_REL), "Cargo.toml");
    const out = [];
    for (const file of manifests) {
        for (const dep of parseCargoDependencyVersions(readFileSync(file, "utf8"))) {
            out.push({ ecosystem: "cargo", ...dep });
        }
    }
    return dedupeCandidates(out);
}

/** maven 候选：从 CP 的 pom.xml 取直接依赖（含 dependencyManagement 的受管版本）。 */
export function discoverMavenCandidates(root) {
    const pom = join(root, CP_POM_REL);
    if (!existsSync(pom)) return [];
    return dedupeCandidates(
        parseMavenDependencyVersions(readFileSync(pom, "utf8")).map((dep) => ({ ecosystem: "maven", ...dep })),
    );
}

export function dedupeCandidates(candidates) {
    const seen = new Set();
    const out = [];
    for (const item of candidates) {
        const key = `${item.ecosystem}|${item.groupId ?? ""}|${item.name}@${item.version}`;
        if (seen.has(key)) continue;
        seen.add(key);
        out.push(item);
    }
    return out;
}

/**
 * 尝试取 `cargo outdated --format json`。未安装 / 解析失败一律返回 null，
 * 由调用方回退到「清单当前声明版本」——本卡不装 `cargo-outdated`（属 task-1345）。
 */
export function readCargoOutdatedJson(root = ONE_ROOT) {
    const dir = join(root, RUNTIME_DIR_REL);
    if (!existsSync(dir)) return null;
    const probe = spawnSyncSafe("cargo", ["outdated", "--format", "json"], { cwd: dir, timeout: 120_000 });
    if (probe.status !== 0 || !probe.stdout) return null;
    const start = probe.stdout.indexOf("{");
    if (start < 0) return null;
    try {
        const parsed = JSON.parse(probe.stdout.slice(start));
        const deps = Object.values(parsed?.dependencies ?? {});
        return deps
            .filter((item) => item?.name && item?.latest)
            .map((item) => ({ name: item.name, latest: item.latest }));
    } catch {
        return null;
    }
}

/**
 * 给候选补 `publishedAt`。已有的不重复取（夹具可直接给日期）。
 * 并发 4：够快，又不至于把 crates.io 打出限流。
 */
export async function resolvePublishedAt(
    candidates,
    { fetcherCrates = fetchCratesPublishedAt, fetcherMaven = fetchMavenPublishedAt, concurrency = 4, log = () => {} } = {},
) {
    const out = new Array(candidates.length);
    let cursor = 0;
    const worker = async () => {
        while (cursor < candidates.length) {
            const index = cursor;
            cursor += 1;
            const item = candidates[index];
            if (item.publishedAt) {
                out[index] = item;
                continue;
            }
            let result = { publishedAt: null, error: `E_FETCH ${item.ecosystem} 不支持取发布日期` };
            try {
                if (item.ecosystem === "cargo") {
                    result = await fetcherCrates(item.name, item.version);
                } else if (item.ecosystem === "maven") {
                    result = await fetcherMaven(item.groupId, item.name, item.version);
                }
            } catch (err) {
                result = { publishedAt: null, error: `E_FETCH ${err.message}` };
            }
            out[index] = { ...item, publishedAt: result.publishedAt ?? null, fetchError: result.error ?? null };
            log(
                `${item.ecosystem}/${item.groupId ? `${item.groupId}:` : ""}${item.name}@${item.version} => ` +
                    `${out[index].publishedAt ?? `null（${result.error}）`}`,
            );
        }
    };
    await Promise.all(Array.from({ length: Math.max(1, Math.min(concurrency, candidates.length || 1)) }, worker));
    return out;
}

export function parseFixture(text) {
    const parsed = JSON.parse(text);
    if (!Array.isArray(parsed)) throw new Error("夹具必须是候选数组");
    for (const [index, item] of parsed.entries()) {
        if (!ECOSYSTEMS.includes(item?.ecosystem)) {
            throw new Error(`夹具[${index}].ecosystem 必须是 ${ECOSYSTEMS.join("|")}`);
        }
        if (typeof item.name !== "string" || !item.name.trim()) {
            throw new Error(`夹具[${index}].name 不能为空`);
        }
    }
    return parsed;
}

/** 纯编排：给 CLI 与单测共用。 */
export function evaluate({ root, windows, now, fixtureCandidates = null, ecosystems = ECOSYSTEMS }) {
    const candidates = fixtureCandidates ?? [];
    const perEcosystem = {};
    const collected = [];

    const byEcosystem = (eco) => candidates.filter((item) => item.ecosystem === eco);
    const push = (name, result) => {
        perEcosystem[name] = result;
        if (result.sourceFiles === 0) {
            collected.push({
                ecosystem: name,
                reason: `E_NO_SOURCE_FILES ${name} 在本仓找不到清单文件（0 文件不许算通过）`,
            });
        }
        for (const problem of result.problems ?? []) {
            if (problem.startsWith("NOTE_")) continue;
            collected.push({ ecosystem: name, reason: problem });
        }
    };

    for (const eco of ecosystems) {
        if (eco === "pnpm") push("pnpm", collectPnpm(root, windows, byEcosystem("pnpm"), now));
        else if (eco === "uv") push("uv", collectUv(root, windows, byEcosystem("uv"), now));
        else if (eco === "cargo") push("cargo", collectCargo(root, byEcosystem("cargo")));
        else if (eco === "maven") push("maven", collectMaven(root, byEcosystem("maven")));
    }

    const { checked, violations } = judgeCandidates({ candidates, windows, now });
    for (const violation of violations) collected.push(violation);

    return { perEcosystem, checked, problems: collected };
}

/* ---------------------------------------------------------------------------------------------
 * CLI
 * ------------------------------------------------------------------------------------------- */
function parseArgs(argv) {
    const flags = new Set();
    const values = {};
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (!arg.startsWith("--")) continue;
        const key = arg.slice(2);
        const next = argv[i + 1];
        if (next !== undefined && !next.startsWith("--")) {
            values[key] = next;
            i += 1;
        } else {
            flags.add(key);
        }
    }
    return { flags, values };
}

async function main(argv) {
    const { flags, values } = parseArgs(argv);
    const windows = loadWindows();
    const now = values.now ? parseIso(values.now) : Date.now();
    if (now === null) {
        console.error("E_BAD_NOW --now 不是合法 ISO 时间");
        return 2;
    }

    if (flags.has("roll")) {
        const file = join(ONE_ROOT, UV_TOML_REL);
        const text = readFileSync(file, "utf8");
        const current = readUvExcludeNewer(text);
        const roll = computeUvRoll({ now, windowHours: windows.uv, current });
        if (!roll.changed) {
            console.log(`UV_ROLL_SKIP unchanged current=${current} target=${roll.target}（容差内，幂等）`);
            return 0;
        }
        writeFileSync(file, rewriteUvToml(text, roll.target), "utf8");
        console.log(`UV_ROLL_WROTE ${current} -> ${roll.target}（now-${windows.uv}h）`);
        return 0;
    }

    const ecosystems = values.ecosystem ? String(values.ecosystem).split(",") : ECOSYSTEMS;
    for (const eco of ecosystems) {
        if (eco !== "all" && !ECOSYSTEMS.includes(eco)) {
            console.error(`E_BAD_ECOSYSTEM ${eco}（可选 ${ECOSYSTEMS.join("|")} 或 all）`);
            return 2;
        }
    }
    if (ecosystems.includes("all") && ecosystems.length > 1) {
        console.error("E_BAD_ECOSYSTEM all 不能与其它值并列");
        return 2;
    }

    let fixtureCandidates = null;
    if (values.fixture) {
        fixtureCandidates = parseFixture(readFileSync(resolve(values.fixture), "utf8"));
    }

    const root = values.root ? resolve(values.root) : ONE_ROOT;
    /* `all` 展开成四生态；单值只评它自己（否则 `--ecosystem uv` 会被其它生态的 0 文件判红）。 */
    const selected = ecosystems.includes("all") ? ECOSYSTEMS : ecosystems;

    let candidates = fixtureCandidates;
    /* `--candidates` 与 `--fixture` 一样是「权威候选清单」：给了就不再全量探测（否则每次都要跑一遍 cargo outdated）。 */
    if (!candidates && values.candidates) {
        candidates = parseFixture(readFileSync(resolve(values.candidates), "utf8"));
    }
    if (!candidates && flags.has("live")) {
        /*
         * `--live` 才触网。没有 `cargo outdated` / `mvn versions:*` 时回退到
         * 「仓里当前声明的版本」——判据变成「已声明版本必须 ≥ 窗口」。
         */
        candidates = [];
        if (selected.includes("cargo")) candidates.push(...discoverCargoCandidates(root, { outdatedJson: readCargoOutdatedJson() }));
        if (selected.includes("maven")) candidates.push(...discoverMavenCandidates(root));
        candidates = dedupeCandidates(candidates);
    }
    if (flags.has("live") && candidates?.length) {
        console.log(`LIVE 取发布日期：${candidates.length} 个候选（crates.io / Maven Central，并发 4）`);
        candidates = await resolvePublishedAt(candidates, { log: (line) => console.log(`LIVE ${line}`) });
    }

    const result = evaluate({ root, windows, now, fixtureCandidates: candidates, ecosystems: selected });

    for (const eco of selected) {
        const item = result.perEcosystem[eco];
        if (!item) continue;
        console.log(`${eco}: sourceFiles=${item.sourceFiles} candidates=${item.candidates.length}`);
        for (const [key, value] of Object.entries(item.readings ?? {})) {
            console.log(`  ${key}=${value}`);
        }
        for (const note of (item.problems ?? []).filter((p) => p.startsWith("NOTE_"))) {
            console.log(`  ${note}`);
        }
    }
    console.log(`judged=${result.checked.length} problems=${result.problems.length}`);

    const noSource = result.problems.filter((p) => String(p.reason).startsWith("E_NO_SOURCE_FILES"));
    if (noSource.length) {
        for (const item of noSource) console.error(`FAIL ${item.ecosystem} :: ${item.reason}`);
        console.error("E_NO_SOURCE_FILES ⇒ exit 2（0 文件不许算通过）");
        return 2;
    }

    const violations = result.problems.filter((p) => !String(p.reason).startsWith("E_NO_SOURCE_FILES"));
    for (const item of violations) {
        const label = item.name ? `${item.ecosystem}/${item.name}@${item.version ?? "?"}` : item.ecosystem;
        console.error(`${flags.has("enforce") ? "FAIL" : "NOTE"} ${label} :: ${item.reason}`);
    }

    if (flags.has("enforce") && violations.length) {
        console.error(`E_DEPS_COOLDOWN ${violations.length} 项 < 窗口或配置不符`);
        return 1;
    }
    if (!flags.has("enforce") && violations.length) {
        console.log("report-only：以下仅为提示，加 --enforce 才判红");
    }
    console.log("DEPS_COOLDOWN_OK");
    return 0;
}

export async function runCli(argv = process.argv.slice(2)) {
    return main(argv);
}

/* 只有直接运行才执行；被 import 时不产生任何副作用（反证与单测要能直接取纯函数）。 */
if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
    runCli().then((code) => {
        process.exitCode = code;
    });
}
