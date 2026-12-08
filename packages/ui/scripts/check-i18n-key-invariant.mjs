#!/usr/bin/env node
/**
 * i18n 扁平键集合不变量门（task-1059）。
 *
 * <p>要防的具体形态：`src/i18n/flatten-keys.ts` 用 **按 locale 的浅合并**
 * （`Object.assign(merged[locale], subtree)`）——同一 locale 下的两个域文件若写了同一个顶层键，
 * 后者整棵覆盖前者，叶子**静默丢失**，而所有既有门照样 exit 0（task-1035/1055 同族假绿）。</p>
 *
 * <p>判据：把 `flattenI18nKeys()` 的产物（与真实消费方 `virtual:xihe-i18n-keys`、
 * `test-utils/i18nKeys.ts`、`vite.config.ts` 完全同一条求值路径，**不复制第二份实现**）
 * 归约成「扁平键 → 出现次数（locale 数）」的多重集合，与仓内基线
 * `scripts/i18n-key-baseline.json` **逐键比对**：少键 / 多键 / 计数变化 / locale 集合变化
 * 一律 exit 1 并逐条点名。**不用地板常量**（`MIN_I18N_LEAVES` 那种「丢 356 键照样绿」的形态）。</p>
 *
 * <p>为什么基线与多重集合：两个 locale 的键集合正常应一致。某个键从 2 变 1 表示「只在一个
 * locale 里丢了」，从 1 变 0 表示「两个 locale 都丢了」；两者都能被逐键点名。仅当同一键在
 * 两个 locale 间对调（总数不变、键名不变）这种直接编辑 locale 块的手工形态多重集合看不见——
 * 浅合并丢键不会产生该形态，已在证据里注明边界。</p>
 *
 * <p>额外一层（不依赖基线）：直接按域文件扫描**顶层键根归属**，同一 `locale::根键` 出现在
 * 两个域文件里 ⇒ `E_TOP_LEVEL_COLLISION` exit 1。这一层覆盖「新加的碰撞域文件排在前面、
 * 只丢自己那批新键」的情形——那些新键从未进过基线，多重集合比对看不见，但作者以为写进去的
 * 键实际上被整棵覆盖。</p>
 *
 * 用法：
 *   node scripts/check-i18n-key-invariant.mjs                    # 判定（lint gate 用）
 *   node scripts/check-i18n-key-invariant.mjs --json             # 机读
 *   node scripts/check-i18n-key-invariant.mjs --write-baseline   # 显式重建（丢键默认拒绝）
 *   node scripts/check-i18n-key-invariant.mjs --write-baseline --allow-key-loss
 *   options: --i18n-dir <dir> --baseline <file>
 *
 * 退出码：0 通过 ／ 1 判定失败 ／ 2 用法错误。
 * 空树、空基线、locale 数 0 一律 exit 1（`E_BASELINE_EMPTY`）——「什么都没扫到」不等于绿。
 */
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

import { flattenI18nKeys } from "../src/i18n/flatten-keys.ts";

const HERE = import.meta.dirname;
const UI_ROOT = path.resolve(HERE, "..");
const DEFAULT_I18N_DIR = path.join(UI_ROOT, "src", "i18n");
const DEFAULT_BASELINE = path.join(HERE, "i18n-key-baseline.json");

export const BASELINE_COMMENT =
    "i18n 扁平键不变量基线（task-1059）：由 flatten-keys.ts 的同一求值路径产出，逐键比对。" +
    "只能由 node scripts/check-i18n-key-invariant.mjs --write-baseline 生成；丢键默认拒绝覆盖，" +
    "确需删除必须再加 --allow-key-loss 并在提交说明里写明原因。勿手改。";

/** 路径统一成正斜杠（错误信息与基线跨平台稳定）。 */
export function toPosix(p) {
    return String(p).split(path.sep).join("/");
}

/** 排序用的稳定比较（避免 locale/平台相关的默认排序差异）。 */
function byString(a, b) {
    return a < b ? -1 : a > b ? 1 : 0;
}

