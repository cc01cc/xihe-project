/**
 * i18n key 不变量的扫描/盘点/基线构建与比较内核。
 *
 * <p>由 `check-i18n-key-invariant.mjs` 拆分而来。
 */
import fs from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";
import { flattenI18nKeys } from "../../../src/i18n/flatten-keys.ts";

export const HERE = path.resolve(import.meta.dirname, "..", "..");
export const UI_ROOT = path.resolve(HERE, "..");
export const DEFAULT_I18N_DIR = path.join(UI_ROOT, "src", "i18n");
export const DEFAULT_BASELINE = path.join(HERE, "i18n-key-baseline.json");

export const BASELINE_COMMENT =
    "i18n 扁平键不变量基线：由 flatten-keys.ts 的同一求值路径产出，逐键比对。" +
    "只能由 node scripts/check-i18n-key-invariant.mjs --write-baseline 生成；丢键默认拒绝覆盖，" +
    "确需删除必须再加 --allow-key-loss 并在提交说明里写明原因。勿手改。";

/** 路径统一成正斜杠（错误信息与基线跨平台稳定）。 */
export function toPosix(p) {
    return String(p).split(path.sep).join("/");
}

/** 排序用的稳定比较（避免 locale/平台相关的默认排序差异）。 */
export function byString(a, b) {
    return a < b ? -1 : a > b ? 1 : 0;
}

/**
 * 扫描 `messages/*.ts` 的顶层结构（Node 原生 TS 剥离 + 模块加载，不手写 parser）：
 * 返回出现的 locale 名，以及同一 `locale::顶层根键` 被多个域文件声明的碰撞清单。
 * **不参与叶子键抽取**（叶子只来自 `flattenI18nKeys`），所以不会与消费方口径分叉。
 *
 * 同一判据必须能吃两种形状 —— 普通域（`mod.messages`，locale 块下是第一层根键）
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

    const collectLeaves = ({ node, prefix, locale, root, name }) => {
        if (typeof node === "string") {
            if (prefix === "") return;
            const id = locale + "::" + root + "." + prefix;
            if (!leafOwners.has(id)) leafOwners.set(id, []);
            leafOwners.get(id).push(name);
            return;
        }
        if (!node || typeof node !== "object") return;
        for (const [key, value] of Object.entries(node)) {
            collectLeaves({
                node: value,
                prefix: prefix ? prefix + "." + key : key,
                locale,
                root,
                name,
            });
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
                collectLeaves({ node: subtree, prefix: "", locale, root: shardRoot, name });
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
            const [locale, pathKey] = id.split("::");
            const root = pathKey.includes(".") ? pathKey.slice(0, pathKey.indexOf(".")) : pathKey;
            collisions.push({ locale, root, path: pathKey, files: unique });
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
    // 把它降级成「叶子清单为空」，让上层用 `E_TOP_LEVEL_COLLISION` 逐条点名；
    // 深合并能成功的碰撞（不同叶子、同根）仍照常抽叶子。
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