/**
 * 扫描 `messages/*.ts` 的顶层结构（Node 原生 TS 剥离 + 模块加载，不手写 parser）：
 * 返回出现的 locale 名，以及同一 `locale::顶层根键` 被多个域文件声明的碰撞清单。
 * **不参与叶子键抽取**（叶子只来自 `flattenI18nKeys`），所以不会与消费方口径分叉。
 *
 * task-1080：同一判据必须能吃两种形状 —— 普通域（`mod.messages`，locale 块下是第一层根键）
 * 与分片（`i18nRoot` + `shardMessages`，locale 块下是**根键下的第二层键**）。
 * 归属单位随形状而定：普通域按 `locale::根键` 判重（同根两文件 = 整棵覆盖）；
 * 分片按 `locale::<root>.<叶子路径>` 判重（同根多片是设计，只有真正写同一叶子才算碰撞）。
 * 两种形状都不像（既无 `messages` 也无 `i18nRoot`+`shardMessages`）⇒ 抛错并点名文件。
 */
export async function scanDomains(messagesDir) {
    if (!fs.existsSync(messagesDir)) return { locales: [], collisions: [], files: 0 };
    const locales = new Set();
    const rootOwners = new Map();
    const leafOwners = new Map();
    const shapes = new Map();
    const files = fs
        .readdirSync(messagesDir)
        .filter((name) => name.endsWith(".ts") && !name.endsWith(".d.ts"))
        .sort(byString);

    const collectLeaves = (node, prefix, locale, root, name) => {
        if (typeof node === "string") {
            if (prefix === "") return;
            const id = locale + "::" + root + "." + prefix;
            if (!leafOwners.has(id)) leafOwners.set(id, []);
            leafOwners.get(id).push(name);
            return;
        }
        if (!node || typeof node !== "object") return;
        for (const [key, value] of Object.entries(node)) {
            collectLeaves(value, prefix ? prefix + "." + key : key, locale, root, name);
        }
    };

    for (const name of files) {
        const mod = await import(pathToFileURL(path.join(messagesDir, name)).href);
        const shardRoot = typeof mod.i18nRoot === "string" ? mod.i18nRoot : undefined;
        const shardMessages = mod.shardMessages;
        const messages = mod.messages;

        if (shardRoot !== undefined) {
            if (!shardMessages || typeof shardMessages !== "object") {
                throw new Error(
                    "[check-i18n-key-invariant] 分片 " +
                        name +
                        " 声明了 i18nRoot=" +
                        shardRoot +
                        " 但没有导出 shardMessages 对象 ⇒ 门的输入契约已分叉",
                );
            }
            for (const locale of Object.keys(shardMessages)) {
                const subtree = shardMessages[locale];
                if (typeof subtree !== "object" || subtree === null) continue;
                locales.add(locale);
                const id = locale + "::" + shardRoot;
                if (!shapes.has(id)) shapes.set(id, { kinds: new Set(), files: [] });
                shapes.get(id).kinds.add("shard");
                shapes.get(id).files.push(name);
                collectLeaves(subtree, "", locale, shardRoot, name);
            }
            continue;
        }

        if (!messages || typeof messages !== "object") {
            throw new Error(
                "[check-i18n-key-invariant] 既没有 `messages` 也没有 `i18nRoot`+`shardMessages` 的 " +
                    name +
                    " ⇒ 两种形状都不像，门的输入契约已分叉（不是「跳过」）",
            );
        }
        for (const locale of Object.keys(messages)) {
            const subtree = messages[locale];
            if (typeof subtree !== "object" || subtree === null) continue;
            locales.add(locale);
            for (const root of Object.keys(subtree)) {
                const id = locale + "::" + root;
                if (!rootOwners.has(id)) rootOwners.set(id, []);
                rootOwners.get(id).push(name);
                if (!shapes.has(id)) shapes.set(id, { kinds: new Set(), files: [] });
                shapes.get(id).kinds.add("domain");
                shapes.get(id).files.push(name);
            }
        }
    }

    const collisions = [];
    for (const [id, owners] of rootOwners) {
        const unique = [...new Set(owners)].sort(byString);
        if (unique.length > 1) {
            const [locale, root] = id.split("::");
            collisions.push({ locale, root, files: unique });
        }
    }
    for (const [id, owners] of leafOwners) {
        const unique = [...new Set(owners)].sort(byString);
        if (unique.length > 1) {
            const [locale, path] = id.split("::");
            const root = path.includes(".") ? path.slice(0, path.indexOf(".")) : path;
            collisions.push({ locale, root, path, files: unique });
        }
    }
    // 同一根键被「普通域」与「分片」两种形状同时声明：合并语义完全不同，必须显式点名。
    for (const [id, shape] of shapes) {
        if (shape.kinds.size > 1) {
            const [locale, root] = id.split("::");
            collisions.push({
                locale,
                root,
                shape: "mixed",
                files: [...new Set(shape.files)].sort(byString),
            });
        }
    }
    collisions.sort(
        (a, b) =>
            byString(a.locale + "::" + a.root, b.locale + "::" + b.root) ||
            byString(a.path ?? "", b.path ?? ""),
    );
    return { locales: [...locales].sort(byString), collisions, files: files.length };
}

/** 只要 locale 名（兼容旧导出）。 */
export async function detectLocales(messagesDir) {
    return (await scanDomains(messagesDir)).locales;
}

/**
 * 计算当前树的键清单。
 * @returns {{locales:string[], collisions:object[], total:number, unique:number,
 *   keys:string[], multiplicity:Record<string,number>}}
 *   `keys` 为排序后的唯一键；`multiplicity` 只记录「不在全部 locale 都出现」的键（正常应空）。
 */
export async function computeInventory(i18nDir = DEFAULT_I18N_DIR) {
    const { locales, collisions, files } = await scanDomains(path.join(i18nDir, "messages"));
    // `flattenI18nKeys` 的深合并遇到同一叶子会抛 `I18nMergeConflictError`
    // （fail-closed，但以崩溃形式退出 ⇒ 结构化碰撞报告丢了）。碰撞层已经知道冲突时，
    // 把它降级成「叶子清单为空」，让上层用 `E_TOP_LEVEL_COLLISION` 逐条点名
    // （task-1080 补充二）。深合并能成功的碰撞（不同叶子、同根）仍照常抽叶子。
    let flattened = [];
    try {
        flattened = flattenI18nKeys(i18nDir);
    } catch (error) {
        if (collisions.length === 0) throw error;
        return {
            locales,
            collisions,
            domainFiles: files,
            total: 0,
            unique: 0,
            keys: [],
            multiplicity: {},
        };
    }

    const counts = new Map();
    for (const key of flattened) counts.set(key, (counts.get(key) ?? 0) + 1);

    const keys = [...counts.keys()].sort(byString);
    const multiplicity = {};
    if (locales.length > 0) {
        for (const key of keys) {
            const count = counts.get(key);
            if (count !== locales.length) multiplicity[key] = count;
        }
    }
    return {
        locales,
        collisions,
        domainFiles: files,
        total: flattened.length,
        unique: keys.length,
        keys,
        multiplicity,
    };
}

/** 把清单规约成可入库的基线对象（键数组 + 例外计数）。 */
export function buildBaseline(inventory) {
    return {
        $comment: BASELINE_COMMENT,
        locales: [...inventory.locales],
        total: inventory.total,
        unique: inventory.unique,
        keys: [...inventory.keys],
        multiplicity: { ...inventory.multiplicity },
    };
}

/**
 * 只校验基线「存在且有内容」，不比对。用于把「基线为空」与「键不一致」分成两个错误码。
 * @returns {string|null} 错误码或 null
 */
export function validateBaseline(baseline) {
    if (!baseline || typeof baseline !== "object") return "E_BASELINE_EMPTY";
    if (!Array.isArray(baseline.locales) || baseline.locales.length === 0) {
        return "E_BASELINE_EMPTY";
    }
    if (!Array.isArray(baseline.keys) || baseline.keys.length === 0) {
        return "E_BASELINE_EMPTY";
    }
    if (!Number.isInteger(baseline.total) || baseline.total <= 0) return "E_BASELINE_EMPTY";
    return null;
}

/**
 * 比对当前清单与基线。纯函数，便于单测。
 * @returns {{ok:boolean, error:string|null, collisions:object[], lost:object[], added:object[],
 *   missingLocales:string[], extraLocales:string[], totalMismatch:object|null}}
 */
export function compareBaseline(baseline, inventory) {
    const collisions = inventory.collisions ?? [];
    const emptyError = validateBaseline(baseline);
    if (emptyError) {
        return {
            ok: false,
            error: emptyError,
            collisions,
            lost: [],
            added: [],
            missingLocales: [],
            extraLocales: [],
            totalMismatch: null,
        };
    }

    const baseKeys = new Set(baseline.keys);
    const currentKeys = new Set(inventory.keys);
    const baseMulti = baseline.multiplicity ?? {};
    const currentMulti = inventory.multiplicity ?? {};
    const expectedCount = (key) =>
        Object.hasOwn(baseMulti, key) ? baseMulti[key] : baseline.locales.length;
    const actualCount = (key) =>
        Object.hasOwn(currentMulti, key) ? currentMulti[key] : inventory.locales.length;

    const lost = [];
    const added = [];

    for (const key of baseline.keys) {
        if (!currentKeys.has(key)) {
            lost.push({ key, expected: expectedCount(key), actual: 0 });
            continue;
        }
        const before = expectedCount(key);
        const now = actualCount(key);
        if (now < before) lost.push({ key, expected: before, actual: now });
    }

    for (const key of inventory.keys) {
        if (!baseKeys.has(key)) {
            added.push({ key, expected: 0, actual: actualCount(key) });
            continue;
        }
        const before = expectedCount(key);
        const now = actualCount(key);
        if (now > before) added.push({ key, expected: before, actual: now });
    }

    const missingLocales = baseline.locales.filter((l) => !inventory.locales.includes(l));
    const extraLocales = inventory.locales.filter((l) => !baseline.locales.includes(l));
    const totalMismatch =
        baseline.total !== inventory.total || baseline.unique !== inventory.unique
            ? {
                  expectedTotal: baseline.total,
                  actualTotal: inventory.total,
                  expectedUnique: baseline.unique,
                  actualUnique: inventory.unique,
              }
            : null;

    const ok =
        lost.length === 0 &&
        added.length === 0 &&
        missingLocales.length === 0 &&
        extraLocales.length === 0 &&
        totalMismatch === null &&
        collisions.length === 0;
    return {
        ok,
        error: ok ? null : collisions.length > 0 ? "E_TOP_LEVEL_COLLISION" : "E_KEY_SET_DRIFT",
        collisions,
        lost,
        added,
        missingLocales,
        extraLocales,
        totalMismatch,
    };
}

/**
 * 重建基线时的决策（纯函数）：已有基线且新清单**丢键**时默认拒绝静默覆盖。
 * @returns {{write:boolean, error:string|null, lost:object[]}}
 */
export function decideWriteBaseline(previous, inventory, { allowKeyLoss = false } = {}) {
    if (!previous) return { write: true, error: null, lost: [] };
    const diff = compareBaseline(previous, inventory);
    const keyLoss = diff.lost.length > 0;
    if (keyLoss && !allowKeyLoss) {
        return { write: false, error: "E_REFUSE_SILENT_OVERWRITE", lost: diff.lost };
    }
    return { write: true, error: null, lost: diff.lost };
}

function readBaseline(baselinePath) {
    if (!fs.existsSync(baselinePath))
        return { exists: false, baseline: null, error: "E_BASELINE_EMPTY" };
    try {
        const baseline = JSON.parse(fs.readFileSync(baselinePath, "utf8"));
        return { exists: true, baseline, error: null };
    } catch (error) {
        return { exists: true, baseline: null, error: "E_BASELINE_PARSE: " + error.message };
    }
}

function writeBaselineFile(baselinePath, baseline) {
    const text = JSON.stringify(baseline, null, 4) + "\n";
    fs.writeFileSync(baselinePath, text, "utf8");
}

/** 打印丢失键（最多 limit 条，其余汇总），返回是否还有被截断的项。 */
function printLost(lost, limit = 30) {
    for (const item of lost.slice(0, limit)) {
        console.error(`  - ${item.key}  (baseline count=${item.expected}, now=${item.actual})`);
    }
    if (lost.length > limit) console.error(`  … 另有 ${lost.length - limit} 个键未逐条打印`);
}

/** 打印顶层键碰撞（locale::root <= 域文件列表）。 */
function printCollisions(collisions, limit = 30) {
    for (const item of collisions.slice(0, limit)) {
        const label = item.path ? item.locale + "::" + item.path : item.locale + "::" + item.root;
        const suffix = item.shape ? "（" + item.shape + "：普通域与分片两种形状共用同一根键）" : "";
        console.error(`  ! ${label}  <=  ${item.files.join(", ")}${suffix}`);
    }
    if (collisions.length > limit)
        console.error(`  … 另有 ${collisions.length - limit} 处碰撞未打印`);
}

export function parseArgs(argv) {
    const out = {
        i18nDir: DEFAULT_I18N_DIR,
        baselinePath: DEFAULT_BASELINE,
        json: false,
        writeBaseline: false,
        allowKeyLoss: false,
    };
    for (let i = 0; i < argv.length; i += 1) {
        const arg = argv[i];
        if (arg === "--json") out.json = true;
        else if (arg === "--write-baseline") out.writeBaseline = true;
        else if (arg === "--allow-key-loss") out.allowKeyLoss = true;
        else if (arg === "--i18n-dir") out.i18nDir = path.resolve(argv[++i]);
        else if (arg === "--baseline") out.baselinePath = path.resolve(argv[++i]);
        else throw new Error("unknown argument: " + arg);
    }
    return out;
}

/** CLI 主流程；返回退出码（不调用 process.exit，便于单测直接调）。 */
export async function runCli(argv) {
    let options;
    try {
        options = parseArgs(argv);
    } catch (error) {
        console.error("[check-i18n-key-invariant] " + error.message);
        return 2;
    }

    const inventory = await computeInventory(options.i18nDir);
    // 结构碰撞优先于「空集」判定：两者都会红，但碰撞必须带结构化清单点名，
    // 否则「分片里写了重名键」会退化成一句 `E_BASELINE_EMPTY`（task-1080 补充二）。
    if (inventory.collisions.length > 0) {
        const payload = {
            ok: false,
            error: "E_TOP_LEVEL_COLLISION",
            counts: {
                locales: inventory.locales.length,
                total: inventory.total,
                unique: inventory.unique,
                domainFiles: inventory.domainFiles,
            },
            collisions: inventory.collisions,
        };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else {
            console.error(
                "[check-i18n-key-invariant] E_TOP_LEVEL_COLLISION: " +
                    inventory.collisions.length +
                    " 处（同 locale 同一归属键被多个文件声明）",
            );
            printCollisions(inventory.collisions);
        }
        return 1;
    }
    if (inventory.locales.length === 0 || inventory.total === 0) {
        const payload = {
            ok: false,
            error: "E_BASELINE_EMPTY",
            counts: {
                locales: inventory.locales.length,
                total: inventory.total,
                unique: inventory.unique,
                domainFiles: inventory.domainFiles,
            },
        };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else
            console.error(
                "[check-i18n-key-invariant] E_BASELINE_EMPTY: locale 数=" +
                    inventory.locales.length +
                    " 域文件=" +
                    inventory.domainFiles +
                    " 键总数=" +
                    inventory.total +
                    " —— 门什么都没扫到，不等于绿",
            );
        return 1;
    }

    const counts = {
        locales: inventory.locales.length,
        total: inventory.total,
        unique: inventory.unique,
        domainFiles: inventory.domainFiles,
    };

    if (options.writeBaseline) {
        if (inventory.collisions.length > 0) {
            const payload = {
                ok: false,
                error: "E_TOP_LEVEL_COLLISION",
                counts,
                collisions: inventory.collisions,
            };
            if (options.json) console.log(JSON.stringify(payload, null, 4));
            else {
                console.error(
                    "[check-i18n-key-invariant] E_TOP_LEVEL_COLLISION: 拒绝用碰撞树重建基线（先修域文件顶层键归属）",
                );
                printCollisions(inventory.collisions);
            }
            return 1;
        }
        const current = readBaseline(options.baselinePath);
        const decision = decideWriteBaseline(current.baseline, inventory, {
            allowKeyLoss: options.allowKeyLoss,
        });
        if (!decision.write) {
            const payload = { ok: false, error: decision.error, counts, lost: decision.lost };
            if (options.json) console.log(JSON.stringify(payload, null, 4));
            else {
                console.error(
                    "[check-i18n-key-invariant] " +
                        decision.error +
                        ": 新清单比基线少 " +
                        decision.lost.length +
                        " 个键，拒绝静默覆盖（确需删除加 --allow-key-loss）",
                );
                printLost(decision.lost);
            }
            return 1;
        }
        const baseline = buildBaseline(inventory);
        writeBaselineFile(options.baselinePath, baseline);
        const payload = {
            ok: true,
            written: toPosix(options.baselinePath),
            counts,
            lost: decision.lost,
        };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else {
            console.log(
                "[check-i18n-key-invariant] WROTE baseline " +
                    toPosix(options.baselinePath) +
                    " locales=" +
                    counts.locales +
                    " total=" +
                    counts.total +
                    " unique=" +
                    counts.unique +
                    " lost=" +
                    decision.lost.length,
            );
            printLost(decision.lost);
        }
        return 0;
    }

    const current = readBaseline(options.baselinePath);
    if (current.error) {
        const payload = { ok: false, error: current.error, counts };
        if (options.json) console.log(JSON.stringify(payload, null, 4));
        else console.error("[check-i18n-key-invariant] " + current.error);
        return 1;
    }

    const diff = compareBaseline(current.baseline, inventory);
    const payload = {
        ok: diff.ok,
        error: diff.error,
        counts,
        collisions: diff.collisions,
        lost: diff.lost,
        added: diff.added,
        missingLocales: diff.missingLocales,
        extraLocales: diff.extraLocales,
        totalMismatch: diff.totalMismatch,
    };
    if (options.json) {
        console.log(JSON.stringify(payload, null, 4));
        return diff.ok ? 0 : 1;
    }

    if (!diff.ok) {
        console.error(
            "[check-i18n-key-invariant] " +
                diff.error +
                ": lost=" +
                diff.lost.length +
                " added=" +
                diff.added.length +
                " collisions=" +
                diff.collisions.length +
                " missingLocales=" +
                diff.missingLocales.length +
                " extraLocales=" +
                diff.extraLocales.length +
                " locales=" +
                counts.locales +
                " domains=" +
                counts.domainFiles +
                " total=" +
                counts.total +
                " unique=" +
                counts.unique,
        );
        if (diff.collisions.length > 0) {
            console.error("顶层键碰撞（同一 locale 下两个域文件写同一个根键，后者整棵覆盖前者）：");
            printCollisions(diff.collisions);
        }
        if (diff.lost.length > 0) {
            console.error(
                "丢失的键（i18n 扁平键集合比基线收缩，通常是域文件顶层键撞车导致浅合并覆盖）：",
            );
            printLost(diff.lost);
        }
        if (diff.added.length > 0) {
            console.error("新增的键（确认无误后跑 --write-baseline 显式更新基线）：");
            for (const item of diff.added.slice(0, 30)) {
                console.error(
                    `  + ${item.key}  (baseline count=${item.expected}, now=${item.actual})`,
                );
            }
        }
        for (const locale of diff.missingLocales) console.error("  - locale 消失: " + locale);
        for (const locale of diff.extraLocales) console.error("  + locale 新增: " + locale);
        if (diff.totalMismatch)
            console.error("  total/unique 漂移: " + JSON.stringify(diff.totalMismatch));
        return 1;
    }

    console.log(
        "[check-i18n-key-invariant] PASS locales=" +
            counts.locales +
            " domains=" +
            counts.domainFiles +
            " total=" +
            counts.total +
            " unique=" +
            counts.unique,
    );
    return 0;
}

const invokedDirectly =
    process.argv[1] !== undefined &&
    import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
if (invokedDirectly) {
    runCli(process.argv.slice(2)).then((code) => process.exit(code));
}
